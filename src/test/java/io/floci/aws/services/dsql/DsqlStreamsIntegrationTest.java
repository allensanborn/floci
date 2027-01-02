package io.floci.aws.services.dsql;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A DSQL stream delivers what clients commit to a real cluster database into a Kinesis data stream. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
class DsqlStreamsIntegrationTest {

    private static final Duration DELIVERY = Duration.ofSeconds(30);

    @Inject
    DockerClient dockerClient;

    @Inject
    DsqlEndpoint endpoint;

    @Inject
    ObjectMapper mapper;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private DsqlClusterFixture cluster;

    @BeforeAll
    void createCluster() {
        cluster = new DsqlClusterFixture(httpPort, endpoint);
        cluster.create(dockerClient);
    }

    @AfterAll
    void deleteCluster() {
        cluster.delete();
    }

    @Test
    void committedChangesArriveAsTheirNetChange() throws Exception {
        kinesis("CreateStream", Map.of("StreamName", "changes", "ShardCount", 1));
        run("CREATE TABLE orders (id int PRIMARY KEY, price numeric, placed date, note text)",
                "INSERT INTO orders VALUES (1, 1.50, '2026-01-02', 'before the stream')");
        String stream = createStream("changes");
        awaitStatus(stream, "ACTIVE");

        run("INSERT INTO orders VALUES (2, 29.99, '2026-01-02', 'say \"hi\"'), (3, 5, NULL, NULL)");
        run("UPDATE orders SET price = 2.50 WHERE id = 1");
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("INSERT INTO orders VALUES (4, 1, NULL, 'rolled back')");
            connection.rollback();
            statement.execute("INSERT INTO orders VALUES (5, 1, NULL, 'gone in the same transaction')");
            statement.execute("DELETE FROM orders WHERE id = 5");
            statement.execute("DELETE FROM orders WHERE id = 3");
            connection.commit();
        }

        List<JsonNode> records = awaitRecords("changes", 4);
        assertEquals(List.of("c", "c", "u", "d"), records.stream().map(record -> record.path("op").asString())
                .sorted((a, b) -> "cud".indexOf(a) - "cud".indexOf(b)).toList());
        JsonNode created = byId(records, "c", 2);
        assertEquals(mapper.readTree("""
                {"id": 2, "price": "29.99", "placed": 20455, "note": "say \\"hi\\""}"""), created.path("after"));
        assertTrue(created.path("before").isNull());
        assertEquals("orders", created.path("source").path("table").asString());
        assertEquals(cluster.identifier(), created.path("source").path("cluster").asString());
        assertEquals(2, created.path("transaction").path("total_records").asInt());
        assertEquals("2.50", byId(records, "u", 1).path("after").path("price").asString());
        JsonNode deleted = records.stream().filter(record -> "d".equals(record.path("op").asString())).findFirst()
                .orElseThrow();
        assertEquals(mapper.readTree("{\"id\": 3}"), deleted.path("before"));

