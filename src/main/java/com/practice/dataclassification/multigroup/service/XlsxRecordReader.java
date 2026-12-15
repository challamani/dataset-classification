package com.practice.dataclassification.multigroup.service;

import com.google.gson.JsonObject;
import org.springframework.stereotype.Component;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads the first XLSX worksheet without loading the workbook or shared strings into heap. */
@Component
public class XlsxRecordReader {
    private static final long MAX_XML_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_CELL_CHARS = 1_000_000;
    private static final int MAX_COLUMNS = 16_384;

    public void read(Path file, Consumer<JsonObject> consumer) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile()); SharedStrings strings = new SharedStrings()) {
            ZipEntry shared = zip.getEntry("xl/sharedStrings.xml");
            if (shared != null) {
                readSharedStrings(zip, shared, strings);
            }
            readSheet(zip, requiredEntry(zip, firstSheetPath(zip)), strings, consumer);
        } catch (XMLStreamException e) {
            throw new IOException("Invalid XLSX XML", e);
        }
    }

    private String firstSheetPath(ZipFile zip) throws IOException, XMLStreamException {
        String relationship = null;
        try (InputStream input = open(zip, requiredEntry(zip, "xl/workbook.xml"))) {
            XMLStreamReader xml = xml(input);
            try {
                while (xml.hasNext()) {
                    if (next(xml) == XMLStreamConstants.START_ELEMENT && "sheet".equals(xml.getLocalName())) {
                        relationship = xml.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id");
                        break;
                    }
                }
            } finally {
                xml.close();
            }
        }
        if (relationship == null) {
            throw new IOException("XLSX has no worksheet");
        }
        try (InputStream input = open(zip, requiredEntry(zip, "xl/_rels/workbook.xml.rels"))) {
            XMLStreamReader xml = xml(input);
            try {
                while (xml.hasNext()) {
                    if (next(xml) == XMLStreamConstants.START_ELEMENT && "Relationship".equals(xml.getLocalName())
                            && relationship.equals(xml.getAttributeValue(null, "Id"))) {
                        String target = xml.getAttributeValue(null, "Target");
                        String type = xml.getAttributeValue(null, "Type");
                        if ("External".equalsIgnoreCase(xml.getAttributeValue(null, "TargetMode"))
                                || target == null || type == null || !type.endsWith("/worksheet")) {
                            throw new IOException("First XLSX sheet is not an internal worksheet");
                        }
                        Path path = target.startsWith("/") ? Path.of(target.substring(1)) : Path.of("xl").resolve(target);
                        String normalized = path.normalize().toString().replace('\\', '/');
                        if (!normalized.startsWith("xl/worksheets/")) {
                            throw new IOException("Invalid worksheet path");
                        }
                        return normalized;
                    }
                }
            } finally {
                xml.close();
            }
        }
        throw new IOException("XLSX worksheet relationship not found");
    }

    private void readSharedStrings(ZipFile zip, ZipEntry entry, SharedStrings strings) throws IOException, XMLStreamException {
        try (InputStream input = open(zip, entry)) {
            XMLStreamReader xml = xml(input);
            try {
                StringBuilder value = null;
                boolean text = false;
                boolean phonetic = false;
                while (xml.hasNext()) {
                    int event = next(xml);
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        switch (xml.getLocalName()) {
                            case "si" -> value = new StringBuilder();
                            case "rPh" -> phonetic = true;
                            case "t" -> text = !phonetic;
                            default -> { }
                        }
                    } else if (event == XMLStreamConstants.CHARACTERS && text && value != null) {
                        append(value, xml.getText());
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        switch (xml.getLocalName()) {
                            case "t" -> text = false;
                            case "rPh" -> phonetic = false;
                            case "si" -> { strings.add(value.toString()); value = null; }
                            default -> { }
                        }
                    }
                }
            } finally {
                xml.close();
            }
        }
    }

    private void readSheet(ZipFile zip, ZipEntry entry, SharedStrings strings, Consumer<JsonObject> consumer)
            throws IOException, XMLStreamException {
        try (InputStream input = open(zip, entry)) {
            XMLStreamReader xml = xml(input);
            try {
                List<String> headers = null;
                List<String> row = null;
                String type = null;
                int column = -1;
                StringBuilder value = null;
                boolean text = false;
                boolean formula = false;
                boolean cached = false;
                boolean phonetic = false;
                while (xml.hasNext()) {
                    int event = next(xml);
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        switch (xml.getLocalName()) {
                            case "row" -> row = new ArrayList<>();
                            case "c" -> {
                                if (row == null) throw new IOException("Cell outside worksheet row");
                                column = columnIndex(xml.getAttributeValue(null, "r"));
                                type = xml.getAttributeValue(null, "t");
                                value = new StringBuilder();
                                formula = false;
                                cached = false;
                            }
                            case "f" -> formula = true;
                            case "rPh" -> phonetic = true;
                            case "v" -> { if (value != null) { text = true; cached = true; } }
                            case "t" -> { if (value != null && !phonetic) text = true; }
                            default -> { }
                        }
                    } else if (event == XMLStreamConstants.CHARACTERS && text) {
                        append(value, xml.getText());
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        switch (xml.getLocalName()) {
                            case "v", "t" -> text = false;
                            case "rPh" -> phonetic = false;
                            case "c" -> {
                                while (row.size() <= column) row.add(null);
                                String cell = value.toString();
                                if (formula && (!cached || cell.isEmpty()))
                                    throw new IOException("Formula cell has no cached value");
                                if ("s".equals(type)) cell = strings.get(Integer.parseInt(cell));
                                else if ("b".equals(type)) {
                                    if (!"0".equals(cell) && !"1".equals(cell)) throw new IOException("Invalid boolean cell");
                                    cell = "1".equals(cell) ? "true" : "false";
                                } else if ("e".equals(type)) throw new IOException("XLSX contains an error cell");
                                else if (type != null && !Set.of("n", "str", "inlineStr", "d").contains(type))
                                    throw new IOException("Unsupported XLSX cell type: " + type);
                                row.set(column, cell);
                                value = null;
                            }
                            case "row" -> {
                                if (headers == null) {
                                    headers = row;
                                    Set<String> seen = new HashSet<>();
                                    for (String header : headers) {
                                        if (header == null || header.isBlank() || !seen.add(header))
                                            throw new IOException("XLSX headers must be nonempty and unique");
                                    }
                                    if (headers.isEmpty()) throw new IOException("XLSX header row is empty");
                                } else if (row.stream().anyMatch(cell -> cell != null && !cell.isEmpty())) {
                                    if (row.size() > headers.size()) throw new IOException("XLSX row has more columns than its header");
                                    JsonObject record = new JsonObject();
                                    for (int i = 0; i < row.size(); i++) {
                                        if (row.get(i) != null) record.addProperty(headers.get(i), row.get(i));
                                    }
                                    consumer.accept(record);
                                }
                                row = null;
                            }
                            default -> { }
                        }
                    }
                }
                if (headers == null) throw new IOException("XLSX worksheet is empty");
            } finally {
                xml.close();
            }
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            throw new IOException("Invalid XLSX cell value", e);
        }
    }

    private int columnIndex(String reference) throws IOException {
        if (reference == null) throw new IOException("XLSX cell has no reference");
        int index = 0;
        int position = 0;
        while (position < reference.length() && reference.charAt(position) >= 'A' && reference.charAt(position) <= 'Z') {
            index = index * 26 + reference.charAt(position++) - 'A' + 1;
            if (index > MAX_COLUMNS) throw new IOException("XLSX column limit exceeded");
        }
        if (index == 0 || position == reference.length()) throw new IOException("Invalid XLSX cell reference");
        return index - 1;
    }

    private void append(StringBuilder builder, String text) throws IOException {
        if (builder.length() + text.length() > MAX_CELL_CHARS) throw new IOException("XLSX cell is too large");
        builder.append(text);
    }

    private ZipEntry requiredEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new IOException("Missing XLSX entry: " + name);
        return entry;
    }

    private InputStream open(ZipFile zip, ZipEntry entry) throws IOException {
        return new FilterInputStream(zip.getInputStream(entry)) {
            long count;
            @Override public int read() throws IOException {
                int result = in.read();
                if (result != -1 && ++count > MAX_XML_BYTES) throw new IOException("XLSX XML entry too large");
                return result;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int result = in.read(b, off, len);
                if (result > 0 && (count += result) > MAX_XML_BYTES) throw new IOException("XLSX XML entry too large");
                return result;
            }
        };
    }

    private XMLStreamReader xml(InputStream input) throws XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
        return factory.createXMLStreamReader(input);
    }

    private int next(XMLStreamReader xml) throws XMLStreamException, IOException {
        int event = xml.next();
        if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE)
            throw new IOException("DTD and entity references are not supported in XLSX");
        return event;
    }

    private static final class SharedStrings implements AutoCloseable {
        private final Path dataPath;
        private final Path indexPath;
        private final RandomAccessFile data;
        private final RandomAccessFile index;

        SharedStrings() throws IOException {
            dataPath = Files.createTempFile("xlsx-strings-", ".data");
            indexPath = Files.createTempFile("xlsx-strings-", ".index");
            data = new RandomAccessFile(dataPath.toFile(), "rw");
            index = new RandomAccessFile(indexPath.toFile(), "rw");
        }

        void add(String value) throws IOException {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            index.writeLong(data.getFilePointer());
            data.writeInt(bytes.length);
            data.write(bytes);
        }

        String get(int id) throws IOException {
            if (id < 0 || (long) id * Long.BYTES >= index.length()) throw new IOException("Invalid shared string index");
            index.seek((long) id * Long.BYTES);
            data.seek(index.readLong());
            int length = data.readInt();
            byte[] bytes = new byte[length];
            data.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        @Override public void close() throws IOException {
            try (data; index) {
                // Close both files before deleting them.
            } finally {
                try {
                    Files.deleteIfExists(dataPath);
                } finally {
                    Files.deleteIfExists(indexPath);
                }
            }
        }
    }
}
