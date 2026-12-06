# Consumer 데드락 원인·READ COMMITTED 적용과 offset 유실 로컬 재현 (2026-11-24)

11-23 로컬 검증에서 남은 세 문제를 로컬 Docker에서 끝까지 재현했다. 대상은 offset 유실(L2), Consumer 데드락(L3), Redis 장애 중 정합성(L6)이다. 데드락에는 해결책을 적용해 검증했다. 해결책은 같은 날 AWS 테스트 환경(RDS)에서도 끔/켬으로 확인했다(5-4). 로컬 성능 수치는 1대 참고값이다.

근거 등급: **[확정-실험]** 반복 재현 / **[확정-관찰]** 직접 관찰 / **[추정]** 측정하지 않음.

## 한눈에 보기

| 주제 | 결론 | 등급 |
| --- | --- | --- |
| offset 유실 | yml의 `auto-offset-reset: earliest`가 `KafkaConfig.consumerFactory()`에 적용되지 않아 모든 환경이 `latest`였다. 커밋 위치가 없을 때마다(새 그룹, 파티션 증설, 토픽 재생성, 보관 초과) 유실됐다. 수정 이미지는 매회 무손실이다 | 확정-실험 |
| 데드락 메커니즘 | 이미 저장된 행(중복)이 묶음 INSERT의 **맨 앞**에 있거나 묶음 전체가 중복이면, REPEATABLE READ에서 PRIMARY 인덱스 끝 틈(supremum)에 X 잠금이 걸린다. 동시 INSERT의 insert intention과 순환해 데드락이 된다. 단건 INSERT도 같은 잠금을 잡지만 기다릴 다음 행이 없어 데드락은 0이었다(3-3) | 확정-실험 |
| 중복의 출처 | Redis 장애 중 Kafka 발행은 성공하고 Redis ACK만 실패한 claim이 lease 5분 뒤 reclaim으로 다시 발행된 것 | 확정-실험 |
| 정합성 | Redis 장애 6종 18회 모두 202 후 유실 0, DB = 재고 차감. 데드락은 재시도로 자기 회복된다 | 확정-실험 |
| 해결 | Consumer의 참여 이력 INSERT만 READ COMMITTED로 실행하는 설정(`consumer.insert-read-committed`, 기본 끔). 중복 재투입 시 데드락이 끔 36·35·19 / 켬 0·0·0이었다. Redis 장애로 reclaim 중복이 생긴 4회에서도 0이었다(수정 전 29~64). AWS에서 30만~250만 건 처리량·API 지연 차이 없음, 묶음 약 +1ms, 5만 건 중복 재투입 데드락 끔 17 / 켬 0·0(5-4, 5-6) | 확정-실험 |
| 부수 발견 | Redis 참여 키에 TTL이 없어 캠페인마다 메모리가 쌓인다(로컬에서 키 약 2,550만 개, 5.2GB → Kafka·앱 OOM) | 확정-관찰·코드 |

## 1. 조건

| 항목 | 값 |
| --- | --- |
| 비교 이미지 | `main` `03cb986` / 수정 통합 이미지 = 접수 지연 계측 `da09c51` + `earliest` `4a69281` + Bridge 전용 연결 `b7a76a4`. 데드락 수정 검증에는 여기에 `3dd50a1`(`a7f237c`를 cherry-pick)을 더했다 |
| 앱 | 1대, `prod` 프로필, claim N=10, 가상 스레드 끔, `-Xmx1g` |
| 인프라 | Docker compose: MySQL 8.4.13(REPEATABLE-READ, `innodb_autoinc_lock_mode=2`, `innodb_print_all_deadlocks=ON`), Kafka 7.5 KRaft 1대(복제 1), Redis 7.2 Cluster primary 3 + 복제 3(node-timeout 5초) |
| 부하 | k6 `integrity`, 60만 건(약 65초), 로컬 처리 약 9,300건/s. 장애는 부하 15초 뒤에 주입했다 |
| 데드락 집계 | `information_schema.INNODB_METRICS`의 `lock_deadlocks` 증가분과 Consumer `db_failure` 재시도 수(항상 같았다). 앱 로그의 "Deadlock found" 줄은 예외 1건에 3줄이라 쓰지 않았다 |

증거(Git 제외): `evidence/local-20261124/`. 단계 시각은 `chain.log`, 외부 자료 인용 원문은 `references.md`에 있다.

## 2. offset 유실 [확정-실험]

**원인.** `spring.kafka.consumer.auto-offset-reset: earliest`는 Spring Boot 자동 구성에만 적용된다. 그런데 `KafkaConfig.consumerFactory()`가 팩토리를 직접 만들어 이 값을 읽지 않았다. 그래서 Kafka 기본값 `latest`가 쓰였다. `latest`는 커밋 위치가 없거나 범위 밖일 때 "지금의 끝"으로 이동해, 그 앞에 쌓인 메시지를 건너뛴다. 수정: `4a69281`(`fix/consumer-offset-reset-earliest`).

