#!/usr/bin/env bash
set -euo pipefail
API="${API:-http://localhost:8080}"
WORKER="${WORKER_API:-http://localhost:8000}"
: "${MODEL_ENDPOINT:?Set MODEL_ENDPOINT to an OpenAI-compatible base URL}"
: "${MODEL_NAME:?Set MODEL_NAME to the served model name}"
MODEL_API_KEY_ENV="${MODEL_API_KEY_ENV:-OPENAI_API_KEY}"
curl -fsS "$WORKER/health" >/dev/null
json_field(){ python3 -c 'import json,sys; print(json.load(sys.stdin)["data"][sys.argv[1]])' "$1"; }
status_field(){ python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["status"])'; }
poll_status(){
  local url="$1" expected="$2" i body status
  for i in $(seq 1 120); do
    body=$(curl -fsS "$url"); status=$(printf '%s' "$body"|status_field)
    test "$status" = "$expected" && { printf '%s' "$body"; return 0; }
    test "$status" = "FAILED" && { echo "Task failed: $body" >&2; return 1; }
    sleep 1
  done
  echo "Timed out waiting for $expected at $url" >&2; return 1
}
USER=$(curl -fsS -H 'Content-Type: application/json' -d '{"username":"smoke","displayName":"Smoke User","email":"smoke@example.com"}' "$API/api/users")
UID_VALUE=$(printf '%s' "$USER"|json_field id)
DATASET=$(curl -fsS -H "X-User-Id: $UID_VALUE" -H 'Content-Type: application/json' -d '{"name":"smoke dataset"}' "$API/api/datasets")
DATASET_ID=$(printf '%s' "$DATASET"|json_field id)
VERSION=$(curl -fsS -H "X-User-Id: $UID_VALUE" -F dataFormat=ALPACA_JSONL -F "file=@samples/datasets/alpaca_sample.jsonl" "$API/api/datasets/$DATASET_ID/versions")
VERSION_ID=$(printf '%s' "$VERSION"|json_field id)
for _ in $(seq 1 60); do
  VERSION=$(curl -fsS "$API/api/dataset-versions/$VERSION_ID")
  VALID=$(printf '%s' "$VERSION"|python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["validation_status"])')
  test "$VALID" = VALID && break
  sleep 1
