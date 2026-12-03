# Kafka · Bridge 발행과 Consumer 저장

Bridge는 Redis in-flight에 보관한 참여 이벤트를 `campaign-participation-topic`에 발행한다. Consumer는 같은 그룹에서 파티션을 나눠 읽고 MySQL에 저장한다. [전체 아키텍처](../../ARCHITECTURE.md) · [Bridge와 Redis 상태](redis.md)

## 파티션과 복제

| 항목 | 내맘캠 구성과 의미 |
| --- | --- |
| 토픽과 메시지 키 | 참여 토픽은 파티션 10개를 기준으로 운영했다. Bridge는 정상 이벤트의 `userId`를 키로 쓰므로 단일 캠페인 안에서도 이벤트가 여러 파티션에 분산된다. 여러 캠페인은 같은 토픽과 파티션을 공유한다. 캠페인 전체의 선착순 순번은 Redis에서 이미 정해진다. |
| 브로커와 복제 | KRaft 브로커 3대, 참여 토픽 `RF=3`, `min.insync.replicas=2`로 운용한 기록이 있다. 10개 파티션의 복제본 합계는 30개이며, 같은 Consumer Group에서 참여 토픽을 동시에 맡을 수 있는 활성 Consumer는 최대 10개다. |
| Producer | prod는 `acks=all`과 idempotence를 설정한다. 리더를 포함해 최소 2개 ISR이 있어야 쓰기가 성공하며, ISR이 부족하면 발행 성공 응답을 받을 수 없다. Bridge의 애플리케이션 재발행까지 중복 제거되는 것은 아니다. |

[Bridge 발행 코드](../../app/campaign-core/src/main/java/io/eventdriven/campaign/application/bridge/ParticipationBridge.java) · [Kafka 설정](../../app/campaign-core/src/main/java/io/eventdriven/campaign/config/KafkaConfig.java) · [prod 프로파일](../../app/campaign-core/src/main/resources/application-prod.yml)

## 세 가지 완료 시점

| 시점 | 보장하는 범위 |
| --- | --- |
| API의 HTTP `202` | Redis 접수 완료 |
| Producer 발행 성공 확인 | 설정한 Kafka 복제 조건에 따라 발행 완료. Bridge는 in-flight 삭제를 ACK 큐에 요청한다. 큐가 등록을 거절하면 claim은 남고, lease 만료 후 회수되어 다시 발행될 수 있다. |
| Consumer ACK | 정상 이벤트가 DB에 반영되거나, 격리할 이벤트가 `dlq_message`에 보존된 뒤 오프셋 커밋 대상으로 넘긴다. DB 일시 장애나 DLQ 저장 실패 때는 배치를 다시 받는다. |

재발행이나 DB 커밋 직후 재전달로 중복 이벤트가 생길 수 있다. Consumer의 배치 내 중복 제거와 DB 고유 제약으로 최종 중복 저장을 막는다. DLQ 운영자는 원래 캠페인·사용자·순번으로 재발행한다. [Consumer 코드](../../app/campaign-core/src/main/java/io/eventdriven/campaign/application/consumer/ParticipationEventConsumer.java) · [배치 내 중복 시험](../reports/2026-11-11-consumer-in-batch-duplicate-stall.md) · [DLQ 재처리 가이드](../runbooks/dlq-replay.md)

## 변경 전 확인

- **파티션·복제·보존 변경** — 실제 토픽의 파티션·리더·ISR과 보존 설정을 확인한다. [Kafka 보존 제한 운영 절차](../../ops/README.md#kafka-보관-제한)
- **발행·ACK·재처리 변경** — Kafka 전송 실패, DB 장애, DLQ 저장 실패와 재전달 중복을 검증한다. 부하 시험에서는 Kafka lag 외에 캠페인별 접수·발행·DB 성공 건수와 최종 Queue·in-flight까지 대조한다. [실패 시나리오](../reports/2026-11-01-dlq-failure-scenarios.md) · [정합성 하네스](../../stress-test/harness/README.md)
- **브로커 장애 판단** — [T05](../../README.md#t05--kafka-브로커-1대-장애)는 브로커 한 대 종료 후 Kafka lag 회복과 API 5xx 0을 기록했다. 리더·ISR 전후와 유실 여부를 검증하려면 브로커 상태 변화와 최종 건수 대조를 함께 남긴다. Kafka 파티션 리더 재선출과 [앱 워커 장애 후 claim 회수](../../stress-test/local-fault/bridge-batch-claim/README.md)는 각각 다른 경로다.
