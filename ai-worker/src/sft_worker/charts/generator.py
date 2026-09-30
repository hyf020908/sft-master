from pathlib import Path
from threading import RLock
from typing import Callable

from matplotlib.backends.backend_agg import FigureCanvasAgg
from matplotlib.figure import Figure


# Matplotlib's font/cache state is shared even when figures are separate.
_render_lock = RLock()


def _render(path: Path, draw: Callable, *, polar: bool = False):
    with _render_lock:
        figure = Figure()
        FigureCanvasAgg(figure)
        try:
            axes = figure.add_subplot(111, polar=polar)
            draw(axes)
            path.parent.mkdir(parents=True, exist_ok=True)
            figure.tight_layout()
            figure.savefig(path)
        finally:
            figure.clear()


def training_loss(metrics: list[dict], path: Path):
    def draw(axes):
        axes.plot([x["step"] for x in metrics], [x["trainLoss"] for x in metrics])
        axes.set(xlabel="Step", ylabel="Loss", title="Training Loss")
    _render(path, draw)


def score_comparison(base: dict[str, float], candidate: dict[str, float], path: Path):
    def draw(axes):
        keys = sorted(set(base) | set(candidate))
        x = range(len(keys))
        axes.bar([i-.2 for i in x], [base.get(k, 0) for k in keys], .4, label="Base")
        axes.bar([i+.2 for i in x], [candidate.get(k, 0) for k in keys], .4, label="Candidate")
        axes.set_xticks(list(x), keys, rotation=20)
        axes.legend()
        axes.set_title("Evaluation Scores")
    _render(path, draw)


def latency_distribution(base: list[float], candidate: list[float], path: Path):
    def draw(axes):
        axes.hist(base, alpha=.6, label="Base")
        axes.hist(candidate, alpha=.6, label="Candidate")
        axes.set(xlabel="Latency (ms)", title="Latency Distribution")
        axes.legend()
    _render(path, draw)


def human_preference(counts: dict[str, int], path: Path):
    def draw(axes):
        axes.bar(list(counts), list(counts.values()))
        axes.tick_params(axis="x", labelrotation=20)
        axes.set_title("Human Preference")
    _render(path, draw)


def error_categories(counts: dict[str, int], path: Path):
    def draw(axes):
        axes.bar(list(counts), list(counts.values()))
        axes.tick_params(axis="x", labelrotation=20)
        axes.set_title("Error Categories")
    _render(path, draw)


def radar(dimensions: dict[str, float], path: Path):
    import numpy as np

    def draw(axes):
        labels = list(dimensions)
        values = list(dimensions.values())
        angles = np.linspace(0, 2*np.pi, len(labels), endpoint=False).tolist()
        values += values[:1]
        angles += angles[:1]
        axes.plot(angles, values)
        axes.fill(angles, values, alpha=.2)
        axes.set_xticks(angles[:-1], labels)
        axes.set_title("Dimension Scores")
    _render(path, draw, polar=True)
