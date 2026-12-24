package com.productsearch.search_indexer.consumer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productsearch.search_indexer.config.ShardedWorkerPool;
import com.productsearch.search_indexer.document.ProductDocument;
import com.productsearch.search_indexer.service.ProductIndexingService;
import com.productsearch.search_indexer.service.ProductIndexingService.BulkSyncResult;
import com.productsearch.search_indexer.service.ProductProjectionReader;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
public class ProductChangeConsumer {

    private final ObjectMapper objectMapper;
    private final ProductProjectionReader productProjectionReader;
    private final ProductIndexingService productIndexingService;
    private final ShardedWorkerPool workerPool;
    private final ConsumerRecordRecoverer deadLetterRecoverer;
    private final int processingBatchSize;
    private final MeterRegistry meterRegistry;

    public ProductChangeConsumer(
            ObjectMapper objectMapper,
            ProductProjectionReader productProjectionReader,
            ProductIndexingService productIndexingService,
            ShardedWorkerPool workerPool,
            ConsumerRecordRecoverer deadLetterRecoverer,
            int processingBatchSize) {
        this(
                objectMapper,
                productProjectionReader,
                productIndexingService,
                workerPool,
                deadLetterRecoverer,
                processingBatchSize,
                new SimpleMeterRegistry());
    }

    @Autowired
    public ProductChangeConsumer(
            ObjectMapper objectMapper,
            ProductProjectionReader productProjectionReader,
            ProductIndexingService productIndexingService,
            ShardedWorkerPool workerPool,
            ConsumerRecordRecoverer deadLetterRecoverer,
            @Value("${search-indexer.cdc.processing-batch-size:50}") int processingBatchSize,
            MeterRegistry meterRegistry) {
        if (processingBatchSize < 1 || processingBatchSize > 1000) {
            throw new IllegalArgumentException("search-indexer.cdc.processing-batch-size must be between 1 and 1000");
        }
        this.objectMapper = objectMapper;
        this.productProjectionReader = productProjectionReader;
        this.productIndexingService = productIndexingService;
        this.workerPool = workerPool;
        this.deadLetterRecoverer = deadLetterRecoverer;
        this.processingBatchSize = processingBatchSize;
        this.meterRegistry = meterRegistry;
    }

    @KafkaListener(
            topics = "${search-indexer.cdc.topic:product-changes}",
            groupId = "${spring.kafka.consumer.group-id:product-search-indexer}",
            concurrency = "${search-indexer.cdc.concurrency:1}",
            autoStartup = "false")
    public void consume(List<ConsumerRecord<String, String>> records, Acknowledgment acknowledgment) {
        if (records == null || records.isEmpty()) {
            return;
        }

        Timer.Sample batchTimer = Timer.start(meterRegistry);
        String batchOutcome = "success";
        meterRegistry.counter("search_indexer.cdc.records.received").increment(records.size());

        try {
            List<ResolvedRecord> resolvedRecords = resolveBatch(records);
            Map<Long, List<ConsumerRecord<String, String>>> recordsByProductId = new LinkedHashMap<>();
            Set<RecordKey> sentToDlt = ConcurrentHashMap.newKeySet();
            int totalProductEvents = 0;

            for (ResolvedRecord resolved : resolvedRecords) {
                if (resolved.record().value() == null) {
                    meterRegistry.counter("search_indexer.cdc.records.tombstone").increment();
                    continue;
                }
                if (resolved.poisonError() != null) {
                    log.error("Isolating malformed CDC record from {}-{} at offset {} to DLT",
                            resolved.record().topic(), resolved.record().partition(), resolved.record().offset(),
                            resolved.poisonError());
                    meterRegistry.counter("search_indexer.cdc.records.poison_dlt", "stage", "parse").increment();
                    publishToDltOnce(resolved.record(), resolved.poisonError(), sentToDlt);
                    continue;
                }
                totalProductEvents += resolved.productIds().size();
                for (Long productId : resolved.productIds()) {
                    recordsByProductId.computeIfAbsent(productId, ignored -> new ArrayList<>()).add(resolved.record());
                }
            }

            if (recordsByProductId.isEmpty()) {
                batchOutcome = "empty";
                acknowledgment.acknowledge();
                return;
            }

            int coalescedSaved = Math.max(0, totalProductEvents - recordsByProductId.size());
            if (coalescedSaved > 0) {
                meterRegistry.counter("search_indexer.cdc.records.coalesced_saved").increment(coalescedSaved);
            }

            Map<Integer, List<Long>> productIdsByShard = new LinkedHashMap<>();
            for (Long productId : recordsByProductId.keySet()) {
                productIdsByShard.computeIfAbsent(workerPool.shardFor(productId), ignored -> new ArrayList<>())
                        .add(productId);
            }

            List<CompletableFuture<Map<Long, String>>> shardFutures = new ArrayList<>(productIdsByShard.size());
            for (Map.Entry<Integer, List<Long>> entry : productIdsByShard.entrySet()) {
                int shard = entry.getKey();
                List<Long> shardProductIds = entry.getValue();
                shardFutures.add(workerPool.supplyShard(
                        shard,
                        () -> processShard(shardProductIds, recordsByProductId, sentToDlt)));
            }

            awaitAllShards(shardFutures, records.size(), recordsByProductId.size());
            acknowledgment.acknowledge();
        } catch (RuntimeException ex) {
            batchOutcome = "error";
            throw ex;
        } finally {
            batchTimer.stop(Timer.builder("search_indexer.cdc.batch.duration")
                    .tag("outcome", batchOutcome)
                    .register(meterRegistry));
        }
    }