| 시나리오 (각 회차) | 기존 `main` | 수정 |
| --- | --- | --- |
| 그룹 기록 없는 동안 100건 (3회) | 0/100 ×3 | 100/100 ×3 |
| 실행 중 파티션 2개 증설 → 300건 (3회) | 31·24·31건 유실 (= 새 파티션 메시지 수와 정확히 같음) | 0 |
| 보관 초과(커밋 위치 구간 삭제) 뒤 기동 (2회) | 2/2회 남아 있던 뒤 구간 100건까지 전부 유실 | 2/2회 100/100 |
| 토픽 삭제·재생성 직후 200건 (2회) | 1회 200건 전부 유실, 1회 0 (Consumer 할당과 메시지 도착의 경쟁) | 2/2회 200/200 |

- 파티션 증설: Producer는 즉시 새 파티션에 쓴다. Consumer는 메타데이터 갱신(`metadata.max.age.ms` 기본 300초) 뒤에야 새 파티션을 맡아, 그때 끝으로 리셋했다. Kafka 클라이언트 로그 "Found no committed offset" → "Resetting offset ... offset=(끝)"이 회차마다 남았다.
- 수정 뒤에도 새 파티션 처리까지 약 280초 지연은 남는다(유실은 아님).

## 3. 데드락 메커니즘 [확정-실험]

### 3-1. 묶음 INSERT 하나가 잡는 잠금

Consumer와 같은 형태의 묶음 INSERT(ON DUPLICATE KEY UPDATE)를 트랜잭션 안에서 실행하고 `performance_schema.data_locks`를 읽었다.

| 조건 | `participation_history` 행 잠금 |
| --- | --- |
| 새 행만 (ODKU / INSERT IGNORE / 일반 INSERT) | 없음 (암묵적 잠금만) |
| 새 행 + 기존 행 1 (ODKU) | PRIMARY **supremum X**, PRIMARY X,GAP, 기존 행 X,REC_NOT_GAP, 고유 키 X |
| 새 행 + 기존 행 1 (INSERT IGNORE) | PRIMARY **supremum X**, PRIMARY X,GAP, 고유 키 S |
| 같은 조건 + **READ COMMITTED** | 고유 키 잠금과 기존 행 잠금만 있음. **supremum 없음** |

- supremum은 자동 증가 PRIMARY의 맨 끝 틈이다. 모든 새 행이 이곳에 들어가므로, 여기에 X 잠금이 있으면 다른 Consumer의 INSERT(insert intention)가 모두 기다린다.
- MySQL 8.4 매뉴얼(17.7.3)은 중복 시 고유 키 잠금까지만 설명하고, PRIMARY supremum 잠금은 언급하지 않는다.
- 그러나 **알려진 동작**이다. MySQL Bug #98324(Verified, 수정 없음)에서 Oracle InnoDB 개발자가 같은 잠금을 `data_locks`로 찍어 보였다. 고유 키 X, PRIMARY X,REC_NOT_GAP, PRIMARY X supremum, 그리고 X,INSERT_INTENTION supremum 대기다. 원인도 설명했다.
  - 보조 고유 키에서 중복이 나면, 이미 임시로 넣은 PRIMARY 행을 지운다.
  - 이때 그 행의 잠금이 다음 레코드(끝이면 supremum)의 틈 잠금으로 상속된다. "PK가 충돌하지 않았다"는 근거를 보호하기 위해서다.
  - 5.7.26의 Bug #25966845 수정이 직렬성 보장을 위해 잠금을 늘린 결과이고, 데드락이 늘어난 것은 "의도된 변경"이다.
  - 같은 글타래의 다른 사용자도 REPEATABLE READ의 묶음 INSERT IGNORE·REPLACE·ODKU 데드락이 READ COMMITTED에서 사라졌다고 보고했다.
