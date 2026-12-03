# Redis · 선착순 접수와 대기열

Redis는 참여 요청을 받을지 결정하고, Kafka로 보낼 이벤트를 임시 보관한다. `202 Accepted`는 Redis 접수 성공을 뜻한다. 현재 구조의 출발점과 각 단계의 구현 링크는 [전체 아키텍처](../../ARCHITECTURE.md)에 있다.

## 키 배치와 수명

| 키 | 역할과 정리 시점 |
| --- | --- |
| `active:campaign:{id}`, `stock:campaign:{id}`, `total:campaign:{id}` | 활성 여부, 잔여 재고, 순번 계산용 총재고. 캠페인 상태 전환과 정합성 복구에서 정리한다. |
| `queue:campaign:{id}` | Kafka 발행 대기 이벤트 목록. TTL 없이 처리할 때마다 항목을 꺼내며, 마지막 항목을 꺼내면 리스트 키도 사라진다. |
| `bridge:inflight:campaign:{id}` | Kafka 확인과 Redis 정리를 기다리는 이벤트. 발행이 성공해도 삭제 요청이 ACK 큐에서 거절되면 claim이 남는다. 5분 lease가 지나면 Queue로 돌려보낼 수 있으며, 재발행된 이벤트의 중복 저장은 [Consumer와 DB에서 방지](kafka.md#세-가지-완료-시점)한다. |
| `participated:campaign:{id}:user:<userId>` | 사용자별 중복 참여 방지. TTL을 설정하지 않아 큐가 비어도 남을 수 있으며, 반복 부하에서는 시작 메모리에 영향을 준다. |

[접수 Lua](../../app/campaign-core/src/main/resources/scripts/check-decr-enqueue.lua)는 Key의 `{campaignId}` 해시태그를 통일해 활성·중복·Queue 상한을 검사한 뒤 재고 차감, 순번 계산, 큐 적재를 같은 실행에서 처리한다. Queue 상한에 걸리면 쓰기 전에 거절한다. 이 실행의 원자성은 다른 명령이 중간에 끼어들지 않는다는 뜻이다. Redis failover에서 `202` 직후 데이터가 남는지를 보장하거나, 스크립트 실행 중 오류가 난 뒤 앞선 명령을 롤백하지는 않는다.

[ElastiCache 구성](../../infra/elasticache.tf)은 primary 3샤드와 샤드당 replica 1개다. **단일 캠페인의 접수와 큐 처리는 한 슬롯, 한 primary에 모인다.** 여러 캠페인의 키는 각기 다른 primary에 배치될 수 있으나, 두 캠페인의 슬롯이 같은 primary에 속할 수도 있다. 다중 캠페인 시험에서는 캠페인별 슬롯과 primary를 먼저 기록한다.

## Bridge와 메모리

- [BridgeQueueService](../../app/campaign-core/src/main/java/io/eventdriven/campaign/application/bridge/BridgeQueueService.java)는 Lua로 Queue에서 in-flight로 옮긴다. 캠페인당 in-flight는 최대 10,000건이다. 캠페인 정리 전에는 Queue와 in-flight 잔량을 하나의 Lua 호출로 함께 확인한다. `bridge.claim-batch-size`의 코드 기본값은 1이고 범위는 1~50이다. 실환경 값은 SSM을 확인한다. Kafka 발행 확인 후에는 캠페인별 최대 100건을 묶어 삭제한다. 앱 인스턴스의 대기 ACK가 5,000건 이상이면 새 claim을 잠시 쉰다. [ACK 묶음 처리 기록](../reports/2026-11-04-bridge-ack-batch.md) 새 claim을 보호하려면 늦게 도착한 콜백도 자신이 가져간 claim만 제거해야 한다.
- Lettuce는 primary 장애 후 승격된 노드를 찾도록 adaptive 및 주기적 토폴로지 갱신을 사용한다. 앱을 재시작하지 않고 회복한 시험에서도 전환 구간 요청 실패는 관측됐다. [ElastiCache failover 시험](../reports/2026-11-04-ops-batch-claim-ack.md)
- Queue 상한은 **이벤트 개수**, 하네스의 `REDIS_GUARD_BYTES`는 **primary 메모리 사용량** 기준이다. 큐가 0이어도 중복 방지 키가 남을 수 있으므로 샤드별 시작·최대 메모리를 함께 본다. 342MB는 일부 회차에서 사용한 시험 중단값이며, 실행 시 대상 primary의 `maxmemory`와 시작 사용량을 확인한다. [200만·250만 시험의 메모리 기록](../reports/2026-11-17-2m-2.5m-revalidation.md#redis-메모리)
- 과거 ElastiCache에서 관측한 `volatile-lru`는 TTL이 붙은 키를 퇴거 대상으로 삼는다. Queue와 참여 키처럼 TTL 없는 상태도 메모리를 쓰므로, 현재 환경의 정책·여유와 `Evictions` 또는 OOM을 따로 본다. 정책값만으로 실제 퇴거 여부를 판단하지 않는다.

## 변경 전 확인

| 변경 | 유지할 동작과 검증 |
| --- | --- |
| 접수 Lua·키 배치 | 동일 슬롯, 상한 도달 시 429와 재고 유지, 같은 사용자의 중복 접수 방지를 확인한다. [T03 Queue 만원 검증](../../README.md#t03--queue-만원-원자화-검증) |
| claim·만료·정리 | Kafka 성공 전 원본을 보관하고, 실패·종료 후 재시도할 수 있어야 한다. Queue·in-flight가 둘 다 비워진 뒤 DB 성공·중복·순번을 대조한다. [로컬 Docker 장애 시험](../../stress-test/local-fault/bridge-batch-claim/README.md) |
| 샤딩·메모리 정책 | 시작 상태와 RPS를 맞추고 Queue·in-flight·primary 메모리와 최종 건수를 비교한다. [부하 가이드](../../stress-test/TEST_GUIDE.md) · [정합성 하네스](../../stress-test/harness/README.md) |
