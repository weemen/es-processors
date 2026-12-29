# Makefile for managing Redis, PostgreSQL and the application

REDIS_IMAGE_NAME = es-processors-sagas-redis-server
REDIS_CONTAINER_NAME = redis-recovery
REDIS_PORT = 6379
REDIS_USER = es-processors-sagas
REDIS_PASSWORD = es-processors-sagas

POSTGRES_IMAGE = postgres:16
POSTGRES_CONTAINER_NAME = postgres-recovery
POSTGRES_PORT = 5432
POSTGRES_USER = es-processors-sagas
POSTGRES_PASSWORD = es-processors-sagas
POSTGRES_DB = es-processors-sagas

.PHONY: redis-build redis-start redis-stop redis-status postgres-start postgres-stop postgres-status docker-build docker-run docker-stop docker-status

redis-stop:
	docker stop $(REDIS_CONTAINER_NAME) || true
	docker rm $(REDIS_CONTAINER_NAME) || true

redis-status:
	docker ps -f name=$(REDIS_CONTAINER_NAME)

redis-build:
	docker build -t $(REDIS_IMAGE_NAME) .

redis-start:
	docker run --name $(REDIS_CONTAINER_NAME) -p $(REDIS_PORT):6379 -d $(REDIS_IMAGE_NAME) redis-server --user $(REDIS_USER) on ">"$(REDIS_PASSWORD) "~*" "+@all"

postgres-stop:
	docker stop $(POSTGRES_CONTAINER_NAME) || true
	docker rm $(POSTGRES_CONTAINER_NAME) || true

postgres-status:
	docker ps -f name=$(POSTGRES_CONTAINER_NAME)

postgres-start:
	docker run --name $(POSTGRES_CONTAINER_NAME) -p $(POSTGRES_PORT):5432 -e POSTGRES_USER=$(POSTGRES_USER) -e POSTGRES_PASSWORD=$(POSTGRES_PASSWORD) -e POSTGRES_DB=$(POSTGRES_DB) -d $(POSTGRES_IMAGE)
