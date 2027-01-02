package io.floci.aws.services.dsql;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.dsql.model.DsqlStream;
import io.floci.aws.services.dsql.streams.ChangeStreams;
import io.floci.aws.services.dsql.streams.KinesisTarget;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Aurora DSQL's change data capture streams. A stream is kept with its cluster and goes with it, and
 * {@link ChangeStreams} delivers it. With {@code floci.services.dsql.mock} there is no database to capture from, so
 * a stream is ACTIVE at once and delivers nothing.
 */
@ApplicationScoped
public class DsqlStreamService {

    private static final Logger LOG = Logger.getLogger(DsqlStreamService.class);
    private static final int DEFAULT_RESULTS = 10;
    private static final int MAX_STREAMS = 5;
    private static final Pattern KINESIS_ARN = Pattern.compile(
            "arn:aws[a-zA-Z-]*:kinesis:[a-z0-9-]*:[0-9]{12}:stream/[a-zA-Z0-9+=,.@_/\\-]+"); // partition-literal: model pattern quoted in the message
    private static final Pattern ROLE_ARN = Pattern.compile(
            "arn:aws(-[^:]+)?:iam::[0-9]{12}:role(/[a-zA-Z0-9+=,.@_-]+)+"); // partition-literal: model pattern quoted in the message
    private static final String INVALID_STREAM_ID = "Aurora DSQL can't process the request because the"
            + " streamIdentifier that you specified isn't valid. Provide the streamIdentifier in the format 'a valid"
            + " base32-encoded 26-character string' and try again.";

    private final DsqlService clusters;
    private final ChangeStreams deliveries;
    private final KinesisTarget target;
    private final RegionResolver regionResolver;
    private final boolean enabled;
    private final boolean mock;

    @Inject
    public DsqlStreamService(DsqlService clusters, ChangeStreams deliveries, KinesisTarget target,
                             RegionResolver regionResolver, EmulatorConfig config) {
        this.clusters = clusters;
        this.deliveries = deliveries;
        this.target = target;
        this.regionResolver = regionResolver;
        this.enabled = config.services().dsql().enabled();
        this.mock = config.services().dsql().mock();
    }

    /** What CreateStream asks for, each member as sent or null. */
    public record CreateRequest(String kinesisStreamArn, String roleArn, String ordering, String format,
                                Map<String, String> tags, String clientToken) {
    }

    public DsqlStream createStream(String region, String clusterIdentifier, CreateRequest request) {
        DsqlService.requireIdentifierPattern("clusterIdentifier", clusterIdentifier);
        requireOwnRole(request.roleArn());
        requireMembers(request);
        DsqlCluster found = clusters.getCluster(region, clusterIdentifier);
        requireOwnTarget(found, request.kinesisStreamArn());
        String asked = String.join("\n", request.kinesisStreamArn(), request.roleArn(), request.ordering(),
                request.format(), String.valueOf(request.tags() == null ? null : new TreeMap<>(request.tags())));
        Optional<DsqlStream> earlier = earlierStream(found, request.clientToken(), asked);
        if (earlier.isPresent()) {
            return earlier.get();
        }
        String identifier = DsqlIdentifiers.newId();
        DsqlStream stream = new DsqlStream(identifier, clusterIdentifier, found.getArn() + "/stream/" + identifier,
                request.kinesisStreamArn(), request.roleArn(), request.ordering(), request.format(), Instant.now(),
                request.tags() == null ? Map.of() : new LinkedHashMap<>(request.tags()), request.clientToken(),
                request.clientToken() == null ? null : asked, mock ? DsqlStream.ACTIVE : DsqlStream.CREATING, null,
                null);
        if (target.roleRefusal(stream.roleArn(), stream.arn()).isPresent()) {
            throw roleRefused(stream.roleArn());
        }
        return clusters.changeCluster(found, cluster -> {
            DsqlStream kept = add(cluster, stream, asked);
            if (kept == stream) {
                LOG.infov("Created DSQL stream {0} of cluster {1}", identifier, clusterIdentifier);
                // Under the cluster's lock, so that a deletion of the stream comes after and is not undone.
                deliver(found, stream);
            }
            return kept;
        }).orElseThrow(() -> DsqlService.notFound(found.getArn(), clusterIdentifier, "cluster"));
    }

