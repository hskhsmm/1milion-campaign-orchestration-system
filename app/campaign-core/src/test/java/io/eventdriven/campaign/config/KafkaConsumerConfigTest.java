package io.eventdriven.campaign.config;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaConsumerConfigTest {

    @Test
    @DisplayName("커밋 오프셋이 없으면 처음부터 읽고, 자동 커밋은 끈다")
    void consumerStartsFromEarliestWithoutCommittedOffset() {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        ReflectionTestUtils.setField(config, "consumerMaxPollRecords", 100);
        ReflectionTestUtils.setField(config, "consumerMaxPollIntervalMs", 600_000);
        ReflectionTestUtils.setField(config, "consumerSessionTimeoutMs", 45_000);

        Map<String, Object> props = config.consumerFactory().getConfigurationProperties();

        assertThat(props.get(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)).isEqualTo("earliest");
        assertThat(props.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG)).isEqualTo(false);
        assertThat(props.get(ConsumerConfig.GROUP_ID_CONFIG)).isEqualTo("campaign-participation-group");
    }
}
