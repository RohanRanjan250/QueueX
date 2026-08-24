.PHONY: up down test build bench logs

up:
	docker compose up -d --build

down:
	docker compose down

# Backend tests in a JDK 21 container (Testcontainers starts Postgres and Redis).
test:
	docker run --rm -v "$(CURDIR)/backend":/src -w /src -v queuex-m2:/root/.m2 \
	  -v /var/run/docker.sock:/var/run/docker.sock \
	  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
	  -e TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
	  maven:3.9-eclipse-temurin-21 mvn -B test

build:
	cd frontend && npm ci && npm run build

bench:
	loadtest/bench_all.sh

logs:
	docker compose logs -f app1 app2