    /** Adds the stream under the cluster's lock, or answers the one an equal request with its token made. */
    private static DsqlStream add(DsqlCluster cluster, DsqlStream stream, String asked) {
        Optional<DsqlStream> earlier = earlierStream(cluster, stream.clientToken(), asked);
        if (earlier.isPresent()) {
            return earlier.get();
        }
        if (!DsqlService.ACTIVE.equals(cluster.getStatus())) {
            throw new AwsException("ConflictException", "The cluster " + cluster.getIdentifier() + " is "
                    + cluster.getStatus() + ". A stream needs a cluster that is ACTIVE.", 409,
                    Map.of("resourceId", cluster.getIdentifier(), "resourceType", "cluster"));
        }
        if (cluster.getStreams().size() >= MAX_STREAMS) {
            throw new AwsException("ServiceQuotaExceededException", "You have reached the stream limit.", 402);
        }
        DsqlService.putStream(cluster, stream);
        return stream;
    }

    private static Optional<DsqlStream> earlierStream(DsqlCluster cluster, String clientToken, String asked) {
        if (clientToken == null) {
            return Optional.empty();
        }
        Optional<DsqlStream> earlier = cluster.getStreams().values().stream()
                .filter(stream -> clientToken.equals(stream.clientToken())).findFirst();
        if (earlier.isPresent() && !asked.equals(earlier.get().clientRequest())) {
            throw new AwsException("ConflictException",
                    "Requests using a client token should supply identical request parameters", 409);
        }
        return earlier;
    }

    public DsqlStream getStream(String region, String clusterIdentifier, String streamIdentifier) {
        return streamOf(clusterOfStream(region, clusterIdentifier, streamIdentifier), streamIdentifier);
    }

    public DsqlService.Slice<DsqlStream> listStreams(String region, String clusterIdentifier, Integer maxResults,
                                                     String nextToken) {
        DsqlService.requireIdentifierPattern("clusterIdentifier", clusterIdentifier);
        DsqlCluster cluster = clusters.getCluster(region, clusterIdentifier);
        return DsqlService.slice(List.copyOf(cluster.getStreams().values()), DsqlStream::creationTime,
                DsqlStream::identifier, maxResults, DEFAULT_RESULTS, nextToken);
    }

    /** Deletes the stream. The same request sent again with its token is answered as it was, the stream gone or not. */
    public DsqlStream deleteStream(String region, String clusterIdentifier, String streamIdentifier,
                                   String clientToken) {
        DsqlCluster found = clusterOfStream(region, clusterIdentifier, streamIdentifier);
        boolean[] first = new boolean[1];
        DsqlStream deleting = clusters.changeCluster(found, cluster -> {
            DsqlStream answered = clientToken == null ? null : cluster.getStreamDeletions().get(clientToken);
            if (answered != null && answered.identifier().equals(streamIdentifier)) {
                return answered;
            }
            DsqlStream stream = streamOf(cluster, streamIdentifier);
            first[0] = !DsqlStream.DELETING.equals(stream.status());
            DsqlStream marked = first[0] ? stream.withStatus(DsqlStream.DELETING, null, null) : stream;
            DsqlService.putStream(cluster, marked);
            if (clientToken != null) {
                Map<String, DsqlStream> deletions = new LinkedHashMap<>(cluster.getStreamDeletions());
                deletions.put(clientToken, marked);
                cluster.setStreamDeletions(deletions);
            }
            return marked;
        }).orElseThrow(() -> DsqlService.notFound(found.getArn(), clusterIdentifier, "cluster"));
        if (first[0]) {
            remove(found, deleting);
        }
        return deleting;
    }

    /**
     * Carries on with every stream when Floci starts with clusters in its storage. For one that has FAILED that is
     * only to have its database forget it, should Floci have stopped before.
     */
    void onStart(@Observes StartupEvent ignored) {
        if (!enabled) {
            return;
        }
        for (DsqlCluster cluster : clusters.everyCluster()) {
            if (DsqlService.DELETING.equals(cluster.getStatus())) {
                continue;
            }
            for (DsqlStream stream : cluster.getStreams().values()) {
                if (DsqlStream.DELETING.equals(stream.status())) {
                    remove(cluster, stream);
                } else {
                    deliver(cluster, stream);
                }
            }
        }
    }

    private void deliver(DsqlCluster cluster, DsqlStream stream) {
        if (!mock) {
            deliveries.deliver(stream, (status, error) -> changeStatus(cluster, stream.identifier(), status, error));
        }
    }

