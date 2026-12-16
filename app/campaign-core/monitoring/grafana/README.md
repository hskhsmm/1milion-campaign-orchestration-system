# Grafana 대시보드 Provisioning

이 디렉터리는 캠페인 모니터링에 사용하는 Grafana 대시보드 JSON과 provisioning 설정을 관리한다.

## 로컬 docker compose 환경

로컬 개발 환경의 `app/campaign-core/docker-compose.yml`은 아래 두 경로를 Grafana 컨테이너에 mount한다.

```text
./monitoring/grafana/provisioning -> /etc/grafana/provisioning
./monitoring/grafana/dashboards   -> /var/lib/grafana/dashboards
```

따라서 로컬 환경에서는 `provisioning/dashboards/dashboard.yml`이 `/var/lib/grafana/dashboards` 아래의 dashboard JSON을 읽는다.

## EC2 monitoring 서버 환경

실제 monitoring EC2에서는 Grafana가 별도 디렉터리에서 실행될 수 있다.

현재 확인된 운영 환경에서는 아래 경로만 Grafana 컨테이너에 mount되어 있었다.

```text
/home/ssm-user/monitoring/grafana/provisioning -> /etc/grafana/provisioning
```

이 경우 저장소를 `git pull`하고 Grafana 컨테이너를 재시작해도, 저장소 안의 `campaign.json`이 컨테이너 내부로 들어가지 않는다.

즉, 아래 파일이 최신이어도 Grafana는 자동으로 읽지 못한다.

```text
app/campaign-core/monitoring/grafana/dashboards/campaign.json
```

그래서 EC2에서는 dashboard JSON을 Grafana가 실제로 보고 있는 provisioning 경로로 복사해야 한다.

## 적용 방법

monitoring EC2에서 저장소 루트로 이동한 뒤 스크립트를 실행한다.

```bash
cd /home/ssm-user/1milion-campaign-orchestration-system
bash app/campaign-core/monitoring/grafana/apply-provisioning.sh
```

스크립트는 다음 작업을 수행한다.

```text
1. 저장소의 campaign.json을 monitoring provisioning 경로로 복사
2. dashboard provider 설정 파일 생성 또는 갱신
3. grafana 컨테이너 재시작
```

복사 대상 dashboard JSON:

```text
/home/ssm-user/monitoring/grafana/provisioning/dashboards/json/campaign.json
```

생성되는 provider 설정:

```text
/home/ssm-user/monitoring/grafana/provisioning/dashboards/dashboard.yml
```

Grafana 컨테이너 내부에서는 다음 경로로 보인다.

```text
/etc/grafana/provisioning/dashboards/json/campaign.json
```

## 환경 변수

기본값이 맞지 않는 환경에서는 아래 환경 변수를 바꿔 실행할 수 있다.

```bash
MONITORING_ROOT=/home/ssm-user/monitoring
GRAFANA_CONTAINER=grafana
GRAFANA_PROVISIONING_ROOT=/home/ssm-user/monitoring/grafana/provisioning
DASHBOARD_SRC=/path/to/campaign.json
```

예시:

```bash
GRAFANA_CONTAINER=grafana \
MONITORING_ROOT=/home/ssm-user/monitoring \
bash app/campaign-core/monitoring/grafana/apply-provisioning.sh
```

## 반영 확인

스크립트 실행 후 Grafana 컨테이너 안에서 dashboard JSON이 보이는지 확인한다.

```bash
sudo docker exec grafana sh -c 'grep -n "consumer_db_committed_total" /etc/grafana/provisioning/dashboards/json/campaign.json'
```

Grafana에서 대시보드를 새로고침하면 상단 **단계별 처리량**에 HTTP 202 접수, Kafka 발행 성공, Consumer DB 처리율이 표시된다. DB 처리 카운터에는 이미 저장된 중복 이벤트가 포함되므로 최종 신규 저장 건수는 하네스의 DB 조회로 확인한다.

- **Spring 앱 응답 지연**은 참여 202 응답의 앱 내 처리 시간을 보여준다.
- **접수 → Kafka 발행 성공**과 **접수 → DB 반영**은 Redis 접수 시각부터의 지연이다. 각 패널에 p95와 p99를 함께 표시하며, 직전 1분의 Prometheus 히스토그램 추정치다. Explore와 같은 쿼리를 쓰며, 데이터가 없는 구간은 빈 값으로 표시된다.
- **Redis Queue**와 **Kafka lag 합계**에서 적체 지점을 확인한다. 파티션별 lag, Hikari 커넥션 풀, Bridge 내부 계측은 접힌 상세 행에 있다. 한 그래프에서 커서를 움직이면 다른 패널에서도 같은 시각을 확인할 수 있다.

두 백분위의 차이로 단계별 대기 시간을 계산할 수 없다. k6 클라이언트 지연과 시험 전체 정합성은 실행별 하네스 증거에서 확인한다.

`redis_queue_size`는 앱 프로세스가 주기적으로 관측한 Gauge다. 캠페인 종료 직후 과거 값이 남아 있으면 실제 Redis `LLEN`, Kafka lag, DB 최종 건수를 함께 확인한다. 현재 코드는 active set에서 빠진 캠페인의 로컬 Gauge를 `0`으로 갱신한다.

## S3 업로드 여부

`apply-provisioning.sh`는 CodeDeploy 앱 배포 번들에 포함할 필요가 없다.

CodeDeploy의 S3 번들은 앱 서버 배포를 위한 파일을 전달한다.

```text
appspec.yml
deploy scripts
docker-compose.prod.yml
```

반면 이 스크립트는 monitoring EC2에서 Grafana dashboard를 반영하기 위한 운영 스크립트다.

따라서 현재 구조에서는 S3에 올리지 않고, 저장소에 버전 관리한 뒤 monitoring EC2에서 `git pull` 후 직접 실행한다.

완전 자동화를 하려면 별도의 방식이 필요하다.

```text
1. monitoring 서버의 docker compose까지 저장소에서 관리
2. CI/CD에서 SSM RunCommand로 monitoring EC2에 스크립트 실행
3. Grafana dashboard를 repo 경로로 직접 mount하도록 컨테이너 구성 변경
```

현재 단계에서는 `git pull -> apply-provisioning.sh 실행` 방식이 가장 단순하고 재현 가능하다.

## Bridge 병목 진단 패널

Bridge 상세 행에 Redis 호출 평균·p95 추정, Kafka send/응답 평균, claim 결과 패널이 있다. 지표 해석·로컬 시험·AWS 재개 절차는 [Bridge 관측 가이드](../../../../docs/runbooks/bridge-observability.md), 수집식은 [PromQL 목록](../../../../stress-test/bridge-observation-queries.tsv)을 따른다. `send`와 응답 시간은 겹치므로 합산하지 않는다.

## Provisioning 파일 권한

Grafana UID가 읽는 비밀값 없는 dashboard.yml·campaign.json은 0644, dashboard 디렉터리는 0755로 설치한다. mktemp의 0600 권한을 그대로 복사하면 Grafana 시작이 permission denied로 실패할 수 있다. 로컬 회귀 검증은 저장소 루트에서 `bash ops/tests/grafana-provisioning-test.sh`로 실행한다.
