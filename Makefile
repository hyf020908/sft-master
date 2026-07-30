.PHONY: install test test-java test-python integration-test up down logs smoke clean clean-all
install:
	python3 -m venv .venv
	.venv/bin/pip install -e 'ai-worker[test]'
test: test-java test-python
test-java:
	cd backend-java && mvn test
test-python:
	.venv/bin/python -m pytest ai-worker/tests
integration-test:
	cd backend-java && mvn verify -Pintegration
up:
	docker compose -f deploy/docker-compose.yml up -d --build
down:
	docker compose -f deploy/docker-compose.yml down
logs:
	docker compose -f deploy/docker-compose.yml logs -f
smoke:
	bash scripts/e2e-smoke.sh
clean:
	find . -type d \( -name __pycache__ -o -name .pytest_cache -o -name target -o -name node_modules -o -name '*.egg-info' \) -prune -exec rm -rf {} +
	find . -type f \( -name '*.pyc' -o -name '*.pyo' -o -name .coverage \) -delete
clean-all: clean
	find storage -mindepth 2 -type f ! -name .gitkeep -delete
