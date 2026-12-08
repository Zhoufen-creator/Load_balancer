#!/usr/bin/env bash
# Stop every demo process (backends + load balancer).
cd "$(dirname "$0")/.."
for f in logs/*.pid; do
  [ -f "$f" ] || continue
  pid=$(cat "$f")
  kill "$pid" 2>/dev/null && echo "stopped $(basename "$f" .pid) (pid $pid)"
  rm -f "$f"
done
# also catch backends started by hand with scripts/backend.sh
pkill -f 'backend/target/backend.jar' 2>/dev/null || true
pkill -f 'balancer/target/balancer.jar' 2>/dev/null || true
echo "Stopped."
