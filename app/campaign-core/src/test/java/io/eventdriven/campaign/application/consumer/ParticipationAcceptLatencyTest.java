package io.eventdriven.campaign.application.consumer;

import io.eventdriven.campaign.application.event.AcceptLatency;
import io.eventdriven.campaign.application.event.ParticipationEvent;
import io.eventdriven.campaign.application.service.DlqMessageService;
import io.eventdriven.campaign.application.service.SlackNotificationService;
import io.eventdriven.campaign.application.event.DlqEventPayload;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.Acknowledgment;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 접수 시각(acceptedAt)이 실린 실제 JSON으로 접수 → DB 지연 기록을 확인한다. */
@ExtendWith(MockitoExtension.class)
class ParticipationAcceptLatencyTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private SlackNotificationService slackNotificationService;
    @Mock private DlqMessageService dlqMessageService;
    @Mock private Acknowledgment acknowledgment;

    private SimpleMeterRegistry meterRegistry;
    private ParticipationEventConsumer consumer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        consumer = new ParticipationEventConsumer(jsonMapper, jdbcTemplate, slackNotificationService,
                dlqMessageService, meterRegistry);
    }

    @Test
    @DisplayName("Lua가 만든 메시지 형식에서 acceptedAt을 읽는다")
    void parsesLuaMessageWithAcceptedAt() {
        ParticipationEvent event = jsonMapper.readValue(
                "{\"campaignId\":61,\"userId\":7,\"sequence\":3,\"acceptedAt\":1763856000123}", ParticipationEvent.class);

        assertThat(event.getAcceptedAt()).isEqualTo(1763856000123L);
        assertThat(event.getSequence()).isEqualTo(3L);
    }

    @Test
    @DisplayName("모르는 필드가 있어도 파싱한다(배포 중 신·구버전 혼재 시 DLQ로 가지 않음)")
    void ignoresUnknownFields() {
        ParticipationEvent event = jsonMapper.readValue(
                "{\"campaignId\":61,\"userId\":7,\"sequence\":3,\"futureField\":1}", ParticipationEvent.class);

        assertThat(event.getUserId()).isEqualTo(7L);
        assertThat(event.getAcceptedAt()).isNull();
    }

    @Test
    @DisplayName("저장 후 ACK하면 저장된 건마다 접수 → DB 지연을 기록한다")
    void recordsLatencyForStoredEvents() {
        long acceptedAt = System.currentTimeMillis() - 1_500;
        List<ConsumerRecord<String, String>> records = List.of(
                record("1", message(1, acceptedAt)),
                record("2", message(2, acceptedAt)));

        consumer.consumeParticipationEvent(records, acknowledgment);

        verify(acknowledgment).acknowledge();
        Timer timer = meterRegistry.get(AcceptLatency.ACCEPT_TO_DB).timer();
        assertThat(timer.count()).isEqualTo(2L);
        assertThat(timer.max(TimeUnit.MILLISECONDS)).isBetween(1_500D, 60_000D);
    }

    @Test
    @DisplayName("acceptedAt이 없는 메시지(구버전·DLQ 재처리)는 저장하지만 지연은 기록하지 않는다")
    void skipsLatencyWithoutAcceptedAt() {
        consumer.consumeParticipationEvent(
                List.of(record("1", "{\"campaignId\":61,\"userId\":1,\"sequence\":1}")), acknowledgment);

        verify(jdbcTemplate).batchUpdate(anyString(), anyList());
        verify(acknowledgment).acknowledge();
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_DB).timer().count()).isZero();
    }

    @Test
    @DisplayName("DB 장애로 nack하면 지연을 기록하지 않는다")
    void noLatencyOnNack() {
        when(jdbcTemplate.batchUpdate(anyString(), anyList()))
                .thenThrow(new CannotGetJdbcConnectionException("db unavailable"));

        consumer.consumeParticipationEvent(
                List.of(record("1", message(1, System.currentTimeMillis()))), acknowledgment);

        verify(acknowledgment).nack(eq(0), any(Duration.class));
        assertThat(meterRegistry.find(AcceptLatency.ACCEPT_TO_DB).timer()).isNull();
    }

    @Test
    @DisplayName("건별 처리에서 DLQ로 간 건은 지연에 넣지 않는다")
    void dlqRowsAreNotRecorded() {
        when(jdbcTemplate.batchUpdate(anyString(), anyList()))
                .thenThrow(new DataIntegrityViolationException("fk violation"));
        // 다른 행의 update 호출이 strict stubbing 예외로 바뀌지 않게 lenient로 둔다.
        lenient().doThrow(new DataIntegrityViolationException("fk violation"))
                .when(jdbcTemplate).update(anyString(), eq(61L), eq(2L), eq(2L));
        when(dlqMessageService.createConsumerPayload(any(), any(), anyString(), any()))
                .thenAnswer(invocation -> {
                    DlqEventPayload payload = new DlqEventPayload();
                    payload.setOriginalMessage(invocation.getArgument(1));
                    payload.setErrorReason(invocation.getArgument(2));
                    return payload;
                });
        long acceptedAt = System.currentTimeMillis();

        consumer.consumeParticipationEvent(
                List.of(record("1", message(1, acceptedAt)), record("2", message(2, acceptedAt))), acknowledgment);

        verify(acknowledgment).acknowledge();
        assertThat(meterRegistry.get(AcceptLatency.ACCEPT_TO_DB).timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("서버 간 시계 차이로 음수가 되면 0으로 기록한다")
    void negativeSkewIsClampedToZero() {
        Timer timer = AcceptLatency.timer(meterRegistry, "test.latency", "test");

        AcceptLatency.record(timer, 2_000L, 1_000L);
        AcceptLatency.record(timer, null, 1_000L);

        assertThat(timer.count()).isEqualTo(1L);
        assertThat(timer.max(TimeUnit.MILLISECONDS)).isZero();
    }

    private static String message(long userId, long acceptedAt) {
        return "{\"campaignId\":61,\"userId\":" + userId + ",\"sequence\":" + userId
                + ",\"acceptedAt\":" + acceptedAt + "}";
    }

    private static ConsumerRecord<String, String> record(String key, String value) {
        return new ConsumerRecord<>("campaign-participation-topic", 0, 0L, key, value);
    }
}
