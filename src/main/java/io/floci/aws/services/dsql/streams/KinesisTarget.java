package io.floci.aws.services.dsql.streams;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.dsql.model.DsqlStream;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Writes a stream's records to its Kinesis data stream, as the role the stream names. */
@ApplicationScoped
public class KinesisTarget {

    static final String STREAM_NOT_FOUND = "KINESIS_STREAM_NOT_FOUND";
    static final String THROUGHPUT_EXCEEDED = "KINESIS_THROUGHPUT_EXCEEDED";
    static final String OVERSIZE_RECORD = "KINESIS_OVERSIZE_RECORD";
    static final String ROLE_ACCESS_DENIED = "ROLE_ACCESS_DENIED";
    static final String ACCESS_DENIED = "KINESIS_ACCESS_DENIED";
    static final String KMS_ACCESS_DENIED = "KINESIS_KMS_ACCESS_DENIED";
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private static final Logger LOG = Logger.getLogger(KinesisTarget.class);
    private static final String SERVICE = "dsql";

    private final KinesisService kinesis;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public KinesisTarget(KinesisService kinesis, ServiceRoleAuthorizer serviceRoles,
                         RoleResourceAccessAuthorizer roleAccess) {
        this.kinesis = kinesis;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    /** Why DSQL may not assume {@code roleArn} for the stream {@code streamArn}, or empty when it may. */
    public Optional<String> roleRefusal(String roleArn, String streamArn) {
        return serviceRoles.refusal(roleArn, AwsArnUtils.parse(streamArn).accountId(), ServicePrincipals.of(SERVICE),
                streamArn, List.of());
    }

    /**
     * Whether the Kinesis data stream is there, by its whole ARN: one of the same name in another partition, or under
     * a longer path, is not the one the role is allowed to write to. Any other failure to look it up is thrown.
     */
    boolean exists(DsqlStream stream) {
        AwsArnUtils.Arn target = AwsArnUtils.parse(stream.kinesisStreamArn());
        try {
            return stream.kinesisStreamArn().equals(kinesis.describeStreamForAccount(target.accountId(),
                    target.resourceId(), target.region()).getStreamArn());
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** Writes one record. Answers the stream's error code when it could not, or empty when it did. */
    Optional<String> put(DsqlStream stream, byte[] data) {
        AwsArnUtils.Arn owner = AwsArnUtils.parse(stream.arn());
        return RequestScopes.callAs(owner.accountId(), owner.region(), () -> putAsRole(stream, owner, data));
    }

    private Optional<String> putAsRole(DsqlStream stream, AwsArnUtils.Arn owner, byte[] data) {
        AwsArnUtils.Arn target = AwsArnUtils.parse(stream.kinesisStreamArn());
        if (!exists(stream)) {
            return Optional.of(STREAM_NOT_FOUND);
        }
        if (serviceRoles.enforces()) {
            Optional<String> refused = refusal(stream);
            if (refused.isPresent()) {
                return refused;
            }
        }
        try {
            kinesis.putRecordForAccount(target.accountId(), target.resourceId(), data,
                    UUID.randomUUID().toString(), target.region());
            return Optional.empty();
        } catch (AwsException e) {
            LOG.debugv(e, "DSQL stream {0} could not write to {1}", stream.arn(), stream.kinesisStreamArn());
            return Optional.of(errorOf(e.getErrorCode()));
        }
    }

    /**
     * Why the stream's role may not write: it no longer trusts DSQL, lacks one of the actions the DSQL user guide's
     * policy of the role gives it on the Kinesis stream, or may not use the key the Kinesis stream is encrypted with.
     */
    private Optional<String> refusal(DsqlStream stream) {
        if (roleRefusal(stream.roleArn(), stream.arn()).isPresent()) {
            return Optional.of(ROLE_ACCESS_DENIED);
        }
        String target = stream.kinesisStreamArn();
        List<String> actions = IamAuthorizedActions.roleGrantedOn(SERVICE, stream.arn(), target);
        String region = AwsArnUtils.parse(target).region();
        if (actions.isEmpty() || actions.stream().anyMatch(action ->
                roleAccess.resourceRefusal(stream.roleArn(), action, target, region).isPresent())) {
            return Optional.of(ACCESS_DENIED);
        }
        return actions.stream().anyMatch(action ->
                roleAccess.heldRefusal(stream.roleArn(), action, List.of(target)).isPresent())
                ? Optional.of(KMS_ACCESS_DENIED) : Optional.empty();
    }

    /** A put of a stream's record has a valid partition key and no hash key, so only its size can be invalid. */
    private static String errorOf(String code) {
        if (code.startsWith("KMS")) {
            return KMS_ACCESS_DENIED;
        }
        return switch (code) {
            case "ResourceNotFoundException" -> STREAM_NOT_FOUND;
            case "ProvisionedThroughputExceededException" -> THROUGHPUT_EXCEEDED;
            case "InvalidArgumentException", "ValidationException" -> OVERSIZE_RECORD;
            case "AccessDeniedException" -> ACCESS_DENIED;
            default -> INTERNAL_ERROR;
        };
    }
}