    private List<ResolvedRecord> resolveBatch(List<ConsumerRecord<String, String>> records) {
        if (records.size() == 1 || workerPool.workerCount() == 1) {
            List<ResolvedRecord> results = new ArrayList<>(records.size());
            for (ConsumerRecord<String, String> record : records) {
                results.add(resolveSingleRecord(record));
            }
            return results;
        }

        List<CompletableFuture<ResolvedRecord>> futures = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            ConsumerRecord<String, String> record = records.get(i);
            futures.add(workerPool.supplyShard(i, () -> resolveSingleRecord(record)));
        }

        List<ResolvedRecord> results = new ArrayList<>(records.size());
        try {
            for (CompletableFuture<ResolvedRecord> future : futures) {
                results.add(future.join());
            }
            return results;
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("Product CDC dependency resolution failed", cause);
        }
    }

    private ResolvedRecord resolveSingleRecord(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            return new ResolvedRecord(record, Set.of(), null);
        }

        try {
            Set<Long> productIds = extractAffectedProductIds(record.value());
            return new ResolvedRecord(record, productIds, null);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return new ResolvedRecord(record, Set.of(), e);
        }
    }

    private Set<Long> extractAffectedProductIds(String json) throws JsonProcessingException {
        JsonNode root = objectMapper.readTree(json);
        JsonNode event = root.has("payload") ? root.get("payload") : root;
        String table = event.path("source").path("table").asText(null);
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("CDC event is missing source.table");
        }

        JsonNode before = event.path("before");
        JsonNode after = event.path("after");
        Set<Long> affectedProductIds = new LinkedHashSet<>();
        affectedProductIds.addAll(productProjectionReader.findAffectedProductIds(table, before));
        affectedProductIds.addAll(productProjectionReader.findAffectedProductIds(table, after));
        return affectedProductIds;
    }

    private Map<Long, String> processShard(
            List<Long> shardProductIds,
            Map<Long, List<ConsumerRecord<String, String>>> recordsByProductId,
            Set<RecordKey> sentToDlt) throws IOException {
        Map<Long, String> retryableFailures = new LinkedHashMap<>();

        for (int start = 0; start < shardProductIds.size(); start += processingBatchSize) {
            int end = Math.min(start + processingBatchSize, shardProductIds.size());
            List<Long> chunk = shardProductIds.subList(start, end);

            List<ProductDocument> products = productProjectionReader.findProductsByIds(chunk);
            Set<Long> foundIds = new LinkedHashSet<>(products.size());
            for (ProductDocument product : products) {
                foundIds.add(product.id());
            }

            List<Long> deleteIds = new ArrayList<>();
            for (Long productId : chunk) {
                if (!foundIds.contains(productId)) {
                    deleteIds.add(productId);
                }
            }

            BulkSyncResult result = productIndexingService.bulkSync(products, deleteIds);
            int permanentCount = result.permanentFailures().size();
            int retryableCount = result.retryableFailures().size();
            int succeededUpserts = Math.max(0, products.size() - permanentCount - retryableCount);
            if (succeededUpserts > 0) {
                meterRegistry.counter("search_indexer.cdc.products.synced", "action", "upsert")
                        .increment(succeededUpserts);
            }
            if (!deleteIds.isEmpty() && permanentCount == 0 && retryableCount == 0) {
                meterRegistry.counter("search_indexer.cdc.products.synced", "action", "delete")
                        .increment(deleteIds.size());
            }

            if (!result.permanentFailures().isEmpty()) {
                meterRegistry.counter("search_indexer.cdc.products.synced", "action", "permanent_error")
                        .increment(result.permanentFailures().size());
                for (Map.Entry<Long, String> failure : result.permanentFailures().entrySet()) {
                    Long poisonProductId = failure.getKey();
                    String reason = failure.getValue();
                    IllegalArgumentException poisonException = new IllegalArgumentException(
                            "Permanent OpenSearch indexing error for product " + poisonProductId + ": " + reason);
                    List<ConsumerRecord<String, String>> poisonRecords =
                            recordsByProductId.getOrDefault(poisonProductId, List.of());
                    for (ConsumerRecord<String, String> poisonRecord : poisonRecords) {
                        log.error("Isolating poison product {} record {}-{}@offset {} to DLT: {}",
                                poisonProductId, poisonRecord.topic(), poisonRecord.partition(),
                                poisonRecord.offset(), reason);
                        meterRegistry.counter("search_indexer.cdc.records.poison_dlt", "stage", "opensearch")
                                .increment();
                        publishToDltOnce(poisonRecord, poisonException, sentToDlt);
                    }
                }
            }

            if (result.hasRetryableFailures()) {
                meterRegistry.counter("search_indexer.cdc.products.synced", "action", "retryable_error")
                        .increment(result.retryableFailures().size());
                retryableFailures.putAll(result.retryableFailures());
            }
        }

        return retryableFailures;
    }

    private void awaitAllShards(
            List<CompletableFuture<Map<Long, String>>> shardFutures,
            int recordCount,
            int uniqueProductCount) {
        Map<Long, String> allRetryableFailures = new LinkedHashMap<>();
        try {
            for (CompletableFuture<Map<Long, String>> future : shardFutures) {
                Map<Long, String> shardRetryables = future.join();
                if (shardRetryables != null && !shardRetryables.isEmpty()) {
                    allRetryableFailures.putAll(shardRetryables);
                }
            }
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            log.error("Failed to index CDC batch of {} records ({} unique products)",
                    recordCount, uniqueProductCount, cause);
            throw new IllegalStateException("Product CDC batch indexing failed", cause);
        }

        if (!allRetryableFailures.isEmpty()) {
            log.error("Retryable OpenSearch bulk failures for {} product(s) in batch of {} records: {}",
                    allRetryableFailures.size(), recordCount, allRetryableFailures);
            throw new IllegalStateException(
                    "Retryable OpenSearch bulk failures for products: " + allRetryableFailures.keySet());
        }
    }

    private void publishToDltOnce(
            ConsumerRecord<String, String> record,
            Exception exception,
            Set<RecordKey> sentToDlt) {
        RecordKey key = new RecordKey(record.topic(), record.partition(), record.offset());
        if (sentToDlt.add(key)) {
            deadLetterRecoverer.accept(record, exception);
        }
    }

    private record ResolvedRecord(
            ConsumerRecord<String, String> record,
            Set<Long> productIds,
            Exception poisonError
    ) {}

    private record RecordKey(String topic, int partition, long offset) {}
}
