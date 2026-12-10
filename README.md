# clj-gradle

A Clojure/Java/Kotlin template targeting JDK 25.

Set `JAVA_HOME` to a JDK 25 installation, then build and run the Java, Kotlin,
and Clojure interop tests:

```bash
./gradlew clean build
```

The Gradle wrapper downloads Gradle 9.3.0 automatically. Java and Kotlin both
target JVM 25, so the compiled library requires Java 25 or later.

You should be able to just import this into IntelliJ IDEA and work on Java/Kotlin.
Set the project SDK and Gradle JVM to JDK 25.

To get a Clojure REPL you need to run
```bash
./gradlew clojureRepl
```
and then connect via your favourite editor. You can then import Java and Kotlin classes as needed. See [example.clj](lib/src/main/clojure/org/example.clj) for examples.

## Restate

This project includes the Kotlin flavour of the [Restate SDK](https://github.com/restatedev/sdk-java)
(`dev.restate:sdk-kotlin-http`, version 2.11.0) and the `Greeter` example from the SDK README:
[Greeter.kt](lib/src/main/kotlin/org/example/greeter/Greeter.kt) and
[GreeterApp.kt](lib/src/main/kotlin/org/example/greeter/GreeterApp.kt).

Start the 3-node Restate cluster (`1.8.2-rc.1`) configured with the new `distributed-datafusion` (V2) SQL engine enabled by default ([docker-compose.yml](docker-compose.yml), [restate.toml](restate.toml)):

```bash
docker compose up -d --wait
```

Port mapping per node:

| Node | Ingress | Admin / SQL / UI | Node / Metrics | Fabric |
| --- | --- | --- | --- | --- |
| `restate-1` | `8080` | `9070` | `9071` | `5122` |
| `restate-2` | `8081` | `9072` | `9073` | `5123` |
| `restate-3` | `8082` | `9074` | `9075` | `5124` |

The Restate Web UI is served on any node's Admin port (e.g. `http://localhost:9070`, which redirects to `/ui/` and introspects all 3 nodes).

Check cluster status and run distributed V2 SQL queries:

```bash
docker compose exec restate-1 restatectl status
docker compose exec restate-1 restate sql "EXPLAIN SELECT effective_status, COUNT(*) FROM sys_invocation_status GROUP BY effective_status"
docker compose exec restate-1 restatectl sql "SELECT plain_node_id, name, address FROM nodes ORDER BY plain_node_id"
```

You can also override the engine per query via `restate sql --engine v1|v2` or the `X-Restate-Query-Engine: v1|v2` HTTP header on `POST http://localhost:9070/query`.

Stop the cluster (add `-v` to wipe persisted volumes):

```bash
docker compose down
```

Start all Restate services, virtual objects, and workflows on port 9080 (`Greeter`, `Register`, `Set`, `Ingestion`, and `IngestWorkflow`):

```bash
./gradlew :lib:runServices
```

(To run only the minimal `Greeter` example, `./gradlew :lib:runGreeter` is still available.)

Register the deployment and ingest a Jepsen-inspired mix of succeeding, failing (terminal 400/412/422 & rejected promises), timed-out (409 durable promise/call timeouts, 2s server-side inactivity/abort timeouts recovering on retry or pausing after 3 attempts), retried, backing-off, and suspended invocations across all 3 nodes:

```bash
./gradlew :lib:runWorkload
```

Configurable environment variables for `runWorkload`:
- `WORKLOAD_CONCURRENCY=100` — number of concurrent virtual-thread workers (default: `100`)
- `WORKLOAD_FACTOR=1.0` — multiplier scaling per-worker operation counts in each round, e.g. `0.5` or `2.0` (default: `1.0`)
- `WORKLOAD_ROUNDS=5` — run multiple rounds (default: `1`)
- `WORKLOAD_CONTINUOUS=true` — keep ingesting continuously with `WORKLOAD_INTERVAL_MS` pause between rounds (default: `0`)
- `INGRESS_URLS` — comma-separated ingress endpoints (default: `http://localhost:8080,http://localhost:8081,http://localhost:8082`)

Example V2 SQL queries against the ingested data:

```bash
# Invocations by service type and status
docker compose exec restate-1 restate sql \
  "SELECT target_service_name, target_service_ty, effective_status, COUNT(*) AS cnt FROM sys_invocation GROUP BY target_service_name, target_service_ty, effective_status ORDER BY target_service_name, effective_status"

# Inspect failures and retries
docker compose exec restate-1 restate sql \
  "SELECT target_service_name, target_handler_name, effective_status, retry_count, COALESCE(completion_failure, last_failure) AS err FROM sys_invocation WHERE completion_failure IS NOT NULL OR last_failure IS NOT NULL OR retry_count > 0 ORDER BY created_at DESC LIMIT 15"

# Durable state rows per service
docker compose exec restate-1 restate sql \
  "SELECT service_name, COUNT(*) AS keys_count FROM state GROUP BY service_name ORDER BY service_name"

# Workflow promises (resolved, rejected, and pending)
docker compose exec restate-1 restate sql \
  "SELECT service_name, service_key, key, completed, completion_success_value_utf8, completion_failure FROM sys_promise ORDER BY service_key"

# V2 service statistics table
docker compose exec restate-1 restate sql \
  "SELECT service_name, handler, stage, status, num_entries FROM sys_service_stats ORDER BY service_name, handler, stage, status"
```

Or call a single handler manually:

```bash
curl localhost:8080/Greeter/Alice/greet -H 'content-type: application/json' -d '"Sarah"'
# "Hello Sarah for the 0 time!"
```
