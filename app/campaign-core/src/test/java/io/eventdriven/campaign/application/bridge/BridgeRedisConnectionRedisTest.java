package io.eventdriven.campaign.application.bridge;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** Optional localhost-only Redis check: 전용 연결이 실제로 따로 열리고 claim·ACK가 그 연결로 동작한다. */
@EnabledIfEnvironmentVariable(named = "BRIDGE_TEST_REDIS_PORT", matches = "[0-9]+")
class BridgeRedisConnectionRedisTest {

    private LettuceConnectionFactory sharedFactory;
    private StringRedisTemplate shared;
    private BridgeRedisConnection connection;
    private long campaignId;

    @BeforeEach
    void setUp() {
        sharedFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(
                "127.0.0.1", Integer.parseInt(System.getenv("BRIDGE_TEST_REDIS_PORT"))));
        sharedFactory.afterPropertiesSet();
        sharedFactory.start();
        shared = new StringRedisTemplate(sharedFactory);
        connection = new BridgeRedisConnection(sharedFactory, shared, true, "combined");
        campaignId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    }

    @AfterEach
    void tearDown() {
        shared.delete(List.of("queue:campaign:{" + campaignId + "}", BridgeQueueService.inFlightKey(campaignId)));
        connection.destroy();
        sharedFactory.destroy();
    }

    @Test
    void dedicatedConnectionIsSeparateNamedClient() {
        connection.template().opsForValue().get("bridge-connection-probe");
        shared.opsForValue().get("shared-connection-probe");

        String clients = shared.execute(c -> c.serverCommands().getClientList().toString(), true);
        assertThat(clients).contains(BridgeRedisConnection.CLIENT_NAME);
        assertThat(connection.template()).isNotSameAs(shared);
    }

    @Test
    void claimAndAckWorkThroughDedicatedConnection() {
        String queue = "queue:campaign:{" + campaignId + "}";
        List.of("{\"seq\":1}", "{\"seq\":2}", "{\"seq\":3}").forEach(m -> shared.opsForList().leftPush(queue, m));
        BridgeQueueService service = new BridgeQueueService(connection, new SimpleMeterRegistry());

        List<BridgeQueueService.Claim> claims = service.claimBatch(campaignId, 10);
        claims.forEach(service::acknowledge);

        assertThat(claims).extracting(BridgeQueueService.Claim::message)
                .containsExactly("{\"seq\":1}", "{\"seq\":2}", "{\"seq\":3}");
        assertThat(shared.opsForList().size(queue)).isZero();
        assertThat(shared.opsForZSet().size(BridgeQueueService.inFlightKey(campaignId))).isZero();
    }
}
