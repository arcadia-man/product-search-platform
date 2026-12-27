# CDC Pipeline

The `search-indexer` is a standalone worker. It reads MySQL directly for full
sync and consumes Debezium JSON records from Kafka for incremental updates.
It has no HTTP controller; product-service owns both DB and OpenSearch APIs.

## Data flow

```mermaid
flowchart LR
    DB[(MySQL product_search)]
    CDC[Debezium Connect]
    K[(Kafka product-changes)]
    IDX[search-indexer]
    OS[(OpenSearch products alias)]
    DB -->|direct JDBC full sync| IDX
    DB -->|row-based binlog| CDC
    CDC -->|JSON change records| K
    K --> IDX
    IDX -->|bulk / upsert / delete| OS
```

Full sync reads MySQL in ascending product-ID batches (default 100, range
1–1000), assembles each complete product projection, and bulk indexes into a
new physical index. It switches the `products` alias after indexing completes.
Full sync does not use Kafka or a product-service endpoint.

## Incremental updates

The connector template captures these tables:

`products`, `brands`, `categories`, `product_categories`, `product_variants`,
`product_prices`, `components`, `product_components`, `product_attributes`,
`inventory`, and `warehouses`.

The connector uses database `product_search`, topic prefix `product-search`,
and `snapshot.mode=initial`. Its RegexRouter SMT routes the matching
`product-search.product_search.<table>` topics to `product-changes`. JSON
converters have schemas disabled. Each event carries a Debezium envelope; the
indexer reads `source.table` and collects IDs from both `before` and `after`,
resolves affected product IDs, then reloads current projections from MySQL:

| Changed table | Product-ID resolution |
|---|---|
| `products` | Row `id` |
| `product_variants`, `product_prices`, `product_categories`, `product_components`, `product_attributes` | Row `product_id` |
| `inventory` | `variant_id` → `product_variants.product_id` |
| `brands` | Brand `id` → `products.brand_id` |
| `categories` | Category `id` → `product_categories.product_id` |
| `components` | Component `id` → `product_components.product_id` |
| `warehouses` | Warehouse `id` → inventory → variant → product |

Existing products are upserted; products no longer present are deleted.
Document IDs are the MySQL product IDs, so replay updates the same document.
The listener acknowledges a record only after the resulting OpenSearch writes
succeed. Changes to shared rows such as brands, categories, components, and
warehouses can resolve to multiple products, and each affected projection is
reloaded. See [failure handling](failure-handling.md) for retry and DLQ
behavior.

## Local configuration

Both features are disabled by default:

```properties
search-indexer.full-sync-on-startup=false
search-indexer.cdc.enabled=false
```

Start OpenSearch, Kafka, Debezium Connect, and Kafka UI together:

```bash
docker compose -p kafka -f infrastructure/docker-compose.yml up -d
```

Kafka UI is available at `http://localhost:8091` and connects to the
`product-search` Kafka cluster.

MySQL remains external. Configure its server with `log_bin=ON`,
`binlog_format=ROW`, `binlog_row_image=FULL`, and a unique nonzero `server_id`.
The bootstrap script checks these settings, creates/resets the CDC account
with the configured credentials, and registers or updates the connector from
the JSON file supplied by `--env`:

```bash
cp infrastructure/env.example.json env.json
# Edit env.json for your local MySQL and Debezium settings.
bash infrastructure/kafka/bootstrap-mysql-cdc.sh --env env.json
```

The local `env.json` is ignored by Git and keeps passwords out of tracked
files. The script uses `jq` and the MySQL CLI to read the config and bootstrap
the account. Run product-service first so Flyway has created the catalog
tables. Then, for
initial setup, enable both indexer flags so it performs the full sync before
starting the CDC listener:

```bash
DB_URL=jdbc:mysql://localhost:3306/product_search \
DB_USER=root DB_PASSWORD=your-password \
mvn -f search-indexer/pom.xml spring-boot:run \
  '-Dspring-boot.run.arguments=--search-indexer.full-sync-on-startup=true,--search-indexer.cdc.enabled=true'
```

For later restarts, leave full sync disabled and keep CDC enabled. A standalone
rebuild uses full sync enabled and CDC disabled.

The indexer reads:

| Property | Default |
|---|---|
| `DB_URL` | `jdbc:mysql://localhost:3306/product_search` |
| `DB_USER` / `DB_PASSWORD` | `root` / `password` |
| `opensearch.host` / `opensearch.index` | `http://localhost:9200` / `products` |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` |
| `search-indexer.cdc.topic` | `product-changes` |
| `search-indexer.cdc.dlt-topic` | `product-changes.DLT` |
| `search-indexer.cdc.concurrency` | `1` |
| `search-indexer.worker-threads` | `4` |
| `search-indexer.worker-queue-capacity` | `32` |
| `search-indexer.cdc.processing-batch-size` | `50` |
| `spring.kafka.consumer.max-poll-records` | `100` |
| CDC retry policy | 10 retries; exponential backoff from 1s to 30s with jitter |

Configuration source:
[`search-indexer/src/main/resources/application.properties`](../search-indexer/src/main/resources/application.properties).

CDC processing uses batch consumption (`max.poll.records=100`), deduplicates
affected product IDs across the batch, shards work by `productId % workerThreads`
onto bounded single-threaded lanes (`ShardedWorkerPool`), and writes via bulk
projection queries and OpenSearch `_bulk` requests before acknowledging offsets.
This scales throughput across worker threads without inflating Kafka consumer
concurrency beyond the topic's partition count. Poison records isolate directly
to the DLT, while transient failures trigger bounded exponential backoff with
jitter. See [failure handling](failure-handling.md) for recovery details.

## Boundaries and verification

- No full-sync or CDC endpoint exists in product-service or search-indexer.
- Starting Kafka alone does not register or start the MySQL connector.
- CDC startup requires an existing OpenSearch index/alias.
- Unit/projection tests do not constitute a live MySQL → Debezium → Kafka →
  OpenSearch test. Verify connector status, topic records, consumer lag, and
  the indexed product in an environment running the complete pipeline.
