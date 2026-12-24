# Product Search Platform

Spring Boot product catalog with separate MySQL and OpenSearch search paths.  
**MySQL** is the authoritative source of truth; **OpenSearch** is a denormalized, rebuildable read model kept synchronized by **search-indexer** via batch full-rebuild and real-time **Debezium + Kafka CDC**.

---

## Architecture

```mermaid
flowchart LR
    UI[Frontend Hub & Demos] --> API[product-service :8080]
    API -->|MySQL routes| DB[(MySQL 9.6)]
    API -->|OpenSearch routes| OS[(OpenSearch 3.x alias: products)]
    DB -->|Full sync JDBC + 4 worker shards| IDX[search-indexer :8081]
    DB -->|Row binlog| CDC[Debezium Connect :8083]
    CDC -->|product-changes| K[(Kafka :9092)]
    K -->|Batch poll + sharded lanes| IDX
    IDX -->|Bulk upserts / deletes| OS
    IDX -.->|Poison isolation| DLT[(product-changes.DLT)]
```

- **`product-service` (`:8080`)**: Serves static UI demos (`index.html`, `demo-db.html`, `demo-os.html`), relational MySQL search/suggestions, OpenSearch search/suggestions, catalog PATCH API for CDC testing, and Micrometer metrics.
- **`search-indexer` (`:8081`)**: Standalone pipeline engine handling zero-downtime alias full syncs (`POST /api/v1/sync/full` or `full-sync-on-startup=true`) and multi-threaded, backpressure-aware Kafka CDC indexing.

See [Architecture](docs/architecture.md) and [OpenSearch Index Design](docs/opensearch-index-design.md).

---

## Production Resilience & Concurrency Engineering (10-Point Design)

Instead of naively raising Kafka consumer `concurrency` to 1000 (which leaves threads idle beyond topic partition count `3` and exhausts DB connections), `search-indexer` pairs **bounded Kafka partition polling** (`max.poll.records=100`) with **key-sharded bounded multithreading** (`ShardedWorkerPool`) and **bulk I/O**:

| # | Problem | Implemented Solution | Verification |
|---|---|---|---|
| **1** | **CDC spike** | Kafka batch listener (`setBatchListener(true)`, `max-poll-records=100`) fans out work across 4 bounded worker lanes (`search-indexer.worker-threads=4`). | Verified (`10` rapid bursts drained in `2` batches / `105ms`) |
| **2** | **OpenSearch overload** | Bounded queue (`worker-queue-capacity=32`) with blocking backpressure, batch barrier wait before next poll, and full-sync `Semaphore` (`workerCount * 2`). | Verified (unit + E2E burst) |
| **3** | **Poison product** | Malformed JSON, unsupported tables, and permanent OpenSearch `4xx` item errors isolate per record directly to `product-changes.DLT` (`partition 0`) so healthy products continue unblocked. | Verified live (`product-changes.DLT:0:1`, `poison_dlt=1`, lag=`0`) |
| **4** | **Rapid same-product updates** | Batch coalescing deduplicates `recordsByProductId` across the poll batch, reloading MySQL once per affected product. | Verified live (`10` events -> `8` coalesced / saved) |
| **5** | **Out-of-order events** | `ProductProjectionReader` reloads latest authoritative MySQL state, and `productId % workerThreads` pins each product ID to one serial lane across partitions. | Verified (`ProductChangeConsumerTest`) |
| **6** | **Duplicate events** | OpenSearch document `_id` equals MySQL `product_id`, making repeated bulk upserts and deletes idempotent. | Verified (`bulkSync` + replay) |
| **7** | **Indexer crash** | Auto-commit is disabled (`AckMode.MANUAL_IMMEDIATE`); Kafka offsets commit only after all shard worker futures succeed. | Verified (`ProductChangeConsumerTest`) |
| **8** | **OpenSearch outage** | `IOException` and retryable bulk statuses (`408`, `429`, `5xx`) abort offset commit and trigger `DefaultErrorHandler` with `ExponentialJitterBackOff`. | Verified (`ProductChangeConsumerTest`, `ProductIndexingServiceTest`) |
| **9** | **Related entity change** | `findAffectedProductIds` resolves table dependencies (`brands`, `categories`, `inventory`, `warehouses`, etc.), then `findProductsByIds` reloads full projections in 6 batched `IN (...)` queries. | Verified live (`brands/1` update visible in OS in `915.4 ms`) |
| **10** | **Retry storm** | `ExponentialJitterBackOff` (`1s` → `30s`, `50%`–`150%` jitter, `10` retries) prevents synchronized retry bursts + immediate per-record DLT isolation for permanent errors. | Verified (`ExponentialJitterBackOffTest`) |

