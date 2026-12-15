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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads XLSX worksheets without loading the workbook or shared strings into heap. */
@Component
public class XlsxRecordReader {
    private static final long MAX_XML_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_CELL_CHARS = 1_000_000;
    private static final int MAX_COLUMNS = 16_384;

    public void read(Path file, Consumer<JsonObject> consumer) throws IOException {
        read(file, false, consumer);
    }

    public void read(Path file, boolean allSheets, Consumer<JsonObject> consumer) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile()); SharedStrings strings = new SharedStrings()) {
            ZipEntry shared = zip.getEntry("xl/sharedStrings.xml");
            if (shared != null) {
                readSharedStrings(zip, shared, strings);
            }
            strings.finish();
            List<String> headers = null;
            for (String sheetPath : sheetPaths(zip, allSheets)) {
                headers = readSheet(zip, requiredEntry(zip, sheetPath), strings, headers, consumer);
            }
        } catch (XMLStreamException e) {
            throw new IOException("Invalid XLSX XML", e);
        }
    }

    private List<String> sheetPaths(ZipFile zip, boolean allSheets) throws IOException, XMLStreamException {
        List<String> relationships = new ArrayList<>();
        try (InputStream input = open(zip, requiredEntry(zip, "xl/workbook.xml"))) {
            XMLStreamReader xml = xml(input);
            try {
                while (xml.hasNext()) {
                    if (next(xml) == XMLStreamConstants.START_ELEMENT && "sheet".equals(xml.getLocalName())) {
                        String relationship = xml.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id");
                        if (relationship == null) throw new IOException("XLSX sheet has no relationship");
                        relationships.add(relationship);
                        if (!allSheets) break;
                    }
                }
            } finally {
                xml.close();
            }
        }
        if (relationships.isEmpty()) {
            throw new IOException("XLSX has no worksheet");
        }
        Set<String> requested = new HashSet<>(relationships);
        if (requested.size() != relationships.size()) throw new IOException("Duplicate XLSX worksheet relationship");
        Map<String, String> paths = new java.util.HashMap<>();
        try (InputStream input = open(zip, requiredEntry(zip, "xl/_rels/workbook.xml.rels"))) {
            XMLStreamReader xml = xml(input);
            try {
                while (xml.hasNext()) {
                    if (next(xml) == XMLStreamConstants.START_ELEMENT && "Relationship".equals(xml.getLocalName())
                            && requested.contains(xml.getAttributeValue(null, "Id"))) {
                        String relationship = xml.getAttributeValue(null, "Id");
                        String target = xml.getAttributeValue(null, "Target");
                        String type = xml.getAttributeValue(null, "Type");
                        if ("External".equalsIgnoreCase(xml.getAttributeValue(null, "TargetMode"))
                                || target == null || type == null || !type.endsWith("/worksheet")) {
                            throw new IOException("XLSX sheet is not an internal worksheet");
                        }
                        Path path = target.startsWith("/") ? Path.of(target.substring(1)) : Path.of("xl").resolve(target);
                        String normalized = path.normalize().toString().replace('\\', '/');
                        if (!normalized.startsWith("xl/worksheets/")) {
                            throw new IOException("Invalid worksheet path");
                        }
                        if (paths.putIfAbsent(relationship, normalized) != null)
                            throw new IOException("Duplicate XLSX relationship definition");
                    }
                }
            } finally {
                xml.close();
            }
        }
        List<String> result = new ArrayList<>(relationships.size());
        Set<String> seenPaths = new HashSet<>();
        for (String relationship : relationships) {
            String path = paths.get(relationship);
            if (path == null) throw new IOException("XLSX worksheet relationship not found");
            if (!seenPaths.add(path)) throw new IOException("XLSX worksheets must reference distinct files");
            result.add(path);
        }
        return result;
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

    private List<String> readSheet(ZipFile zip, ZipEntry entry, SharedStrings strings,
                                   List<String> expectedHeaders, Consumer<JsonObject> consumer)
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
                                    if (expectedHeaders != null && !headers.equals(expectedHeaders))
                                        throw new IOException("XLSX worksheets must have identical headers in the same order");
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
                return headers;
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
        private static final int BUFFER_SIZE = 64 * 1024;
        private static final int INDEX_RECORD_SIZE = Long.BYTES + Integer.BYTES;
        private static final int MAX_CACHE_ENTRIES = 4096;
        private static final int MAX_CACHE_BYTES = 2 * 1024 * 1024;
        private final Path dataPath;
        private final Path indexPath;
        private final RandomAccessFile data;
        private final RandomAccessFile index;
        private final ByteBuffer dataBuffer = ByteBuffer.allocate(BUFFER_SIZE);
        private final ByteBuffer indexBuffer = ByteBuffer.allocate(BUFFER_SIZE);
        private final byte[] indexRecord = new byte[INDEX_RECORD_SIZE];
        private final ByteBuffer indexReader = ByteBuffer.wrap(indexRecord);
        private final Map<Integer, String> cache = new LinkedHashMap<>(128, 0.75f, true);
        private long dataOffset;
        private int stringCount;
        private int cacheBytes;

        SharedStrings() throws IOException {
            dataPath = Files.createTempFile("xlsx-strings-", ".data");
            Path createdIndex = null;
            RandomAccessFile openedData = null;
            RandomAccessFile openedIndex = null;
            try {
                createdIndex = Files.createTempFile("xlsx-strings-", ".index");
                openedData = new RandomAccessFile(dataPath.toFile(), "rw");
                openedIndex = new RandomAccessFile(createdIndex.toFile(), "rw");
            } catch (IOException e) {
                try {
                    if (openedData != null) openedData.close();
                    if (openedIndex != null) openedIndex.close();
                    if (createdIndex != null) Files.deleteIfExists(createdIndex);
                    Files.deleteIfExists(dataPath);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
            indexPath = createdIndex;
            data = openedData;
            index = openedIndex;
        }

        void add(String value) throws IOException {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            if (stringCount == Integer.MAX_VALUE) throw new IOException("Too many XLSX shared strings");
            if (indexBuffer.remaining() < INDEX_RECORD_SIZE) flush(index.getChannel(), indexBuffer);
            indexBuffer.putLong(dataOffset).putInt(bytes.length);
            dataOffset += bytes.length;
            stringCount++;
            int position = 0;
            while (position < bytes.length) {
                if (!dataBuffer.hasRemaining()) flush(data.getChannel(), dataBuffer);
                int length = Math.min(dataBuffer.remaining(), bytes.length - position);
                dataBuffer.put(bytes, position, length);
                position += length;
            }
        }

        void finish() throws IOException {
            flush(index.getChannel(), indexBuffer);
            flush(data.getChannel(), dataBuffer);
        }

        private void flush(FileChannel channel, ByteBuffer buffer) throws IOException {
            buffer.flip();
            while (buffer.hasRemaining()) channel.write(buffer);
            buffer.clear();
        }

        String get(int id) throws IOException {
            if (id < 0 || id >= stringCount) throw new IOException("Invalid shared string index");
            String cached = cache.get(id);
            if (cached != null) return cached;
            index.seek((long) id * INDEX_RECORD_SIZE);
            index.readFully(indexRecord);
            indexReader.rewind();
            long offset = indexReader.getLong();
            int length = indexReader.getInt();
            byte[] bytes = new byte[length];
            data.seek(offset);
            data.readFully(bytes);
            String value = new String(bytes, StandardCharsets.UTF_8);
            int weight = value.length() * 2 + 96;
            if (weight <= MAX_CACHE_BYTES) {
                while (!cache.isEmpty() && (cache.size() >= MAX_CACHE_ENTRIES || cacheBytes + weight > MAX_CACHE_BYTES)) {
                    var entries = cache.entrySet().iterator();
                    var oldest = entries.next();
                    cacheBytes -= oldest.getValue().length() * 2 + 96;
                    entries.remove();
                }
                cache.put(id, value);
                cacheBytes += weight;
            }
            return value;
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
