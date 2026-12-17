package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.mq.MqClient;
import software.amazon.awssdk.services.mq.model.CreateConfigurationResponse;
import software.amazon.awssdk.services.mq.model.DescribeConfigurationResponse;
import software.amazon.awssdk.services.mq.model.EngineType;
import software.amazon.awssdk.services.mq.model.NotFoundException;

import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Amazon MQ configurations over the SDK: MQ and MSK share /v1/configurations and
 * differ only by the signing service, so the MQ client must reach the MQ handler.
 */
@DisplayName("Amazon MQ configurations")
class AmazonMqConfigurationTest {

    private static MqClient mq;
    private static String configurationId;

    @BeforeAll
    static void setup() {
        mq = TestFixtures.mqClient();
    }

    @AfterAll
    static void cleanup() {
        if (mq != null && configurationId != null) {
            try {
                mq.deleteConfiguration(b -> b.configurationId(configurationId));
            } catch (Exception ignored) {
                // best-effort cleanup
            }
        }
    }

    @Test
    void configurationLifecycle() {
        String name = TestFixtures.uniqueName("mq-cfg");
        CreateConfigurationResponse created = mq.createConfiguration(b -> b
                .name(name).engineType(EngineType.ACTIVEMQ).engineVersion("5.17.6")
                .tags(Map.of("env", "test")));
        configurationId = created.id();
        assertThat(created.arn()).contains(":configuration:" + configurationId);
        assertThat(created.latestRevision().revision()).isEqualTo(1);

        mq.updateConfiguration(b -> b.configurationId(configurationId).description("second")
                .data(Base64.getEncoder().encodeToString("<broker/>".getBytes())));

        DescribeConfigurationResponse described = mq.describeConfiguration(b -> b.configurationId(configurationId));
        assertThat(described.name()).isEqualTo(name);
        assertThat(described.engineTypeAsString()).isEqualTo("ActiveMQ");
        assertThat(described.latestRevision().revision()).isEqualTo(2);
        assertThat(mq.listConfigurations().configurations())
                .anyMatch(c -> configurationId.equals(c.id()));
        assertThat(mq.listConfigurationRevisions(b -> b.configurationId(configurationId)).revisions()).hasSize(2);
        assertThat(mq.listTags(b -> b.resourceArn(created.arn())).tags()).containsEntry("env", "test");

        mq.deleteConfiguration(b -> b.configurationId(configurationId));
        assertThatThrownBy(() -> mq.describeConfiguration(b -> b.configurationId(configurationId)))
                .isInstanceOf(NotFoundException.class);
        configurationId = null;
    }
}
