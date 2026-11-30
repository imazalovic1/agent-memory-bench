---
name: local-db
description: Port and container of the local benchmark Postgres
metadata:
  type: project
---
The local benchmark database is the `memorybench-pg` container (pgvector/pgvector:pg17) on port 5433.

**Why:** port 5432 is taken by another project's Postgres (`wsdp-postgresql-1`).

**How to apply:** use `DB_URL=jdbc:postgresql://localhost:5433/memorybench` for local runs.
