package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A deleted configuration id stays a conflict after the service restarts, as AWS has it. */
class AmazonMqConfigurationTombstoneTest {

    @Test
    void deletedIdStaysAConflictAcrossARestart() {
        // One store per file name, kept across both services: what a persistent backend does over a restart.
        Map<String, Object> stores = new HashMap<>();
        StorageFactory factory = Mockito.mock(StorageFactory.class);
        Mockito.when(factory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any())).thenAnswer(
                call -> stores.computeIfAbsent(call.getArgument(1), k -> AccountAwareStorageBackend.inMemory("000000000000")));
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");

        AmazonMqConfigurationService before = new AmazonMqConfigurationService(factory, regions);
        String id = before.create("tomb", "ACTIVEMQ", null, null, null).id;
        before.delete(id);

        AmazonMqConfigurationService after = new AmazonMqConfigurationService(factory, regions);
        String data = Base64.getEncoder().encodeToString("<broker/>".getBytes());
        AwsException e = assertThrows(AwsException.class, () -> after.update(id, data, null));
        assertEquals("ConflictException", e.getErrorCode());
        AwsException never = assertThrows(AwsException.class, () -> after.update("c-never", data, null));
        assertEquals("NotFoundException", never.getErrorCode());
    }
}
