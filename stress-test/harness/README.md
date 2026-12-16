# 정합성 테스트 하네스

`combined-fixed` 공용 앱 3대에서 같은 절차로 **사전 점검 → 새 캠페인 생성 → k6 `shared-iterations` → 배출 확인 → 증거 수집 → 판정**을 실행한다. [부하 테스트 가이드](../TEST_GUIDE.md)의 수동 절차와 기존 k6 시나리오를 사용한다.

## AWS 테스트 환경에서 실행

이미 켜진 테스트 환경에서 실행한다. 로컬 운영 PC에는 Git·AWS CLI·curl·Python 3.9+·Bash가 필요하다. terraform-mcp의 SSM·Docker·k6·systemd가 동작하고, 부하 발생기 저장소는 지정한 커밋으로 맞춘다. `EXPECTED_APP_SHA`에는 **실제 배포한 앱 커밋**, `LOADGEN_SHA`에는 **부하 발생기가 checkout한 커밋**을 넣는다. 후자를 생략하면 로컬의 `origin/main`을 사용한다. 하네스 자체가 들어 있는 브랜치와 두 값을 별도로 지정할 수 있다.

첫 실환경 확인은 아래처럼 새 캠페인에 소량만 보낸다. `REDIS_GUARD_BYTES`는 현재 Redis primary의 메모리 한도와 평상시 사용량을 보고 실행자가 정한다. `START_CONDITION`은 `cold` 또는 `warmed`를 기록한다. 예열을 비교하려면 팀이 정한 동일한 예열을 별도 캠페인에서 끝내고 실행한다.

```bash
CONFIRM_RUN=yes \
EXPECTED_APP_SHA="배포한_전체_SHA" \
LOADGEN_SHA="terraform-mcp가_checkout한_전체_SHA" \
START_CONDITION=warmed \
REDIS_GUARD_BYTES="샤드당_중단_기준_바이트" \
TOTAL_REQUESTS=1000 MAX_VUS=20 DURATION=60 \
bash stress-test/harness/run.sh
```

- 사전 점검은 서울 리전 프로젝트 계정, 부하 발생기 Git SHA·파일 해시, ECR의 배포 이미지 digest, 앱 컨테이너 역할·상태, 고정 ASG 용량, ALB healthy 대상을 확인한다. Kafka lag와 Hikari pending이 모두 0이어야 부하를 시작한다.
- 부하 중 각 Redis primary의 `INFO memory`를 확인한다. 한도를 넘거나 표본을 읽을 수 없으면 해당 k6를 중단하고 이미 접수된 요청의 배출을 기다린다. 표본 사이에 사용량이 더 올라갈 수 있으므로 한도에 여유를 두고 사용한다.
- 종료 후 Queue·in-flight·Kafka lag가 두 번 연속 0인지 확인한다. 배출 대기 기본값은 900초(`DRAIN_TIMEOUT`)다. 원격 실행은 고유 systemd 서비스로 관리하며, 운영 PC의 중단 요청은 그 서비스에만 전달한다.
- `run.json`, k6, Redis 표본, Prometheus, 최종 상태·DB SELECT·DLQ 건수, 정합성 dry-run, ASG 활동을 저장한다. 자동화는 전후 앱 컨테이너 교체 여부와 부하 발생기 버전 변경도 확인한다.
- 환경 기동과 종료는 별도다. 결과를 확인한 뒤 기존 절차로 `env-down`을 실행한다. 원격 증거는 terraform-mcp의 `/var/tmp/campaign-harness/<RUN_ID>`에, 로컬 증거는 Git에서 제외되는 `evidence/<RUN_ID>`(또는 `EVIDENCE_ROOT`)에 남는다. 이 경로에는 해당 실행에서 얻은 증거가 포함되므로 선별해서 공유한다.

## 클라이언트·ALB·앱 지연 비교

`run.json`의 `load_start_epoch`와 `load_end_epoch`(UTC)로 아래 지표를 같은 부하 구간에 맞춘다.

