"""Feature-branch CI check. All services, credentials and incident state are disposable."""
import base64
import concurrent.futures
import json
import math
import os
import pathlib
import signal
import statistics
import subprocess
import threading
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

ROOT = pathlib.Path.cwd()
OBS = ROOT / "observability"
TARGET = ROOT / "target"
PROM = "http://127.0.0.1:9090"
APP = "http://127.0.0.1:8080"
GRAFANA = "http://127.0.0.1:3000"
METRICS = {"X-Metrics-Key": "ci-metrics-only"}
ADMIN = {"X-Admin-Key": "ci-machine-only"}
GRAFANA_AUTH = {"Authorization": "Basic " + base64.b64encode(b"admin:ci-grafana-only").decode()}
PROXY = GRAFANA + "/api/datasources/proxy/uid/devdynamics-prometheus"
IMAGES = {
    "prometheus": "prom/prometheus:v3.13.5",
    "grafana": "grafana/grafana:13.2.4",
    "alertmanager": "prom/alertmanager:v0.35.1",
    "elastic": "docker.elastic.co/elasticsearch/elasticsearch:8.19.26",
}
NAMES = {name: "phase3c-" + name for name in IMAGES}
RECEIPTS = []
RECEIPTS_LOCK = threading.Lock()


def utc(epoch):
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat(timespec="milliseconds")


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        size = int(self.headers.get("Content-Length", 0))
        if self.path != "/alerts" or not 0 < size <= 65536:
            self.send_error(400)
            return
        received = time.time()
        with RECEIPTS_LOCK:
            for item in json.loads(self.rfile.read(size))["alerts"]:
                RECEIPTS.append((item["labels"]["alertname"], item["status"], received))
        self.send_response(204)
        self.end_headers()

    def log_message(self, *args):
        pass


def call(url, headers=None, body=None, method=None):
    content = None if body is None else json.dumps(body).encode()
    request = Request(url, data=content, headers=headers or {}, method=method)
    if content:
        request.add_header("Content-Type", "application/json")
    with urlopen(request, timeout=8) as response:
        return response.read()


def read(url, headers=None):
    return json.loads(call(url, headers))


def status(url, headers=None):
    try:
        call(url, headers)
        return 200
    except HTTPError as error:
        return error.code


def query(expression, origin=PROM, headers=None):
    data = read(origin + "/api/v1/query?" + urlencode({"query": expression}), headers)
    assert data["status"] == "success", expression
    return [float(sample["value"][1]) for sample in data["data"]["result"]]


def wait_until(label, predicate, timeout=85):
    deadline = time.monotonic() + timeout
    cause = None
    while time.monotonic() < deadline:
        try:
            result = predicate()
            if result:
                return result
        except OSError as failure:
            cause = failure
        time.sleep(0.75)
    raise AssertionError(f"Timed out waiting for {label}") from cause


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True).strip()


def start(name, options, args=()):
    docker("run", "--detach", "--network", "host", "--name", NAMES[name], *options, IMAGES[name], *args)


def sql(statement):
    return docker("exec", os.environ["OBS_POSTGRES_CONTAINER"], "psql", "-qAt", "-v", "ON_ERROR_STOP=1",
                  "-U", "devdynamics_test", "-d", "devdynamics_test", "-c", statement)


def publication(outcome, expires=None):
    body = {"outcome": outcome}
    if expires is not None:
        body["expiresAt"] = utc(expires)
    call(APP + "/api/v1/operations/publication", ADMIN, body, "PUT")


def alert_state(alerts):
    return {alert["labels"]["alertname"]: alert["state"]
            for alert in read(PROM + "/api/v1/alerts")["data"]["alerts"] if alert["labels"]["alertname"] in alerts}


def received_since(offset, names, state):
    with RECEIPTS_LOCK:
        return {name: next((stamp for seen, outcome, stamp in RECEIPTS[offset:] if seen == name and outcome == state), None)
                for name in names}


