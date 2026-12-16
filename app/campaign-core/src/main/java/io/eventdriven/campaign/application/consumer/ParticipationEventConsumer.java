package io.eventdriven.campaign.application.consumer;

import io.eventdriven.campaign.config.CampaignRole;
import io.eventdriven.campaign.application.event.DlqEventPayload;
import io.eventdriven.campaign.application.event.AcceptLatency;
import io.eventdriven.campaign.application.event.ParticipationEvent;
import io.eventdriven.campaign.application.service.DlqMessageService;
import io.eventdriven.campaign.application.service.SlackNotificationService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.Conditional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 배치의 모든 메시지가 참여 이력(정상) 또는 dlq_message(메시지 자체의 문제)에 저장된 뒤에만 ACK한다.
 * 어느 쪽에도 저장하지 못하면 nack으로 배치 처음부터 다시 받는다. ACK 생략만으로는 재전달되지 않는다.
 */
@Slf4j
@Component
@Conditional(CampaignRole.BackgroundWork.class)
@RequiredArgsConstructor
public class ParticipationEventConsumer {

    private final JsonMapper jsonMapper;
    private final JdbcTemplate jdbcTemplate;
    private final SlackNotificationService slackNotificationService;
    private final DlqMessageService dlqMessageService;
    private final MeterRegistry meterRegistry;

    @Value("${kafka.consumer.retry-backoff-ms:1000}")
    private long retryBackoffMs;

    /**
     * 참여 이력 INSERT만 READ COMMITTED로 실행한다. 앱의 다른 DB 작업(정합성 복구·DLQ 재처리·집계)은 기본 격리 수준 그대로다.
     * REPEATABLE READ에서는 이미 저장된 행이 묶음 INSERT 맨 앞에 오면 PRIMARY 끝 틈(supremum)에 X 잠금이 남고,
     * 동시에 끝에 행을 붙이는 다른 묶음의 insert intention과 순환해 데드락이 난다(Bridge reclaim 재발행·Kafka 재전송 중복).
     * READ COMMITTED에서는 이 틈 잠금이 없다. 중복 판정은 고유 키 잠금이라 격리 수준과 무관하다.
     * 전제: binlog가 켜져 있으면 binlog_format이 ROW 또는 MIXED여야 한다(STATEMENT면 INSERT가 거부된다).
     */
    @Value("${consumer.insert-read-committed:false}")
    private boolean insertReadCommitted;

    // 중복만 무시한다. INSERT IGNORE는 FK·NOT NULL 위반까지 경고로 바꿔 성공처럼 보이게 한다.
    private static final String INSERT_SUCCESS_SQL =
            "INSERT INTO participation_history "
                    + "(campaign_id, user_id, sequence, status, created_at, updated_at) "
                    + "VALUES (?, ?, ?, 'SUCCESS', NOW(), NOW()) "
                    + "ON DUPLICATE KEY UPDATE id = id";

    private static final int RETRY_REQUIRED = -1;

    private static final String METRIC_CONSUMER_POLLED = "consumer.kafka.records.polled";
    private static final String METRIC_CONSUMER_PARSED = "consumer.events.parsed";
    private static final String METRIC_DB_COMMITTED = "consumer.db.committed";
    private static final String METRIC_DB_COMMIT_BATCH_SIZE = "consumer.db.commit.batch.size";
    private static final String METRIC_DB_TRANSIENT_FAILURE = "consumer.db.transient.failures";
    private static final String METRIC_BATCH_RETRIED = "consumer.batch.retried";
    private static final String METRIC_IN_BATCH_DUPLICATES = "consumer.batch.in_batch_duplicates";

