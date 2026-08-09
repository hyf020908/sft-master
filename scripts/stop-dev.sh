#!/usr/bin/env bash
set -euo pipefail
pkill -f 'com.sftmaster.SftMasterApplication' 2>/dev/null || true
pkill -f 'python -m sft_worker.main' 2>/dev/null || true
