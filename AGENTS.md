# Repository Guide for AI Agents

## Scope

Spring Batch Plugin Lab is a monorepo containing a shared Java API, a Spring Boot plugin host,
independent batch-job plugin JARs, and a Svelte operations UI. Make focused changes in the owning
module; do not introduce cross-module coupling outside `batch-job-api` unless the plugin contract
requires it.

## Repository Layout

- `batch-job-api/` — shared plugin contract; host and plugins depend on it.
- `fr-batch-service/` — Spring Boot 4 / Spring Batch 6 host, REST API, Flyway migrations, and
  dynamic JAR loader.
- `ticket-pdf-job/`, `ticket-bundle-job/`, `fault-tolerant-harvester-job/`,
  `partitioned-harvester-job/`, `fuzzy-match-wasm-job/`, `example-payment-job/` — plugin modules,
  each built on its own from its directory.
- `plugins-parent/` — shared plugin parent POM; pins the platform versions (via Spring Boot's
  parent, same version as `fr-batch-service`) that every plugin inherits. Bump it together with
  `fr-batch-service` and `batch-job-api` when upgrading Spring Boot.
- `batch-ops-ui/` — Svelte + Vite dashboard.
- `scripts/`, `Taskfile.yml`, and `RUNNING_LOCALLY.md` — local-development automation and runbook.

## Toolchains and Commands

- Use Java 21 and Node 22 (pinned in `.mise.toml`).
- `fuzzy-match-wasm-job` also needs Rust (`cargo`) with the `wasm32-unknown-unknown` target: its Maven
  build compiles `rust/` to WebAssembly and runs the Rust tests.
- Install the shared API before building dependents: `task deps`.
- Run backend checks from `fr-batch-service/`: `./mvnw test` and `./mvnw verify` as appropriate.
  The Spring context tests run on MySQL in a Testcontainers-managed container, so they need a
  running Docker engine. For Podman, set the variables in the
  [Testcontainers Podman guide](https://java.testcontainers.org/supported_docker_environment/#podman).
- Run UI checks from `batch-ops-ui/`: `npm run check`, `npm test`, and `npm run build` as
  appropriate.
- Prefer `Taskfile.yml` tasks for local stack workflows (`task doctor`, `task up`, `task backend`,
  `task seed`, `task plugins`, `task ui`).

## Change Guidelines

- Preserve the plugin boundary: shared SPI changes belong in `batch-job-api`; update each affected
  plugin and the host together.
- Add or update tests with behavior changes. For database changes, add Flyway migrations rather than
  changing existing applied migrations.
- Do not commit credentials, tokens, local environment files, generated build output, or plugin
  JARs.
- Format Java code with Palantir Java Format (120 columns) through Spotless: run
  `./mvnw spotless:apply` in `fr-batch-service/`, and `./mvnw -f ../<module>/pom.xml spotless:apply`
  from there for `batch-job-api` and each plugin. Builds fail on unformatted code. Keep UI
  formatting consistent with existing Svelte/TypeScript code.
- Update `RUNNING_LOCALLY.md` or module README files when setup, ports, API behavior, or
  plugin-loading workflows change.

## Validation and Review

- Run the narrowest relevant checks first, then broader module checks when practical.
- Record commands not run and the reason in the final handoff.