    @KafkaListener(
            topics = "campaign-participation-topic",
            groupId = "campaign-participation-group",
            containerFactory = "kafkaListenerContainerFactory"
    )
    public void consumeParticipationEvent(List<ConsumerRecord<String, String>> records, Acknowledgment acknowledgment) {
        long batchStartNanos = System.nanoTime();
        List<ParticipationEvent> events = new ArrayList<>();
        List<DlqEventPayload> dlqPayloads = new ArrayList<>();
        java.util.Map<ParticipationEvent, ConsumerRecord<String,String>> origins = new java.util.IdentityHashMap<>();
        parseRecords(records, events, dlqPayloads, origins);

        int storedCount = 0;
        List<ParticipationEvent> storedEvents = new ArrayList<>(events.size());
        if (!events.isEmpty()) {
            storedCount = storeEvents(events, dlqPayloads, origins, storedEvents);
            long dbProcessingNanos = System.nanoTime() - batchStartNanos;
            recordDbProcessingLatency(dbProcessingNanos);

            if (storedCount == RETRY_REQUIRED) {
                recordBackendThroughput(records.size(), events.size(), 0, events.size());
                retryBatch(acknowledgment, "db_failure", records.size());
                return;
            }

            log.info("Consumer batch stored. polled={}, parsed={}, stored={}, dlq={}, latencyMs={}",
                    records.size(), events.size(), storedCount, dlqPayloads.size(),
                    TimeUnit.NANOSECONDS.toMillis(dbProcessingNanos));
        }
        recordBackendThroughput(records.size(), events.size(), storedCount, 0);

        if (!storeDlqPayloads(dlqPayloads)) {
            retryBatch(acknowledgment, "dlq_store_failure", records.size());
            return;
        }

        acknowledgment.acknowledge();
        recordAcceptToDbLatency(storedEvents);
    }

    // 재전달(nack)된 배치는 저장에 성공한 회차에서만 기록된다. Bridge 재발행 사본은 사본마다 한 번씩 기록된다.
    private void recordAcceptToDbLatency(List<ParticipationEvent> storedEvents) {
        if (storedEvents.isEmpty()) {
            return;
        }
        Timer timer = AcceptLatency.timer(meterRegistry, AcceptLatency.ACCEPT_TO_DB,
                "Time from API Redis acceptance to participation_history stored and offset ack requested");
        long now = System.currentTimeMillis();
        for (ParticipationEvent event : storedEvents) {
            AcceptLatency.record(timer, event.getAcceptedAt(), now);
        }
    }

    /**
     * @return 참여 이력에 저장된(이미 있던 중복 포함) 이벤트 수. 메시지 탓이 아닌 DB 실패면 RETRY_REQUIRED.
     */
    private int storeEvents(List<ParticipationEvent> events, List<DlqEventPayload> dlqPayloads,
            java.util.Map<ParticipationEvent, ConsumerRecord<String,String>> origins,
            List<ParticipationEvent> storedEvents) {
        if (!insertReadCommitted) {
            return storeEvents(jdbcTemplate, events, dlqPayloads, origins, storedEvents);
        }
        try {
            // 연결 하나를 빌려 이 연결의 격리 수준만 바꾼다. 반납할 때 Hikari가 풀 기본값으로 되돌린다.
            Integer stored = jdbcTemplate.execute((ConnectionCallback<Integer>) connection -> {
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                return storeEvents(singleConnectionTemplate(connection), events, dlqPayloads, origins, storedEvents);
            });
            return stored == null ? RETRY_REQUIRED : stored;
        } catch (Exception e) {
            // 연결 획득·격리 수준 설정 실패. 메시지 탓이 아니므로 DLQ로 보내지 않는다.
            log.error("Consumer DB connection setup failed. Retrying batch. count={}", events.size(), e);
            return RETRY_REQUIRED;
        }
    }

    private JdbcTemplate singleConnectionTemplate(Connection connection) {
        JdbcTemplate template = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        template.setExceptionTranslator(jdbcTemplate.getExceptionTranslator());
        return template;
    }

