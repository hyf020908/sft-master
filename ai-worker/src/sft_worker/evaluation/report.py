from pathlib import Path
import json
from .metrics import exact_match, json_validity, rouge_l, length_ratio, percentile
from ..charts.generator import score_comparison, latency_distribution


def build_report(samples: list[dict], output: Path, config: dict | None = None) -> dict:
    output.mkdir(parents=True, exist_ok=True); charts = output / "charts"; charts.mkdir(exist_ok=True)
    rows = []
    for i, sample in enumerate(samples):
        reference, base, candidate = sample.get("reference", ""), sample["baseAnswer"], sample["candidateAnswer"]
        rows.append({"sampleIndex": i, "inputText": sample.get("input", ""), "referenceAnswer": reference,
                     "baseAnswer": base, "candidateAnswer": candidate,
                     "latencyMetrics": {"baseLatencyMs": sample.get("baseLatencyMs", 0), "candidateLatencyMs": sample.get("candidateLatencyMs", 0)},
                     "automaticMetrics": {
            "base": {"exactMatch": exact_match(base, reference), "rougeL": rouge_l(base, reference),
                     "jsonValidity": json_validity(base), "lengthRatio": length_ratio(base, reference)},
            "candidate": {"exactMatch": exact_match(candidate, reference), "rougeL": rouge_l(candidate, reference),
                          "jsonValidity": json_validity(candidate), "lengthRatio": length_ratio(candidate, reference)}}})
    names = ["exactMatch", "rougeL", "jsonValidity"]
    base_avg = {n: sum(x["automaticMetrics"]["base"][n] for x in rows)/len(rows) for n in names}
    cand_avg = {n: sum(x["automaticMetrics"]["candidate"][n] for x in rows)/len(rows) for n in names}
    base_lat = [float(s.get("baseLatencyMs", 0)) for s in samples]
    cand_lat = [float(s.get("candidateLatencyMs", 0)) for s in samples]
    score_comparison(base_avg, cand_avg, charts / "evaluation_score_comparison.png")
    latency_distribution(base_lat, cand_lat, charts / "latency_distribution.png")
    summary = {"sampleCount": len(samples), "automaticMetrics": {"base": base_avg, "candidate": cand_avg},
               "performance": {"base": {"averageMs": sum(base_lat)/len(base_lat), "p95Ms": percentile(base_lat, .95)},
                               "candidate": {"averageMs": sum(cand_lat)/len(cand_lat), "p95Ms": percentile(cand_lat, .95)}}}
    report = {"config": config or {}, "summary": summary, "samples": rows,
              "charts": [str(charts / "evaluation_score_comparison.png"), str(charts / "latency_distribution.png")]}
    (output / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    (output / "summary.md").write_text(
        f"# Evaluation Summary\n\nSamples: {len(samples)}\n\n## Automatic metrics\n\n{json.dumps(summary, indent=2)}\n",
        encoding="utf-8")
    return report
