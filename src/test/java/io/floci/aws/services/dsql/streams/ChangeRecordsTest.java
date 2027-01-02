package io.floci.aws.services.dsql.streams;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dsql.streams.ChangeRecords.Change;
import io.floci.aws.services.dsql.streams.ChangeRecords.Transaction;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The records of the DSQL user guide's "Understanding CDC records", and its compaction rules. */
class ChangeRecordsTest {

    private static final Instant COMMITTED = Instant.parse("2024-01-15T11:10:00Z");
    private static final Instant PROCESSED = Instant.parse("2024-01-15T11:10:00.125483291Z");
    private static final String TX = "ffthunp5stx6ffs2vyfqoatmfu";
    private static final String CLUSTER = "abc0def1baz2quux3quuxquux4";
    private static final String KEY = "{\"order_id\":1001,\"item_id\":42}";
    private static final String ROW = "{\"order_id\":1001,\"item_id\":42,\"quantity\":5,\"price\":\"29.99\"}";
    private static final String CHANGED = "{\"order_id\":1001,\"item_id\":42,\"quantity\":10,\"price\":\"29.99\"}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void anInsertedRowIsWrittenWhole() {
        JsonNode record = only(insert(KEY, ROW));
        String recordId = record.path("transaction").path("record_id").asString();
        assertTrue(recordId.matches("[0-9a-f]{32}"), recordId);
        assertEquals(mapper.readTree("""
                {"type": "full", "op": "c", "before": null,
                 "after": {"order_id": 1001, "item_id": 42, "quantity": 5, "price": "29.99"},
                 "source": {"version": "1.1", "ts_ms": 1705317000000, "ts_ns": 1705317000000000000,
                   "txId": "%s", "schema": "public", "table": "order_items", "db": "postgres", "cluster": "%s"},
                 "ts_ms": 1705317000125, "ts_ns": 1705317000125483291,
                 "transaction": {"total_records": 1, "record_id": "%s"}}""".formatted(TX, CLUSTER, recordId)), record);
    }

    @Test
    void aDeletedRowKeepsItsPrimaryKey() {
        JsonNode record = only(delete(KEY));
        assertEquals("d", record.path("op").asString());
        assertEquals(mapper.readTree(KEY), record.path("before"));
        assertTrue(record.path("after").isNull());
    }

    @Test
    void aTransactionsChangesToARowBecomeItsNetChange() {
        assertEquals("u", only(update(KEY, KEY, CHANGED)).path("op").asString());
        assertEquals("u", only(delete(KEY), insert(KEY, CHANGED)).path("op").asString());
        assertEquals("d", only(update(KEY, KEY, CHANGED), delete(KEY)).path("op").asString());
        JsonNode created = only(insert(KEY, ROW), update(KEY, KEY, CHANGED));
        assertEquals("c", created.path("op").asString());
        assertEquals(10, created.path("after").path("quantity").asInt());
        assertEquals(List.of(), records(insert(KEY, ROW), delete(KEY)));
    }

    @Test
    void aNewPrimaryKeyIsAnotherRow() {
        List<JsonNode> records = records(update(KEY, "{\"order_id\":1002,\"item_id\":42}", CHANGED));
        assertEquals(List.of("d", "c"), records.stream().map(record -> record.path("op").asString()).toList());
        assertEquals(2, records.getFirst().path("transaction").path("total_records").asInt());
        assertNotEquals(records.get(0).path("transaction").path("record_id"),
                records.get(1).path("transaction").path("record_id"));
    }

    @Test
    void aRowWithoutAPrimaryKeyIsFollowedAcrossItsUpdates() {
        JsonNode created = only(new Change("public", "log", 7, null, "(0,1)", null, "{\"n\":1}"),
                new Change("public", "log", 7, "(0,1)", "(0,2)", null, "{\"n\":2}"));
        assertEquals("c", created.path("op").asString());
        assertEquals(2, created.path("after").path("n").asInt());
        JsonNode deleted = only(new Change("public", "log", 7, "(0,1)", "(0,2)", null, "{\"n\":2}"),
                new Change("public", "log", 7, "(0,2)", null, null, null));
        assertEquals("d", deleted.path("op").asString());
        assertTrue(deleted.path("before").isNull());
    }

    @Test
    void anImageTooLargeForARecordIsSplitIntoFragments() {
        String image = "{\"text\":\"" + "é\\\"😀".repeat(400) + "\"}";
        ChangeRecords small = new ChangeRecords(mapper, 1024);
        List<byte[]> written = small.of(new Transaction(TX, COMMITTED, List.of(insert(KEY, image))),
                CLUSTER, PROCESSED);
        written.forEach(record -> assertTrue(record.length <= 1024, "a record of " + record.length));

        JsonNode main = mapper.readTree(written.getFirst());
        assertEquals("chunked", main.path("type").asString());
        assertTrue(main.path("after").isNull());
        JsonNode chunked = main.path("chunked").path("after");
        assertEquals(written.size() - 1, chunked.path("total_fragments").asInt());
        StringBuilder joined = new StringBuilder();
        for (int i = 1; i < written.size(); i++) {
            JsonNode fragment = mapper.readTree(written.get(i));
            assertEquals("fragment", fragment.path("type").asString());
            assertEquals(chunked.path("chunk_id"), fragment.path("chunk_id"));
            assertEquals(i - 1, fragment.path("index").asInt());
            joined.append(fragment.path("data").asString());
        }
        assertEquals(image, joined.toString());
        CRC32C checksum = new CRC32C();
        checksum.update(image.getBytes(StandardCharsets.UTF_8));
        assertEquals(Long.toString(checksum.getValue()), chunked.path("crc32c").asString());
    }

    private static Change insert(String key, String row) {
        return new Change("public", "order_items", 1, null, key, null, row);
    }

    private static Change update(String key, String newKey, String row) {
        return new Change("public", "order_items", 1, key, newKey, key, row);
    }

    private static Change delete(String key) {
        return new Change("public", "order_items", 1, key, null, key, null);
    }

    private JsonNode only(Change... changes) {
        List<JsonNode> records = records(changes);
        assertEquals(1, records.size(), records.toString());
        return records.getFirst();
    }

    private List<JsonNode> records(Change... changes) {
        List<JsonNode> records = new ArrayList<>();
        new ChangeRecords(mapper).of(new Transaction(TX, COMMITTED, List.of(changes)), CLUSTER, PROCESSED)
                .forEach(record -> records.add(mapper.readTree(record)));
        return records;
    }
}
