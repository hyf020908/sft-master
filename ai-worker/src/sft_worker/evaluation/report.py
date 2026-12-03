from pathlib import Path
import json
from .metrics import exact_match, json_validity, keyword_coverage, rouge_l, length_ratio, percentile, structured_json_metrics
from ..charts.generator import score_comparison, latency_distribution


def build_report(samples: list[dict], output: Path, config: dict | None = None) -> dict:
    if not samples:
        raise ValueError("evaluation requires at least one sample")
    output.mkdir(parents=True, exist_ok=True)
    charts = output / "charts"
    charts.mkdir(exist_ok=True)
    config = config or {}
    rows = []
    for i, sample in enumerate(samples):
        reference, base, candidate = sample.get("reference", ""), sample["baseAnswer"], sample["candidateAnswer"]
        rows.append({"sampleIndex": i, "inputText": sample.get("input", ""), "referenceAnswer": reference,
                     "baseAnswer": base, "candidateAnswer": candidate,
                     "judgeResult": sample.get("judgeResult"),
                     "latencyMetrics": {"baseLatencyMs": sample.get("baseLatencyMs", 0), "candidateLatencyMs": sample.get("candidateLatencyMs", 0)},
                     "automaticMetrics": {"sampleId": sample.get("sampleId"), "messages": sample.get("messages"),
                                          "tag": sample.get("tag", "default"), "base": _metrics(base, reference, config),
                                          "candidate": _metrics(candidate, reference, config)}})
    names = ["exactMatch", "rougeL", "jsonValidity", "keywordCoverage"]
    base_avg = {n: sum(x["automaticMetrics"]["base"][n] for x in rows)/len(rows) for n in names}
    cand_avg = {n: sum(x["automaticMetrics"]["candidate"][n] for x in rows)/len(rows) for n in names}
    base_lat = [float(s.get("baseLatencyMs", 0)) for s in samples]
    cand_lat = [float(s.get("candidateLatencyMs", 0)) for s in samples]
    score_comparison(base_avg, cand_avg, charts / "evaluation_score_comparison.png")
    latency_distribution(base_lat, cand_lat, charts / "latency_distribution.png")
    summary = {"sampleCount": len(samples), "automaticMetrics": {"base": base_avg, "candidate": cand_avg},
               "performance": {"base": {"averageMs": sum(base_lat)/len(base_lat), "p95Ms": percentile(base_lat, .95)},
                               "candidate": {"averageMs": sum(cand_lat)/len(cand_lat), "p95Ms": percentile(cand_lat, .95)}}}
    by_tag = {}
    for row in rows:
        metrics = row["automaticMetrics"]
        delta = metrics["candidate"]["exactMatch"] - metrics["base"]["exactMatch"]
        direction = "improved" if delta > 0 else "regressed" if delta < 0 else "unchanged"
        metrics["exactMatchChange"] = direction
        counts = by_tag.setdefault(metrics["tag"], {"improved": 0, "unchanged": 0, "regressed": 0})
        counts[direction] += 1
    summary["exactMatchChangeByTag"] = by_tag
    report = {"config": config, "summary": summary, "samples": rows,
              "charts": [str(charts / "evaluation_score_comparison.png"), str(charts / "latency_distribution.png")]}
    (output / "report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    (output / "summary.md").write_text(
        f"# Evaluation Summary\n\nSamples: {len(samples)}\n\n## Automatic metrics\n\n{json.dumps(summary, indent=2)}\n",
        encoding="utf-8")
    return report


def _metrics(answer: str, reference: str, config: dict) -> dict:
    value = {"exactMatch": exact_match(answer, reference), "rougeL": rouge_l(answer, reference),
             "jsonValidity": json_validity(answer), "lengthRatio": length_ratio(answer, reference),
             "keywordCoverage": keyword_coverage(answer, list(config.get("keywords", [])))}
    value.update(structured_json_metrics(answer, reference or None, list(config.get("requiredFields", []))))
    return value
