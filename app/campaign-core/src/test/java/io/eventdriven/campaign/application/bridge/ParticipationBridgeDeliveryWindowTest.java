package io.eventdriven.campaign.application.bridge;

import io.eventdriven.campaign.application.event.AcceptLatency;
import io.eventdriven.campaign.application.event.ParticipationEvent;
import io.eventdriven.campaign.application.service.RedisStockService;
import io.eventdriven.campaign.config.KafkaConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kafka ack 전에는 claim을 삭제하지 않는 전달 경계를 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class ParticipationBridgeDeliveryWindowTest {

    private static final String QUEUE_KEY = "queue:campaign:{91}";
    private static final String MESSAGE = "{\"campaignId\":91,\"userId\":7,\"sequence\":1}";

    @Mock private RedisTemplate<String, String> redisTemplate;
    @Mock private KafkaTemplate<String, String> kafkaTemplate;
    @Mock private BridgeQueueService bridgeQueueService;
    @Mock private RedisStockService redisStockService;
    @Mock private JsonMapper jsonMapper;
    @Mock private SetOperations<String, String> setOperations;
    @Mock private ListOperations<String, String> listOperations;

    @Test
    void claimIsAcknowledgedOnlyAfterKafkaSuccess() throws Exception {
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("active:campaigns")).thenReturn(Set.of("91"));
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.size(QUEUE_KEY)).thenReturn(1L);
        BridgeQueueService.Claim claim = new BridgeQueueService.Claim(91L, "token|" + MESSAGE, MESSAGE);
        when(bridgeQueueService.claim(91L)).thenReturn(claim, (BridgeQueueService.Claim) null);
        when(redisStockService.isActive(91L)).thenReturn(true);
        ParticipationEvent accepted = new ParticipationEvent(91L, 7L, 1L);
        accepted.setAcceptedAt(System.currentTimeMillis() - 250);
        when(jsonMapper.readValue(MESSAGE, ParticipationEvent.class)).thenReturn(accepted);

        CompletableFuture<SendResult<String, String>> unacknowledged = new CompletableFuture<>();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE)).thenReturn(unacknowledged);

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ParticipationBridge bridge = new ParticipationBridge(
                redisTemplate, kafkaTemplate, bridgeQueueService, Runnable::run, redisStockService,
                meterRegistry, jsonMapper);
        bridge.drainQueues();

        assertThat(unacknowledged).isNotDone();
        verify(bridgeQueueService, never()).acknowledge(claim);
        assertThat(meterRegistry.find("bridge.messages.published").counter()).isNull();
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_PUBLISH).timer().count()).isZero();
        unacknowledged.complete(null);
        verify(bridgeQueueService).acknowledge(claim);
        // 접수 → Kafka 발행 성공 지연은 발행이 성공한 뒤에만 기록한다.
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_PUBLISH).timer().count()).isEqualTo(1L);
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_PUBLISH).timer().max(TimeUnit.MILLISECONDS))
                .isGreaterThanOrEqualTo(250D);
    }

    @Test
    void failedKafkaSendRetainsClaimForReclaim() throws Exception {
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("active:campaigns")).thenReturn(Set.of("91"));
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.size(QUEUE_KEY)).thenReturn(1L);
        BridgeQueueService.Claim claim = new BridgeQueueService.Claim(91L, "token|" + MESSAGE, MESSAGE);
        when(bridgeQueueService.claim(91L)).thenReturn(claim, (BridgeQueueService.Claim) null);
        when(redisStockService.isActive(91L)).thenReturn(true);
        when(jsonMapper.readValue(MESSAGE, ParticipationEvent.class))
                .thenReturn(new ParticipationEvent(91L, 7L, 1L));
        CompletableFuture<SendResult<String, String>> failed = new CompletableFuture<>();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE)).thenReturn(failed);

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ParticipationBridge bridge = new ParticipationBridge(redisTemplate, kafkaTemplate,
                bridgeQueueService, command -> { throw new RejectedExecutionException("full"); },
                redisStockService, meterRegistry, jsonMapper);
        bridge.drainQueues();
        failed.completeExceptionally(new IllegalStateException("broker unavailable"));

        verify(bridgeQueueService, never()).acknowledge(claim);
        assertThat(meterRegistry.find("bridge.claims.ack.rejected").counter()).isNull();
        assertThat(meterRegistry.find("bridge.messages.published").counter()).isNull();
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_PUBLISH).timer().count()).isZero();
    }

    @Test
    void successfulKafkaCallbackDoesNotAcknowledgeOnCompletingThread() throws Exception {
        BridgeQueueService.Claim claim = prepareClaim();
        CompletableFuture<SendResult<String, String>> send = new CompletableFuture<>();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE)).thenReturn(send);
        AtomicReference<Runnable> queuedAck = new AtomicReference<>();
        Executor controlledExecutor = queuedAck::set;

        ParticipationBridge bridge = new ParticipationBridge(redisTemplate, kafkaTemplate,
                bridgeQueueService, controlledExecutor, redisStockService, new SimpleMeterRegistry(), jsonMapper);
        bridge.drainQueues();
        send.complete(null);

        assertThat(queuedAck.get()).isNotNull();
        verify(bridgeQueueService, never()).acknowledge(claim);
        queuedAck.get().run();
        verify(bridgeQueueService).acknowledge(claim);
    }

    /** ACK drainer 실행이 거부돼도 claim은 ACK되지 않고 in-flight에 남는다(lease 만료 후 reclaim). */
    @Test
    void rejectedAckDrainerRetainsClaimForLeaseRetry() throws Exception {
        BridgeQueueService.Claim claim = prepareClaim();
        CompletableFuture<SendResult<String, String>> send = new CompletableFuture<>();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE)).thenReturn(send);
        Executor rejectingExecutor = command -> { throw new RejectedExecutionException("full"); };
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        ParticipationBridge bridge = new ParticipationBridge(redisTemplate, kafkaTemplate,
                bridgeQueueService, rejectingExecutor, redisStockService, meterRegistry, jsonMapper);
        bridge.drainQueues();
        send.complete(null);

        verify(bridgeQueueService, never()).acknowledge(claim);
        assertThat(meterRegistry.get("bridge.ack.pending").gauge().value()).isEqualTo(1);
        // 대기열에는 들어갔으므로 "대기열 가득 참" 거부는 아니다.
        assertThat(meterRegistry.counter("bridge.claims.ack.rejected").count()).isZero();
        assertThat(meterRegistry.counter("bridge.messages.published", "campaignId", "91").count()).isEqualTo(1);
    }

    @Test
    void synchronousSendWaitIsSeparateFromAsyncConfirmation() throws Exception {
        BridgeQueueService.Claim claim = prepareClaim();
        var clock = new io.micrometer.core.instrument.MockClock();
        var registry = new SimpleMeterRegistry(io.micrometer.core.instrument.simple.SimpleConfig.DEFAULT, clock);
        CompletableFuture<SendResult<String, String>> pending = new CompletableFuture<>();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE)).thenAnswer(invocation -> {
            clock.add(java.time.Duration.ofMillis(10));
            return pending;
        });
        var bridge = new ParticipationBridge(redisTemplate, kafkaTemplate, bridgeQueueService,
                Runnable::run, redisStockService, registry, jsonMapper);
        bridge.drainQueues();
        assertThat(registry.get("bridge.kafka.send.duration").timer()
                .totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(10);
        assertThat(registry.get("bridge.kafka.confirm.duration").timer().count()).isZero();
        verify(bridgeQueueService, never()).acknowledge(claim);
        clock.add(java.time.Duration.ofMillis(20));
        pending.complete(null);
        assertThat(registry.get("bridge.kafka.confirm.duration").timer()
                .totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(30);
        verify(bridgeQueueService).acknowledge(claim);
    }

    @Test
    void synchronousSendFailureRecordsBothTimersAndRetainsClaim() throws Exception {
        BridgeQueueService.Claim claim = prepareClaim();
        var registry = new SimpleMeterRegistry();
        when(kafkaTemplate.send(KafkaConfig.TOPIC_NAME, "7", MESSAGE))
                .thenThrow(new IllegalStateException("metadata unavailable"));
        var bridge = new ParticipationBridge(redisTemplate, kafkaTemplate, bridgeQueueService,
                Runnable::run, redisStockService, registry, jsonMapper);

        bridge.drainQueues();

        assertThat(registry.get("bridge.kafka.send.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("bridge.kafka.confirm.duration").timer().count()).isEqualTo(1);
        verify(bridgeQueueService, never()).acknowledge(claim);
        assertThat(registry.find("bridge.messages.published").counter()).isNull();
    }

    private BridgeQueueService.Claim prepareClaim() throws Exception {
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("active:campaigns")).thenReturn(Set.of("91"));
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.size(QUEUE_KEY)).thenReturn(1L);
        BridgeQueueService.Claim claim = new BridgeQueueService.Claim(91L, "token|" + MESSAGE, MESSAGE);
        when(bridgeQueueService.claim(91L)).thenReturn(claim, (BridgeQueueService.Claim) null);
        when(redisStockService.isActive(91L)).thenReturn(true);
        when(jsonMapper.readValue(MESSAGE, ParticipationEvent.class))
                .thenReturn(new ParticipationEvent(91L, 7L, 1L));
        return claim;
    }
}
