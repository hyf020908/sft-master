#!/usr/bin/env bash
set -euo pipefail
pkill -f 'com.sftmaster.SftMasterApplication' 2>/dev/null || true
pkill -f 'uvicorn sft_worker.api.app' 2>/dev/null || true