    private int storeEvents(JdbcTemplate jdbc, List<ParticipationEvent> events, List<DlqEventPayload> dlqPayloads,
            java.util.Map<ParticipationEvent, ConsumerRecord<String,String>> origins,
            List<ParticipationEvent> storedEvents) {
        try {
            // 같은 (campaign_id, user_id)가 한 배치에 두 번 오면(Bridge 재발행 사본이 원본과 같은 poll에 든 경우)
            // rewriteBatchedStatements=true로 합쳐진 한 INSERT 안에서 방금 만든 행에 ON DUPLICATE KEY UPDATE id = id가
            // 걸려 MySQL 1869(Auto-increment value in UPDATE conflicts with internally generated values)로 배치 전체가 거부된다.
            // 메시지 탓이 아니고 재시도해도 같은 배치가 오므로 무한 nack에 빠진다. 고유 키 기준 첫 건만 보낸다.
            List<Object[]> batchArgs = new ArrayList<>(events.size());
            Set<List<Long>> seen = new HashSet<>();
            for (ParticipationEvent event : events) {
                if (seen.add(Arrays.asList(event.getCampaignId(), event.getUserId()))) {
                    batchArgs.add(new Object[]{event.getCampaignId(), event.getUserId(), event.getSequence()});
                }
            }
            int inBatchDuplicates = events.size() - batchArgs.size();
            if (inBatchDuplicates > 0) {
                incrementCounter(METRIC_IN_BATCH_DUPLICATES, "Duplicate participation events within one consumer batch",
                        inBatchDuplicates);
                log.warn("Dropped in-batch duplicate participation events before insert. duplicates={}, batch={}",
                        inBatchDuplicates, events.size());
            }
            jdbc.batchUpdate(INSERT_SUCCESS_SQL, batchArgs);
            storedEvents.addAll(events);
            return events.size();
        } catch (DataIntegrityViolationException batchException) {
            log.warn("Batch insert hit a data integrity violation. Isolating rows. count={}",
                    events.size(), batchException);
        } catch (Exception batchException) {
            // 연결 실패·타임아웃뿐 아니라 권한·읽기 전용·디스크 부족도 메시지 탓이 아니므로 DLQ로 보내지 않는다.
            log.error("Batch insert failed without a message-level cause. Retrying batch. count={}",
                    events.size(), batchException);
            return RETRY_REQUIRED;
        }

        int storedCount = 0;
        for (ParticipationEvent event : events) {
            try {
                jdbc.update(INSERT_SUCCESS_SQL, event.getCampaignId(), event.getUserId(), event.getSequence());
                storedEvents.add(event);
                storedCount++;
            } catch (DataIntegrityViolationException e) {
                log.warn("Insert rejected by data integrity. Sending to DLQ. campaignId={}, userId={}, sequence={}",
                        event.getCampaignId(), event.getUserId(), event.getSequence(), e);
                dlqPayloads.add(createDlqPayload(origins.get(event), "INSERT_FAILED", e));
            } catch (Exception e) {
                log.error("Row insert failed without a message-level cause. Retrying batch. campaignId={}, userId={}, sequence={}",
                        event.getCampaignId(), event.getUserId(), event.getSequence(), e);
                return RETRY_REQUIRED;
            }
        }
        return storedCount;
    }

    private boolean storeDlqPayloads(List<DlqEventPayload> dlqPayloads) {
        for (DlqEventPayload payload : dlqPayloads) {
            try {
                dlqMessageService.publishAndStore(payload);
            } catch (Exception e) {
                log.error("Failed to persist consumer DLQ payload. Retrying batch. reason={}",
                        payload.getErrorReason(), e);
                return false;
            }
            slackNotificationService.sendDlqAlert("Consumer " + payload.getErrorReason(), payload.getOriginalMessage());
        }
        return true;
    }

    // nack(0)은 이 배치의 어떤 offset도 커밋하지 않고 배치 처음부터 다시 받게 한다.
    // 이미 저장한 행은 중복 무시로 걸러지지만, 이미 저장한 DLQ 기록은 다시 쌓일 수 있다.
    private void retryBatch(Acknowledgment acknowledgment, String reason, int recordCount) {
        incrementCounter(METRIC_BATCH_RETRIED, "Consumer batches nacked for redelivery", 1, "reason", reason);
        log.warn("Nacking consumer batch for redelivery. reason={}, records={}, backoffMs={}",
                reason, recordCount, retryBackoffMs);
        acknowledgment.nack(0, Duration.ofMillis(retryBackoffMs));
    }

