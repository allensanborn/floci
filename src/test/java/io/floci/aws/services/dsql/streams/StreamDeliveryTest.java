package io.floci.aws.services.dsql.streams;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dsql.model.DsqlStream;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a delivery reports, with a database that has nothing to deliver. */
class StreamDeliveryTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    private final KinesisTarget target = mock(KinesisTarget.class);
    private final Connection connection = mock(Connection.class, call ->
            "prepareStatement".equals(call.getMethod().getName()) ? statement(call.getArgument(0)) : null);
    private final List<String> reported = new CopyOnWriteArrayList<>();
    private final CountDownLatch ended = new CountDownLatch(1);

    @Test
    void aFailedLookupOfTheKinesisStreamIsTriedAgain() {
        when(target.exists(any())).thenThrow(new AwsException("InternalFailure", "down", 500)).thenReturn(true);
        StreamDelivery delivery = start(DsqlStream.CREATING);
        await().atMost(WAIT).until(() -> !reported.isEmpty());
        delivery.stop();
        assertEquals(List.of("ACTIVE"), reported);
        assertEquals(1, ended.getCount(), "a stopped delivery has not ended by itself");
    }

    @Test
    void anUnexpectedFailureImpairsTheStreamUntilItDeliversAgain() {
        when(target.exists(any())).thenThrow(new IllegalStateException("down")).thenReturn(true);
        StreamDelivery delivery = start(DsqlStream.ACTIVE);
        await().atMost(WAIT).until(() -> reported.size() == 2);
        delivery.stop();
        assertEquals(List.of("IMPAIRED INTERNAL_ERROR", "ACTIVE"), reported);
    }

    @Test
    void aStreamWhoseKinesisStreamGoesFailsAndEnds() {
        when(target.exists(any())).thenReturn(true, true, false);
        start(DsqlStream.CREATING);
        await().atMost(WAIT).until(() -> ended.getCount() == 0);
        assertEquals(List.of("ACTIVE", "FAILED KINESIS_STREAM_NOT_FOUND"), reported);
    }

    @Test
    void aFailedStreamIsOnlyForgotten() {
        start(DsqlStream.FAILED);
        await().atMost(WAIT).until(() -> ended.getCount() == 0);
        assertEquals(List.of(), reported);
    }

    /** A query for a transaction's number finds one, and no other query finds anything. */
    private static PreparedStatement statement(String sql) throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class, RETURNS_DEEP_STUBS);
        boolean number = sql.startsWith("SELECT registered_by") || sql.startsWith("SELECT pg_current_xact_id");
        when(statement.executeQuery().next()).thenReturn(number);
        return statement;
    }

    private StreamDelivery start(String status) {
        DsqlStream stream = new DsqlStream("stream", "cluster",
                "arn:aws:dsql:eu-west-1:111122223333:cluster/c/stream/s",
                "arn:aws:kinesis:eu-west-1:111122223333:stream/changes", "role", "UNORDERED", "JSON", Instant.EPOCH,
                Map.of(), null, null, status, null, null);
        ChangeStreams.Job job = new ChangeStreams.Job(stream,
                (changed, error) -> reported.add(error == null ? changed : changed + " " + error), null);
        StreamDelivery delivery = new StreamDelivery(job, () -> connection, target,
                new ChangeRecords(JacksonConfig.jsonMapper()), (done, by) -> ended.countDown());
        delivery.start();
        return delivery;
    }
}
