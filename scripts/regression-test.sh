#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
.venv/bin/python -m pytest ai-worker/tests/test_regression.py -q
cd backend-java
mvn -q -Dtest=WorkflowRegressionTest test
