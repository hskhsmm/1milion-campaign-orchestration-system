"""지연 비교용 Prometheus 결과의 결측 판정을 AWS 없이 검증한다."""

import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class CollectLatencyTest(unittest.TestCase):
    def collect(self, values, drained=True):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            harness = Path(__file__).resolve().parents[1]
            shutil.copy(harness / "collect.sh", root)
            (root / "campaign-id").write_text("1")
            (root / "run.json").write_text('{"run_id":"test"}')
            (root / "apps-before.txt").write_text("no-instance")
            (root / "drain-response.json").write_text(json.dumps({"drained": drained}))
            (root / "latency-response.json").write_text(json.dumps({
                "status": "success",
                "data": {"result": [{"values": values}]},
            }))
            (root / "live-common.sh").write_text(r"""
json_field() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$1" "$2"; }
prom_command() { printf 'prom %s %s' "$1" "$2"; }
ssm_run() {
  case "$2" in
    *"/load-start"*) echo 100 ;;
    *"/load-end"*) echo 110 ;;
    *"/drain-end"*) echo 130 ;;
    *"/drain.json"*) cat drain-response.json ;;
    *"/k6-exit"*) echo 0 ;;
    *) echo '{}' ;;
  esac
}
ssm_fetch() {
  case "$3" in
    */load_api_p9[59]_ms.json|*/accept_to_*_seconds.json) cp latency-response.json "$3" ;;
    */k6-run.log) echo 'LATENCY_SAMPLE {"status":202}' > "$3" ;;
    *) echo '{"status":"success","data":{"result":[{"values":[[100,"0"]]}]}}' > "$3" ;;
  esac
}
aws_() {
  case "$1" in
    elbv2) printf 'example.test\tarn:aws:elasticloadbalancing:region:0:loadbalancer/app/example/123\n' ;;
    cloudwatch) echo '{"points":[{"ExtendedStatistics":{"p95":0.12,"p99":0.24}}]}' ;;
    *) echo '[]' ;;
  esac
}
curl() { return 1; }
app_instance_ids() { return 1; }
APP_ASG=app WORKER_ASG=worker ALB_NAME=example LAG=lag LOADGEN_PATH=/bin LOADGEN_REPO=/mock
""")
            result = subprocess.run(
                ["bash", "collect.sh", str(root), "mock", "http://example.test", "/mock"],
                cwd=root, capture_output=True, text=True, timeout=15,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            errors = (root / "latency/collect-errors.txt").read_text().splitlines()
            integrity_errors = (root / "collect-errors.txt").read_text().splitlines()
            self.assertTrue(set(errors).isdisjoint(integrity_errors))
            self.assertIn("load_api_p95_ms\t100\t110\t10\t", (root / "prometheus/queries.tsv").read_text())
            self.assertIn("api_p95_ms\t100\t130\t10\t", (root / "prometheus/queries.tsv").read_text())
            for stage in ("publish", "db"):
                for percentile in (95, 99):
                    self.assertIn(
                        f"accept_to_{stage}_p{percentile}_seconds\t100\t130\t10\t",
                        (root / "prometheus/queries.tsv").read_text(),
                    )
            return errors

    def test_nonfinite_only_is_missing(self):
        self.assertEqual(
            ["load-api-p95", "load-api-p99", "accept-to-publish-p95", "accept-to-publish-p99",
             "accept-to-db-p95", "accept-to-db-p99"],
            self.collect([[100, "NaN"], [110, "+Inf"]]),
        )

    def test_finite_value_with_initial_nan_is_accepted(self):
        self.assertEqual([], self.collect([[100, "NaN"], [110, "12.5"]]))


    def test_unconfirmed_drain_keeps_values_and_marks_partial(self):
        self.assertEqual(
            ["accept-latency-partial: drain unconfirmed; observed until drain-end"],
            self.collect([[100, "12.5"]], drained=None),
        )