    private void recordBackendThroughput(
            int polledCount,
            int parsedCount,
            int storedCount,
            int transientFailureCount
    ) {
        incrementCounter(METRIC_CONSUMER_POLLED, "Kafka records polled by participation consumer", polledCount);
        incrementCounter(METRIC_CONSUMER_PARSED, "Participation events parsed by consumer", parsedCount);
        // 신규 INSERT 수가 아니다. 이미 있던 중복과 재전달된 배치의 재처리도 포함한다.
        incrementCounter(METRIC_DB_COMMITTED,
                "Participation events stored or already present in DB, including redelivered duplicates", storedCount);

        if (parsedCount > 0) {
            DistributionSummary.builder(METRIC_DB_COMMIT_BATCH_SIZE)
                    .description("DB commit batch size per consumer poll")
                    .register(meterRegistry)
                    .record(storedCount);
        }

        incrementCounter(
                METRIC_DB_TRANSIENT_FAILURE,
                "Participation events in batches retried after a DB failure",
                transientFailureCount
        );
    }

    private void recordDbProcessingLatency(long latencyNanos) {
        Timer.builder("consumer.pending_to_success.latency")
                .description("Time from Kafka batch receipt to DB processing completion")
                .register(meterRegistry)
                .record(latencyNanos, TimeUnit.NANOSECONDS);
    }

    private void incrementCounter(String name, String description, double amount, String... tags) {
        if (amount <= 0) {
            return;
        }
        Counter.builder(name)
                .description(description)
                .tags(tags)
                .register(meterRegistry)
                .increment(amount);
    }

    private void parseRecords(
            List<ConsumerRecord<String, String>> records,
            List<ParticipationEvent> events,
            List<DlqEventPayload> dlqPayloads,
            java.util.Map<ParticipationEvent, ConsumerRecord<String,String>> origins
    ) {
        for (ConsumerRecord<String, String> record : records) {
            // 실제 null value(tombstone)는 JSON 문자열 "null"(INVALID_PAYLOAD)과 사유로 구별해 보관한다.
            if (record.value() == null) {
                log.warn("Null participation record value. Sending to DLQ. key={}", record.key());
                dlqPayloads.add(createDlqPayload(record, "NULL_VALUE", null));
                continue;
            }
            ParticipationEvent event;
            try {
                event = jsonMapper.readValue(record.value(), ParticipationEvent.class);
            } catch (Exception e) {
                log.error("Failed to parse consumer payload. Sending to DLQ. payload={}", record.value(), e);
                dlqPayloads.add(createDlqPayload(record, "JSON_PARSE_ERROR", e));
                continue;
            }
            if (!hasRequiredFields(event)) {
                log.warn("Invalid participation payload. Sending to DLQ. payload={}", record.value());
                dlqPayloads.add(createDlqPayload(record, "INVALID_PAYLOAD", null));
                continue;
            }
            events.add(event);
            origins.put(event, record);
        }
    }

    private boolean hasRequiredFields(ParticipationEvent event) {
        return event != null
                && isPositive(event.getCampaignId())
                && isPositive(event.getUserId())
                && isPositive(event.getSequence());
    }

    private boolean isPositive(Long value) {
        return value != null && value > 0;
    }

    private DlqEventPayload createDlqPayload(ConsumerRecord<String,String> record, String reason, Exception cause) {
        DlqEventPayload payload = createDlqPayload(record.key(), record.value(), reason, cause);
        payload.setOriginalTopic(record.topic());
        payload.setOriginalPartition(record.partition());
        payload.setOriginalOffset(record.offset());
        return payload;
    }

    private DlqEventPayload createDlqPayload(
            String originalKey,
            String originalMessage,
            String errorReason,
            Exception exception
    ) {
        return dlqMessageService.createConsumerPayload(
                originalKey,
                originalMessage,
                errorReason,
                exception != null ? exception.getMessage() : null
        );
    }

}
