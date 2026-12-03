# PostgreSQL 17 with PostGIS and pgvector (decision B05, docs/decisions/0001-m01-readiness-decisions.md).
# Base: official postgres image on Debian trixie; extensions come from the Debian repository.
# To change the major version, update this file, docker-compose.yml and the image tag used in tests together.
FROM postgres:17-trixie

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        postgresql-17-postgis-3 \
        postgresql-17-pgvector \
    && rm -rf /var/lib/apt/lists/*
