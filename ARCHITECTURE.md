# 내맘대로캠페인: 현재 코드 구조 안내

> 저장소의 참여 처리 코드를 찾기 위한 길잡이. 배포된 AWS 환경과 일치하는지는 별도 확인이 필요하다. 2026-05의 상세 설계·실험 기록은 [보관 문서](docs/archive/2026-05-architecture.md)에 있다.

## 참여 요청에서 DB 반영까지

```text
POST /api/campaigns/{id}/participation
  → RateLimitService
  → Redis Lua: 캠페인 활성·중복·대기열·재고 확인, 재고 차감, 순번 발급, Queue 적재
  → HTTP 202 Accepted

Redis Queue
  → ParticipationBridge: Queue → Redis in-flight 원자 이동, Kafka 확인 후 in-flight 제거
  → Kafka campaign-participation-topic
  → ParticipationEventConsumer: batch INSERT/단건 폴백, ack 또는 실패 처리
  → MySQL participation_history
```

`202`는 Redis에서 요청을 접수했다는 뜻이지, Kafka 저장이나 DB 반영 완료를 뜻하지 않는다. 이 단계별 처리량과 지연을 섞어 해석하지 않는다.

| 구간 | 현재 구현 근거 |
| --- | --- |
| HTTP 접수 | [ParticipationController](app/campaign-core/src/main/java/io/eventdriven/campaign/api/controller/ParticipationController.java), [ParticipationService](app/campaign-core/src/main/java/io/eventdriven/campaign/application/service/ParticipationService.java) |
| Redis 원자 처리 | [RedisStockService](app/campaign-core/src/main/java/io/eventdriven/campaign/application/service/RedisStockService.java), [Lua 스크립트](app/campaign-core/src/main/resources/scripts/check-decr-enqueue.lua) |
| Redis → Kafka | [ParticipationBridge](app/campaign-core/src/main/java/io/eventdriven/campaign/application/bridge/ParticipationBridge.java), [KafkaConfig](app/campaign-core/src/main/java/io/eventdriven/campaign/config/KafkaConfig.java) |
| Kafka → DB | [ParticipationEventConsumer](app/campaign-core/src/main/java/io/eventdriven/campaign/application/consumer/ParticipationEventConsumer.java) |

Bridge가 동작하는 각 앱은 활성 캠페인을 순회한다. **Redis 슬롯·키 보존·in-flight 회수**는 [Redis 설계](docs/design/redis.md), **발행 확인·파티션·Consumer ACK**는 [Kafka 설계](docs/design/kafka.md)에서 이어서 읽는다.

## 배치·DLQ·관측

- [BatchScheduler](app/campaign-core/src/main/java/io/eventdriven/campaign/batch/BatchScheduler.java)의 정기 스케줄은 일별 통계 집계와 주별 배치 메타데이터 정리다. 정합성 복구·DLQ 재처리 Job과 API도 존재하지만, 각각을 정상 처리 경로에서 어떤 역할로 운영할지는 앞으로 명확히 정할 설계 과제다.
- [Consumer](app/campaign-core/src/main/java/io/eventdriven/campaign/application/consumer/ParticipationEventConsumer.java)는 배치의 모든 메시지가 참여 이력(정상) 또는 `dlq_message`(메시지 자체의 문제)에 저장된 뒤에만 ACK한다. 파싱 실패·필수 값 누락·무결성 위반은 DLQ에 보관하고, DB 장애나 DLQ 저장 실패처럼 메시지 탓이 아닌 실패는 배치 전체를 `nack`해 다시 받는다. 장애가 지속되는 동안 해당 파티션은 멈추며 Kafka 보존 기간이 상한이다. DLQ 토픽은 보조 기록이다. 로컬 장애 주입에서는 유실 0을 확인했고, 실환경 재검증은 진행 전이다([시나리오 목록](docs/reports/2026-11-01-dlq-failure-scenarios.md)).
- `mcp-server/`는 지표 조회 도구와 폴링·Slack 알림을 포함한다. 하네스 리포트와 알림을 대체·검증하기 전에는 MCP 엔드포인트만 보고 전체 서버를 제거하지 않는다.

## 인프라와 검증 문서

- [Terraform](infra/)은 앱 ASG, ALB, Valkey/Redis, RDS, Kafka 브로커 EC2 등을 정의한다. 리소스 정의와 Kafka 설정·데이터를 포함한 클러스터 완전 재생성 능력은 별개다.
- API와 워커는 같은 이미지에서 역할 설정으로 실행 범위를 나눈다. 공용 `combined`·`combined-fixed`와 분리 `split`·`split-fixed`를 지원하며, 200만 건 기준선은 `combined-fixed` 공용 앱 3대에서 얻었다. [역할 전환 절차](ops/README.md#앱워커-레이아웃-전환) · [프로젝트 검증 결과](README.md)
- 환경 기동·종료는 [운영 가이드](ops/README.md), 부하 테스트 모드는 [테스트 가이드](stress-test/TEST_GUIDE.md), 하네스 도입 순서는 [계획](docs/plans/performance-harness.md)을 따른다.
- 날짜별 수치와 장애 원인은 [문서 안내](docs/README.md)에서 해당 보고서를 찾아 확인한다. 오래된 문서의 "현재"는 작성 당시를 가리킨다.