def exercise(names, inject, recover):
    assert not alert_state(names), names
    with RECEIPTS_LOCK:
        offset = len(RECEIPTS)
    injected = inject()
    detected = {}

    def firing():
        for name, state in alert_state(names).items():
            if state == "firing" and name not in detected:
                stamp = query(f'timestamp(ALERTS{{alertname="{name}",alertstate="firing"}})')
                if stamp:
                    detected[name] = stamp[0]
        return len(detected) == len(names)

    def delivery(state):
        receipts = received_since(offset, names, state)
        return receipts if all(receipts.values()) else None

    wait_until("Prometheus firing " + str(names), firing, 120)
    notified = wait_until("Alertmanager firing notifications", lambda: delivery("firing"), 30)
    recovered = recover()
    resolved = {}

    def resolution():
        states = alert_state(names)
        for name in names:
            if name not in resolved and name not in states:
                resolved[name] = time.time()
        return len(resolved) == len(names)

    wait_until("Prometheus resolution", resolution, 120)
    resolved_receipts = wait_until("Alertmanager resolved notifications", lambda: delivery("resolved"), 30)
    records = {}
    for name in names:
        detection = detected[name] - injected[name]
        assert 0 <= detection <= 120, (name, detection)
        records[name] = {
            "injectedAt": utc(injected[name]), "prometheusFiringAt": utc(detected[name]),
            "notificationAt": utc(notified[name]), "recoveredAt": utc(recovered[name]),
            "prometheusResolutionObservedAt": utc(resolved[name]),
            "resolvedNotificationAt": utc(resolved_receipts[name]),
            "detectionSeconds": detection, "notificationAfterFiringSeconds": notified[name] - detected[name],
            "faultToServiceRecoverySeconds": recovered[name] - injected[name],
            "serviceRecoveryToResolutionSeconds": max(0, resolved[name] - recovered[name]),
        }
    return records


def verify_grafana():
    dashboard = "/api/dashboards/uid/devdynamics-backend"
    assert status(GRAFANA + dashboard) in (401, 403)
    db = read(GRAFANA + dashboard, GRAFANA_AUTH)
    assert db["meta"]["provisioned"] is True
    health = read(GRAFANA + "/api/datasources/uid/devdynamics-prometheus/health", GRAFANA_AUTH)
    assert health["status"].lower() == "ok", health["status"]
    no_traffic = query("sum(rate(http_server_requests_seconds_count{job=\"devdynamics\",uri=~\"/api/.*\"}[1m]))")
    assert not no_traffic or no_traffic == [0], no_traffic
    latency = "histogram_quantile(0.95,sum by(le)(rate(http_server_requests_seconds_bucket{uri=~\"/api/.*\"}[1m])))"
    no_latency = query(latency)
    assert not no_latency or all(math.isnan(value) for value in no_latency), no_latency
    assert query("devdynamics_sync_queue_depth") == [0]
    assert query("devdynamics_sync_schedule_enabled") == [0]
    for _ in range(20):
        read(APP + "/api/public/operations")
    wait_until("scrape of HTTP requests", lambda: query(
        'sum(http_server_requests_seconds_count{uri="/api/public/operations"})') == [20])
    for _ in range(20):
        read(APP + "/api/public/operations")
    wait_until("finite histogram p95", lambda: (samples := query(latency)) and all(math.isfinite(x) and x > 0 for x in samples))
    executed = 0
    empty = 0
    for panel in db["dashboard"]["panels"]:
        for target in panel["targets"]:
            values = query(target["expr"].replace("$__rate_interval", "1m"), PROXY, GRAFANA_AUTH)
            if not values or not any(math.isfinite(value) for value in values):
                empty += 1
            executed += 1
    return {"provisioned": True, "authenticated": True, "datasourceHealthy": True,
            "panelQueries": executed, "queriesWithoutFiniteSamples": empty,
            "zeroTrafficHandled": True, "httpHistogramP95Seconds": query(latency)[0]}


