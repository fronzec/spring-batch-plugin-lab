# Example Batch Service

A **learning and experimentation project** for Spring Batch and Spring Framework features. This
repository serves as a reference implementation showcasing different approaches to solve common
batch processing challenges.

## Project Philosophy

This project intentionally demonstrates **multiple ways to implement similar functionality**. You
may find:

- Different pagination strategies (offset-based vs keyset pagination)
- Various reader/writer implementations (JDBC vs JPA)
- Multiple configuration approaches (Java config, annotations)
- Different error handling patterns
- Various testing strategies

This diversity is by design - it provides an easy reference for how to implement things in different
ways with Spring and Spring Batch.

## Tech Stack

- Java 21
- Spring Boot 4.0
- Spring Batch
- Spring Data JPA
- MySQL 8.x
- Vavr (functional programming utilities)
- Micrometer + Prometheus (metrics)

## How to run locally

### Requirements

- Java 21 SDK
- Maven 3.9+
- MySQL 8.2 (via Docker/Podman — see below)
- Docker or Podman

### Run locally

```bash
cd fr-batch-service
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The `local` profile is required. It wires a local MySQL connection (`fr_batch_local` database, root
user, empty password).

### Database schema

In every profile, Spring Boot runs the Flyway migrations in `src/main/resources/db/migration` at
startup, before JPA and Spring Batch use the database. The migrations build the whole schema,
including the Spring Batch `BATCH_*` tables (`V3`), so Spring Batch never initializes tables itself
(`spring.batch.jdbc.initialize-schema=never`). The tests build their database the same way.

For the full setup — starting MySQL, seeding data, building and loading plugins, and running the UI
— see the root [RUNNING_LOCALLY.md](../RUNNING_LOCALLY.md).

### Run with the production profile

```bash
java -jar target/fr-batch-service-0.0.1-SNAPSHOT.jar --spring.profiles.active=production
```

The `production` profile reads its configuration from these environment variables:

| Variable | Required | Purpose |
|---|---|---|
| `DB_HOST`, `DB_PORT`, `DB_NAME` | Yes | MySQL server and database (`jdbc:mysql://DB_HOST:DB_PORT/DB_NAME`) |
| `DB_USERNAME`, `DB_PASSWORD` | Yes | Database credentials |
| `APP_SECURITY_ADMIN_PASSWORD`, `APP_SECURITY_VIEWER_PASSWORD` | Yes | `{bcrypt}`-prefixed password hashes for the two users |
| `APP_SECURITY_ADMIN_USER`, `APP_SECURITY_VIEWER_USER` | No | User names, `admin` and `viewer` by default |

If either password variable is unset, empty, or lacks a known `{id}` prefix (for example a bcrypt
hash without its `{bcrypt}` prefix), the service refuses to start and the error names the variable
to set. A value with a valid prefix but a malformed hash is not detected at startup: the service
starts, and that user cannot sign in.

Plugin JARs are stored in `/data/plugins/jars`; mount a volume there. The schema is created at
startup by the Flyway migrations (see [Database schema](#database-schema)).

## How to develop

See [AGENTS.md](AGENTS.md) for coding standards and development guidelines.

## Spring Batch Jobs

### Job1 - ETL Pipeline Demo

A 3-step pipeline demonstrating a complete ETL workflow:

| Step   | Description       | Reader                          | Writer                |
| ------ | ----------------- | ------------------------------- | --------------------- |
| Step 1 | CSV to Database   | `FlatFileItemReader`            | `JdbcBatchItemWriter` |
| Step 2 | DB Transformation | Custom Keyset Pagination Reader | JPA Repository        |
| Step 3 | DB to REST API    | `JdbcPagingItemReader`          | Custom REST Writer    |

### Implementation Patterns Demonstrated

- **Keyset Pagination**: `Step2KeySetPagingItemReader` - efficient pagination for large datasets
- **Process Indicator Pattern**: Track which records have been processed
- **Chunk-oriented Processing**: Configurable chunk sizes per step
- **External API Integration**: REST client calls within batch processing

## HTTP Web Endpoints

| Endpoint                          | Method | Description           |
| --------------------------------- | ------ | --------------------- |
| `/api/batch-service/jobs/run`     | POST   | Trigger job execution |
| `/api/batch-service/jobs/stop`    | POST   | Stop running jobs     |
| `/api/batch-service/jobs/running` | GET    | List running jobs     |
| `/actuator/health`                | GET    | Health check          |
| `/actuator/prometheus`            | GET    | Prometheus metrics    |

## Roadmap for development experience

- [ ] Easy dev environment setup using docker, docker compose or podman and podman compose, using
  maven wrapper and reusing local m2 artifacs. Some limitations found here was the resources
  limitations for the DB container.

## Roadmap for features included

- [ ] Allow run list of jobs sync and async
- [ ] At least one complex job using csv to db and db to rest endpoint
- [ ] Thirdparty services mocking using mockintosh
- [ ] Metrics with prometheus and grafana
- [ ] Web admin using svelte or react

## How to set up mock service powered by mockintosh

1. Fist install `pipx` to isolate `mockintosh` environment
1. Install `mockintosh` using pipx `pipx install mockintosh`. Latest version `0.13.17`
1. Sometimetimes mockintosh venv doesn't work correctly by incompatible version of `markupsafe`,
   install a compatible version with the mockintosh version using
   `pipx inject mockintosh markupsafe==2.0.1`
1. Test using `mockintosh --version` command
