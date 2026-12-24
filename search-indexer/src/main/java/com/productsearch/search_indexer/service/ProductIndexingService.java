package com.productsearch.search_indexer.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.indices.update_aliases.Action;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.productsearch.search_indexer.config.ShardedWorkerPool;
import com.productsearch.search_indexer.document.ProductDocument;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ProductIndexingService {

    private final ProductProjectionReader productProjectionReader;
    private final OpenSearchClient openSearchClient;
    private final ShardedWorkerPool workerPool;
    private final MeterRegistry meterRegistry;
    private final AtomicInteger lastFullSyncCount = new AtomicInteger(0);

    @Value("${opensearch.index:products}")
    private String indexName;

    @Value("${opensearch.index.shards:1}")
    private int indexShards = 1;

    @Value("${opensearch.index.replicas:0}")
    private int indexReplicas = 0;

    @Value("${search-indexer.batch-size:250}")
    private int batchSize = 250;

    public ProductIndexingService(
            ProductProjectionReader productProjectionReader,
            OpenSearchClient openSearchClient,
            ShardedWorkerPool workerPool) {
        this(productProjectionReader, openSearchClient, workerPool, new SimpleMeterRegistry());
    }

    @Autowired
    public ProductIndexingService(
            ProductProjectionReader productProjectionReader,
            OpenSearchClient openSearchClient,
            ShardedWorkerPool workerPool,
            MeterRegistry meterRegistry) {
        this.productProjectionReader = productProjectionReader;
        this.openSearchClient = openSearchClient;
        this.workerPool = workerPool;
        this.meterRegistry = meterRegistry;

        Gauge.builder("search_indexer.full_sync.last_indexed_count", lastFullSyncCount, AtomicInteger::get)
                .register(meterRegistry);
        Gauge.builder("search_indexer.worker_pool.threads", workerPool, ShardedWorkerPool::workerCount)
                .register(meterRegistry);
        Gauge.builder("search_indexer.worker_pool.queued_tasks", workerPool, ShardedWorkerPool::queuedTaskCount)
                .register(meterRegistry);
        Gauge.builder("search_indexer.worker_pool.active_threads", workerPool, ShardedWorkerPool::activeThreadCount)
                .register(meterRegistry);
    }

    public synchronized int rebuildAllProducts() throws IOException {
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalStateException("search-indexer.batch-size must be between 1 and 1000");
        }

        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "success";
        String rebuildIndex = indexName + "-rebuild-" + UUID.randomUUID().toString().replace("-", "");
        log.info("Starting full database sync into temporary OpenSearch index '{}' using {} worker threads",
                rebuildIndex, workerPool.workerCount());

        try {
            int syncedProducts;
            try {
                createProductIndex(rebuildIndex);
                syncedProducts = loadAllProducts(rebuildIndex);
            } catch (IOException | RuntimeException e) {
                deleteTemporaryIndex(rebuildIndex, e);
                throw e;
            }

            Set<String> previousIndices;
            try {
                previousIndices = replaceSearchAlias(rebuildIndex);
            } catch (IOException | RuntimeException e) {
                deleteTemporaryIndex(rebuildIndex, e);
                throw e;
            }

            for (String previousIndex : previousIndices) {
                openSearchClient.indices().delete(delete -> delete.index(previousIndex));
            }

            lastFullSyncCount.set(syncedProducts);
            log.info("Full database sync completed. Indexed {} products into '{}'", syncedProducts, indexName);
            return syncedProducts;
        } catch (IOException | RuntimeException e) {
            outcome = "error";
            throw e;
        } finally {
            sample.stop(Timer.builder("search_indexer.full_sync.duration")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }

    public void index(ProductDocument product) throws IOException {
        openSearchClient.index(request -> request
                .index(indexName)
                .id(product.id().toString())
                .document(product));
    }

    public void delete(long productId) throws IOException {
        openSearchClient.delete(request -> request
                .index(indexName)
                .id(Long.toString(productId)));
    }

    public BulkSyncResult bulkSync(List<ProductDocument> upserts, Collection<Long> deleteIds) throws IOException {
        int upsertCount = upserts == null ? 0 : upserts.size();
        int deleteCount = deleteIds == null ? 0 : deleteIds.size();
        if (upsertCount == 0 && deleteCount == 0) {
            return BulkSyncResult.empty();
        }

        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "success";
        try {
            BulkRequest.Builder bulkRequest = new BulkRequest.Builder();
            if (upserts != null) {
                for (ProductDocument product : upserts) {
                    bulkRequest.operations(operation -> operation
                            .index(idx -> idx
                                    .index(indexName)
                                    .id(product.id().toString())
                                    .document(product)));
                }
            }
            if (deleteIds != null) {
                for (Long deleteId : deleteIds) {
                    bulkRequest.operations(operation -> operation
                            .delete(del -> del
                                    .index(indexName)
                                    .id(Long.toString(deleteId))));
                }
            }

            BulkResponse response = openSearchClient.bulk(bulkRequest.build());
            if (!response.errors()) {
                return new BulkSyncResult(upsertCount + deleteCount, Map.of(), Map.of());
            }

            int succeeded = 0;
            Map<Long, String> permanentFailures = new LinkedHashMap<>();
            Map<Long, String> retryableFailures = new LinkedHashMap<>();

            for (BulkResponseItem item : response.items()) {
                if (item.error() == null) {
                    succeeded++;
                    continue;
                }

                Long productId = parseProductId(item.id());
                String reason = formatBulkError(item);
                if (productId == null) {
                    throw new IllegalStateException("OpenSearch bulk item failed without numeric product id: " + reason);
                }
                if (isPermanentBulkError(item.status())) {
                    permanentFailures.put(productId, reason);
                } else {
                    retryableFailures.put(productId, reason);
                }
            }

            outcome = retryableFailures.isEmpty() ? "partial_poison" : "retryable_error";
            return new BulkSyncResult(succeeded, permanentFailures, retryableFailures);
        } catch (IOException | RuntimeException e) {
            outcome = "error";
            throw e;
        } finally {
            sample.stop(Timer.builder("search_indexer.cdc.bulk.duration")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }

    public void requireExistingSearchIndex() throws IOException {
        if (!openSearchClient.indices().exists(exists -> exists.index(indexName)).value()) {
            throw new IllegalStateException(
                    "OpenSearch index '" + indexName + "' is missing; enable a full sync before CDC consumption");
        }
    }

    private int loadAllProducts(String targetIndex) throws IOException {
        int maxInFlightBatches = Math.max(2, workerPool.workerCount() * 2);
        Semaphore inFlightPermits = new Semaphore(maxInFlightBatches);
        AtomicInteger totalSynced = new AtomicInteger(0);
        AtomicBoolean failed = new AtomicBoolean(false);
        List<CompletableFuture<Void>> futures = new ArrayList<>();

        long lastId = 0;
        int chunkIndex = 0;

        while (!failed.get()) {
            List<Long> ids = productProjectionReader.findProductIdsAfterId(lastId, batchSize);
            if (ids.isEmpty()) {
                break;
            }
            lastId = ids.getLast();

            acquirePermit(inFlightPermits);
            int lane = chunkIndex++;
            CompletableFuture<Void> future = workerPool.submitShard(lane, () -> {
                try {
                    if (failed.get()) {
                        return;
                    }
                    List<ProductDocument> products = productProjectionReader.findProductsByIds(ids);
                    if (!products.isEmpty()) {
                        bulkIndexBatch(targetIndex, products);
                        int synced = totalSynced.addAndGet(products.size());
                        if (synced % (batchSize * 10L) == 0 || products.size() < batchSize) {
                            log.info("Indexed {} products into '{}'", synced, targetIndex);
                        }
                    }
                } catch (Exception e) {
                    failed.set(true);
                    throw e;
                } finally {
                    inFlightPermits.release();
                }
            });
            futures.add(future);
        }

        awaitAllBatches(futures);
        return totalSynced.get();
    }

    private void bulkIndexBatch(String targetIndex, List<ProductDocument> products) throws IOException {
        BulkRequest.Builder bulkRequest = new BulkRequest.Builder();
        for (ProductDocument product : products) {
            bulkRequest.operations(operation -> operation
                    .index(index -> index
                            .index(targetIndex)
                            .id(product.id().toString())
                            .document(product)));
        }

        BulkResponse response = openSearchClient.bulk(bulkRequest.build());
        if (response.errors()) {
            throw new IllegalStateException("Bulk indexing failed: " + response.items());
        }
    }

    private static void acquirePermit(Semaphore semaphore) {
        try {
            semaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for batch slot", e);
        }
    }

    private static void awaitAllBatches(List<CompletableFuture<Void>> futures) throws IOException {
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("Full sync worker failed", cause);
        }
    }

    private static boolean isPermanentBulkError(int status) {
        return status >= 400 && status < 500 && status != 408 && status != 429;
    }

    private static Long parseProductId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String formatBulkError(BulkResponseItem item) {
        String type = item.error() != null ? item.error().type() : "unknown";
        String reason = item.error() != null ? item.error().reason() : "unknown";
        return "status=" + item.status() + ", type=" + type + ", reason=" + reason;
    }

    private void createProductIndex(String targetIndex) throws IOException {
        openSearchClient.indices().create(create -> create
                .index(targetIndex)
                .settings(settings -> settings
                        .numberOfShards(indexShards)
                        .numberOfReplicas(indexReplicas)
                        .refreshInterval(time -> time.time("1s")))
                .mappings(mappings -> mappings
                        .properties("id", property -> property.long_(value -> value))
                        .properties("name", property -> property.text(text -> text
                                .fields("keyword", field -> field.keyword(keyword -> keyword.ignoreAbove(256)))))
                        .properties("slug", property -> property.keyword(keyword -> keyword))
                        .properties("description", property -> property.text(text -> text))
                        .properties("sku", property -> property.keyword(keyword -> keyword))
                        .properties("brand", property -> property.keyword(keyword -> keyword
                                .fields("text", field -> field.text(text -> text))))
                        .properties("brandDetail", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("name", field -> field.keyword(keyword -> keyword))
                                .properties("slug", field -> field.keyword(keyword -> keyword))))
                        .properties("categories", property -> property.keyword(keyword -> keyword))
                        .properties("categoryDetails", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("name", field -> field.keyword(keyword -> keyword))
                                .properties("slug", field -> field.keyword(keyword -> keyword))))
                        .properties("price", property -> property.double_(value -> value))
                        .properties("status", property -> property.keyword(keyword -> keyword))
                        .properties("available", property -> property.boolean_(value -> value))
                        .properties("variants", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("sku", field -> field.keyword(keyword -> keyword))
                                .properties("color", field -> field.keyword(keyword -> keyword))
                                .properties("size", field -> field.keyword(keyword -> keyword))
                                .properties("material", field -> field.keyword(keyword -> keyword))
                                .properties("status", field -> field.keyword(keyword -> keyword))
                                .properties("inventory", field -> field.object(inv -> inv
                                        .properties("id", f -> f.long_(v -> v))
                                        .properties("warehouseId", f -> f.long_(v -> v))
                                        .properties("warehouseName", f -> f.keyword(k -> k))
                                        .properties("warehouseCity", f -> f.keyword(k -> k))
                                        .properties("availableQuantity", f -> f.integer(v -> v))))))
                        .properties("prices", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("variantId", field -> field.long_(value -> value))
                                .properties("variantSku", field -> field.keyword(keyword -> keyword))
                                .properties("currency", field -> field.keyword(keyword -> keyword))
                                .properties("price", field -> field.double_(value -> value))
                                .properties("discountPrice", field -> field.double_(value -> value))
                                .properties("validFrom", field -> field.date(date -> date))
                                .properties("validTo", field -> field.date(date -> date))))
                        .properties("attributes", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("name", field -> field.keyword(keyword -> keyword))
                                .properties("value", field -> field.text(text -> text
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))))))
                        .properties("components", property -> property.object(object -> object
                                .properties("id", field -> field.long_(value -> value))
                                .properties("name", field -> field.keyword(keyword -> keyword))
                                .properties("type", field -> field.keyword(keyword -> keyword))
                                .properties("quantity", field -> field.double_(value -> value))))
                        .properties("createdAt", property -> property.date(date -> date))
                        .properties("updatedAt", property -> property.date(date -> date))
                )
        );
    }

    private Set<String> replaceSearchAlias(String newIndex) throws IOException {
        Set<String> previousIndices = new HashSet<>();
        boolean resourceExists = openSearchClient.indices().exists(exists -> exists.index(indexName)).value();
        boolean existingConcreteIndex = false;

        if (resourceExists) {
            try {
                previousIndices.addAll(openSearchClient.indices()
                        .getAlias(alias -> alias.name(indexName))
                        .result()
                        .keySet());
            } catch (OpenSearchException e) {
                if (e.status() != 404) {
                    throw e;
                }
                existingConcreteIndex = true;
            }
        }

        List<Action> actions = new ArrayList<>();
        if (existingConcreteIndex) {
            actions.add(new Action.Builder()
                    .removeIndex(remove -> remove.index(indexName))
                    .build());
        } else {
            for (String previousIndex : previousIndices) {
                actions.add(new Action.Builder()
                        .remove(remove -> remove.index(previousIndex).alias(indexName))
                        .build());
            }
        }

        actions.add(new Action.Builder()
                .add(add -> add.index(newIndex).alias(indexName).isWriteIndex(true))
                .build());
        var response = openSearchClient.indices().updateAliases(update -> update.actions(actions));
        if (!response.acknowledged()) {
            throw new IllegalStateException("OpenSearch did not acknowledge the product index alias switch");
        }

        if (existingConcreteIndex) {
            previousIndices.clear();
        }
        return previousIndices;
    }

    private void deleteTemporaryIndex(String index, Exception originalFailure) {
        try {
            openSearchClient.indices().delete(delete -> delete.index(index));
        } catch (IOException | RuntimeException cleanupFailure) {
            originalFailure.addSuppressed(cleanupFailure);
        }
    }

    public record BulkSyncResult(
            int succeededCount,
            Map<Long, String> permanentFailures,
            Map<Long, String> retryableFailures
    ) {
        public static BulkSyncResult empty() {
            return new BulkSyncResult(0, Map.of(), Map.of());
        }

        public boolean hasRetryableFailures() {
            return retryableFailures != null && !retryableFailures.isEmpty();
        }
    }
}
