package io.eventdriven.campaign.application.event;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * API 접수 시각(acceptedAt)부터 각 단계까지의 지연을 기록한다.
 * 접수 시각은 API 서버 시계, 기록 시각은 Bridge·Consumer 서버 시계라 서버 간 시계 차이만큼 오차가 있다.
 */
public final class AcceptLatency {

    public static final String ACCEPT_TO_PUBLISH = "participation.accept_to_publish.latency";
    public static final String ACCEPT_TO_DB = "participation.accept_to_db.latency";

    // Queue 적체·reclaim(lease 5분)까지 담도록 상한을 넉넉히 둔다.
    private static final Duration MIN_EXPECTED = Duration.ofMillis(1);
    private static final Duration MAX_EXPECTED = Duration.ofMinutes(10);

    private AcceptLatency() {
    }

    public static Timer timer(MeterRegistry registry, String name, String description) {
        return Timer.builder(name)
                .description(description)
                .publishPercentileHistogram()
                .minimumExpectedValue(MIN_EXPECTED)
                .maximumExpectedValue(MAX_EXPECTED)
                .register(registry);
    }

    /** 접수 시각이 없으면(구버전·DLQ 재처리 메시지) 기록하지 않는다. 시계 차이로 음수가 되면 0으로 기록한다. */
    public static void record(Timer timer, Long acceptedAt, long nowMillis) {
        if (acceptedAt == null || acceptedAt <= 0) {
            return;
        }
        timer.record(Math.max(0L, nowMillis - acceptedAt), TimeUnit.MILLISECONDS);
    }
}
