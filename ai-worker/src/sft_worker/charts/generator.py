from pathlib import Path
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def _save(path: Path):
    path.parent.mkdir(parents=True, exist_ok=True); plt.tight_layout(); plt.savefig(path); plt.close()


def training_loss(metrics: list[dict], path: Path):
    plt.figure(); plt.plot([x["step"] for x in metrics], [x["trainLoss"] for x in metrics])
    plt.xlabel("Step"); plt.ylabel("Loss"); plt.title("Training Loss"); _save(path)


def score_comparison(base: dict[str, float], candidate: dict[str, float], path: Path):
    keys = sorted(set(base) | set(candidate)); x = range(len(keys))
    plt.figure(); plt.bar([i-.2 for i in x], [base.get(k, 0) for k in keys], .4, label="Base")
    plt.bar([i+.2 for i in x], [candidate.get(k, 0) for k in keys], .4, label="Candidate")
    plt.xticks(list(x), keys, rotation=20); plt.legend(); plt.title("Evaluation Scores"); _save(path)


def latency_distribution(base: list[float], candidate: list[float], path: Path):
    plt.figure(); plt.hist(base, alpha=.6, label="Base"); plt.hist(candidate, alpha=.6, label="Candidate")
    plt.xlabel("Latency (ms)"); plt.legend(); plt.title("Latency Distribution"); _save(path)


def human_preference(counts: dict[str, int], path: Path):
    plt.figure(); plt.bar(list(counts), list(counts.values())); plt.xticks(rotation=20)
    plt.title("Human Preference"); _save(path)


def error_categories(counts: dict[str, int], path: Path):
    plt.figure(); plt.bar(list(counts), list(counts.values())); plt.xticks(rotation=20)
    plt.title("Error Categories"); _save(path)


def radar(dimensions: dict[str, float], path: Path):
    import numpy as np
    labels = list(dimensions); values = list(dimensions.values())
    angles = np.linspace(0, 2*np.pi, len(labels), endpoint=False).tolist()
    values += values[:1]; angles += angles[:1]
    fig = plt.figure(); ax = fig.add_subplot(111, polar=True)
    ax.plot(angles, values); ax.fill(angles, values, alpha=.2); ax.set_xticks(angles[:-1], labels)
    ax.set_title("Dimension Scores"); _save(path)