        deleteStream(stream);
        run("INSERT INTO orders VALUES (6, 1, NULL, 'after the stream')");
        assertEquals(4, records("changes").size());
    }

    @Test
    void anOversizeRecordImpairsTheStreamUntilKinesisTakesIt() throws Exception {
        String kinesisArn = "arn:aws:kinesis:" + DsqlClusterFixture.REGION + ":" + DsqlClusterFixture.ACCOUNT
                + ":stream/narrow";
        kinesis("CreateStream", Map.of("StreamName", "narrow", "ShardCount", 1, "MaxRecordSizeInKiB", 1024));
        run("CREATE TABLE documents (id int PRIMARY KEY, a text, b text)");
        String stream = createStream("narrow");
        awaitStatus(stream, "ACTIVE");

        run("INSERT INTO documents VALUES (1, repeat('a', 900000), repeat('b', 900000)), (2, 'small', NULL)");
        awaitStatus(stream, "IMPAIRED").body("statusReason.error", equalTo("KINESIS_OVERSIZE_RECORD"));
        assertEquals(2, awaitRecords("narrow", 1).getFirst().path("after").path("id").asInt());

        kinesis("UpdateMaxRecordSize", Map.of("StreamARN", kinesisArn, "MaxRecordSizeInKiB", 10240));
        awaitRecords("narrow", 2);
        awaitStatus(stream, "ACTIVE");
        deleteStream(stream);
    }

    @Test
    void aStreamWithoutItsKinesisStreamFails() {
        String stream = createStream("never-created");
        awaitStatus(stream, "FAILED").body("statusReason.error", equalTo("KINESIS_STREAM_NOT_FOUND"));
        deleteStream(stream);
    }

    @Test
    void anIdleStreamFailsOnceItsKinesisStreamIsDeleted() {
        kinesis("CreateStream", Map.of("StreamName", "short-lived", "ShardCount", 1));
        String stream = createStream("short-lived");
        awaitStatus(stream, "ACTIVE");
        kinesis("DeleteStream", Map.of("StreamName", "short-lived"));
        awaitStatus(stream, "FAILED").body("statusReason.error", equalTo("KINESIS_STREAM_NOT_FOUND"));
        deleteStream(stream);
    }

    @Test
    void aKeyWrittenAnotherWayIsTheSameRow() throws Exception {
        kinesis("CreateStream", Map.of("StreamName", "keys", "ShardCount", 1));
        run("CREATE TABLE readings (id numeric, span interval, level float8, latest timestamp, note text,"
                + " PRIMARY KEY (id, span, level) INCLUDE (note))");
        String stream = createStream("keys");
        awaitStatus(stream, "ACTIVE");
        run("INSERT INTO readings VALUES (1.0, '1 month', '-0', '294276-12-31 23:59:59', 'a')");
        run("UPDATE readings SET id = 1.00, span = '30 days', level = 0, note = 'b'");

        List<JsonNode> records = awaitRecords("keys", 2);
        assertEquals(List.of("c", "u"), records.stream().map(record -> record.path("op").asString()).sorted()
                .toList());
        records.forEach(record -> assertEquals("9224318015999000000",
                record.path("after").path("latest").bigIntegerValue().toString()));
        deleteStream(stream);
    }

    @Test
    void aStreamIsDeletedOnceTheTransactionsThatSawItHaveEnded() throws Exception {
        kinesis("CreateStream", Map.of("StreamName", "left", "ShardCount", 1));
        run("CREATE TABLE visits (id int PRIMARY KEY)");
        String stream = createStream("left");
        awaitStatus(stream, "ACTIVE");
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("INSERT INTO visits VALUES (1)");
            request("dsql").delete("/stream/" + cluster.identifier() + "/" + stream).then().statusCode(200);
            getStream(stream).statusCode(200).body("status", equalTo("DELETING"));
            connection.commit();
        }
        await().atMost(DELIVERY).until(() -> getStream(stream).extract().statusCode() == 404);
        assertEquals(List.of(), records("left"));
    }

    private String createStream(String kinesisStream) {
        String account = DsqlClusterFixture.ACCOUNT;
        return request("dsql").contentType("application/json").body(Map.of("ordering", "UNORDERED", "format", "JSON",
                        "targetDefinition", Map.of("kinesis", Map.of(
                                "streamArn", "arn:aws:kinesis:" + DsqlClusterFixture.REGION + ":" + account
                                        + ":stream/" + kinesisStream,
                                "roleArn", "arn:aws:iam::" + account + ":role/dsql-stream"))))
                .post("/stream/" + cluster.identifier()).then().statusCode(200)
                .body("status", equalTo("CREATING")).extract().path("streamIdentifier");
    }

    private ValidatableResponse awaitStatus(String stream, String status) {
        await().atMost(DELIVERY).until(() -> status.equals(getStream(stream).extract().path("status")));
        return getStream(stream);
    }

    private ValidatableResponse getStream(String stream) {
        return request("dsql").get("/stream/" + cluster.identifier() + "/" + stream).then();
    }

    private void deleteStream(String stream) {
        request("dsql").delete("/stream/" + cluster.identifier() + "/" + stream).then().statusCode(200);
        await().atMost(DELIVERY).until(() -> getStream(stream).extract().statusCode() == 404);
    }

    private List<JsonNode> awaitRecords(String stream, int count) {
        await().atMost(DELIVERY).until(() -> records(stream).size() >= count);
        List<JsonNode> records = records(stream);
        assertEquals(count, records.size());
        return records;
    }

    private List<JsonNode> records(String stream) {
        String iterator = kinesis("GetShardIterator", Map.of("StreamName", stream, "ShardId", "shardId-000000000000",
                "ShardIteratorType", "TRIM_HORIZON")).extract().path("ShardIterator");
        List<String> data = kinesis("GetRecords", Map.of("ShardIterator", iterator)).extract().path("Records.Data");
        List<JsonNode> records = new ArrayList<>();
        data.forEach(record -> records.add(
                mapper.readTree(new String(Base64.getDecoder().decode(record), StandardCharsets.UTF_8))));
        return records;
    }

    private static JsonNode byId(List<JsonNode> records, String operation, int id) {
        return records.stream().filter(record -> operation.equals(record.path("op").asString())
                && record.path("after").path("id").asInt() == id).findFirst().orElseThrow();
    }

    private ValidatableResponse kinesis(String operation, Map<String, Object> body) {
        return request("kinesis").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Kinesis_20131202." + operation).body(mapper.writeValueAsString(body))
                .post("/").then().statusCode(200);
    }

    private static RequestSpecification request(String service) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + DsqlClusterFixture.ACCOUNT
                + "/20261016/" + DsqlClusterFixture.REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc");
    }

    private Connection admin() throws Exception {
        return cluster.connect("admin", cluster.adminToken());
    }

    /** Runs each statement in a transaction of its own. */
    private void run(String... statements) throws Exception {
        try (Connection connection = admin(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }
}
