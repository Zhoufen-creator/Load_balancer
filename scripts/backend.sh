#!/usr/bin/env bash
# Start one demo backend in the foreground (Ctrl+C = "kill the server").
# Usage: ./scripts/backend.sh B [max-concurrent=8] [delay-ms=0]
set -euo pipefail
cd "$(dirname "$0")/.."
id=$(echo "${1:?usage: backend.sh <A|B|C|D>}" | tr '[:lower:]' '[:upper:]')
maxc=${2:-8}
delay=${3:-0}
port=$((9000 + $(printf '%d' "'$id") - 64))
jar=backend/target/backend.jar
[ -f "$jar" ] || { echo "backend.jar not found - build first: mvn -q package -DskipTests" >&2; exit 1; }
echo "Backend $id on port $port (max-concurrent $maxc). Press Ctrl+C to stop it."
exec java -jar "$jar" --id "$id" --port "$port" --max-concurrent "$maxc" --delay-ms "$delay"