---

## Monitoring & Observed Production Telemetry

Both services expose Spring Boot Actuator health details and custom **Micrometer** metrics under `/actuator/metrics`:

- **`product-service` (`http://localhost:8080/actuator/metrics`)**:
  - `product.search.duration` (`engine=db|os`, `outcome=success|error`, p50/p95/p99 histograms)
  - `product.suggestions.duration` (`engine=db|os`, `outcome=success|error`, p50/p95/p99 histograms)
  - `product.catalog.updates` (`entity`, `outcome`)
- **`search-indexer` (`http://localhost:8081/actuator/metrics`)**:
  - `search_indexer.full_sync.duration`, `search_indexer.full_sync.last_indexed_count`
  - `search_indexer.cdc.batch.duration` (`outcome=success|empty|error`), `search_indexer.cdc.bulk.duration`
  - `search_indexer.cdc.records.received`, `search_indexer.cdc.records.coalesced_saved`, `search_indexer.cdc.records.poison_dlt`, `search_indexer.cdc.records.tombstone`, `search_indexer.cdc.products.synced`
  - `search_indexer.worker_pool.threads`, `search_indexer.worker_pool.queued_tasks`, `search_indexer.worker_pool.active_threads`

### End-to-End Load Test & Telemetry (10,000 Products, `-Xms256m -Xmx512m`)

- **Concurrent Search Scaling (`c=1` → `c=32`, 8 mixed queries, `size=20`)**:
  - **`c=1`**: MySQL `14.9 req/s` (`p50 = 64.22 ms`) vs OpenSearch **`145.9 req/s`** (`p50 = 5.95 ms`) — **9.8x**
  - **`c=8`**: MySQL `43.2 req/s` (`p50 = 173.31 ms`) vs OpenSearch **`685.1 req/s`** (`p50 = 10.61 ms`) — **15.9x**
  - **`c=16`**: MySQL `47.5 req/s` (`p50 = 286.84 ms`) vs OpenSearch **`949.4 req/s`** (`p50 = 15.14 ms`) — **20.0x**
  - **`c=32`**: MySQL `47.2 req/s` (`p50 = 610.50 ms`, `p99 = 1,162.82 ms`) vs OpenSearch **`1,143.2 req/s`** (`p50 = 24.46 ms`, `p99 = 62.60 ms`, `0%` errors) — **24.2x throughput**
- **Concurrent Suggestions (`c=16`, `400` requests)**: MySQL `363.2 req/s` (`p50 = 46.70 ms`) vs OpenSearch **`701.0 req/s`** (`p50 = 19.71 ms`).
- **Mixed Search + 220-Event CDC Spike (`c=16`)**: OpenSearch sustained **`1,010.9 req/s`** (`p50 = 13.74 ms`, `0%` errors) while `search-indexer` coalesced **`156` / `220`** rapid updates (`70.9%`).
- **Full Sync (`10,000` products, 4 shard workers, `batch-size=250`)**: **`1.636s`** (~`6,112 products/s`, `green` index).
- **126,220-Event CDC Spike & Resource Footprint (`-Xmx512m`)**:
  - Drained `126,220` CDC records across `1,351` batches (`14.48s` total batch time, **`30,604`** coalesced updates saved, consumer lag = **`0`** across all 3 partitions).
  - Heap & GC: `product-service` `143.5 MB` heap (`208 ms` GC across 36 minor pauses); `search-indexer` `122.6 MB` heap (`60 ms` GC across 51 minor pauses).
  - `search_indexer.cdc.records.poison_dlt{stage=parse}`: `1.0` (`product-changes.DLT` offset `1` verified isolated with zero partition stall).

See [Performance Benchmark](docs/performance-benchmark.md) for full concurrency breakdown, HikariCP/JVM telemetry, and parity notes.

---

## Live Application & Pipeline Screenshots

### 1. Demo Hub (`http://localhost:8080/index.html`)
![Product Search Platform Hub](docs/screenshots/hub.png)

### 2. OpenSearch Demo (`http://localhost:8080/demo-os.html`)
*Query `keyword=Apple`: 11 products in **18ms** (UI end-to-end).*
![OpenSearch Demo UI](docs/screenshots/demo-os.png)

