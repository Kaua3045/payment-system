
COMPOSE = docker-compose

OBSERVABILITY = docker/sandbox/observability/docker-compose.yml
REDIS = docker/sandbox/redis/docker-compose.yml
LOCAL = docker/sandbox/local/docker-compose.yml

# Tempo de espera antes de iniciar o ambiente local (segundos)
LOCAL_DELAY = 5

.PHONY: up down clean \
        up-observability up-redis up-local \
        down-observability down-redis down-local

# Sobe todos os ambientes
up:
	$(MAKE) up-observability
	$(MAKE) up-redis
	@echo "Aguardando $(LOCAL_DELAY)s antes de iniciar o ambiente local..."
	sleep $(LOCAL_DELAY)
	$(MAKE) up-local

# Derruba todos os ambientes
down:
	$(MAKE) down-local
	$(MAKE) down-redis
	$(MAKE) down-observability

# Sobe individualmente
up-observability:
	$(COMPOSE) -f $(OBSERVABILITY) up -d

up-redis:
	$(COMPOSE) -f $(REDIS) up -d

up-local:
	$(COMPOSE) -f $(LOCAL) up -d

# Derruba individualmente
down-observability:
	$(COMPOSE) -f $(OBSERVABILITY) down

down-redis:
	$(COMPOSE) -f $(REDIS) down

down-local:
	$(COMPOSE) -f $(LOCAL) down

# Down e remove volumes
reset: down
	$(MAKE) clean-volumes

# Limpeza de imagem e volume
clean:
	docker rmi -f local-app:latest || true
	docker volume rm local_postgres_data || true

# Limpeza só do volume
clean-volumes:
	docker volume rm local_postgres_data || true
	docker volume rm observability_elasticsearch-data || true
	docker volume rm observability_grafana-data || true
	docker volume rm observability_tempo-data || true
