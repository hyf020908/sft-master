#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
test -x .venv/bin/uvicorn || { echo "Run make install first"; exit 1; }
(cd backend-java && mvn spring-boot:run) &
.venv/bin/uvicorn sft_worker.api.app:app --app-dir ai-worker/src --host 0.0.0.0 --port 8000 &
echo "Started backend and mock API; run the Redis worker separately with sft_worker.main.worker when needed."