    /** Stops the delivery, then takes the stream from its cluster. Called without the cluster's lock. */
    private void remove(DsqlCluster cluster, DsqlStream stream) {
        Runnable gone = () -> clusters.changeCluster(cluster, current -> {
            Map<String, DsqlStream> left = new LinkedHashMap<>(current.getStreams());
            left.remove(stream.identifier());
            current.setStreams(left);
            LOG.infov("Deleted DSQL stream {0} of cluster {1}", stream.identifier(), cluster.getIdentifier());
            return left;
        });
        if (mock) {
            gone.run();
        } else {
            deliveries.remove(stream, gone);
        }
    }

    /** Keeps the status a delivery reports, unless the stream is being deleted. */
    private void changeStatus(DsqlCluster found, String streamIdentifier, String status, String error) {
        clusters.changeCluster(found, cluster -> {
            DsqlStream stream = cluster.getStreams().get(streamIdentifier);
            if (stream != null && !DsqlStream.DELETING.equals(stream.status())) {
                DsqlService.putStream(cluster, stream.withStatus(status, error, Instant.now()));
            }
            return cluster;
        });
    }

    private DsqlCluster clusterOfStream(String region, String clusterIdentifier, String streamIdentifier) {
        DsqlService.requireIdentifierPattern("clusterIdentifier", clusterIdentifier);
        DsqlService.requireIdentifierPattern("streamIdentifier", streamIdentifier);
        if (DsqlIdentifiers.decode(streamIdentifier).isEmpty()) {
            throw new AwsException("ValidationException", INVALID_STREAM_ID, 400);
        }
        return clusters.getCluster(region, clusterIdentifier);
    }

    private static DsqlStream streamOf(DsqlCluster cluster, String streamIdentifier) {
        DsqlStream stream = cluster.getStreams().get(streamIdentifier);
        if (stream == null) {
            throw DsqlService.notFound(cluster.getArn() + "/stream/" + streamIdentifier, streamIdentifier, "stream");
        }
        return stream;
    }

    /** Recorded: a role of another account is refused before anything else of the target is looked at. */
    private void requireOwnRole(String roleArn) {
        if (roleArn != null && ROLE_ARN.matcher(roleArn).matches()
                && !regionResolver.getAccountId().equals(AwsArnUtils.parse(roleArn).accountId())) {
            throw new AwsException("AccessDeniedException", "Cross-account pass role is not allowed.", 403);
        }
    }

    /** The DSQL user guide: the cluster and its Kinesis data stream must be in the same account and Region. */
    private static void requireOwnTarget(DsqlCluster cluster, String kinesisStreamArn) {
        AwsArnUtils.Arn target = AwsArnUtils.parse(kinesisStreamArn);
        AwsArnUtils.Arn owner = AwsArnUtils.parse(cluster.getArn());
        if (!owner.accountId().equals(target.accountId()) || !owner.region().equals(target.region())) {
            throw new AwsException("ValidationException", "The Kinesis data stream " + kinesisStreamArn
                    + " must be in the same account and Region as the cluster.", 400);
        }
    }

    private static void requireMembers(CreateRequest request) {
        requirePattern("targetDefinition.kinesis.streamArn", request.kinesisStreamArn(), KINESIS_ARN);
        requirePattern("targetDefinition.kinesis.roleArn", request.roleArn(), ROLE_ARN);
        requireValue("ordering", request.ordering(), "UNORDERED");
        requireValue("format", request.format(), "JSON");
    }

    private static void requirePattern(String member, String value, Pattern pattern) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(Violations.WITHOUT_VALUES.notNull(member));
        }
        if (!pattern.matcher(value).matches()) {
            throw SmithyValidationErrors.validationException(
                    Violations.WITHOUT_VALUES.pattern(member, value, pattern.pattern()));
        }
    }

    private static void requireValue(String member, String value, String only) {
        if (value == null) {
            throw SmithyValidationErrors.validationException(Violations.WITHOUT_VALUES.notNull(member));
        }
        if (!only.equals(value)) {
            throw SmithyValidationErrors.validationException(
                    Violations.WITHOUT_VALUES.notInEnum(value, member, List.of(only)));
        }
    }

    private static AwsException roleRefused(String roleArn) {
        String message = "Aurora DSQL can't access the specified IAM role " + roleArn + " because the role doesn't"
                + " exist or doesn't allow Aurora DSQL access. Create the role or modify its trust policy to grant"
                + " Aurora DSQL access.";
        return new AwsException("ValidationException", message, 400, Map.of("reason", "fieldValidationFailed",
                "fieldList", List.of(Map.of("name", "role-arn", "message", message))));
    }
}