- INSERT IGNORE에서도 같은 supremum X 잠금이 생긴다는 보고가 있다(Bug #116459, 검증팀 "Not a Bug").
- 우리 실험에서 새로 나온 것: 중복이 **묶음 맨 앞**일 때만 데드락이 나고 가운데·맨 뒤는 0이라는 것, 그리고 **전부 중복인 묶음끼리**도 데드락이 난다는 것. 찾은 자료에는 이 두 가지가 없었다. Bug #98324의 "한 연결이 한 행씩 넣으면 데드락이 없다"는 결과와는 방향이 같다.

### 3-2. 조건: 중복의 위치 (SQL만, 워커 10, 묶음 100행, 각 3회)

| 변형 | 데드락 |
| --- | --- |
| 중복 없음 (섞음·정렬) | 0 / 0 / 0 |
| 중복 50%가 **묶음 맨 앞** | **103 / 105 / 80** |
| 중복 50%가 가운데 / 맨 뒤 | 0 / 0 / 0, 0 / 0 / 0 |
| 맨 앞 중복 10% / 2% | 5 / 6 / 3, 0 / 1 / 0 |
| 맨 앞 + INSERT IGNORE | 170 / 152 / 153 (안 풀림) |
| 맨 앞 + **READ COMMITTED** | **0 / 0 / 0** |
| 짝수 워커는 **묶음 전체가 중복**, 홀수 워커는 새 행 | 256 / 228 / 232 |
| 같은 조건 + **READ COMMITTED** | **0 / 0 / 0** |

해석:
- 묶음 INSERT는 행 수만큼 자동 증가 ID를 미리 받는다.
- 중복이 **맨 앞**이면 아직 자기 행이 하나도 없다. 그래서 잠긴 틈이 인덱스 끝 전체가 되고, 자기도 나머지 행을 그 끝에 넣어야 한다. 두 트랜잭션이 동시에 이렇게 되면 서로 상대가 넣을 자리를 잠근 채 기다려 순환한다.
- 중복이 가운데나 맨 뒤면 이미 넣은 자기 행이 경계가 되어 순환이 생기지 않는다. 이 "경계" 설명은 관찰과 맞는 해석이며, InnoDB 소스로 확인하지는 않았다.
- **전부 중복인 묶음**도 각 행을 PRIMARY에 먼저 넣으려 한다. 그래서 supremum X를 쥔 채 insert intention을 기다리고, 둘끼리도 데드락이 난다. "전부 중복이면 새 행을 넣지 않으니 안전하다"는 처음 가설은 실험으로 틀렸다. 마지막 데드락 기록에서 두 트랜잭션 모두 전부 중복 워커였다. 앱 강제 종료·리밸런스로 Kafka 재전송 묶음이 여러 개 동시에 들어오는 경우가 여기에 해당한다(앱 수준에서는 관찰하지 못함).

### 3-3. 단건 INSERT에서는? (SQL만, 같은 날 17:0x) [확정-실험]

묶음 INSERT는 2026-04-28 `6d6c4b2`에서 들어왔다. 그 전에는 Consumer가 메시지마다 `INSERT IGNORE` 한 건을 자동 커밋으로 실행했다. 같은 중복이 단건에서도 데드락을 만드는지 확인했다(전용 MySQL 8.4.13, RR, `innodb_autoinc_lock_mode=2`).

| 잠금 사진 (`data_locks`) | PRIMARY supremum X |
| --- | --- |
| 단건 새 행 (IGNORE / ODKU) | 없음 (테이블 IX만) |
| 단건 중복 (IGNORE / ODKU) | **있음** (+ 고유 키 S / X) |
| 단건 중복 + READ COMMITTED | 없음 |
| 묶음 3행, 중복 맨 앞 (ODKU) | 있음 + PRIMARY X,GAP 2개 |

| 동시성 (워커 10, 워커당 1만 5천 건, 각 3회) | 데드락 | 시간 |
| --- | --- | --- |
| 기준선: 묶음 100행, 맨 앞 중복 50% (ODKU) | 125 / 113 / 122 | 1.3초 |
| **단건 INSERT IGNORE, 중복 50% (묶기 전 코드 형태)** | **0 / 0 / 0** | 17~19초 |
| 단건 INSERT IGNORE, 중복 10% | 0 / 0 / 0 | 24초 |
| 단건 ODKU, 중복 50% | 0 / 0 / 0 | 18~20초 |
| 단건 INSERT IGNORE + READ COMMITTED | 0 / 0 / 0 | 17~22초 |

- 단건 중복도 supremum X를 잡는다. 잠금 자체는 묶음과 같다.
- 그래도 데드락은 없다. 단건 문장은 잠금을 잡은 뒤 더 넣을 행이 없어 아무것도 기다리지 않고 커밋한다. 묶음은 supremum을 쥔 채 같은 문장의 다음 새 행을 끝 틈에 넣으려 insert intention을 기다리므로 순환이 생긴다.
- 따라서 데드락 조건은 **묶음 INSERT + 이미 저장된 중복 + REPEATABLE READ** 세 가지가 함께일 때다. 묶기 전 코드였다면 같은 중복에서도 데드락은 없었을 것이다(같은 SQL 형태로 재현, 당시 앱으로 실행한 것은 아님).
- 단건은 같은 양을 넣는 데 약 14배 느렸다(1.3초 vs 17~19초). 묶음으로 바꾼 이유(100만 건 Consumer 병목)는 그대로이므로, 해결은 묶음을 유지하고 격리 수준만 바꾸는 쪽이다.
- 증거: `evidence/local-20261124/l3/single-locks.txt`, `single.tsv`(Git 제외).

### 3-4. 2026-11-11 MySQL 1869 장애와의 차이

| | 11-11 장애 (1869) | 이번 데드락 (1213) |
| --- | --- | --- |
| 사본의 위치 | 원본과 **같은 묶음** | 원본은 이미 DB에 있고, 사본은 **다른 묶음** |
| 무슨 일 | 한 문장이 방금 넣은 행을 다시 갱신하려 해 문장 전체가 거부됨 | 두 트랜잭션이 끝 틈 잠금으로 서로 기다림 |
| 결과 | 같은 묶음이 계속 같은 이유로 실패 → **무한 nack** | 한쪽이 롤백 → 재시도로 약 30초 안에 자기 회복, 유실 없음 |
| 해결 | 묶음 안 중복 제거 | Consumer INSERT만 READ COMMITTED (아래 5장) |

중복을 만든 출처(Bridge 재발행)는 같다. 11-04 AWS 보고서의 reclaim 중복 뒤 데드락 51회도 이 경로로 설명된다.

## 4. Redis 장애 중 정합성과 데드락 경로 [확정-실험]

캠페인 primary에 stop·kill·partition(20초)·pause(20초), 앱에 SIGTERM·SIGKILL을 각 3회 주입했다. 모든 회차에서 장애가 부하와 겹쳤다(k6 실패가 관측됨).

| 회차 | k6 202 | DB = 재고 차감 | 202 후 유실 | reclaim = 처리된 중복 | 데드락 = 재시도 | 배출(초) |
| --- | --- | --- | --- | --- | --- | --- |
| kill 1 / 2 / 3 | 598,419 / 599,000 / 597,599 | 같음 | 0 | 80 / 0 / 0 | 59 / 0 / 0 | 314 / 84 / 88 |
| partition 1 / 2 / 3 | 597,200 / 598,180 / 597,800 | 597,200 / 598,180 / 597,801 | 0 | 67 / 0 / 0 | 49 / 0 / 0 | 314 / 91 / 93 |
| stop 1 / 2 / 3 | 599,000 / 598,607 / 598,800 | 같음 | 0 | 0 / 60 / 90 | 0 / 29 / 47 | 87 / 315 / 321 |
| pause 1 / 2 / 3 | 597,425 / 597,691 / 598,200 | 597,425 / 597,691 / 598,208 | 0 | 0 / 0 / 90 | 0 / 0 / 64 | 94 / 97 / 322 |
| app-stop ×3 | 42만~46만 | 같음 | 0 | 0 | 0 | 89~90 |
| app-kill ×3 | 43만~46만 | 202 + 10~54 | 0 | 0 | 0 | 89~91 |

- **정합성**: 18회 모두 202 후 유실이 0이고 DB = 재고 차감이었다. "202보다 DB가 많은" 경우(1·8·10~54건)는 Redis Lua는 실행됐지만 응답이 클라이언트에 닿지 못한 요청이다. 재고도 같이 차감됐으므로 초과 판매가 아니다.
- **경로**:
  - ACK 실패 로그(`Kafka succeeded but Redis claim ack failed`)는 Redis 장애 12회 중 5회에만 있었다.
  - 그 5회는 ACK 실패 수 = 만료 반환 수 = reclaim = 처리된 중복(80·67·60·90·90)이었고, 데드락도 5회 모두 있었다. 나머지 7회는 모두 0이었다.
  - ACK 실패가 생길지는 장애 순간 "Kafka 확인은 받았고 Redis ACK는 아직인 claim"이 있었는지라는 타이밍으로 갈렸다. 장애 종류와는 관계없었다.

| 회차 | ACK 실패 | reclaim | 재시도 구간 | 10초 단위 재시도 수 |
| --- | --- | --- | --- | --- |
| kill-1 | 장애 +2초 | +304초 | +304~339초 | 32, 16, 8, 3 |
| partition-1 | +2초 | +303초 | +303~333초 | 31, 12, 5, 1 |
| stop-2 | +2초 | +303초 | +303~318초 | 23, 6 |
| stop-3 | +2초 | +303초 | +303~323초 | 34, 12, 1 |
| pause-3 | +2초 | +305초 | +306~331초 | 19, 30, 14, 1 |

→ 장애 2초 뒤 ACK 실패, lease 300초와 reclaim 주기(5초) 뒤 재발행, 그 직후 30여 초 동안에만 데드락이 났다. 실제 데드락 기록(`SHOW ENGINE INNODB STATUS`)에서도 두 트랜잭션이 PRIMARY `heap no 1`(supremum)에 X를 쥐고 insert intention을 기다렸다. 그 SQL의 맨 앞 행은 약 5분 전에 저장된 행이었다.

- app-kill 6회(본 시험 3회 + 정밀 관찰 3회)는 강제 종료 순간 in-flight가 모두 비어 있었다(표본에서 0인 비율 약 75%). Kafka 발행 수 = DB이고 lag가 0이라 중복이 없었고, 그래서 데드락도 없었다. "in-flight가 남은 채 SIGKILL"은 깔끔하게 관찰하지 못했다. 다만 코드 경로는 ACK 실패와 같다(lease 만료 → reclaim).
- 11-23 보고서의 "정상 흐름에서도 데드락 20회"도 L6 장애 전환 약 5분 뒤에 몰려 있었다. 같은 경로로 본다(당시 로그는 남아 있지 않음).

## 5. 해결: Consumer INSERT만 READ COMMITTED

### 5-1. 적용 범위 결정

DB를 쓰는 역할을 모두 확인했다.

| 작업 | DB 사용 | RC로 바꾸면 | 판단 |
| --- | --- | --- | --- |
| Consumer 저장 | 묶음 ODKU 한 문장(autocommit) | 끝 틈 잠금이 사라짐. 중복 판정은 고유 키로 하므로 그대로 | **적용** |
| 정합성 복구 | 한 트랜잭션에서 성공 수와 대기 수를 따로 세고, 합으로 Redis 재고 복구를 판단 | 두 조회가 서로 다른 시점을 볼 수 있음 | 제외(위험) |
| DLQ 재처리 | PK `FOR UPDATE` | 차이 거의 없음 | 제외 |
| 일별 집계 | `INSERT ... SELECT` | 원본 공유 잠금이 사라짐 | 제외(별도 주제) |
| API 통계 | count 두 번, 트랜잭션 없음 | 차이 없음 | 제외 |

- `campaign.role`로는 나눌 수 없다. worker에서도 정기 배치가 돌 수 있고, combined는 모든 역할을 한 앱이 한다.
- 앱 전체 RC(Hikari 설정)도 데드락을 없앴다. reclaim 중복 회차 3회(중복 100·70·40)에서 데드락이 0이었다. 하지만 정합성 복구에 영향이 있어 택하지 않았다.
- Consumer 전용 연결 풀은 연결 수가 늘어난다. 그래서 연결 단위 설정을 택했다.

### 5-2. 구현 (`a7f237c`, `fix/consumer-insert-read-committed`)

- 설정: `consumer.insert-read-committed`, 기본 `false`. 배포 시 SSM `/batch-kafka/prod/CONSUMER_INSERT_READ_COMMITTED`(선택)를 사용한다.
- 동작:
  - `JdbcTemplate.execute(ConnectionCallback)`로 연결 하나를 빌린다.
  - `setTransactionIsolation(READ_COMMITTED)`를 건 뒤, 그 연결로 묶음 INSERT와 건별 fallback을 실행한다.
  - 반납할 때 Hikari가 풀 기본값(REPEATABLE READ)으로 되돌린다.
  - 연결을 얻거나 격리 수준을 설정하다 실패하면 묶음 전체를 재시도(nack)한다.
- 전제: binlog가 켜져 있으면 `binlog_format`이 ROW 또는 MIXED여야 한다. STATEMENT면 MySQL이 RC의 INSERT를 거부한다. Bug #98324에서 Oracle 개발자도 RC 우회책을 "충돌 행 뒤 틈 보호를 끄는 것"이라 설명하며 statement 기반 복제에서 안전하지 않을 수 있다고 했다. 우리는 ROW/MIXED를 전제로 두고, 중복 판정은 고유 키 잠금으로 그대로 유지됨을 확인했다(3-1). 운영 RDS는 백업 보존 1일이라 binlog가 켜져 있다. 파라미터 그룹은 binlog_format을 지정하지 않는다(엔진 기본값). 실제 값은 같은 날 AWS 검증에서 `ROW`로 확인했다(5-4). 켜기 전에 `SELECT @@binlog_format`을 확인한다(`ops/README.md`에 기록). 잘못 설정됐을 때의 동작은 5-5에 있다.
- 단위 테스트 4개를 추가했다.
  - 빌린 연결에만 격리 수준을 건다.
  - 연결을 얻지 못하면 nack한다.
  - 격리 수준 설정이 실패하면 nack한다.
  - 데드락이면 건별 fallback 없이 nack한다.
  - 전체 테스트: `main` 기준 143개 실패 0, 통합 기준 159개 실패 0.

### 5-3. 검증 (같은 이미지에서 설정만 끔/켬)

**범위 (켬, 10만 건)** [확정-관찰]

| 항목 | 값 |
| --- | --- |
| 202 / DB | 100,000 / 100,000 |
| Consumer 묶음 수 | 18,364 |
| `SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED` | 18,328회, 평균 42µs |
| `SET ... REPEATABLE READ` (반납 때 Hikari 복원) | 18,321회, 평균 41µs |
| 끝난 뒤 쉬는 연결 20개 | 전부 `REPEATABLE-READ` |

→ RC는 INSERT를 실행하는 동안에만 걸리고, 다른 작업은 REPEATABLE READ를 그대로 쓴다.

**효과: 이미 저장된 5,000건을 부하 중에 다시 투입 (60만 건, 각 3회)** [확정-실험]

| 설정 | 202 | DB / 기대(202 + 5,000) | 데드락 = 재시도 | 처리된 중복 | 배출(초) |
| --- | --- | --- | --- | --- | --- |
| 끔 | 600,000 ×3 | 605,000 / 605,000 ×3 | **36 / 35 / 19** | 5,000 ×3 | 46 ×3 |
| 켬 | 600,000 ×3 | 605,000 / 605,000 ×3 | **0 / 0 / 0** | 5,000 ×3 | 46 ×3 |

→ 중복은 양쪽 모두 중복으로 판정돼 행이 늘지 않았다. 데드락은 켬에서만 사라졌다. 데드락은 원래 재시도로 회복되므로 배출 시간 차이는 없다. 이 수정의 효과는 데드락·재시도·오류 로그를 없애는 것이고, 처리량 개선이 아니다.

**성능 (장애 없음, 60만 건, 참고값: 로컬 1대)**

| 설정 | 회차 | k6 p95 | 배출(초) | 묶음 수 | 묶음 평균 / p99 ms | INSERT 평균(서버) µs |
| --- | --- | --- | --- | --- | --- | --- |
| 끔 | 1 | 87.28ms | 46 | 100,788 | 6.6 / 25 | 5,030 |
| 켬 | 1 | 88.67ms | 44 | 88,570 | 8.6 / 32 | 6,268 |
| 끔 | 2 | 93.06ms | 47 | 105,834 | 6.1 / 24 | 4,617 |
| 켬 | 2 | 94.17ms | 46 | 102,690 | 6.8 / 28 | 4,685 |
| 끔 | 3 | 101.99ms | 18 | 118,498 | 7.0 / 29 | 5,101 |
| 켬 | 3 | 104.19ms | 18 | 131,505 | 7.1 / 27 | 4,644 |

- 3회차는 메모리 부족으로 무효가 된 첫 실행을 Redis를 비운 뒤 다시 돌린 값이다(6장). 환경이 달라져 배출 시간이 1·2회차와 다르므로, 같은 회차의 끔·켬끼리만 비교한다.
- 끔 3회차에는 장애가 없었는데도 데드락이 9건 났다. Consumer 저장 수가 600,818건으로 DB 600,000건보다 818건 많았다. 차이는 앞선 무효 실행에서 앱이 OOM으로 종료될 때 커밋되지 못한 메시지(이미 저장된 행)가 다시 전달된 것이다. Consumer가 할당받은 직후(05:28:54) 이 중복 묶음(100건씩)이 새 행 INSERT와 동시에 들어와 데드락이 났다. 3-2절 "전부 중복 묶음 + 새 행" 조건이 앱에서 한 번 관찰된 것이다 [확정-관찰, 1회]. 켬 회차에는 남은 메시지가 없어 같은 조건이 아니었다.
- API p95와 배출 시간에는 차이가 없었다. 묶음 시간은 켬이 0.7~2.0ms 길었다. 다만 회차 간 흔들림이 커서 크기를 말할 수 없다.
- 켬은 묶음마다 SET이 2번 늘어난다. 서버 처리 시간은 약 84µs다. 로컬은 네트워크 왕복이 거의 0이지만 RDS에서는 왕복당 수백 µs가 붙을 수 있다. → AWS 시험에서 묶음 시간과 lag로 확인해야 한다.

**실제 장애 경로 (켬, Redis kill·partition 각 3회)**

| 회차 (켬) | k6 202 | DB = 재고 차감 | 202 후 유실 | reclaim = 처리된 중복 | 데드락 = 재시도 | 배출(초) |
| --- | --- | --- | --- | --- | --- | --- |
| kill 1 | 598,800 | 598,801 | 0 | 20 = 20 | **0** | 266 |
| kill 2 | 598,851 | 598,851 | 0 | 20 = 20 | **0** | 275 |
| kill 3 | 598,799 | 598,799 | 0 | 0 | 0 | 67 |
| partition 1 | 596,792 | 596,792 | 0 | 130 = 130 | **0** | 261 |
| partition 2 | 597,285 | 597,289 | 0 | 60 = 60 | **0** | 261 |
| partition 3 | 598,000 | 598,000 | 0 | 0 | 0 | 73 |

→ ACK 실패에서 reclaim 중복이 생긴 4회(중복 20~130)에서 모두 데드락이 0이었다. 수정 전(4장)에는 같은 경로의 5회에서 데드락이 29~64건 났다. 6회 모두 202 후 유실이 0이고 DB = 재고 차감이었다. 배출 260~275초는 lease 5분을 기다린 reclaim 때문이다(수정 전과 같음).

### 5-4. AWS 검증 (같은 날 11:33~12:26) [확정-실험]

**조건**
- RDS `batch-kafka-db`: MySQL 8.4.10, `log_bin=1`, **`binlog_format=ROW`**, REPEATABLE-READ, `innodb_autoinc_lock_mode=2`. RC 설정을 켤 수 있는 조건이다.
- 앱: 공용 t3.small 3대, ASG 3대 고정, 정기 배치 끔, claim N=10.
- 이미지: `3dd50a1`(위 로컬 검증과 같은 커밋, digest `sha256:04756a578c35…`). 설정만 SSM으로 끔/켬 전환했다.
- 부하: terraform-mcp의 k6, 30만 건, 3,000 VU.
- 시험 종류:
  - T1: 장애 없음
  - T2: 부하 전 5,000건 저장 → 부하 15초 뒤 같은 5,000건을 Kafka에 재투입
  - T3: 부하 15초 뒤 캠페인 슬롯 샤드에 ElastiCache `test-failover`

| 시험 | 끔 (회차별) | 켬 (회차별) |
| --- | --- | --- |
| T2 데드락 = DB 재시도 | **9 / 8** | **0 / 0** |
| T3 ACK 실패 → reclaim → 데드락 | 1회차: reclaim 80, 데드락 **7** / 2회차: ACK 실패 없음, 0 | 1회차: reclaim 40, 데드락 **0** / 2회차: ACK 실패 없음, 0 |
| 정합성 (T1·T2·T3 전부, 13회) | DB = 기대값 = 재고 차감 | DB = 기대값 = 재고 차감 |
| Consumer 묶음 평균 / p99 (예열 뒤 T1·T2) | 11.1~11.3 / 31~33ms | 11.9~12.7 / 35~42ms |
| 배출 시간 / k6 p95 (같은 회차) | 27~29초 / 1.0~1.1초 | 27~45초(45초 1회) / 1.0~1.2초 |

- 로컬 결론(RC면 중복으로 생기는 데드락이 0)이 RDS에서도 같게 나왔다.
- 묶음 시간은 켬이 약 1ms(약 10%) 길다. SET 2회 왕복 비용으로 보인다. 다만 30만 건 기준으로 배출 시간과 API 지연에는 차이가 보이지 않았다.
- 150만~250만 건은 5-6에서 측정했다.
- T3 2회차는 양쪽 모두 failover 순간 ACK 실패가 없어 중복이 생기지 않았다. 로컬과 같은 타이밍 의존이다.
- 측정 주의: 켬 T3-1의 배출 시간은 failover 뒤 Redis 조회 실패로 측정하지 못했다. reclaim 수는 Prometheus 원시 카운터로 확인했다.

### 5-5. binlog_format이 STATEMENT일 때 (로컬, 14:00) [확정-실험]

전제가 깨졌을 때의 동작을 확인했다. 로컬 MySQL에서 `SET GLOBAL binlog_format='STATEMENT'` 후 Kafka에 2,000건을 직접 넣었다.

| 단계 | 결과 |
| --- | --- |
| 끔 + STATEMENT | 2,000/2,000 저장 (기준선) |
| 켬 + STATEMENT | 저장 0, lag 2,000. 모든 묶음이 `Cannot execute statement: impossible to write to binary log since BINLOG_FORMAT = STATEMENT ...`로 거부. 45초에 재시도 240회, DLQ 0 |
| 전역 값만 ROW로 복원(재시작 없음) | 1분 40초에 562/2,000만 저장. 앱 연결 15개 중 12개가 연결 때 받은 세션 값 `STATEMENT`를 유지했다(`performance_schema.variables_by_thread`) |
| 앱 재시작 | 15초 안에 2,000/2,000, 중복 0, DLQ 0 |

- 유실·중복은 없다. 오프셋이 커밋되지 않아 메시지가 Kafka에 남는다.
- 대신 Consumer가 멈춘다. 전역 값만 고쳐서는 기존 연결이 `max-lifetime`(30분)으로 교체될 때까지 일부가 계속 실패한다. 복구 절차: 전역 값 복원 → 앱 재시작.
- 재시도마다 ERROR 로그가 묶음당 1줄 남는다. 오래 방치하면 로그가 디스크를 채울 수 있다.
- 증거: `evidence/local-20261124/r2-statement/`(Git 제외).

### 5-6. AWS 대량 성능과 대량 중복 (같은 날 13:56~16:41) [확정-실험]

**조건:** 5-4와 같은 이미지·인프라(앱 t3.small 3대, 3,000 VU). 회차마다 ElastiCache를 비웠다. 참여 키에 TTL이 없어 250만 건은 빈 샤드에서만 들어간다(회차 뒤 샤드 최대 308MB/384MB). 시험 전에 `participation_history`를 비우고(테스트 데이터), 토픽 보관 기간을 임시로 1시간으로 줄였다(브로커 디스크 여유 1.7GB). 순서는 끔 → 켬 → 켬 → 끔(ABBA)이고, 전환마다 앱을 재기동한 뒤 30만 건으로 예열했다.

| 규모 | 설정 | k6 소요 | 배출 | 묶음 평균 | 묶음 p99 | 묶음 수 | lag 최대 | API p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 150만 | 끔 | 257 / 257초 | 32 / 28초 | 10.3 / 9.1ms | 30 / 28ms | 15.9만 / 16.9만 | 987 / 555 | 1.00 / 1.00초 |
| 150만 | 켬 | 258 / 261초 | 27 / 28초 | 10.2 / 10.4ms | 32 / 31ms | 16.3만 / 16.0만 | 502 / 990 | 1.01 / 0.96초 |
| 200만 | 끔 | 345 / 340초 | 34 / 31초 | 9.3 / 8.8ms | 31 / 24ms | 21.5만 / 22.9만 | 637 / 777 | 1.00 / 0.97초 |
| 200만 | 켬 | 341 / 342초 | 30 / 30초 | 10.4 / 10.2ms | 32 / 28ms | 21.4만 / 21.4만 | 915 / 1,154 | 0.99 / 0.97초 |
| 250만 | 끔 | 413 / 412초 | 33 / 32초 | 9.0 / 8.9ms | 25 / 24ms | 28.5만 / 28.5만 | 769 / 609 | 0.99 / 0.96초 |
| 250만 | 켬 | 411 / 413초 | 32 / 32초 | 10.7 / 10.3ms | 32 / 29ms | 24.6만 / 26.3만 | 1,066 / 1,029 | 0.98 / 0.95초 |

- 12회 모두 DB = 기대값 = 재고 차감, 데드락 0(중복 주입 없음).
- 켬은 묶음 평균이 약 +1ms, p99가 +3~8ms다. k6 소요·배출·API p95는 오차 범위 안에서 같다. 250만 건까지 처리량 손실은 없었다.
- 켬 쪽 lag 최대가 조금 높고, 250만 건에서 묶음 수가 약 10% 적다. 묶음이 조금 느린 동안 더 쌓이고 다음 poll에서 더 많이 가져가는 것으로 보인다[추정]. 이 흡수 덕에 1ms가 처리량으로 이어지지 않았다.
- 배출 약 30초는 측정 하한(10초 간격으로 두 번 연속 확인)에 가깝다. 실제 배출은 이보다 짧을 수 있다.
- 범위 밖: Consumer나 DB가 포화되는 부하는 이번에 없었다.

![250만 건 1회차 RC 끔(왼쪽) vs 켬(오른쪽): API TPS·p95, Consumer DB 처리 지연, Kafka lag, Consumer 후단 처리량](assets/2026-11-24-consumer-rc/rc-2500k-off-vs-on.png)


**대량 중복(위험 1):** 부하 전 5만 건 저장 → 부하 15초 뒤 같은 5만 건을 Kafka에 재투입(30만 건 부하).

| 설정 | DB / 기대값 | 데드락 | 묶음 평균 / p99 |
| --- | --- | --- | --- |
| 끔 | 35만 / 35만 | **17** | 9.9 / 41ms |
| 켬 1회 / 2회 | 35만 / 35만 | **0 / 0** | 11.4 / 54ms, 10.8 / 38ms |

- 켬에서도 고유 키 잠금이 남아 있으므로 그 잠금끼리의 데드락이 이론상 가능하다. 5만 건 중복에서도 관찰되지 않았다.
- 증거: `evidence/aws-rc-ab-20261124/`(Git 제외)의 `chain-large.sh`, `timeline-large.log`, `large-resources.tsv`, `ab/results.tsv`.

## 6. 부수 발견: Redis 참여 키에 TTL이 없음 [확정-관찰·코드]

- 검증 도중(04:37·04:52) Kafka가, 05:15에는 앱이 OOM으로 종료됐다(`OOMKilled=true`). 당시 Docker VM 메모리는 7.75GiB였고, Redis 6노드가 합쳐 약 5.2GB를 쓰고 있었다.
- 원인은 참여 키 `participated:campaign:{id}:user:{id}`다. 마스터 3개에 약 2,550만 개(7.65M·8.94M·8.91M)가 있었고 TTL은 전부 -1이었다. 오늘 실행한 캠페인들의 키가 그대로 쌓인 것이다.
- 코드: `check-decr-enqueue.lua`의 `redis.call('SET', KEYS[5], '1')`에 만료 옵션이 없다. 참여 키를 지우는 경로도 없다.
- 해당 회차(V3 3회차, 첫 V4 실행)는 무효로 하고, Redis를 비운 뒤 다시 실행했다. 스크립트에 "회차 중 Kafka 재시작·앱 종료 시 무효" 판정을 추가했다.
- 운영 의미 [추정]: 운영 Redis도 캠페인이 늘수록 메모리가 줄지 않는다. 이 수정과 섞지 않고 별도 과제로 다룬다(만료 시점은 캠페인 종료·정합성 복구와 함께 정해야 함).

## 7. 미검증·남은 위험

| 항목 | 상태 |
| --- | --- |
| 운영 RDS `binlog_format` | **ROW 확인**(5-4). STATEMENT로 바뀌면 유실 없이 Consumer가 멈추고, 복구에는 앱 재시작이 필요하다(5-5) |
| AWS에서 SET 2회 왕복 비용 | 30만~250만 건에서 묶음 약 +1ms, 처리량·배출·API 지연 차이 없음(5-4, 5-6). Consumer·DB 포화 부하는 미측정 |
| 켬 상태 고유 키 잠금끼리의 데드락 | 이론상 가능. 5만 건 중복 재투입 2회에서 0(5-6) |
| 재전송 묶음끼리의 데드락(앱 수준) | SQL로만 확인(RC로 0). 앱에서는 재전송 중복이 관찰되지 않았다 |
| in-flight가 남은 채 SIGKILL | 깔끔한 관찰 없음. 코드 경로는 ACK 실패와 같다 |
| 참여 키 TTL | 별도 과제 |
| reclaim 중복 자체 | 그대로 남는다(RC는 데드락만 없앤다). 중복은 고유 키로 걸러지므로 정합성 문제는 아니다 |

## 8. 참고 자료 (2026-11-24 조회)

1. MySQL 8.4 Reference Manual 17.7.3 Locks Set by Different SQL Statements in InnoDB — https://dev.mysql.com/doc/refman/8.4/en/innodb-locks-set.html (중복 시 잠금 설명. PRIMARY supremum 잠금은 언급 없음)
2. MySQL 8.4 Reference Manual 17.7.2.1 Transaction Isolation Levels — https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html (READ COMMITTED: "Gap locking is only used for foreign-key constraint checking and duplicate-key checking")
3. MariaDB MDEV-17073 INSERT…ON DUPLICATE KEY UPDATE became more deadlock-prone — https://jira.mariadb.org/browse/MDEV-17073
4. MySQL Bug #107656 insert into on duplicate key update with PRIMARY cause a deadlock — https://bugs.mysql.com/bug.php?id=107656
5. MySQL Bug #52020 InnoDB can still deadlock on just INSERT...ON DUPLICATE KEY — https://bugs.mysql.com/bug.php?id=52020
6. Percona Community Forum, Puzzling deadlocks with "on duplicate key update" — https://forums.percona.com/t/puzzling-deadlocks-with-on-duplicate-key-update/7650 (커뮤니티 사례, 공식 근거 아님)
7. **MySQL Bug #98324 Deadlocks more frequent since version 5.7.26** — https://bugs.mysql.com/bug.php?id=98324 (Verified. Oracle 개발자의 supremum 잠금 관찰·잠금 상속 설명·READ COMMITTED 우회책과 복제 우려. 이 보고서 메커니즘의 핵심 외부 근거)
8. MySQL 5.7.26 Release Notes, Bug #25966845 — https://dev.mysql.com/doc/relnotes/mysql/5.7/en/news-5-7-26.html ("Two sessions concurrently executing an INSERT ... ON DUPLICATE KEY UPDATE operation generated a deadlock. During partial rollback of a tuple, another session could update it.")
9. MySQL Bug #116459 Deadlocks in transaction using Insert Ignore Statements post Upgrade to Mysql 8 — https://bugs.mysql.com/bug.php?id=116459 (INSERT IGNORE 중복 시 PRIMARY supremum X, Not a Bug)
10. MariaDB MDEV-19342 Merge new release of InnoDB 5.7.26 to 10.2 — https://jira.mariadb.org/browse/MDEV-19342 (Bug #25966845를 MariaDB에는 적용하지 않음. MariaDB는 동작이 다를 수 있음)

관련 보고서: [Consumer 묶음 중복 장애(1869)](2026-11-11-consumer-in-batch-duplicate-stall.md), [11-04 작업 종합](2026-11-04-ops-batch-claim-ack.md)
