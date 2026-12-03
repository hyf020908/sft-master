#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
case "${SFT_STORAGE_ROOT:-./storage}" in
  /*) ;;
  *) export SFT_STORAGE_ROOT="$ROOT/${SFT_STORAGE_ROOT:-storage}" ;;
esac
test -x .venv/bin/uvicorn || { echo "Run make install first"; exit 1; }
(cd backend-java && mvn spring-boot:run) &
PYTHONPATH=ai-worker/src .venv/bin/python -m sft_worker.main &
echo "Started the Java control plane and Python worker/API."
