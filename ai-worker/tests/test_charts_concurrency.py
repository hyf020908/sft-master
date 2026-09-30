from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

from sft_worker.charts import generator


def test_parallel_charts_match_independent_serial_results(tmp_path):
    jobs = [
        (generator.training_loss, ([{"step": 1, "trainLoss": 2.0}, {"step": 9, "trainLoss": 0.2}],)),
        (generator.score_comparison, ({"match": 0.1, "rouge": 0.4}, {"match": 0.8, "rouge": 0.9})),
        (generator.latency_distribution, ([1, 3, 5, 9], [20, 30, 50, 100])),
        (generator.human_preference, ({"base": 3, "candidate": 7},)),
        (generator.error_categories, ({"timeout": 2, "invalid": 8},)),
        (generator.radar, ({"accuracy": 0.9, "speed": 0.2, "format": 0.5},)),
    ]
    expected = []
    for index, (function, args) in enumerate(jobs):
        path = tmp_path / "serial" / f"{index}.png"
        function(*args, path)
        expected.append(path.read_bytes())

    start = Barrier(len(jobs))

    def render(index):
        function, args = jobs[index]
        path = tmp_path / "parallel" / f"{index}.png"
        start.wait(timeout=10)
        function(*args, path)
        return path.read_bytes()

    with ThreadPoolExecutor(max_workers=len(jobs)) as threads:
        actual = list(threads.map(render, range(len(jobs))))
    assert actual == expected