| 증거 | 관측 범위 |
| --- | --- |
| `k6-summary.json` | 전체 시험의 요청 시간과 waiting·blocked·connecting·TLS 통계(ms) |
| `latency/k6-request-samples.jsonl` | 1,000회마다 요청 한 건의 완료 시각(epoch ms), 상태 코드와 지연(ms). 시계열에서 느린 구간을 찾는 표본 |
| `latency/alb-target-response-time.json` | 시험에 사용한 ALB의 60초 단위 TargetResponseTime p95/p99(초). ALB가 대상으로 요청을 보낸 뒤 응답 헤더가 시작될 때까지 |
| `prometheus/load_api_p95_ms.json`, `load_api_p99_ms.json` | 앱의 참여 202 응답 지연(ms). 직전 1분으로 계산하고 10초 간격으로 조회 |
| `prometheus/tomcat_busy_threads_by_instance.json` | 인스턴스별 사용 중인 Tomcat 스레드(개), 10초 간격. 이 지표에는 새 앱 설정이 필요 |
| `prometheus/accept_to_{publish,db}_p{95,99}_seconds.json` | 접수 → Kafka 발행 성공 및 접수 → DB 저장 후 ACK 요청의 p95/p99(초). 직전 1분으로 계산하고, 부하 시작부터 배출 대기 종료까지 10초 간격으로 조회. 배출이 확인되지 않으면 `latency/collect-errors.txt`에 `accept-latency-partial`로 기록 |

CloudWatch의 첫·마지막 분과 Prometheus의 첫 1분은 부하 구간 바깥을 일부 포함할 수 있다. ALB는 다른 경로의 요청도 포함하고, k6 표본은 전체 요청의 백분위가 아니다. 지연이 오르는 시각을 비교해 조사 범위를 좁힌다. **서로 다른 p95의 차이를 Tomcat 앞단 대기 시간으로 계산할 수 없다.**

로컬 AWS 자격 증명에는 `elasticloadbalancing:DescribeLoadBalancers`와 `cloudwatch:GetMetricStatistics` 읽기 권한이 필요하다. 이전 부하 스크립트로 실행하거나, 새 앱 지표가 배포되지 않았거나, CloudWatch 게시가 늦으면 해당 항목이 `latency/collect-errors.txt`에 남는다. Prometheus 지연 시계열에 유한한 값이 하나도 없어도 누락으로 기록한다. 누락된 지점의 지연 원인은 미확정으로 기록하며, 지연 수집 누락만으로 기존 정합성 판정을 바꾸지 않는다.

시간대 비교만으로 설명하기 어려우면 소량 시험에서 ALB 액세스 로그의 `trace_id`와 앱 로그에 기록한 동일한 `X-Amzn-Trace-Id`를 연결한다. k6까지 연결하려면 시험 요청에 추적 ID를 넣고, ALB와 앱에서 같은 Root 값이 보존되는지 먼저 확인한다. 같은 요청의 ALB 처리 시간과 앱 로그를 대조하고, Tomcat 큐 대기 시간은 별도의 스케줄링 계측이 있을 때 계산한다.

## 판정

`verdict.md`는 사람이 읽는 결과, `verdict.json`은 후속 도구가 읽을 결과다. 종료 코드는 `PASS` 0, `FAIL` 1, `INCONCLUSIVE` 2다. 운영자 중단은 130으로 종료될 수 있다.

| 결과 | 예시 |
| --- | --- |
| PASS | 목표 요청 수 완료, k6 202·Kafka 발행·상태 API·DB SUCCESS 일치, DB 순번 1~N 및 중복·DLQ·배출 잔량 0 |
| FAIL | 완료된 실행에서 확인한 불일치, 중복 또는 오류 |
| INCONCLUSIVE | Redis 가드 중단, 필수 데이터 누락, 목표 부하 미달, 컨테이너 변경 또는 카운터 초기화 |

재고 0은 목표 요청 수를 모두 접수한 실행에서 확인한다. 목표 미달이어도 확인된 Kafka·DB 건수 불일치는 `FAIL`로 기록한다.

k6 클라이언트 p95/p99는 Grafana의 서버 p95/p99와 관측 구간이 다르다. k6 기본 p95 1초 기준의 결과는 정합성과 함께 별도 항목으로 표시한다. `PASS`는 최종 건수와 순번 범위의 검사 결과이며, 개별 요청의 도착 순서까지 재구성하지는 않는다. Kafka 파티션 수, RDS·Redis 사양, 로그 수준을 비교하려면 실험 기록에 함께 적는다.

`combined-fixed`는 3대 고정 모드다. 최대 4대 ASG scale-out, 분리 모드, 지속 RPS, 장애 주입 검증은 해당 시나리오의 기존 절차를 사용한다.

## 저장된 증거를 로컬에서 판정

```bash
python3 stress-test/harness/verdict.py evidence/<RUN_ID>
python3 -m unittest discover -s stress-test/harness/tests
```

`verdict.py`는 AWS나 Docker 없이 실행된다. 과거 실행에서 발행 건수·종료 in-flight 등 필수 증거가 빠졌다면 `INCONCLUSIVE`로 남긴다. 구현은 팀의 기존 `feat/evidence-harness` 판정 초안을 바탕으로 확장했다.
