# Failure Handling

## CDC consumer

| Condition | Current behavior |
|---|---|
| OpenSearch or projection reload fails (transient / 429 / 5xx) | Worker barrier throws; batch is not acknowledged |
| Processing failure (transient) | Exponential retry delay with 50%-150% jitter, starting at 1 second and capped at 30 seconds; 10 retries by default |
| Poison product (malformed JSON / unsupported table / 4xx OpenSearch item error) | Isolated immediately to `product-changes.DLT`, partition 0; healthy products in the batch proceed |
| Retries exhausted | Publish remaining batch records to `product-changes.DLT`, partition 0 |
| DLQ publish fails | Error is surfaced; batch/recovered record is not committed |
| Duplicate/replayed event | Coalesced per batch; product ID is the document `_id`, so upsert is idempotent |
| Deleted product | Reload finds no current row; bulk request deletes its document |
| Null-value tombstone | Acknowledged without a projection update |

Consumer auto-commit is disabled. Acknowledgment mode is `MANUAL_IMMEDIATE`;
the batch listener acknowledges only after the sharded worker barrier finishes
all chunks. Kafka listener concurrency defaults to 1 (and should stay bounded by
partition count), `max.poll.records` defaults to 100, and `ShardedWorkerPool`
fans out deduplicated product IDs across 4 bounded single-threaded shard lanes
(`productId % workerThreads`) using `processing-batch-size=50` per bulk call.
Each lane has a bounded queue (`worker-queue-capacity=32`) with blocking
backpressure, and the consumer awaits all shard futures before acknowledging,
so slow OpenSearch writes naturally throttle Kafka polling rather than growing
an unbounded in-memory queue.

Same-key ordering is preserved across worker lanes and partitions because a given
`productId` always hashes to the same single-threaded lane. Poison records
(parse errors, unsupported tables, or 4xx document errors) are isolated to
`product-changes.DLT` per record so healthy products in the batch are not
blocked, while cluster-wide transient errors (`IOException`, `429`, `5xx`, MySQL
connectivity) trigger bounded exponential backoff with jitter via
`DefaultErrorHandler`.

The consumer logs the topic, partition, and offset for processing failures.
Full-sync batch progress/completion and product-service OpenSearch
search/suggestion errors are also logged. Actuator is a dependency, but
custom retry counts, synchronization-latency, and search-latency metrics are
not configured.

The dead-letter topic must have partition 0 available. A failed DLT publish is
not treated as successful recovery. The repository does not include an
automated DLT replay command.

## Full rebuild and alias cutover

- Index creation or bulk-index failure: the indexer attempts to remove the
  temporary rebuild index; the alias is not switched.
- Alias update failure: the rebuild fails and temporary-index cleanup is
  attempted. If the request outcome is ambiguous (for example, OpenSearch
  applied the action but the response was lost), inspect the alias before
  retrying; cleanup may have removed the index the alias now references.
- Successful alias update: the new index is active. The indexer then deletes
  the previous physical index. If that cleanup fails, the new alias is already
  active and an old index may remain.
- First rebuild from a concrete index named `products`: the alias operation
  replaces that concrete index with the alias.

Failures propagate from the runner; full sync does not silently report
success. Fix the source/cluster issue and run the full sync again.

## Recovery

1. Check indexer logs, Kafka consumer group lag, and the DLT for the failed
   record.
2. Correct the underlying MySQL, connector, Kafka, or OpenSearch issue.
3. Use the existing operational tooling to replay a DLT record if the recovery
   is isolated to that event; replay is not automated by this repository.
4. If index completeness is uncertain, run a full sync from MySQL. The rebuild
   replaces the active alias only after indexing succeeds.

Full sync and CDC are controlled by indexer configuration, not HTTP endpoints.
See [cdc-pipeline](cdc-pipeline.md) for startup settings and
[search-engineering](search-engineering.md) for index mapping and alias
details.
