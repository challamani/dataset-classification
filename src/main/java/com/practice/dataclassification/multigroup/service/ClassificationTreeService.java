package com.practice.dataclassification.multigroup.service;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.practice.dataclassification.multigroup.meta.ClassificationNode;
import com.practice.dataclassification.multigroup.meta.ClassificationOption;
import com.practice.dataclassification.multigroup.meta.DatasetClassificationMeta;
import com.practice.dataclassification.multigroup.meta.Decision;
import com.practice.dataclassification.multigroup.meta.NodeLevel;
import com.practice.dataclassification.multigroup.model.ClassificationTreeNode;
import com.practice.dataclassification.multigroup.model.ClassificationTreeRequest;
import com.practice.dataclassification.multigroup.model.FlatNode;
import com.practice.dataclassification.multigroup.repository.CommonDatasetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Service
@Slf4j
@RequiredArgsConstructor
public class ClassificationTreeService {
    private final DatasetClassificationMetaReader metadataReader;
    private final CommonDatasetRepository repository;

    public ClassificationTreeNode getClassificationTree(ClassificationTreeRequest request) {
        DatasetClassificationMeta metadata = metadataReader.getDatasetClassificationMetadata(request.datasetName());
        if (metadata == null) {
            throw new IllegalArgumentException("Unknown dataset: " + request.datasetName());
        }
        ClassificationOption option = metadata.classificationOptions().stream()
                .filter(item -> item.name().equalsIgnoreCase(request.classificationOption()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown classification option: " + request.classificationOption()));
        List<ClassificationNode> levels = option.nodeLevels().stream()
                .sorted(Comparator.comparingInt(NodeLevel::executionId))
                .map(level -> metadata.classificationNodes().stream()
                        .filter(node -> node.getName().equalsIgnoreCase(level.name()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown classification attribute: " + level.name())))
                .toList();
        if (levels.isEmpty()) {
            throw new IllegalArgumentException("Classification option has no levels");
        }

        Group root = new Group("ROOT", "ROOT", null, null);
        long[] unmatched = {0};
        repository.forEach(request.datasetName(), record -> {
            Group current = root;
            for (ClassificationNode level : levels) {
                String value = value(record, level.getName());
                String label = matchingLabel(level, value);
                if (label == null) {
                    unmatched[0]++;
                    return;
                }
                if (current.children == null) {
                    current.children = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                }
                Group child = current.children.get(label);
                if (child == null) {
                    String name = current == root ? pathSegment(label) : current.name + "." + pathSegment(label);
                    child = new Group(label, name, current.name, level.getAttribute());
                    current.children.put(label, child);
                }
                current = child;
                current.count = Math.addExact(current.count, 1);
            }
        });
        if (unmatched[0] > 0) {
            log.warn("{} records did not match a classification decision for dataset {} and option {}",
                    unmatched[0], request.datasetName(), request.classificationOption());
        }
        ClassificationTreeNode result = new ClassificationTreeNode();
        result.setName("ROOT");
        result.setLabel("ROOT");
        result.setLevel(0);
        result.setChildren(root.children == null ? List.of()
                : root.children.values().stream().map(child -> toNode(child, 1)).toList());
        return result;
    }

    private String pathSegment(String label) {
        return label.isEmpty() ? "%00" : label.replace("%", "%25").replace(".", "%2E");
    }

    private String value(JsonObject record, String name) {
        JsonElement element = record.get(name);
        if (element == null || !element.isJsonPrimitive()) {
            throw new IllegalArgumentException("Record is missing scalar classification attribute: " + name);
        }
        return element.getAsString();
    }

    private String matchingLabel(ClassificationNode node, String value) {
        if (node.getDecisions() == null || node.getDecisions().isEmpty()) {
            throw new IllegalArgumentException("No decisions configured for " + node.getName());
        }
        for (Decision decision : node.getDecisions()) {
            String expected = decision.getValue() == null ? value : decision.getValue();
            boolean matches = switch (decision.getType()) {
                case "STRING_EQ" -> expected.equalsIgnoreCase(value);
                case "NUMBER_EQ" -> Integer.parseInt(expected) == Integer.parseInt(value);
                case "GREATER_THAN" -> Double.parseDouble(value) > Double.parseDouble(expected);
                case "LESS_THAN" -> Double.parseDouble(value) < Double.parseDouble(expected);
                case "BETWEEN" -> {
                    String[] bounds = expected.split(",", -1);
                    if (bounds.length != 2) {
                        throw new IllegalArgumentException("BETWEEN requires two bounds: " + expected);
                    }
                    double number = Double.parseDouble(value);
                    yield number >= Double.parseDouble(bounds[0]) && number <= Double.parseDouble(bounds[1]);
                }
                default -> throw new IllegalArgumentException("Unsupported decision type: " + decision.getType());
            };
            if (matches) {
                return decision.getNodeLabel() == null ? value : decision.getNodeLabel();
            }
        }
        return null;
    }

    private ClassificationTreeNode toNode(Group group, int level) {
        ClassificationTreeNode node = new ClassificationTreeNode();
        node.setName(group.name);
        node.setLabel(group.label);
        node.setParent(group.parent);
        node.setLevel(level);
        node.setRecordsCount(group.count);
        node.setAttribute(group.attribute);
        node.setChildren(group.children == null ? List.of()
                : group.children.values().stream().map(child -> toNode(child, level + 1)).toList());
        if (group.children == null) {
            node.setFileName(group.name.replace('.', '_') + ".csv");
        }
        return node;
    }

    public List<FlatNode> getFlatClassificationNodeRelations(ClassificationTreeRequest request) {
        List<FlatNode> result = new ArrayList<>();
        getClassificationTree(request).getChildren().forEach(node -> populateFlatNodes(node, result));
        return result;
    }

    private void populateFlatNodes(ClassificationTreeNode node, List<FlatNode> result) {
        result.add(new FlatNode(node.getName(), node.getLevel() == 1 ? "" : node.getParent(),
                node.getLabel(), node.getRecordsCount(), node.getAttribute()));
        node.getChildren().forEach(child -> populateFlatNodes(child, result));
    }

    private static final class Group {
        final String label;
        final String name;
        final String parent;
        final String attribute;
        Map<String, Group> children;
        int count;

        Group(String label, String name, String parent, String attribute) {
            this.label = label;
            this.name = name;
            this.parent = parent;
            this.attribute = attribute;
        }
    }
}