def incidents(app_pid):
    ingestion, search, snapshot = "RepeatedIngestionFailures", "SearchDegraded", "SnapshotPublicationUnhealthy"
    concurrent_alerts = [ingestion, search, snapshot]
    target = "ApplicationTargetUnavailable"
    repository = sql("INSERT INTO tracked_repositories (full_name) VALUES ('fixture/alert-state') RETURNING id")
    assert repository.isdecimal()

    def inject(round_number):
        now = {ingestion: time.time()}
        sql(f"""INSERT INTO sync_runs (repository_id, triggered_by, status, completed_at)
                SELECT {repository}, 'ci-fixture', 'FAILED', now() FROM generate_series(1,3)""")
        now[search] = time.time()
        docker("pause", NAMES["elastic"])
        if round_number == 2:
            now[snapshot] = time.time() + 3
            publication("PUBLISHED", now[snapshot])
        else:
            now[snapshot] = time.time()
            publication("FAILED")
        return now

    def recover():
        assert read(APP + "/api/demo/search")["engine"] == "postgresql"
        sql(f"DELETE FROM sync_runs WHERE repository_id = {repository} AND triggered_by = 'ci-fixture'")
        times = {ingestion: time.time()}
        publication("WITHDRAWN")
        times[snapshot] = time.time()
        docker("unpause", NAMES["elastic"])
        wait_until("Elasticsearch engine recovered", lambda: read(APP + "/api/demo/search")["engine"] == "elasticsearch")
        times[search] = time.time()
        return times

    def stop_app():
        now = time.time()
        os.kill(app_pid, signal.SIGSTOP)
        return {target: now}

    def resume_app():
        os.kill(app_pid, signal.SIGCONT)
        wait_until("application serving again", lambda: read(APP + "/actuator/health")["status"] == "UP")
        return {target: time.time()}

    trials = {}
    for round_number in range(1, 4):
        grouped = exercise(concurrent_alerts, lambda: inject(round_number), recover)
        for name, result in grouped.items():
            trials.setdefault(name, []).append(result)
        trials.setdefault(target, []).append(exercise([target], stop_app, resume_app)[target])
        print(f"Completed incident trial {round_number}", flush=True)
    result = {}
    for name, records in trials.items():
        summaries = {}
        for field in ("detectionSeconds", "notificationAfterFiringSeconds", "serviceRecoveryToResolutionSeconds",
                      "faultToServiceRecoverySeconds"):
            values = [record[field] for record in records]
            summaries[field] = {
                "min": round(min(values), 3), "median": round(statistics.median(values), 3),
                "mean": round(statistics.mean(values), 3), "max": round(max(values), 3),
            }
        result[name] = {"trials": records, "statistics": summaries}
    return result