done
test "$VALID" = VALID
EXPERIMENT=$(python3 - "$VERSION_ID" <<'PY' | curl -fsS -H "X-User-Id: $UID_VALUE" -H 'Content-Type: application/json' -d @- "$API/api/experiments"
import json,sys
print(json.dumps({"name":"smoke-lora","baseModel":__import__('os').environ.get('BASE_MODEL','Qwen/Qwen2.5-0.5B'),"datasetVersionId":int(sys.argv[1]),"finetuningType":"LORA",
"trainingConfig":{"learningRate":0.0002,"numTrainEpochs":1,"perDeviceTrainBatchSize":2,"gradientAccumulationSteps":2,"cutoffLen":256,
"loraRank":8,"loraAlpha":16,"loraDropout":0.05,"loraTarget":"all","quantizationBit":None,"gradientCheckpointing":True,"bf16":False,"distributedStrategy":"NONE","maxRetries":1}}))
PY
)
EXPERIMENT_ID=$(printf '%s' "$EXPERIMENT"|json_field id)
RUN=$(curl -fsS -X POST -H "X-User-Id: $UID_VALUE" -H "Idempotency-Key: smoke-$EXPERIMENT_ID" "$API/api/experiments/$EXPERIMENT_ID/training-runs")
RUN_ID=$(printf '%s' "$RUN"|json_field id)
poll_status "$API/api/training-runs/$RUN_ID" SUCCEEDED >/dev/null
MODEL_ID=$(curl -fsS "$API/api/models"|python3 -c 'import json,sys; x=json.load(sys.stdin)["data"]; assert x; print(x[0]["id"])')
deploy(){
 python3 - "$1" "$MODEL_ENDPOINT" "$MODEL_NAME" "$MODEL_API_KEY_ENV" <<'PY' | curl -fsS -H 'Content-Type: application/json' -d @- "$API/api/models/$MODEL_ID/deploy"
import json,sys
print(json.dumps({"deploymentName":sys.argv[1],"backendType":"EXTERNAL_OPENAI_COMPATIBLE","config":{"baseUrl":sys.argv[2],"modelName":sys.argv[3],"apiKeyEnv":sys.argv[4]}}))
PY
}
BASE=$(deploy smoke-base); BASE_ID=$(printf '%s' "$BASE"|json_field id)
CANDIDATE=$(deploy smoke-candidate); CANDIDATE_ID=$(printf '%s' "$CANDIDATE"|json_field id)
poll_status "$API/api/deployments/$BASE_ID" RUNNING >/dev/null
poll_status "$API/api/deployments/$CANDIDATE_ID" RUNNING >/dev/null
CONVERSATION=$(curl -fsS -H "X-User-Id: $UID_VALUE" -H 'Content-Type: application/json' -d "{\"deploymentId\":$CANDIDATE_ID,\"title\":\"smoke\"}" "$API/api/conversations")
CONVERSATION_ID=$(printf '%s' "$CONVERSATION"|json_field id)
curl -fsS -H "X-User-Id: $UID_VALUE" -H 'Content-Type: application/json' -d '{"content":"hello"}' "$API/api/conversations/$CONVERSATION_ID/messages" >/dev/null
test "$(curl -fsS "$API/api/conversations/$CONVERSATION_ID/messages"|python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"]))')" -ge 2
EVAL=$(curl -fsS -H "X-User-Id: $UID_VALUE" -H 'Content-Type: application/json' -d "{\"name\":\"smoke-eval\",\"baseDeploymentId\":$BASE_ID,\"candidateDeploymentId\":$CANDIDATE_ID,\"datasetVersionId\":$VERSION_ID,\"config\":{}}" "$API/api/evaluations")
EVAL_ID=$(printf '%s' "$EVAL"|json_field id)
poll_status "$API/api/evaluations/$EVAL_ID" SUCCEEDED >/dev/null
SAMPLES=$(curl -fsS "$API/api/evaluations/$EVAL_ID/samples")
SAMPLE_ID=$(printf '%s' "$SAMPLES"|python3 -c 'import json,sys; x=json.load(sys.stdin)["data"]; assert x; print(x[0]["id"])')
curl -fsS "$API/api/evaluations/$EVAL_ID/report" >/dev/null
curl -fsS -H 'Content-Type: application/json' -d '{"preference":"CANDIDATE","score":5,"comment":"smoke"}' "$API/api/evaluations/$EVAL_ID/samples/$SAMPLE_ID/human-review" >/dev/null
curl -fsS "$API/api/evaluations/$EVAL_ID" >/dev/null
curl -fsS "$API/api/dataset-versions/$VERSION_ID/preview" | python3 -c 'import json,sys; rows=json.load(sys.stdin)["data"]; assert rows and rows[0]["normalized"]["instruction"]'
curl -fsS "$API/api/training-runs/$RUN_ID/compare/$RUN_ID" | python3 -c 'import json,sys; runs=json.load(sys.stdin)["data"]; assert len(runs)==2 and "datasetSha256" in json.loads(runs[0]["attempts"][0]["config_json"])'
curl -fsS "$API/api/evaluations/$EVAL_ID/compare/$EVAL_ID" | python3 -c 'import json,sys; rows=json.load(sys.stdin)["data"]; assert rows and all(x["previous"]==x["current"] for x in rows)'
curl -fsS -X POST "$API/api/evaluations/$EVAL_ID/samples/$SAMPLE_ID/regression" >/dev/null
curl -fsS "$API/api/evaluations/$EVAL_ID/export/regression" | python3 -c 'import json,sys; assert json.loads(next(sys.stdin))["messages"]'
echo "Full smoke flow succeeded: run=$RUN_ID model=$MODEL_ID conversation=$CONVERSATION_ID evaluation=$EVAL_ID"
