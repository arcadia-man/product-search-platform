# Performance Benchmark

## 1. Production-Constraint Load Test (10,000 Products, `-Xms256m -Xmx512m`)

Measured on **20-Dec-2026** against the live stack (`product-service :8080`, `search-indexer :8081`, MySQL `9.6`, OpenSearch `3.x`, Kafka `3.9.1`, Debezium `3.3.2.Final`) with **10,000 products** (~140,000 catalog rows across 11 tables), JVM heap capped at **`-Xms256m -Xmx512m`**, HikariCP `maxPoolSize=20`, and OpenSearch `PoolingAsyncClientConnectionManager` (`maxConnTotal=128`, `maxConnPerRoute=64`).

### Concurrent Search Scaling (`c=1` → `c=32`, 8 mixed filter/sort queries, `size=20`)

| Concurrency | Requests | Engine | Throughput (RPS) | p50 (ms) | p95 (ms) | p99 (ms) | Errors | Speedup (OS vs DB) |
|---:|---:|---|---:|---:|---:|---:|---:|---:|
| `1` | 100 | MySQL (`/search/db`) | 14.9 | 64.22 | 120.96 | 123.57 | 0% | 1.0x |
| `1` | 100 | OpenSearch (`/search/os`) | **145.9** | **5.95** | **10.37** | **14.87** | 0% | **9.8x** |
| `8` | 400 | MySQL (`/search/db`) | 43.2 | 173.31 | 371.43 | 395.77 | 0% | 1.0x |
| `8` | 400 | OpenSearch (`/search/os`) | **685.1** | **10.61** | **16.21** | **24.91** | 0% | **15.9x** |
| `16` | 600 | MySQL (`/search/db`) | 47.5 | 286.84 | 669.32 | 695.21 | 0% | 1.0x |
| `16` | 600 | OpenSearch (`/search/os`) | **949.4** | **15.14** | **27.53** | **32.81** | 0% | **20.0x** |
| `32` | 800 | MySQL (`/search/db`) | 47.2 | 610.50 | 1124.42 | 1162.82 | 0% | 1.0x |
| `32` | 800 | OpenSearch (`/search/os`) | **1143.2** | **24.46** | **48.98** | **62.60** | 0% | **24.2x** |

> **Key Bottleneck Observation:** MySQL saturates at ~`47.5 req/s` (`c=16`) with HikariCP connection borrow waits (`hikaricp.connections.acquire` max `478 ms`, `198.5s` cumulative wait across `2,533` borrows) while OpenSearch scales linearly to **`1,143.2 req/s`** (`24.2x` higher throughput, `25x` lower p50).

### Concurrent Suggestions (`c=16`, 400 requests across `app`, `sam`, `ele`, `gen`, `alu`)

| Engine | Throughput (RPS) | Mean (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Errors |
|---|---:|---:|---:|---:|---:|---:|
| MySQL (`/suggestions/db`) | 363.2 | 43.24 | 46.70 | 68.83 | 87.12 | 0% |
| OpenSearch (`/suggestions/os`) | **701.0** | **22.10** | **19.71** | **42.71** | **58.45** | 0% |

### Pipeline & Resource Telemetry (`-Xms256m -Xmx512m`)

- **Full Sync (`10,000` products, `worker-threads=4`, `batch-size=250`, `replicas=0`)**: **`1.636s`** (~`6,112 products/s`), index status **`green`**.
- **Large Binlog Spike (`126,000` CDC events from seeding 9k products)**: Drained cleanly across `1,345` poll batches in **`14.33s` cumulative batch processing time**; **`30,448`** duplicate updates coalesced (`24.2%` reduction), **`95,552`** upserts across `5,362` bulk calls, consumer lag = **`0`**.
- **Mixed Read + CDC Write Spike (`c=16`, `400` search reqs + `220` concurrent `PATCH` updates)**: OpenSearch sustained **`1,010.9 req/s`** (`p50 = 13.74 ms`, `0%` errors) while `search-indexer` coalesced **`156`** of `220` rapid product updates (`70.9%` coalesced).
- **JVM Memory & GC Pressure**:
  - `product-service`: `143.5 MB` heap used (`max 512 MB`), `36` minor GC pauses (`208 ms` total, `14 ms` max).
  - `search-indexer`: `122.6 MB` heap used (`max 512 MB`), `51` minor GC pauses (`60 ms` total, `10 ms` max).

---

## 2. Initial 1,000-Product Baseline Snapshot (07-Dec-2026)

| Query (`size=20`, 1k catalog) | MySQL Count | OpenSearch Count | Notes |
|---|---:|---:|---|
| `brand=Apple` | 11 | 11 | Exact parity |
| `category=Electronics` | 10 | 10 | Exact parity |
| `keyword=A18&available=true` | 1 | 1 | Exact parity |
| `keyword=pro` | 998 | 0 | SQL `LIKE '%pro%'` substring vs OpenSearch token `"pro"` |
| `minPrice=10000&maxPrice=90000` | 956 | 829 | MySQL checks `product_prices` effective/discount prices; OpenSearch filters `products.price` |

## Comparison Protocol

Compare the same catalog snapshot and equivalent search criteria using `GET /api/v1/products/search/db` and `GET /api/v1/products/search/os`. Record DB/OpenSearch versions, JVM constraints, pool settings, catalog size, concurrency, and warm-up.
