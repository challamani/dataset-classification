package com.practice.dataclassification.multigroup.repository;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

@Repository
public class CommonDatasetRepository {
    private final Path root;

    public CommonDatasetRepository(@Value("${dataset.storage-dir:./data}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    @FunctionalInterface
    public interface RecordSource {
        void read(Consumer<JsonObject> consumer) throws IOException;
    }

    public void save(String entityName, JsonObject record) {
        saveFrom(entityName, consumer -> consumer.accept(record));
    }

    public void saveAll(String entityName, List<JsonObject> records) {
        saveFrom(entityName, records::forEach);
    }

    // Each upload is published as one immutable chunk, so readers never see partial uploads.
    public void saveFrom(String entityName, RecordSource source) {
        Path directory = datasetDirectory(entityName);
        Path temporary = null;
        try {
            Files.createDirectories(directory);
            temporary = Files.createTempFile(directory, ".upload-", ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                source.read(record -> {
                    if (record == null) {
                        throw new IllegalArgumentException("Dataset records must be JSON objects");
                    }
                    try {
                        writer.write(record.toString());
                        writer.newLine();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
            Path destination = directory.resolve(UUID.randomUUID() + ".jsonl");
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("Dataset storage must support atomic file moves", e);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save dataset " + entityName, e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    throw new UncheckedIOException("Could not remove temporary dataset upload", e);
                }
            }
        }
    }

    public void forEach(String datasetName, Consumer<JsonObject> consumer) {
        Path directory = datasetDirectory(datasetName);
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException("Dataset not found: " + datasetName);
        }
        try {
            List<Path> chunks;
            try (Stream<Path> files = Files.list(directory)) {
                chunks = files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                        .sorted().toList();
            }
            for (Path chunk : chunks) {
                try (BufferedReader reader = Files.newBufferedReader(chunk, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        consumer.accept(JsonParser.parseString(line).getAsJsonObject());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read dataset " + datasetName, e);
        }
    }

    private Path datasetDirectory(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Dataset name must contain only letters, numbers, underscores or hyphens");
        }
        return root.resolve(name);
    }
}
