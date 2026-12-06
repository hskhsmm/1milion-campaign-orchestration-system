package io.eventdriven.campaign.application.bridge;

import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Bridge가 쓰는 Redis 연결.
 *
 * <p>기본(끔)은 API와 같은 연결(Spring Boot 기본 팩토리)을 쓴다. 켜면 Bridge 전용 Lettuce 연결과
 * I/O 스레드를 따로 만들어, API 명령 수백 개 뒤에 Bridge 명령이 줄 서지 않게 한다.
 *
 * <p>전용 팩토리는 Spring 빈으로 등록하지 않는다. {@code RedisConnectionFactory}나 {@code StringRedisTemplate}
 * 빈을 하나 더 두면 Spring Boot 기본 Redis 설정이 꺼지거나(ConditionalOnMissingBean) 타입 주입이 모호해진다.
 * 접속 정보·timeout·토폴로지 갱신(ClientOptions)은 기본 팩토리 것을 그대로 복사한다.
 */
@Slf4j
@Component
public class BridgeRedisConnection implements DisposableBean {

    static final String CLIENT_NAME = "campaign-bridge";

    private final RedisTemplate<String, String> template;
    private final LettuceConnectionFactory dedicatedFactory;
    private final ClientResources dedicatedResources;

    public BridgeRedisConnection(
            RedisConnectionFactory connectionFactory,
            RedisTemplate<String, String> redisTemplate,
            @Value("${bridge.dedicated-redis-connection:false}") boolean dedicated,
            @Value("${campaign.role:combined}") String role
    ) {
        // API 전용 서버는 Bridge를 돌리지 않으므로 연결을 만들지 않는다.
        boolean runsBridge = !"api".equals(role.trim().toLowerCase(Locale.ROOT));
        if (!dedicated || !runsBridge) {
            this.template = redisTemplate;
            this.dedicatedFactory = null;
            this.dedicatedResources = null;
            log.info("Bridge Redis connection: shared with API (dedicated={}, role={})", dedicated, role);
            return;
        }
        if (!(connectionFactory instanceof LettuceConnectionFactory shared)) {
            throw new IllegalStateException("bridge.dedicated-redis-connection requires Lettuce: "
                    + connectionFactory.getClass().getName());
        }
        // Bridge 스레드 1개와 ACK 실행기 4개만 쓰므로 I/O 스레드 1개면 된다. 앱 CPU(2 vCPU) 경쟁을 늘리지 않는다.
        this.dedicatedResources = DefaultClientResources.builder()
                .ioThreadPoolSize(1)
                .computationThreadPoolSize(1)
                .build();
        this.dedicatedFactory = createFactory(shared, dedicatedResources);
        this.dedicatedFactory.afterPropertiesSet();
        this.dedicatedFactory.start();
        StringRedisTemplate dedicatedTemplate = new StringRedisTemplate(dedicatedFactory);
        dedicatedTemplate.afterPropertiesSet();
        this.template = dedicatedTemplate;
        log.info("Bridge Redis connection: dedicated (clientName={}, cluster={}, commandTimeout={})",
                CLIENT_NAME, dedicatedFactory.isClusterAware(),
                dedicatedFactory.getClientConfiguration().getCommandTimeout());
    }

    static LettuceConnectionFactory createFactory(LettuceConnectionFactory shared, ClientResources resources) {
        LettuceClientConfiguration source = shared.getClientConfiguration();
        LettuceClientConfiguration.LettuceClientConfigurationBuilder builder = LettuceClientConfiguration.builder();
        if (source.isUseSsl()) {
            LettuceClientConfiguration.LettuceSslClientConfigurationBuilder ssl =
                    builder.useSsl().verifyPeer(source.getVerifyMode());
            if (source.isStartTls()) {
                ssl.startTls();
            }
            builder = ssl.and();
        }
        builder.clientResources(resources)
                .clientName(CLIENT_NAME)
                .commandTimeout(source.getCommandTimeout())
                .shutdownTimeout(source.getShutdownTimeout())
                .shutdownQuietPeriod(source.getShutdownQuietPeriod());
        // ClusterClientOptions 안의 토폴로지 갱신(adaptive·period) 설정을 그대로 쓴다.
        source.getClientOptions().ifPresent(builder::clientOptions);
        source.getReadFrom().ifPresent(builder::readFrom);
        source.getRedisCredentialsProviderFactory().ifPresent(builder::redisCredentialsProviderFactory);
        LettuceClientConfiguration clientConfiguration = builder.build();

        if (shared.isClusterAware()) {
            return new LettuceConnectionFactory(shared.getClusterConfiguration(), clientConfiguration);
        }
        return new LettuceConnectionFactory(shared.getStandaloneConfiguration(), clientConfiguration);
    }

    public RedisTemplate<String, String> template() {
        return template;
    }

    public boolean isDedicated() {
        return dedicatedFactory != null;
    }

    @Override
    public void destroy() {
        if (dedicatedFactory == null) {
            return;
        }
        dedicatedFactory.destroy();
        dedicatedResources.shutdown(0, 2, java.util.concurrent.TimeUnit.SECONDS);
    }

    LettuceConnectionFactory dedicatedFactory() {
        return dedicatedFactory;
    }
}
