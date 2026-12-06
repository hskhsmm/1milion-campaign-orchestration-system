package io.eventdriven.campaign.application.service;

import io.eventdriven.campaign.application.event.ParticipationEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** Optional localhost-only Redis check for check-decr-enqueue.lua. Deletes only this test's unique keys. */
@EnabledIfEnvironmentVariable(named = "BRIDGE_TEST_REDIS_PORT", matches = "[0-9]+")
class CheckDecrEnqueueRedisTest {

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private RedisStockService service;
    private long campaignId;

    @BeforeEach
    @SuppressWarnings({"rawtypes", "unchecked"})
    void setUp() {
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("BRIDGE_TEST_REDIS_PORT")));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/check-decr-enqueue.lua"));
        script.setResultType(List.class);
        service = new RedisStockService(redis, script);
        campaignId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE / 2);
        redis.opsForValue().set("active:campaign:{" + campaignId + "}", "1");
        redis.opsForValue().set("stock:campaign:{" + campaignId + "}", "3");
        redis.opsForValue().set("total:campaign:{" + campaignId + "}", "3");
    }

    @AfterEach
    void tearDown() {
        redis.delete(List.of(
                "active:campaign:{" + campaignId + "}",
                "stock:campaign:{" + campaignId + "}",
                "total:campaign:{" + campaignId + "}",
                "queue:campaign:{" + campaignId + "}",
                "participated:campaign:{" + campaignId + "}:user:7",
                "participated:campaign:{" + campaignId + "}:user:8"));
        factory.destroy();
    }

    @Test
    void queueMessageCarriesAcceptedAtAndKeepsExistingFields() {
        long before = System.currentTimeMillis();
        long[] result = service.checkDecrEnqueue(campaignId, 7L);
        long after = System.currentTimeMillis();

        assertThat(result).containsExactly(2L, 3L);
        String raw = redis.opsForList().index("queue:campaign:{" + campaignId + "}", 0);
        ParticipationEvent event = JsonMapper.builder().build().readValue(raw, ParticipationEvent.class);
        assertThat(event.getCampaignId()).isEqualTo(campaignId);
        assertThat(event.getUserId()).isEqualTo(7L);
        assertThat(event.getSequence()).isEqualTo(1L);
        assertThat(event.getAcceptedAt()).isBetween(before, after);
    }

    @Test
    void duplicateAndSequenceBehaviourUnchanged() {
        service.checkDecrEnqueue(campaignId, 7L);
        long[] duplicate = service.checkDecrEnqueue(campaignId, 7L);
        long[] second = service.checkDecrEnqueue(campaignId, 8L);

        assertThat(duplicate[0]).isEqualTo(RedisStockService.ALREADY_PARTICIPATED);
        assertThat(second).containsExactly(1L, 3L);
        assertThat(redis.opsForList().size("queue:campaign:{" + campaignId + "}")).isEqualTo(2L);
    }
}
