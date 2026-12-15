package com.practice.dataclassification.multigroup;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClassificationHttpIntegrationTest {
    @TempDir
    static Path storage;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("dataset.storage-dir", () -> storage.toString());
    }

    @Autowired
    TestRestTemplate client;

    @Test
    void acceptsRecordsAndReturnsClassificationOverHttp() {
        String records = """
                [{"superDepartment":"Engineering","department":"Platform","skill":"Java"},
                 {"superDepartment":"Engineering","department":"Platform","skill":"Java"},
                 {"superDepartment":"Engineering","department":"Platform","skill":"Go"}]
                """;
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> upload = client.postForEntity("/api/dataset/employee/records",
                new HttpEntity<>(records, headers), String.class);
        assertEquals(HttpStatus.CREATED, upload.getStatusCode());

        ResponseEntity<JsonNode> response = client.getForEntity(
                "/api/classificationTree/employee/superDepartment.department.skill", JsonNode.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        JsonNode department = response.getBody().path("decisionTree").path("children").get(0)
                .path("children").get(0);
        assertEquals(3, department.path("recordsCount").asInt());
        assertEquals("Go", department.path("children").get(0).path("label").asText());
        assertEquals(1, department.path("children").get(0).path("recordsCount").asInt());
        assertEquals("Java", department.path("children").get(1).path("label").asText());
        assertEquals(2, department.path("children").get(1).path("recordsCount").asInt());
    }
}