### 3. MySQL Database Baseline (`http://localhost:8080/demo-db.html`)
*Query `keyword=Apple`: matching 11 products in **36ms** with full UX parity.*
![MySQL Database Demo UI](docs/screenshots/demo-db.png)

### 4. Kafka UI — Consumer Group (`product-search-indexer`)
*Consumer group `STABLE`, 3 assigned partitions on `product-changes`, **Total lag: 0**.*
![Kafka UI Consumer Group](docs/screenshots/kafka-ui-consumers.png)

### 5. Kafka UI — Topics & Dead-Letter Topic Isolation
*Shows live `product-changes` (`3` partitions) and `product-changes.DLT` (`1` isolated poison message).*
![Kafka UI Topics and DLT](docs/screenshots/kafka-ui-topics.png)

---

## Tech Stack

| Area | Technologies |
|---|---|
| Backend | Java 21, Spring Boot 4.2.0, Spring WebMVC, Spring Data JPA, Spring JDBC, Spring Kafka, Actuator + Micrometer |
| Database | MySQL 9.6, Flyway |
| Search | OpenSearch 3.x, OpenSearch Java Client 3.10.0 |
| Event Pipeline | Apache Kafka 3.9.1, Debezium Connect 3.3.2.Final, Kafka UI |
| Testing | JUnit 5, Mockito, MockMvc (hermetic unit tests + `@Tag("integration")` live tests) |
| CI/CD | GitHub Actions pre-merge workflow ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) |

---

## Local Setup

Requirements: **Java 21**, **Maven**, **Docker Compose**, and **MySQL** running on port `3306` with `log_bin=ON`, `binlog_format=ROW`, `binlog_row_image=FULL`.

1. **Create database:**
   ```sql
   CREATE DATABASE IF NOT EXISTS product_search;
   ```
2. **Start OpenSearch, Kafka, Debezium Connect, and Kafka UI:**
   ```bash
   docker compose -p kafka -f infrastructure/docker-compose.yml up -d
   ```
3. **Start `product-service` (port `8080`, applies Flyway schema & seed):**
   ```bash
   mvn -f product-service/pom.xml spring-boot:run
   ```
4. **Optional — Register MySQL Debezium connector for CDC:**
   ```bash
   cp infrastructure/env.example.json env.json
   bash infrastructure/kafka/bootstrap-mysql-cdc.sh --env env.json
   ```
5. **Start `search-indexer` (port `8081`, initial full sync + real-time CDC):**
   ```bash
   mvn -f search-indexer/pom.xml spring-boot:run \
     '-Dspring-boot.run.arguments=--search-indexer.full-sync-on-startup=true,--search-indexer.cdc.enabled=true'
   ```
6. **Open UI & Monitoring:**
   - Hub & Search Demos: `http://localhost:8080/index.html`
   - Kafka UI: `http://localhost:8091`
   - Actuator Metrics: `http://localhost:8080/actuator/metrics` and `http://localhost:8081/actuator/metrics`

---

## API Routes

| Service | Purpose | Route |
|---|---|---|
| `product-service` | MySQL search & suggestions | `GET /api/v1/products/search/db`, `GET /api/v1/products/suggestions/db?q=...` |
| `product-service` | OpenSearch search & suggestions | `GET /api/v1/products/search/os`, `GET /api/v1/products/suggestions/os?q=...` |
| `product-service` | Catalog test PATCH (triggers CDC) | `PATCH /api/v1/catalog/{entity}/{id}` |
| `search-indexer` | On-demand full MySQL → OS rebuild | `POST /api/v1/sync/full` |

---

## Tests

Pre-merge CI runs fast, hermetic unit tests (no DB or OpenSearch needed):
```bash
mvn -f product-service/pom.xml test
mvn -f search-indexer/pom.xml test
```

With live MySQL and OpenSearch running, include `@Tag("integration")` tests:
```bash
mvn -f product-service/pom.xml test -Dtest.excludedGroups=""
mvn -f search-indexer/pom.xml test -Dtest.excludedGroups=""
```

---

## Documentation

- [Architecture](docs/architecture.md)
- [Database design](docs/database-design.md)
- [OpenSearch index design](docs/opensearch-index-design.md)
- [Search engineering](docs/search-engineering.md)
- [CDC pipeline](docs/cdc-pipeline.md)
- [Failure handling](docs/failure-handling.md)
- [Performance benchmark](docs/performance-benchmark.md)