def main():
    check = TARGET / "monitoring-ci"
    check.mkdir(exist_ok=True)
    key = check / "metrics_key"
    key.write_text(METRICS["X-Metrics-Key"])
    config = check / "prometheus.yml"
    config.write_text((OBS / "prometheus.yml").read_text().replace("app:8080", "127.0.0.1:8080")
                      .replace("alertmanager:9093", "127.0.0.1:9093"))
    alert_config = check / "alertmanager.yml"
    alert_config.write_text((OBS / "alertmanager.yml").read_text().replace("alert-receiver:9095", "127.0.0.1:9095"))
    provisioning = check / "provisioning"
    (provisioning / "datasources").mkdir(parents=True, exist_ok=True)
    (provisioning / "dashboards").mkdir(exist_ok=True)
    (provisioning / "datasources/prometheus.yml").write_text(
        (OBS / "grafana/provisioning/datasources/prometheus.yml").read_text().replace("prometheus:9090", "127.0.0.1:9090"))
    (provisioning / "dashboards/default.yml").write_text((OBS / "grafana/provisioning/dashboards/default.yml").read_text())
    prom_mounts = ["-v", f"{config}:/etc/prometheus/prometheus.yml:ro",
                   "-v", f"{OBS / 'alerts.yml'}:/etc/prometheus/alerts.yml:ro", "-v", f"{key}:/run/secrets/metrics_key:ro"]
    receiver = ThreadingHTTPServer(("127.0.0.1", 9095), Receiver)
    threading.Thread(target=receiver.serve_forever, daemon=True).start()
    app = None
    try:
        with concurrent.futures.ThreadPoolExecutor() as executor:
            list(executor.map(lambda image: docker("pull", image), IMAGES.values()))
        docker("run", "--rm", *prom_mounts, "--entrypoint", "/bin/promtool", IMAGES["prometheus"],
               "check", "config", "/etc/prometheus/prometheus.yml")
        docker("run", "--rm", *prom_mounts, "--entrypoint", "/bin/promtool", IMAGES["prometheus"],
               "check", "rules", "/etc/prometheus/alerts.yml")
        with concurrent.futures.ThreadPoolExecutor() as executor:
            services = [
                executor.submit(start, "prometheus", prom_mounts, ("--web.listen-address=127.0.0.1:9090",
                                "--config.file=/etc/prometheus/prometheus.yml", "--storage.tsdb.retention.time=1h")),
                executor.submit(start, "alertmanager", ["-v", f"{alert_config}:/etc/alertmanager/alertmanager.yml:ro"],
                                ("--config.file=/etc/alertmanager/alertmanager.yml", "--cluster.listen-address=",
                                 "--web.listen-address=127.0.0.1:9093")),
                executor.submit(start, "elastic", ["-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                                "-e", "node.store.allow_mmap=false", "-e", "http.host=127.0.0.1",
                                "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m"]),
                executor.submit(start, "grafana", ["-v", f"{provisioning}:/etc/grafana/provisioning:ro",
                                "-v", f"{OBS / 'grafana/dashboards'}:/var/lib/grafana/dashboards:ro",
                                "-e", "GF_SERVER_HTTP_ADDR=127.0.0.1", "-e", "GF_SECURITY_ADMIN_PASSWORD=ci-grafana-only",
                                "-e", "GF_AUTH_ANONYMOUS_ENABLED=false", "-e", "GF_USERS_ALLOW_SIGN_UP=false"]),
            ]
            for service in services:
                service.result()
        with (check / "spring.log").open("w") as log:
            app = subprocess.Popen(["java", "-Xmx512m", "-jar", "target/devdynamics-platform.jar",
                                    "--devdynamics.search.refresh-ms=2000"], stdout=log,
                                   stderr=subprocess.STDOUT, env={**os.environ,
                "SPRING_DATASOURCE_URL": "jdbc:postgresql://127.0.0.1:5432/devdynamics_test",
                "SPRING_DATASOURCE_USERNAME": "devdynamics_test", "SPRING_DATASOURCE_PASSWORD": "disposable-ci-only",
                "DEVDYNAMICS_ADMIN_KEY": ADMIN["X-Admin-Key"], "DEVDYNAMICS_METRICS_KEY": METRICS["X-Metrics-Key"],
                "DEVDYNAMICS_SEARCH_ENABLED": "true", "SPRING_ELASTICSEARCH_URIS": "http://127.0.0.1:9200",
                "DEVDYNAMICS_PUBLICATION_EXPECTED": "true", "DEVDYNAMICS_SYNC_ENABLED": "false",
                "SERVER_ADDRESS": "127.0.0.1"})
            wait_until("application up", lambda: read(APP + "/actuator/health")["status"] == "UP")
            wait_until("authenticated Prometheus scrape", lambda: query('up{job="devdynamics"}') == [1])
            assert status(APP + "/actuator/prometheus") in (401, 403)
            raw = call(APP + "/actuator/prometheus", METRICS).decode()
            for name, kind in {"devdynamics_sync_queue_depth": "gauge", "devdynamics_sync_runs_total": "counter",
                               "devdynamics_github_requests_total": "counter",
                               "devdynamics_publication_overdue": "gauge", "jvm_memory_used_bytes": "gauge",
                               "hikaricp_connections_active": "gauge"}.items():
                assert f"# TYPE {name} {kind}" in raw, name
            wait_until("Grafana readiness", lambda: read(GRAFANA + "/api/health")["database"] == "ok")
            grafana = verify_grafana()
            assert status(APP + "/api/v1/operations", METRICS) in (401, 403)
            assert set(read(APP + "/api/public/operations")) == {"eligibleRepositories", "lastSuccess"}
            assert read(APP + "/api/v1/operations", ADMIN)["schedulingEnabled"] is False
            assert read(APP + "/api/public/snapshot")["repositories"] == []
            wait_until("initial real Elasticsearch search", lambda: read(APP + "/api/demo/search")["engine"] == "elasticsearch")
            report = {"versions": {**IMAGES, "postgresql": sql("SHOW server_version")},
                      "scrape": {"authenticationVerified": True, "unauthorizedRejected": True,
                                 "metricTypesVerified": True, "scrapeIntervalSeconds": 15},
                      "grafana": grafana, "promtoolConfigAndRules": True, "incidents": incidents(app.pid)}
            (TARGET / "monitoring-verification.json").write_text(json.dumps(report, indent=2) + "\n")
            print("MONITORING " + json.dumps(report), flush=True)
    except Exception:
        for label, output in [("Spring", check / "spring.log")]:
            if output.exists():
                print(f"{label} (last lines):\n" + "\n".join(output.read_text(errors="replace").splitlines()[-18:]), flush=True)
        raise
    finally:
        receiver.shutdown()
        if app is not None and app.poll() is None:
            os.kill(app.pid, signal.SIGCONT)
            app.terminate()
            try:
                app.wait(timeout=10)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
        for container in NAMES.values():
            subprocess.run(["docker", "rm", "-f", container], capture_output=True, check=False)


if __name__ == "__main__":
    main()
