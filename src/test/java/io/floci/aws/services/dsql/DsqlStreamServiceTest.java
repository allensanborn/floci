package io.floci.aws.services.dsql;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dsql.model.DsqlStream;
import io.floci.aws.services.dsql.streams.ChangeStreams;
import io.floci.aws.services.dsql.streams.KinesisTarget;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.core.storage.InMemoryStorage;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How a stream's stored status follows its delivery, its deletion and a restart of Floci. */
class DsqlStreamServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/dsql-stream";

    private final DsqlDataPlane dataPlane = mock(DsqlDataPlane.class);
    private final ChangeStreams deliveries = mock(ChangeStreams.class);
    private final KinesisTarget target = mock(KinesisTarget.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
    private final DsqlService clusters = new DsqlService(
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT), regionResolver,
            "localhost.floci.io", dataPlane, mock(DsqlPrincipals.class), new IamPolicyEvaluator(mapper), mapper, true);
    private DsqlStreamService streams;
    private String cluster;

    @BeforeEach
    void createCluster() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dsql().enabled()).thenReturn(true);
        when(config.services().dsql().mock()).thenReturn(false);
        streams = new DsqlStreamService(clusters, deliveries, target, regionResolver, config);
        when(target.roleRefusal(anyString(), anyString())).thenReturn(Optional.empty());
        doAnswer(call -> {
            call.<Consumer<Boolean>>getArgument(1).accept(true);
            return null;
        }).when(dataPlane).provision(any(), any());
        cluster = clusters.createCluster(REGION, false, null, null, null, null, null, null, false).getIdentifier();
    }

    @Test
    void theStatusIsWhatTheDeliveryReports() {
        DsqlStream stream = create();
        assertEquals(DsqlStream.CREATING, read(stream).status());
        ChangeStreams.StatusListener listener = listenerOf(stream);

        listener.changed(DsqlStream.IMPAIRED, "KINESIS_ACCESS_DENIED");
        assertEquals("KINESIS_ACCESS_DENIED", read(stream).error());

        listener.changed(DsqlStream.ACTIVE, null);
        assertEquals(DsqlStream.ACTIVE, read(stream).status());
        assertNull(read(stream).error());
        assertNull(read(stream).errorAt());
    }

    @Test
    void aStreamIsDeletingUntilItsDatabaseForgetsIt() {
        DsqlStream stream = create();
        assertEquals(DsqlStream.DELETING, streams.deleteStream(REGION, cluster, stream.identifier(), "token").status());
        listenerOf(stream).changed(DsqlStream.IMPAIRED, "INTERNAL_ERROR");
        assertEquals(DsqlStream.DELETING, read(stream).status(), "a last report does not bring it back");

        streams.deleteStream(REGION, cluster, stream.identifier(), null);
        ArgumentCaptor<Runnable> gone = ArgumentCaptor.forClass(Runnable.class);
        verify(deliveries).remove(any(), gone.capture());
        gone.getValue().run();
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> read(stream)).getErrorCode());
        assertEquals(stream.identifier(),
                streams.deleteStream(REGION, cluster, stream.identifier(), "token").identifier(), "a retry");
        assertThrows(AwsException.class, () -> streams.deleteStream(REGION, cluster, stream.identifier(), "other"));
        verify(deliveries).remove(any(), any());
    }

    @Test
    void aMemberOutsideItsModelIsNamed() {
        assertEquals("1 validation error detected: Value at 'targetDefinition.kinesis.streamArn' failed to satisfy"
                + " constraint: Member must not be null",
                assertThrows(AwsException.class, () -> create(null)).getMessage());
    }

    @Test
    void aRestartCarriesOnWithEveryStream() {
        DsqlStream active = create();
        listenerOf(active).changed(DsqlStream.ACTIVE, null);
        DsqlStream failed = create();
        listenerOf(failed).changed(DsqlStream.FAILED, "KINESIS_STREAM_NOT_FOUND");
        DsqlStream deleting = create();
        streams.deleteStream(REGION, cluster, deleting.identifier(), null);
        clearInvocations(deliveries);

        streams.onStart(new StartupEvent());

        verify(deliveries).deliver(eq(read(active)), any());
        verify(deliveries).deliver(eq(read(failed)), any());
        verify(deliveries).remove(eq(read(deleting)), any());
    }

    @Test
    void aDeletionWaitsUntilTheDeliveryOfItsStreamIsQueued() throws Exception {
        AtomicReference<Thread> deletion = new AtomicReference<>();
        doAnswer(call -> {
            String created = call.<DsqlStream>getArgument(0).identifier();
            deletion.set(Thread.ofPlatform().start(() -> streams.deleteStream(REGION, cluster, created, null)));
            await().atMost(Duration.ofSeconds(10)).until(() -> deletion.get().getState() == Thread.State.BLOCKED);
            verify(deliveries, never()).remove(any(), any());
            return null;
        }).when(deliveries).deliver(any(), any());
        create();
        deletion.get().join();
        verify(deliveries).remove(any(), any());
    }

    @Test
    void aKinesisStreamOfAnotherAccountOrRegionIsRefused() {
        for (String elsewhere : List.of(REGION + ":444455556666", "us-east-1:" + ACCOUNT)) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> create("arn:aws:kinesis:" + elsewhere + ":stream/changes"));
            assertEquals("ValidationException", refused.getErrorCode());
        }
        verify(deliveries, never()).deliver(any(), any());
    }

    /** The answer AWS's evaluation suite recorded for a role that does not exist. */
    @Test
    void aRoleThatDsqlCannotAssumeIsRefusedByName() {
        when(target.roleRefusal(eq(ROLE), anyString())).thenReturn(Optional.of("no trust"));
        AwsException refused = assertThrows(AwsException.class, this::create);
        String message = "Aurora DSQL can't access the specified IAM role " + ROLE + " because the role doesn't exist"
                + " or doesn't allow Aurora DSQL access. Create the role or modify its trust policy to grant Aurora"
                + " DSQL access.";
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals(List.of(), streams.listStreams(REGION, cluster, null, null).items());
    }

    private DsqlStream create() {
        return create("arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/changes");
    }

    private DsqlStream create(String kinesisStreamArn) {
        return streams.createStream(REGION, cluster, new DsqlStreamService.CreateRequest(kinesisStreamArn, ROLE,
                "UNORDERED", "JSON", Map.of(), null));
    }

    private DsqlStream read(DsqlStream stream) {
        return streams.getStream(REGION, cluster, stream.identifier());
    }

    private ChangeStreams.StatusListener listenerOf(DsqlStream stream) {
        ArgumentCaptor<ChangeStreams.StatusListener> listener =
                ArgumentCaptor.forClass(ChangeStreams.StatusListener.class);
        verify(deliveries).deliver(eq(stream), listener.capture());
        return listener.getValue();
    }
}
