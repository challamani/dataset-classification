package com.practice.dataclassification.multigroup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.practice.dataclassification.multigroup.model.ClassificationTreeNode;
import com.practice.dataclassification.multigroup.model.ClassificationTreeRequest;
import com.practice.dataclassification.multigroup.repository.CommonDatasetRepository;
import com.practice.dataclassification.multigroup.service.ClassificationTreeService;
import com.practice.dataclassification.multigroup.service.XlsxRecordReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.practice.dataclassification.multigroup.controller.DatasetController;
import com.practice.dataclassification.multigroup.controller.ApiExceptionHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ClassificationIntegrationTest {
    @TempDir Path temp;

    @Test
    void streamsJsonAndAggregatesCaseInsensitiveGroups() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        MockMvc mvc = mvc(repository);
        mvc.perform(post("/api/dataset/employee/records").contentType("application/json").content("""
                [{"superDepartment":"A|B","department":"Finance","skill":"Java"},
                 {"superDepartment":"a|b","department":"FINANCE","skill":"java"},
                 {"superDepartment":"A|B","department":"Finance","skill":"SQL"}]
                """)).andExpect(status().isCreated());

        ClassificationTreeNode tree = service(repository).getClassificationTree(
                new ClassificationTreeRequest("employee", "superDepartment.department.skill"));
        ClassificationTreeNode department = tree.getChildren().get(0).getChildren().get(0);
        assertEquals(2, department.getChildren().size());
        assertEquals(3, department.getRecordsCount());
        assertEquals(2, department.getChildren().get(0).getRecordsCount());
        assertEquals("A|B.Finance", department.getName());
        assertEquals("A|B_Finance_Java.csv", department.getChildren().get(0).getFileName());
    }

    @Test
    void numericSplitsUseLabelsAndCorrectBoundaries() {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        repository.saveFrom("order", consumer -> {
            for (int price : new int[]{4999, 5000, 9999, 10000, 10001}) {
                consumer.accept(com.google.gson.JsonParser.parseString(
                        "{\"category\":\"C\",\"state\":\"S\",\"price\":" + price + ",\"zipCode\":\"Z\"}").getAsJsonObject());
            }
        });
        ClassificationTreeNode state = service(repository).getClassificationTree(
                new ClassificationTreeRequest("order", "category.state.price.zipCode"))
                .getChildren().get(0).getChildren().get(0);
        assertEquals(5, state.getRecordsCount());
        assertEquals(List.of("greaterThan10K", "lessThan5K", "priceBetween"),
                state.getChildren().stream().map(ClassificationTreeNode::getLabel).toList());
        assertEquals(List.of(1, 1, 2), state.getChildren().stream().map(ClassificationTreeNode::getRecordsCount).toList());
        assertEquals("C.S.priceBetween.Z", state.getChildren().get(2).getChildren().get(0).getName());
    }

    @Test
    void rejectsPartialJsonAndDoesNotPublishIt() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        MockMvc mvc = mvc(repository);
        mvc.perform(post("/api/dataset/employee/records")
                .contentType("application/json").content("[{\"skill\":\"Java\"},"))
                .andExpect(status().isBadRequest());
        List<Object> records = new ArrayList<>();
        repository.forEach("employee", records::add);
        assertTrue(records.isEmpty());
    }

    @Test
    void preservesDistinctPathsForDotsAndPercentCharacters() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        mvc(repository).perform(post("/api/dataset/employee/records").contentType("application/json").content("""
                [{"superDepartment":"A.B","department":"C","skill":"%"},
                 {"superDepartment":"A","department":"B.C","skill":""},
                 {"superDepartment":"ROOT","department":"D","skill":"S"}]
                """)).andExpect(status().isCreated());
        var flat = service(repository).getFlatClassificationNodeRelations(
                new ClassificationTreeRequest("employee", "superDepartment.department.skill"));
        assertTrue(flat.stream().anyMatch(node -> node.name().equals("A%2EB.C.%25")));
        assertTrue(flat.stream().anyMatch(node -> node.name().equals("A.B%2EC.%00")));
        assertTrue(flat.stream().anyMatch(node -> node.name().equals("ROOT.D") && node.parentNode().equals("ROOT")));
    }

    @Test
    void uploadsXlsxWithSharedAndInlineStrings() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        MockMvc mvc = mvc(repository);
        byte[] xlsx = workbook("""
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="C1" t="s"><v>2</v></c></row>
                <row r="2"><c r="A2" t="s"><v>3</v></c><c r="B2" t="inlineStr"><is><t>Finance</t></is></c><c r="C2" t="s"><v>4</v></c></row>
                """, """
                <si><t>superDepartment</t></si><si><t>department</t></si><si><t>skill</t></si>
                <si><r><t>Eng</t></r><r><t>ineering</t></r></si><si><t>Java</t></si>
                """);
        mvc.perform(multipart("/api/dataset/employee/xlsx")
                .file(new MockMultipartFile("file", "data.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", xlsx)))
                .andExpect(status().isCreated());
        ClassificationTreeNode leaf = service(repository).getClassificationTree(
                new ClassificationTreeRequest("employee", "superDepartment.department.skill"))
                .getChildren().get(0).getChildren().get(0).getChildren().get(0);
        assertEquals("Engineering.Finance.Java", leaf.getName());
        assertEquals(1, leaf.getRecordsCount());
    }

    @Test
    void invalidXlsxDoesNotPublishEarlierRows() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        Path file = temp.resolve("bad.xlsx");
        Files.write(file, workbook("""
                <row r="1"><c r="A1" t="inlineStr"><is><t>skill</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>Java</t></is></c></row>
                <row r="3"><c r="A3" t="s"><v>999</v></c></row>
                """, ""));
        assertThrows(RuntimeException.class, () -> repository.saveFrom("employee",
                consumer -> new XlsxRecordReader().read(file, consumer)));
        List<Object> records = new ArrayList<>();
        repository.forEach("employee", records::add);
        assertTrue(records.isEmpty());
    }

    @Test
    void rejectsUncachedFormulasAndXmlEntities() throws Exception {
        XlsxRecordReader reader = new XlsxRecordReader();
        Path formula = temp.resolve("formula.xlsx");
        Files.write(formula, workbook("""
                <row r="1"><c r="A1" t="inlineStr"><is><t>skill</t></is></c></row>
                <row r="2"><c r="A2"><f>1+1</f></c></row>
                """, ""));
        assertThrows(IOException.class, () -> reader.read(formula, record -> fail("Must not publish formula")));
        Path entity = temp.resolve("entity.xlsx");
        Files.write(entity, workbook("", "<!DOCTYPE sst [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><sst><si><t>&x;</t></si></sst>"));
        assertThrows(IOException.class, () -> reader.read(entity, record -> fail("Must reject entities")));
    }

    @Test
    void recordsSurviveRepositoryRecreationAndInvalidDatasetNamesAreRejected() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        mvc(repository).perform(post("/api/dataset/employee/record").contentType("application/json")
                .content("{\"skill\":\"Java\"}")).andExpect(status().isCreated());
        List<Object> records = new ArrayList<>();
        new CommonDatasetRepository(temp.toString()).forEach("employee", records::add);
        assertEquals(1, records.size());
        assertThrows(IllegalArgumentException.class, () -> repository.forEach("../other", record -> { }));
    }

    @Test
    void concurrentRequestsDoNotShareTreeState() throws Exception {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        mvc(repository).perform(post("/api/dataset/employee/records").contentType("application/json")
                .content("[{\"superDepartment\":\"A\",\"department\":\"B\",\"skill\":\"C\",\"project\":\"D\",\"team\":\"E\"}]"))
                .andExpect(status().isCreated());
        ClassificationTreeService service = service(repository);
        try (var executor = Executors.newFixedThreadPool(4)) {
            var tasks = java.util.stream.IntStream.range(0, 100).<java.util.concurrent.Callable<String>>mapToObj(i -> () -> {
                String option = i % 2 == 0 ? "superDepartment.department.skill" : "superDepartment.department.project.team";
                return service.getClassificationTree(new ClassificationTreeRequest("employee", option))
                        .getChildren().get(0).getChildren().get(0).getChildren().get(0).getLabel();
            }).toList();
            var results = executor.invokeAll(tasks);
            for (int i = 0; i < results.size(); i++) assertEquals(i % 2 == 0 ? "C" : "D", results.get(i).get());
        }
    }

    private MockMvc mvc(CommonDatasetRepository repository) {
        return MockMvcBuilders.standaloneSetup(new DatasetController(repository, new XlsxRecordReader(), new ObjectMapper()))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private ClassificationTreeService service(CommonDatasetRepository repository) {
        return new ClassificationTreeService(new com.practice.dataclassification.multigroup.service.DatasetClassificationMetaReader(), repository);
    }

    private byte[] workbook(String rows, String strings) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            entry(zip, "xl/workbook.xml", """
                    <workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId5"/></sheets></workbook>
                    """);
            entry(zip, "xl/_rels/workbook.xml.rels", """
                    <Relationships><Relationship Id="rId5" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet7.xml"/></Relationships>
                    """);
            entry(zip, "xl/sharedStrings.xml", strings.startsWith("<!DOCTYPE") ? strings : "<sst>" + strings + "</sst>");
            entry(zip, "xl/worksheets/sheet7.xml", "<worksheet><sheetData>" + rows + "</sheetData></worksheet>");
        }
        return output.toByteArray();
    }

    private void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
