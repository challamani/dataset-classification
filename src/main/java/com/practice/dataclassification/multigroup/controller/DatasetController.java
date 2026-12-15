package com.practice.dataclassification.multigroup.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.practice.dataclassification.multigroup.repository.CommonDatasetRepository;
import com.practice.dataclassification.multigroup.service.XlsxRecordReader;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@RestController
@RequiredArgsConstructor
public class DatasetController {
    private final CommonDatasetRepository repository;
    private final XlsxRecordReader xlsxReader;
    private final ObjectMapper objectMapper;

    @PostMapping("/api/dataset/{datasetName}/record")
    public ResponseEntity<String> saveRecord(@PathVariable String datasetName, @RequestBody JsonNode record) {
        if (!record.isObject()) throw new IllegalArgumentException("Expected a JSON object");
        repository.save(datasetName, com.google.gson.JsonParser.parseString(record.toString()).getAsJsonObject());
        return ResponseEntity.status(HttpStatus.CREATED).body("success");
    }

    @PostMapping(value = "/api/dataset/{datasetName}/records", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveRecords(@PathVariable String datasetName, HttpServletRequest request) {
        repository.saveFrom(datasetName, consumer -> {
            try (JsonParser parser = objectMapper.getFactory().createParser(request.getInputStream())) {
                if (parser.nextToken() != JsonToken.START_ARRAY) throw new IllegalArgumentException("Expected a JSON array");
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    if (parser.currentToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException("Expected a JSON object");
                    JsonNode record = objectMapper.readTree(parser);
                    consumer.accept(com.google.gson.JsonParser.parseString(record.toString()).getAsJsonObject());
                }
                if (parser.nextToken() != null) throw new IllegalArgumentException("Unexpected content after JSON array");
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Invalid JSON array", e);
            }
        });
        return ResponseEntity.status(HttpStatus.CREATED).body("success");
    }

    @PostMapping(value = "/api/dataset/{datasetName}/xlsx", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> saveXlsx(@PathVariable String datasetName, @RequestPart("file") MultipartFile file,
                                           @RequestParam(defaultValue = "false") boolean allSheets) throws IOException {
        Path temporary = Files.createTempFile("dataset-upload-", ".xlsx");
        try {
            file.transferTo(temporary);
            repository.saveFrom(datasetName, consumer -> xlsxReader.read(temporary, allSheets, consumer));
        } finally {
            Files.deleteIfExists(temporary);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body("success");
    }
}
