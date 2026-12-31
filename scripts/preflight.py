"""Sample Docker preflights. Run from repo root with the local port override and built Loadgen."""
import argparse
import csv
import json
import re
import subprocess
import time
from pathlib import Path
from urllib.request import urlopen

parser = argparse.ArgumentParser()
parser.add_argument("case", choices=["default", "4", "10", "failover"])
parser.add_argument("--out", type=Path, required=True)
args = parser.parse_args()
args.out.mkdir(exist_ok=True, parents=True)
failover = args.case == "failover"
node = "B" if failover else "C"


def snapshot():
    with urlopen("http://127.0.0.1:8081/api/snapshot", timeout=3) as response:
        return json.load(response)


def backend(s):
    return next(b for b in s["backends"] if b["id"] == node)


def ready():
    for _ in range(45):
        s = snapshot()
        if all(b["status"] == "UP" and (b["metrics"]["ageMs"] or 0) < 2000 and
               b["metrics"].get("jvmStartMs") for b in s["backends"]):
            return s
        time.sleep(1)
    raise RuntimeError("Backends not ready")


def run(task, duration):
    s = ready()
    if not failover:
        assert not s["scoring"]["memoryGuardEnabled"]
        assert all(b["metrics"]["imageMaxConcurrent"] == 3 for b in s["backends"])
    if failover:
        # Refuse to stop a container from a different Compose service.
        labels = subprocess.check_output(["docker", "inspect", "--format", "{{json .Config.Labels}}",
                                          "ltm-backend-b"], text=True)
        if json.loads(labels).get("com.docker.compose.service") != "backend-b":
            raise RuntimeError("Unexpected backend B container")
    prefix = args.out / (args.case + "-" + task)
    cmd = ["java", "-Duser.language=en", "-Duser.country=US", "-jar", "loadgen/target/loadgen.jar",
           "http", "--url", "http://127.0.0.1:" + ("18880" if failover else "9003"),
           "--task", task, "--mode", "heavy", "--duration-s", str(duration),
           "--concurrency", "16", "--timeout-ms", "30000"]
    times = {}
    rows = []
    killed = False
    with prefix.with_suffix(".txt").open("w") as log:
        print(" ".join(cmd), file=log, flush=True)
        proc = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT)
        try:
            # Synchronize the fault timeline to the start of the measured phase.
            while "Running " not in prefix.with_suffix(".txt").read_text() and proc.poll() is None:
                time.sleep(.02)
            if proc.poll() is not None:
                raise RuntimeError("Loadgen exited before measurement")
            start = time.monotonic()
            while True:
                t = time.monotonic() - start
                if failover and t >= 15 and "kill" not in times:
                    times["kill"] = t
                    killed = True
                    subprocess.run(["docker", "kill", "ltm-backend-b"], check=True, timeout=12)
                if killed and t >= 35:
                    times["start"] = t
                    subprocess.run(["docker", "start", "ltm-backend-b"], check=True, timeout=12)
                    killed = False
                s = snapshot()
                b = backend(s)
                m = b["metrics"]
                if failover and "kill" in times and b["status"] == "DOWN":
                    times.setdefault("down", time.monotonic() - start)
                if "start" in times and b["status"] == "UP":
                    times.setdefault("up", time.monotonic() - start)
                rows.append(dict(seconds=round(time.monotonic()-start, 3), utc=s["ts"], status=b["status"],
                                 lbCpu=s["lb"]["cpu"], lbHeapBytes=s["lb"]["memUsedBytes"],
                                 memoryGuardEnabled=s["scoring"]["memoryGuardEnabled"],
                                 **m, **s["totals"], **{x["id"]+"Requests": x["totalRequests"] for x in s["backends"]}))
                if proc.poll() is not None:
                    break
                time.sleep(.25)
            if proc.returncode:
                raise RuntimeError("Loadgen failed")
        finally:
            if killed:
                subprocess.run(["docker", "start", "ltm-backend-b"], check=True)
            if proc.poll() is None:
                proc.terminate()
                proc.wait()
    with prefix.with_suffix(".csv").open("w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
    text = prefix.with_suffix(".txt").read_text()
    summary = dict(task=task, parallelism=args.case, events=times,
                   p95Ms=float(re.search(r"Latency ms: .*p95=([\d.]+)", text)[1]),
                   requests=int(re.search(r"Requests: (\d+)", text)[1]),
                   failed=int(re.search(r"failed: (\d+)", text)[1]))
    for k in ("staleTransitions", "staleDurationMs", "downTransitions", "downDurationMs",
              "healthTimeouts", "metricsTimeouts", "memoryGuardExclusions", "retries", "retrySuccesses",
              "retryFailures", "connectTimeouts", "readTimeouts"):
        summary[k] = rows[-1][k] - rows[0][k]
    for k in ("gcCount", "gcTimeMs"):
        summary[k] = sum(b[k]-a[k] for a,b in zip(rows,rows[1:]) if a["jvmStartMs"] == b["jvmStartMs"])
    if failover and set(times) != {"kill", "down", "start", "up"}:
        raise RuntimeError(f"Incomplete failover timeline: {times}")
    prefix.with_suffix(".json").write_text(json.dumps(summary, indent=2))
    print(summary, flush=True)


if failover:
    run("info", 60)
    ready()
else:
    run("prime", 20)
    time.sleep(7)
    run("resize", 30)
    ready()
