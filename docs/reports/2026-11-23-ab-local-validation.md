# 접수 지연 계측·offset reset·Bridge 전용 연결 로컬 검증 (2026-11-23)

[인스턴스 유형 × Bridge 전용 연결 A/B 계획](../plans/instance-bridge-connection-ab.md) 5장의 로컬 검증(L1~L6) 결과다. AWS에서는 실행하지 않았다. 성능 판단은 하지 않는다(로컬 1대 결과).

> **정정 (2026-11-24)**
> - L6의 "in-flight 0"은 무효다. 조회한 키(`inflight:campaign:{id}`)가 실제 키(`bridge:inflight:campaign:{id}`)와 달라 항상 0이 나왔다. 202 = DB는 DB 건수로 확인한 값이라 유효하다.
> - L3의 "정상 흐름에서도 데드락"은 근거가 부족하다. 이후 관찰에서 데드락 SQL의 행이 약 5분 전에 이미 저장된 **중복**이었다. Redis 장애 중 ACK에 실패한 claim이 lease 5분 뒤 다시 발행된 것이다(11-24 재현으로 확정).
> - **확정 (2026-11-24)**: 이미 저장된 행이 묶음 INSERT의 맨 앞에 있거나 묶음 전체가 중복이면, REPEATABLE READ에서 PRIMARY 끝 틈(supremum)에 X 잠금이 걸려 동시 INSERT와 순환 데드락이 된다. READ COMMITTED에서는 0건이었다. Redis 장애 18회 중 ACK 실패가 있던 5회에서만 장애 약 303초 뒤 데드락이 났다. 상세와 수정(Consumer INSERT만 READ COMMITTED)은 `2026-11-24-consumer-deadlock-offset-loss.md`(`fix/consumer-insert-read-committed` 브랜치)에 있다.

## 한눈에 보기

| ID | 검증 | 결과 |
| --- | --- | --- |
| L1 | 커밋 오프셋이 없는 동안 들어온 메시지 | **기존 `main`: 100건 중 0건 반영(유실)**, 새 이미지: 100건 모두 반영 |
| L2 | 파티션 증설 직후 새 파티션의 메시지 | **기존 `main`: 300건 중 269건(31건 유실)**, 새 이미지: 300건 모두 반영 |
| L3 | 이미 처리한 토픽을 처음부터 다시 읽음 | 신규 행 0, 건수·중복 변화 없음. 대신 **데드락 재시도 15회**(아래) |
| L4 | `acceptedAt` 없는 구형식 메시지 혼재 | 103건 모두 반영, 지연 기록은 신형식 100건만, DLQ 0 |
| L5 | Bridge 전용 연결 끔/켬, 30만 건씩 | 둘 다 202 = DB = 300,000, DLQ 0. 켬일 때만 캠페인 노드에 `campaign-bridge` 연결 |
| L6 | 전용 연결 켬 + 부하 중 캠페인 primary 정지 | 12초 뒤 복제본 승격, 202 = DB = 198,593, 실패 1,407건은 재고도 미차감. Bridge가 새 primary에 다시 연결 |

## 조건

| 항목 | 값 |
| --- | --- |
| 새 이미지 | 로컬 통합 브랜치 `a82b57c` = N6 `da09c51` + offset reset `4a69281` + 전용 연결 `b7a76a4` (push 안 함) |
| 비교 이미지 | `main` `03cb986` |
| 앱 | 1대, `prod` 프로필, claim N=10, 가상 스레드 끔, `-Xmx1g`. CloudWatch 내보내기만 끔 |
| 인프라 (Docker) | MySQL 8.4, Kafka 7.5(KRaft 1대, 참여 토픽 파티션 10·복제 1), Redis 7.2 Cluster primary 3 + 복제 3(node-timeout 5초) |
| 부하 | k6 `integrity`, 로컬 PC에서 실행 |
| 단위 테스트 | 통합 브랜치 214개 실패 0(환경 의존 11개 건너뜀), Redis 7.2 실서버 테스트 포함 |

## L1·L2: 기존 설정은 실제로 메시지를 건너뛰었다

- 운영 설정 파일의 `spring.kafka.consumer.auto-offset-reset: earliest`는 어느 프로필에서도 적용되지 않았다. Consumer를 `KafkaConfig.consumerFactory()`가 직접 만들고, 이 팩토리는 `spring.kafka.consumer.*`를 읽지 않는다. 그래서 Kafka 기본값 `latest`가 쓰였다.
- **L1:** 앱 정지 → 그룹 삭제 → 메시지 100건 발행 → 앱 기동 순서로 실행했다. `main`은 0건을 반영했다. 같은 순서로 새 이미지를 돌리자 100건과 함께 `main`이 건너뛴 100건까지 모두 반영됐다.
- **L2:** 실행 중 파티션을 늘린 뒤 300건을 발행했다.
  - `main`(12 → 14): 269건만 반영됐다. 빠진 31건은 새 파티션 12·13의 메시지 수(16 + 15)와 같다. 그룹은 두 파티션의 커밋 위치를 끝(16, 15)으로 잡았다.
  - 새 이미지(10 → 12): 새 파티션의 33건을 포함해 300건 모두 반영됐다. Consumer가 새 파티션을 알아채기까지 약 4분 걸렸다(메타데이터 갱신 주기 기본 5분).
