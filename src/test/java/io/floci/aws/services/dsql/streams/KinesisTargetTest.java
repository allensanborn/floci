package io.floci.aws.services.dsql.streams;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dsql.model.DsqlStream;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KinesisTargetTest {

    private static final String OWNER = ":kinesis:eu-west-1:111122223333:stream/";

    private final KinesisService kinesis = mock(KinesisService.class);
    private final KinesisTarget target = new KinesisTarget(kinesis, mock(ServiceRoleAuthorizer.class),
            mock(RoleResourceAccessAuthorizer.class));

    @Test
    void onlyTheStreamOfTheWholeArnIsTheTarget() {
        when(kinesis.describeStreamForAccount(anyString(), anyString(), anyString()))
                .thenReturn(new KinesisStream("changes", "arn:aws" + OWNER + "changes"));
        assertTrue(target.exists(to("arn:aws" + OWNER + "changes")));
        assertFalse(target.exists(to("arn:aws" + OWNER + "other/changes")));
        assertFalse(target.exists(to("arn:aws-cn" + OWNER + "changes")));
    }

    @Test
    void onlyKinesisSayingSoMakesAStreamMissing() {
        when(kinesis.describeStreamForAccount(anyString(), anyString(), anyString()))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 400))
                .thenThrow(new AwsException("LimitExceededException", "slow down", 400));
        DsqlStream stream = to("arn:aws" + OWNER + "changes");
        assertFalse(target.exists(stream));
        assertEquals("LimitExceededException",
                assertThrows(AwsException.class, () -> target.exists(stream)).getErrorCode());
    }

    private static DsqlStream to(String kinesisStreamArn) {
        return new DsqlStream("stream", "cluster", "arn", kinesisStreamArn, "role", "UNORDERED", "JSON", Instant.EPOCH,
                Map.of(), null, null, DsqlStream.ACTIVE, null, null);
    }
}
