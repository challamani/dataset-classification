package com.practice.dataclassification.multigroup;

import com.google.gson.JsonObject;
import com.practice.dataclassification.multigroup.model.ClassificationTreeRequest;
import com.practice.dataclassification.multigroup.repository.CommonDatasetRepository;
import com.practice.dataclassification.multigroup.service.ClassificationTreeService;
import com.practice.dataclassification.multigroup.service.DatasetClassificationMetaReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfSystemProperty(named = "largeDatasetTest", matches = "true")
class LargeDatasetTest {
    @TempDir Path temp;

    @Test
    void classifiesTwoMillionRecordsWithOneHundredThousandLeafGroups() {
        CommonDatasetRepository repository = new CommonDatasetRepository(temp.toString());
        repository.saveFrom("employee", consumer -> {
            for (int i = 0; i < 2_000_000; i++) {
                JsonObject record = new JsonObject();
                record.addProperty("superDepartment", "Engineering");
                record.addProperty("department", "D" + i % 1_000);
                record.addProperty("skill", "S" + (i / 1_000) % 100);
                consumer.accept(record);
            }
        });

        var service = new ClassificationTreeService(new DatasetClassificationMetaReader(), repository);
        var root = service.getClassificationTree(new ClassificationTreeRequest("employee", "superDepartment.department.skill"));
        assertEquals(1, root.getChildren().size());
        var engineering = root.getChildren().get(0);
        assertEquals(2_000_000, engineering.getRecordsCount());
        assertEquals(1_000, engineering.getChildren().size());
        engineering.getChildren().forEach(department -> {
            assertEquals(2_000, department.getRecordsCount());
            assertEquals(100, department.getChildren().size());
            department.getChildren().forEach(skill -> assertEquals(20, skill.getRecordsCount()));
        });
    }
}
