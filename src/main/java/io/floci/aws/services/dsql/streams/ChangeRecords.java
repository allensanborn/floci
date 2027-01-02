package io.floci.aws.services.dsql.streams;

import io.floci.aws.core.common.Digests;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.util.RawValue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/**
 * Writes a committed transaction as the change records a DSQL stream delivers: one for each row with a net change,
 * in the JSON envelope of the DSQL user guide's "Understanding CDC records".
 */
final class ChangeRecords {

    /** The most a record's JSON takes before its image is split into fragments. */
    static final int MAX_RECORD_BYTES = 9 * 1024 * 1024;
    private static final String VERSION = "1.1";
    /** Room for a fragment's own members beside its data. */
    private static final int FRAGMENT_ENVELOPE_BYTES = 256;
    private static final BigInteger NANOS_PER_SECOND = BigInteger.valueOf(1_000_000_000);

    private final ObjectMapper mapper;
    private final int maxRecordBytes;

    ChangeRecords(ObjectMapper mapper) {
        this(mapper, MAX_RECORD_BYTES);
    }

    ChangeRecords(ObjectMapper mapper, int maxRecordBytes) {
        this.mapper = mapper;
        this.maxRecordBytes = maxRecordBytes;
    }

    /** A committed transaction and the rows it changed, in the order it changed them. */
    record Transaction(String txId, Instant committedAt, List<Change> changes) {
    }

    /**
     * One change of a row. {@code oldRow} and {@code newRow} say which row it was and which it is, null where there
     * was or is none; {@code oldKey} is its primary key as JSON, null in a table without one, and {@code after} the
     * whole row as JSON.
     */
    record Change(String schema, String table, long relation, String oldRow, String newRow, String oldKey,
                  String after) {
    }

    /** What a transaction did to one row. */
    private static final class Row {
        private final Change first;
        private final boolean existed;
        private String after;

        private Row(Change first, boolean existed) {
            this.first = first;
            this.existed = existed;
        }

        private boolean changed() {
            return existed || after != null;
        }

        private String operation() {
            if (after == null) {
                return "d";
            }
            return existed ? "u" : "c";
        }
    }

    private record RowId(long relation, String row) {
    }

    /** The Kinesis records of {@code transaction}, each one's JSON, as processed at {@code processedAt}. */
    List<byte[]> of(Transaction transaction, String cluster, Instant processedAt) {
        Map<RowId, Row> rows = new LinkedHashMap<>();
        for (Change change : transaction.changes()) {
            apply(rows, change);
        }
        rows.values().removeIf(row -> !row.changed());
        List<byte[]> records = new ArrayList<>();
        rows.forEach((id, row) -> write(records, transaction, id, row, rows.size(), cluster, processedAt));
        return records;
    }

    /** A new primary key makes another row: the old one goes and the new one comes. */
    private static void apply(Map<RowId, Row> rows, Change change) {
        RowId before = change.oldRow() == null ? null : new RowId(change.relation(), change.oldRow());
        RowId after = change.newRow() == null ? null : new RowId(change.relation(), change.newRow());
        if (before != null && after != null && change.oldKey() == null) {
            Row moved = rows.remove(before);
            Row row = moved == null ? new Row(change, true) : moved;
            row.after = change.after();
            rows.put(after, row);
            return;
        }
        if (before != null) {
            rows.computeIfAbsent(before, id -> new Row(change, true)).after = null;
        }
        if (after != null) {
            rows.computeIfAbsent(after, id -> new Row(change, after.equals(before))).after = change.after();
        }
    }

    private void write(List<byte[]> records, Transaction transaction, RowId id, Row row, int total, String cluster,
                       Instant processedAt) {
        String recordId = Digests.md5Hex((transaction.txId() + "/" + id.relation() + "/" + id.row())
                .getBytes(StandardCharsets.UTF_8));
        ObjectNode record = mapper.createObjectNode().put("type", "full").put("op", row.operation());
        putImage(record, "before", row.after == null ? row.first.oldKey() : null);
        putImage(record, "after", row.after);
        ObjectNode source = record.putObject("source").put("version", VERSION);
        putTime(source, transaction.committedAt());
        source.put("txId", transaction.txId()).put("schema", row.first.schema()).put("table", row.first.table())
                .put("db", "postgres").put("cluster", cluster);
        putTime(record, processedAt);
        record.putObject("transaction").put("total_records", total).put("record_id", recordId);
        byte[] whole = mapper.writeValueAsBytes(record);
        if (whole.length <= maxRecordBytes || row.after == null) {
            records.add(whole);
            return;
        }
        List<String> fragments = fragments(row.after);
        record.put("type", "chunked").putNull("after");
        record.putObject("chunked").putObject("after").put("chunk_id", recordId)
                .put("total_fragments", fragments.size()).put("crc32c", crc32c(row.after));
        records.add(mapper.writeValueAsBytes(record));
        for (int i = 0; i < fragments.size(); i++) {
            records.add(mapper.writeValueAsBytes(mapper.createObjectNode().put("type", "fragment")
                    .put("chunk_id", recordId).put("index", i).put("data", fragments.get(i))));
        }
    }

    private static void putImage(ObjectNode record, String name, String json) {
        if (json == null) {
            record.putNull(name);
        } else {
            record.putRawValue(name, new RawValue(json));
        }
    }

    private static void putTime(ObjectNode node, Instant time) {
        node.put("ts_ms", time.toEpochMilli()).put("ts_ns", BigInteger.valueOf(time.getEpochSecond())
                .multiply(NANOS_PER_SECOND).add(BigInteger.valueOf(time.getNano())));
    }

    private static String crc32c(String image) {
        CRC32C checksum = new CRC32C();
        checksum.update(image.getBytes(StandardCharsets.UTF_8));
        return Long.toString(checksum.getValue());
    }

    /** {@code image} split between characters, each part fitting a record once written as a JSON string. */
    private List<String> fragments(String image) {
        int room = maxRecordBytes - FRAGMENT_ENVELOPE_BYTES;
        List<String> fragments = new ArrayList<>();
        int start = 0;
        int bytes = 0;
        for (int i = 0; i < image.length(); ) {
            int character = image.codePointAt(i);
            int size = writtenBytes(character);
            if (bytes + size > room) {
                fragments.add(image.substring(start, i));
                start = i;
                bytes = 0;
            }
            bytes += size;
            i += Character.charCount(character);
        }
        fragments.add(image.substring(start));
        return fragments;
    }

    /** At most how many bytes {@code character} takes in a JSON string. */
    private static int writtenBytes(int character) {
        if (character < 0x20) {
            return 6;
        }
        if (character == '"' || character == '\\') {
            return 2;
        }
        if (character < 0x80) {
            return 1;
        }
        // A character beyond the basic plane may be written as the escapes of its two surrogates.
        return character < 0x800 ? 2 : character < 0x10000 ? 3 : 12;
    }
}
