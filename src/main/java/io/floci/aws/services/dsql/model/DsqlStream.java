package io.floci.aws.services.dsql.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * A change data capture stream of an Aurora DSQL cluster, stored with its cluster. {@code error} and
 * {@code errorAt} say why it is IMPAIRED or FAILED, and are null otherwise.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DsqlStream(String identifier, String clusterIdentifier, String arn, String kinesisStreamArn,
                         String roleArn, String ordering, String format, Instant creationTime,
                         Map<String, String> tags, String clientToken, String clientRequest, String status,
                         String error, Instant errorAt) {

    public static final String CREATING = "CREATING";
    public static final String ACTIVE = "ACTIVE";
    public static final String IMPAIRED = "IMPAIRED";
    public static final String FAILED = "FAILED";
    public static final String DELETING = "DELETING";

    public DsqlStream withStatus(String newStatus, String newError, Instant at) {
        return new DsqlStream(identifier, clusterIdentifier, arn, kinesisStreamArn, roleArn, ordering, format,
                creationTime, tags, clientToken, clientRequest, newStatus, newError, newError == null ? null : at);
    }

    public DsqlStream withTags(Map<String, String> newTags) {
        return new DsqlStream(identifier, clusterIdentifier, arn, kinesisStreamArn, roleArn, ordering, format,
                creationTime, newTags, clientToken, clientRequest, status, error, errorAt);
    }
}
