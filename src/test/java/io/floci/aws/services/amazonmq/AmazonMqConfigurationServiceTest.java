package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** AmazonMqConfigurationService behaviour that the HTTP-level tests cannot reach. */
class AmazonMqConfigurationServiceTest {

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

    private static AmazonMqConfigurationService service() {
        StorageFactory factory = Mockito.mock(StorageFactory.class);
        Mockito.when(factory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any())).thenAnswer(
                call -> AccountAwareStorageBackend.inMemory("000000000000"));
        return new AmazonMqConfigurationService(factory, new RegionResolver("us-east-1", "000000000000"));
    }

    @Test
    void updateWithoutDescriptionStoresEmptyDescription() {
        AmazonMqConfigurationService service = service();
        String id = service.create("nodesc", "ACTIVEMQ", null, null, null).id;
        String data = Base64.getEncoder().encodeToString("<broker/>".getBytes());
        assertEquals("", service.update(id, data, null).latest().description);
    }

    @Test
    void missingRevisionUsesAwsMessageAndNonIntegerIsNotFound() {
        AmazonMqConfigurationService service = service();
        String id = service.create("norev", "ACTIVEMQ", null, null, null).id;
        String expected = "Configuration revision [%s] of configuration ID [" + id + "] can't be found. Make sure it exists.";
        AwsException missing = assertThrows(AwsException.class, () -> service.revision(id, "99"));
        assertEquals("NotFoundException", missing.getErrorCode());
        assertEquals(expected.formatted("99"), missing.getMessage());
        AwsException junk = assertThrows(AwsException.class, () -> service.revision(id, "abc"));
        assertEquals("NotFoundException", junk.getErrorCode());
        assertEquals(expected.formatted("abc"), junk.getMessage());
    }

    @Test
    void badBase64UsesAwsMessage() {
        AmazonMqConfigurationService service = service();
        String id = service.create("b64", "ACTIVEMQ", null, null, null).id;
        AwsException e = assertThrows(AwsException.class, () -> service.update(id, "not base64!", null));
        assertEquals("Make sure your configuration data is base64-encoded.", e.getMessage());
    }

    @Test
    void activeMqDefaultsToLatestOfferedVersion() {
        assertEquals("5.19", service().create("ver", "ACTIVEMQ", null, null, null).engineVersion);
    }

    @Test
    void deleteWritesTombstoneBeforeRemovingConfiguration() {
        Map<String, AccountAwareStorageBackend<Object>> stores = new HashMap<>();
        StorageFactory factory = Mockito.mock(StorageFactory.class);
        Mockito.when(factory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any())).thenAnswer(
                call -> stores.computeIfAbsent(call.getArgument(1),
                        k -> Mockito.spy(AccountAwareStorageBackend.<Object>inMemory("000000000000"))));
        AmazonMqConfigurationService service = new AmazonMqConfigurationService(factory,
                new RegionResolver("us-east-1", "000000000000"));
        String id = service.create("order", "ACTIVEMQ", null, null, null).id;
        service.delete(id);
        InOrder order = Mockito.inOrder(stores.get("amazonmq-deleted-configurations.json"),
                stores.get("amazonmq-configurations.json"));
        order.verify(stores.get("amazonmq-deleted-configurations.json")).put(Mockito.anyString(), Mockito.any());
        order.verify(stores.get("amazonmq-configurations.json")).delete(id);
    }
}