- 운영에서 이 상황(파티션 증설, 그룹 재생성, 오프셋 만료)이 실제로 있었는지는 확인하지 않았다.

## L3: 다시 읽을 때와 장애 뒤 데드락

- 새 이미지가 토픽 전체를 다시 읽을 때 Consumer 배치 15개가 `Deadlock found`로 실패하고 nack 재시도됐다. 최종 건수·중복은 정확했다.
- 다른 시험(L6 배출, 6만 건 부하) 중 20회가 더 있었다. MySQL 누적 `lock_deadlocks` = 35로 로그 재시도 수(15 + 20)와 맞다. ~~정상 흐름에서도 났다~~ → 20회는 L6 장애 전환 약 5분 뒤(00:10~11)에 몰려 있어, 장애 중 ACK 실패분의 reclaim 재발행(중복)이 원인일 가능성이 크다(정정 참고).
- 마지막 데드락 기록(`SHOW ENGINE INNODB STATUS`):
  - 두 Consumer 트랜잭션이 모두 **새 사용자 행**을 묶음 INSERT(`ON DUPLICATE KEY UPDATE`) 중이었다.
  - 둘 다 PRIMARY 인덱스에 `lock_mode X`(next-key)를 잡은 채, 같은 페이지에 insert intention 잠금을 기다렸다.
- 해석 (당시 [추정], 11-24 확정·보완은 위 정정 참고): `ON DUPLICATE KEY UPDATE`가 자동 증가 PRIMARY 끝쪽에 next-key 잠금을 잡아, 동시에 끝에 행을 붙이는 배치끼리 서로를 막은 것으로 보인다. 원인 확정과 대책은 이번 범위가 아니다.
- AWS RDS에서도 같은 빈도로 나는지는 모른다. A/B 계획에 재시도·데드락 수를 수집 항목으로 넣었다.

## L4: 신·구 메시지 혼재

Queue에 `{"campaignId","userId","sequence"}`만 있는 메시지 3건을 직접 넣고 정상 참여 100건을 보냈다. DB 103건, DLQ 0이었다. `participation_accept_to_db_latency`·`participation_accept_to_publish_latency`는 각각 100건만 기록됐다. 히스토그램 버킷은 88개(1ms~10분)가 나온다.

## L5: 전용 연결 끔/켬

| | 끔 | 켬 |
| --- | --- | --- |
| 202 / DB / DLQ | 300,000 / 300,000 / 0 | 300,000 / 300,000 / 0 |
| 캠페인 노드의 `campaign-bridge` 연결 | 0 | 1 |
| 기동 로그 | `shared with API` | `dedicated (clientName=campaign-bridge, cluster=true, commandTimeout=PT2S)` |
| 접수→발행 p50 / p99 (참고) | 22.9초 / 22.9초 | 14.3초 / 17.2초 |
| k6 p95 (참고) | 127ms | 124ms |

지연 수치는 로컬 PC 1대에서 1회씩 잰 값이고, 이 범위의 히스토그램 버킷 간격도 약 30%라 비교에 쓰지 않는다.

## L6: 전용 연결 켬 상태의 Redis 장애 전환

- 20만 건 부하 20초 뒤 캠페인 primary(redis-3)를 정지했다. 12초 뒤 복제본(redis-4)이 승격됐다.
- 장애 중 요청 1,407건(0.7%)이 실패했다. 원인은 명령 timeout(2초)과 `CLUSTERDOWN`이었다. API와 Bridge 경고 모두 같은 8초(00:05:48~56) 안에만 있었다.
- 202(198,593) = DB(198,593)이고, 남은 재고 1,407은 실패 수와 같다. Queue 0, DLQ 0이었다. (in-flight 값은 키 오류로 무효, 정정 참고)
- 결과를 모르는 Lua timeout(`EVALSHA ... timed out`) 21건이 있었지만, 202와 DB가 같아 실제로 실행된 건은 없었다.
- 승격된 primary에 `campaign-bridge` 연결이 있었다. 전용 연결도 토폴로지 갱신을 따라갔다.

## 수집 항목 확인

A/B 계획 3.4의 새 지표를 로컬 Prometheus(5초 수집)에 같은 조회식으로 실행해 값이 나오는 것을 확인했다.

- 접수→발행·DB의 p50·p99 시계열과 구간 백분위
- Bridge Redis 호출의 평균과 10·50ms 초과 비율
- 6만 건 부하에서 구간 건수는 5.66만으로 실제보다 작았다. Prometheus가 부하 시작 직후부터 긁기 시작해 첫 표본 이전 증가분이 빠졌기 때문으로 본다.

호스트 steal 요약은 11-18 r2 250만 vmstat 원본으로 [보고서](2026-11-17-2m-2.5m-revalidation.md) 표를 다시 계산해 대조했다. 최댓값은 모두 같았고, 평균은 구간 경계 차이로 0.4 이내에서 달랐다.

## 미검증·한계

- AWS(ElastiCache, RDS, 브로커 3대, 앱 3대)에서는 실행하지 않았다. ElastiCache failover는 로컬 Redis Cluster와 동작이 다를 수 있다.
- 성능 효과(Q1·Q2)는 판단하지 않았다.
- 데드락의 원인 메커니즘은 당시 [추정]이었고(11-24 확정, 위 정정 참고), 운영 RDS에서의 빈도는 모른다.
- 파티션 증설은 로컬 토픽에서만 했다(운영 토픽에서는 되돌릴 수 없다).
