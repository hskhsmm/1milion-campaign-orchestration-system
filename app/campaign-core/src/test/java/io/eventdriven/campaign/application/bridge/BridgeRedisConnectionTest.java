package io.eventdriven.campaign.application.bridge;

import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class BridgeRedisConnectionTest {

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, String> sharedTemplate = mock(RedisTemplate.class);

    @Test
    void defaultUsesSharedTemplate() {
        BridgeRedisConnection connection = new BridgeRedisConnection(
                mock(RedisConnectionFactory.class), sharedTemplate, false, "combined");

        assertThat(connection.isDedicated()).isFalse();
        assertThat(connection.template()).isSameAs(sharedTemplate);
        connection.destroy();
    }

    @Test
    void apiRoleNeverOpensDedicatedConnection() {
        BridgeRedisConnection connection = new BridgeRedisConnection(
                mock(RedisConnectionFactory.class), sharedTemplate, true, "API");

        assertThat(connection.isDedicated()).isFalse();
        assertThat(connection.template()).isSameAs(sharedTemplate);
    }

    @Test
    void dedicatedCopiesTimeoutAndTopologyRefreshFromSharedFactory() {
        ClusterClientOptions options = ClusterClientOptions.builder()
                .topologyRefreshOptions(ClusterTopologyRefreshOptions.builder()
                        .enableAllAdaptiveRefreshTriggers()
                        .enablePeriodicRefresh(Duration.ofSeconds(30))
                        .build())
                .build();
        RedisClusterConfiguration cluster = new RedisClusterConfiguration(List.of("127.0.0.1:7001", "127.0.0.1:7002"));
        cluster.setMaxRedirects(3);
        LettuceConnectionFactory shared = new LettuceConnectionFactory(cluster, LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(2))
                .clientOptions(options)
                .build());
        ClientResources resources = DefaultClientResources.builder().ioThreadPoolSize(1).computationThreadPoolSize(1).build();
        try {
            LettuceConnectionFactory dedicated = BridgeRedisConnection.createFactory(shared, resources);
            LettuceClientConfiguration copied = dedicated.getClientConfiguration();

            assertThat(dedicated.isClusterAware()).isTrue();
            assertThat(dedicated.getClusterConfiguration().getClusterNodes())
                    .isEqualTo(cluster.getClusterNodes());
            assertThat(dedicated.getClusterConfiguration().getMaxRedirects()).isEqualTo(3);
            assertThat(copied.getCommandTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(copied.getClientOptions()).containsSame(options);
            ClusterTopologyRefreshOptions refresh =
                    ((ClusterClientOptions) copied.getClientOptions().orElseThrow()).getTopologyRefreshOptions();
            assertThat(refresh.isPeriodicRefreshEnabled()).isTrue();
            assertThat(refresh.getRefreshPeriod()).isEqualTo(Duration.ofSeconds(30));
            assertThat(refresh.getAdaptiveRefreshTriggers()).isNotEmpty();
            assertThat(copied.getClientName()).contains(BridgeRedisConnection.CLIENT_NAME);
            assertThat(copied.getClientResources()).containsSame(resources);
        } finally {
            resources.shutdown(0, 1, TimeUnit.SECONDS);
        }
    }

    /** 운영은 SSM 값을 env 파일로 넣는다. env 이름이 실제로 바인딩되고 Spring이 전용 연결을 만들고 닫는지 확인한다. */
    @Test
    void environmentVariableEnablesDedicatedConnection() {
        new ApplicationContextRunner()
                .withBean(RedisConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6399)))
                .withBean(RedisTemplate.class, () -> sharedTemplate)
                .withBean(BridgeRedisConnection.class)
                .withInitializer(ctx -> {
                    ConfigurableEnvironment env = ctx.getEnvironment();
                    env.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                            Map.of("BRIDGE_DEDICATED_REDIS_CONNECTION", "true")));
                    ConfigurationPropertySources.attach(env);
                })
                .run(context -> {
                    BridgeRedisConnection connection = context.getBean(BridgeRedisConnection.class);
                    assertThat(connection.isDedicated()).isTrue();
                    assertThat(connection.template()).isNotSameAs(sharedTemplate);
                    // 전용 팩토리는 빈이 아니다(Spring Boot 기본 Redis 설정을 끄지 않음).
                    assertThat(context.getBeansOfType(RedisConnectionFactory.class)).hasSize(1);
                });
    }
}
