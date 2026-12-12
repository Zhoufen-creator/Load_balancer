#!/usr/bin/env bash
# Run the whole experiment suite S1 -> S2 -> S3 -> S4 (EXPERIMENTS.md sections 4 and 5), restarting the backends
# between scenarios, then `loadgen recommend` on the result folder reports/experiments/<yyyyMMdd-HHmm>/.
# Always stops every process at the end (also on error). Defaults = EXPERIMENTS section 4 (about 15 minutes).
# Usage: ./scripts/run-experiments.sh [--requests 3000] [--repeats 3] [--duration-s 30] [--midrun-s 10]
#                                     [--warmup-requests 200] [--pause-s 5] [--no-build]
# Quick trial: --requests 200 --repeats 2 --duration-s 12 --warmup-requests 20 --pause-s 1
set -euo pipefail
cd "$(dirname "$0")/.."

requests=3000; repeats=3; duration=30; midrun=10; warmup=200; pause=5; nobuild=""
while [ $# -gt 0 ]; do
  case "$1" in
    --requests) requests=$2; shift 2 ;;
    --repeats) repeats=$2; shift 2 ;;
    --duration-s) duration=$2; shift 2 ;;
    --midrun-s) midrun=$2; shift 2 ;;
    --warmup-requests) warmup=$2; shift 2 ;;
    --pause-s) pause=$2; shift 2 ;;
    --no-build) nobuild=--no-build; shift ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
[ "$repeats" -ge 2 ] || { echo "--repeats must be >= 2 (loadgen recommend needs it)" >&2; exit 2; }
if [ "$midrun" -ge "$duration" ]; then midrun=$(( duration / 3 )); [ "$midrun" -ge 1 ] || midrun=1; fi

jar=loadgen/target/loadgen.jar
url=http://127.0.0.1:8080/api/info
admin=ws://127.0.0.1:8081/ws/admin
algos=ROUND_ROBIN,LEAST_ACTIVE_REQUESTS,DYNAMIC_WEIGHTED_SCORING
out=reports/experiments/$(date +%Y%m%d-%H%M)

cleanup() { ./scripts/stop-demo.sh >/dev/null 2>&1 || true; }
trap cleanup EXIT

start_scenario() { ./scripts/start-experiment.sh "$1" $nobuild; }
# experiment <scenario> <label> <algorithms> [extra loadgen args...]
experiment() {
  local s=$1 label=$2 algs=$3; shift 3
  java -jar "$jar" experiment --scenario "$s" --label "$label" --url "$url" --admin "$admin" \
    --algorithms "$algs" --concurrency 16 --repeats "$repeats" \
    --warmup-requests "$warmup" --pause-s "$pause" --out "$out" "$@"
}

if [ -z "$nobuild" ] && [ ! -f "$jar" ]; then
  echo "Building jars (mvn -q package -DskipTests)..."
  if command -v mvn >/dev/null; then mvn -q package -DskipTests; else ./mvnw -q package -DskipTests; fi
fi
mkdir -p "$out"
echo "Results folder: $out"

# S1 and S2: fixed number of requests, main label
for s in S1 S2; do
  echo "=== $s ==="
  start_scenario "$s"
  experiment "$s" main "$algos" --requests "$requests"
done

# S3: fixed duration, B slows down (delay 200) $midrun seconds into each run, restored (20) after each run
echo "=== S3 ==="
start_scenario S3
experiment S3 main "$algos" --duration-s "$duration" \
  --midrun "${midrun}:http://127.0.0.1:9002/admin/delay?ms=200" \
  --after-run "http://127.0.0.1:9002/admin/delay?ms=20"

# S4: DWS sensitivity on the S2 configuration (EXPERIMENTS section 5): label|weights cpu,mem,load,latency|selection
echo "=== S4 (on S2) ==="
start_scenario S2
for v in "V0-baseline|0.35,0.15,0.30,0.20|P2C" \
         "V1-best|0.35,0.15,0.30,0.20|BEST" \
         "V2-no-mem|0.41,0,0.35,0.24|P2C" \
         "V3-cpu-only|1,0,0,0|P2C" \
         "V4-load-only|0,0,1,0|P2C" \
         "V5-latency-only|0,0,0,1|P2C"; do
  IFS='|' read -r label weights selection <<< "$v"
  experiment S4 "$label" DYNAMIC_WEIGHTED_SCORING --requests "$requests" --weights "$weights" --selection "$selection"
done

echo "=== recommend ==="
java -jar "$jar" recommend --in "$out"
echo "Done. Results in $out"
