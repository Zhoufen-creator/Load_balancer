#!/usr/bin/env bash
# Start one experiment scenario in the background (EXPERIMENTS.md section 3): backends A, B, C with the scenario's
# --cpu-work-ms / --delay-ms / --max-concurrent flags, and the load balancer with config/lb-experiment.json.
# Stops any running demo/experiment processes first. Logs and PIDs go to logs/.
# Usage: ./scripts/start-experiment.sh S1|S2|S3 [--no-build]
set -euo pipefail
cd "$(dirname "$0")/.."
scenario=${1:?usage: start-experiment.sh S1|S2|S3 [--no-build]}
case "$scenario" in S1|S2|S3) ;; *) echo "unknown scenario '$scenario' (use S1, S2 or S3)" >&2; exit 2 ;; esac
nobuild=${2:-}

if [ "$nobuild" != "--no-build" ] && { [ ! -f backend/target/backend.jar ] || [ ! -f balancer/target/balancer.jar ] || [ ! -f loadgen/target/loadgen.jar ]; }; then
  echo "Building jars (mvn -q package -DskipTests)..."
  if command -v mvn >/dev/null; then mvn -q package -DskipTests; else ./mvnw -q package -DskipTests; fi
fi
mkdir -p logs

# stop whatever is running, then wait until the ports are free
./scripts/stop-demo.sh >/dev/null 2>&1 || true
port_busy() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
for _ in $(seq 1 40); do
  busy=""
  for p in 8080 8081 9001 9002 9003; do port_busy "$p" && busy="$busy $p"; done
  [ -z "$busy" ] && break
  sleep 0.25
done
if [ -n "$busy" ]; then echo "Ports still in use:$busy" >&2; exit 1; fi

# scenario table (EXPERIMENTS section 3); S3 starts like S1, the slowdown is injected by loadgen
start_backend() { # id port cpu delay max
  nohup java -jar backend/target/backend.jar --id "$1" --port "$2" --cpu-work-ms "$3" --delay-ms "$4" --max-concurrent "$5" \
    > "logs/backend-$1.out" 2> "logs/backend-$1.err" &
  echo $! > "logs/backend-$1.pid"
  echo "backend $1  port $2  cpu-work $3  delay $4  max-concurrent $5"
}
start_backend A 9001 2 20 8
start_backend B 9002 2 20 8
if [ "$scenario" = "S2" ]; then start_backend C 9003 6 20 4; else start_backend C 9003 2 20 8; fi
sleep 0.8
nohup java -jar balancer/target/balancer.jar --config config/lb-experiment.json > logs/balancer.out 2> logs/balancer.err &
echo $! > logs/balancer.pid
echo "balancer     ports 8080 / 8081  config config/lb-experiment.json"

# wait until all three backends are UP and the LB has polled their /metrics
ready=0
for _ in $(seq 1 120); do
  sleep 0.25
  snap=$(curl -s -m 1 http://127.0.0.1:8081/api/snapshot || true)
  [ -n "$snap" ] || continue
  up=$(printf '%s' "$snap" | grep -o '"status":"UP"' | wc -l)
  age=$(printf '%s' "$snap" | grep -o '"ageMs":[0-9]' | wc -l)
  if [ "$up" -ge 3 ] && [ "$age" -ge 3 ]; then ready=1; break; fi
done
if [ "$ready" -ne 1 ]; then
  echo "Scenario $scenario did not become ready (3 backends UP with metrics). Check logs/." >&2
  ./scripts/stop-demo.sh >/dev/null 2>&1 || true
  exit 1
fi
echo "Scenario $scenario is up. Stop with ./scripts/stop-demo.sh"
