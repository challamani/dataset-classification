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
    void classifiesAnEmptyDataset() {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        repository.saveFrom("employee", consumer -> { });
        var tree = service(repository).getClassificationTree(
                new ClassificationTreeRequest("employee", "superDepartment.department.skill"));
        assertTrue(tree.getChildren().isEmpty());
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
    void importsAllSheetsOnlyWhenRequested() throws Exception {
        byte[] workbook = multiSheetWorkbook("""
                <row r="1"><c r="A1" t="inlineStr"><is><t>superDepartment</t></is></c><c r="B1" t="inlineStr"><is><t>department</t></is></c><c r="C1" t="inlineStr"><is><t>skill</t></is></c></row>
                <row r="2"><c r="A2" t="inlineStr"><is><t>A</t></is></c><c r="B2" t="inlineStr"><is><t>B</t></is></c><c r="C2" t="inlineStr"><is><t>D</t></is></c></row>
                """);
        CommonDatasetRepository firstOnly = new CommonDatasetRepository(temp.resolve("first").toString());
        mvc(firstOnly).perform(multipart("/api/dataset/employee/xlsx")
                .file(new MockMultipartFile("file", "data.xlsx", "application/octet-stream", workbook)))
                .andExpect(status().isCreated());
        var request = new ClassificationTreeRequest("employee", "superDepartment.department.skill");
        assertEquals(1, service(firstOnly).getClassificationTree(request).getChildren().get(0).getRecordsCount());

        CommonDatasetRepository all = new CommonDatasetRepository(temp.resolve("all").toString());
        mvc(all).perform(multipart("/api/dataset/employee/xlsx")
                .file(new MockMultipartFile("file", "data.xlsx", "application/octet-stream", workbook))
                .param("allSheets", "true"))
                .andExpect(status().isCreated());
        var department = service(all).getClassificationTree(request).getChildren().get(0).getChildren().get(0);
        assertEquals(2, department.getRecordsCount());
        assertEquals(List.of("C", "D"), department.getChildren().stream().map(ClassificationTreeNode::getLabel).toList());
    }

    @Test
    void mismatchedSheetHeadersDoNotPublishEarlierSheets() throws Exception {
        Path file = temp.resolve("mismatch.xlsx");
        Files.write(file, multiSheetWorkbook("""
                <row r="1"><c r="A1" t="inlineStr"><is><t>different</t></is></c></row>
                """));
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        assertThrows(RuntimeException.class, () -> repository.saveFrom("employee",
                consumer -> new XlsxRecordReader().read(file, true, consumer)));
        List<Object> records = new ArrayList<>();
        repository.forEach("employee", records::add);
        assertTrue(records.isEmpty());
    }

    @Test
    void rejectsDuplicateWorksheetTargets() throws Exception {
        Path file = temp.resolve("duplicate.xlsx");
        Files.write(file, multiSheetWorkbook("", "worksheets/sheet1.xml"));
        assertThrows(IOException.class, () -> new XlsxRecordReader().read(file, true, record -> fail("Duplicate sheet")));
    }

    @Test
    void readsSharedStringsAcrossBufferBoundariesAndCacheEvictions() throws Exception {
        String large = "x".repeat(70_000) + "中";
        StringBuilder strings = new StringBuilder("<si><t>value</t></si><si><t>").append(large).append("</t></si>");
        StringBuilder rows = new StringBuilder("<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c></row>");
        for (int i = 0; i < 7_000; i++) {
            strings.append("<si><t>id-").append(i).append("</t></si>");
            rows.append("<row r=\"").append(i + 2).append("\"><c r=\"A").append(i + 2)
                    .append("\" t=\"s\"><v>").append(i + 2).append("</v></c></row>");
        }
        rows.append("<row r=\"7002\"><c r=\"A7002\" t=\"s\"><v>1</v></c></row>");
        rows.append("<row r=\"7003\"><c r=\"A7003\" t=\"s\"><v>2</v></c></row>");
        Path file = temp.resolve("strings.xlsx");
        Files.write(file, workbook(rows.toString(), strings.toString()));
        int[] count = {0};
        new XlsxRecordReader().read(file, record -> {
            String expected = count[0] < 7000 ? "id-" + count[0] : count[0] == 7000 ? large : "id-0";
            assertEquals(expected, record.get("value").getAsString());
            count[0]++;
        });
        assertEquals(7002, count[0]);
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

    private byte[] multiSheetWorkbook(String secondRows) throws IOException {
        return multiSheetWorkbook(secondRows, "worksheets/sheet2.xml");
    }

    private byte[] multiSheetWorkbook(String secondRows, String secondTarget) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            entry(zip, "xl/workbook.xml", """
                    <workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId5"/><sheet r:id="rId7"/></sheets></workbook>
                    """);
            entry(zip, "xl/_rels/workbook.xml.rels", """
                    <Relationships><Relationship Id="rId7" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="%s"/><Relationship Id="rId5" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>
                    """.formatted(secondTarget));
            entry(zip, "xl/worksheets/sheet1.xml", """
                    <worksheet><sheetData>
                    <row r="1"><c r="A1" t="inlineStr"><is><t>superDepartment</t></is></c><c r="B1" t="inlineStr"><is><t>department</t></is></c><c r="C1" t="inlineStr"><is><t>skill</t></is></c></row>
                    <row r="2"><c r="A2" t="inlineStr"><is><t>A</t></is></c><c r="B2" t="inlineStr"><is><t>B</t></is></c><c r="C2" t="inlineStr"><is><t>C</t></is></c></row>
                    </sheetData></worksheet>
                    """);
            entry(zip, "xl/worksheets/sheet2.xml", "<worksheet><sheetData>" + secondRows + "</sheetData></worksheet>");
        }
        return output.toByteArray();
    }

    private void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
