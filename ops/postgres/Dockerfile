# PostgreSQL 15 + PostGIS (driver positions, V28) + pgvector (embeddings for Spring AI, V30).
# Built on the same image as before, so the existing oip-postgres-data volume keeps working.
# The base image compiles PostgreSQL itself (not Alpine's package), so pgvector is built from source
# against it. with_llvm=no skips the optional JIT bitcode, which would need a matching clang.
FROM postgis/postgis:15-3.5-alpine

ARG PGVECTOR_VERSION=v0.8.7

RUN apk add --no-cache --virtual .pgvector-build git build-base \
 && git clone --depth 1 --branch "${PGVECTOR_VERSION}" https://github.com/pgvector/pgvector.git /tmp/pgvector \
 && make -C /tmp/pgvector with_llvm=no OPTFLAGS="" \
 && make -C /tmp/pgvector with_llvm=no install \
 && rm -rf /tmp/pgvector \
 && apk del .pgvector-build
