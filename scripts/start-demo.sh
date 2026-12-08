#!/usr/bin/env bash
# Start backends A, B, C (ports 9001-9003, --max-concurrent 8) and the load balancer in the background.
# Logs and PIDs go to logs/. Usage: ./scripts/start-demo.sh [config/lb-demo.json]
set -euo pipefail
cd "$(dirname "$0")/.."
config=${1:-config/lb-demo.json}
mkdir -p logs

if [ ! -f backend/target/backend.jar ] || [ ! -f balancer/target/balancer.jar ] || [ ! -f loadgen/target/loadgen.jar ]; then
  echo "Building jars (mvn -q package -DskipTests)..."
  if command -v mvn >/dev/null; then mvn -q package -DskipTests; else ./mvnw -q package -DskipTests; fi
fi

for id in A B C; do
  port=$((9000 + $(printf '%d' "'$id") - 64))
  nohup java -jar backend/target/backend.jar --id "$id" --port "$port" --max-concurrent 8 > "logs/backend-$id.out" 2>&1 &
  echo $! > "logs/backend-$id.pid"
  echo "backend $id  pid $(cat logs/backend-$id.pid)  port $port"
done
sleep 0.8
nohup java -jar balancer/target/balancer.jar --config "$config" > logs/balancer.out 2>&1 &
echo $! > logs/balancer.pid
echo "balancer   pid $(cat logs/balancer.pid)  ports 8080/8081"

for _ in $(seq 1 40); do
  if curl -s -o /dev/null http://127.0.0.1:8081/api/snapshot; then break; fi
  sleep 0.25
done
lan=$( (hostname -I 2>/dev/null || ipconfig getifaddr en0 2>/dev/null || echo "<LAN-IP>") | awk '{print $1}')
cat <<MSG

Demo is up.
  Dashboard : http://127.0.0.1:8081
  Demo page : http://127.0.0.1:8080/   (LAN: http://$lan:8080/)
  Kill a backend : kill \$(cat logs/backend-B.pid)     (or run it in a terminal: ./scripts/backend.sh B, then Ctrl+C)
  Restart it     : ./scripts/backend.sh B
  Stop everything: ./scripts/stop-demo.sh
MSG
