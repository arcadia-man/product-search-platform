package com.productsearch.search_indexer.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.support.Acknowledgment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productsearch.search_indexer.config.ShardedWorkerPool;
import com.productsearch.search_indexer.document.ProductDocument;
import com.productsearch.search_indexer.service.ProductIndexingService;
import com.productsearch.search_indexer.service.ProductIndexingService.BulkSyncResult;
import com.productsearch.search_indexer.service.ProductProjectionReader;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ProductChangeConsumerTest {

    private final ProductProjectionReader productProjectionReader = mock(ProductProjectionReader.class);
    private final ProductIndexingService productIndexingService = mock(ProductIndexingService.class);
    private final ConsumerRecordRecoverer deadLetterRecoverer = mock(ConsumerRecordRecoverer.class);
    private final Acknowledgment acknowledgment = mock(Acknowledgment.class);

    private ShardedWorkerPool workerPool;
    private SimpleMeterRegistry meterRegistry;
    private ProductChangeConsumer consumer;

    @BeforeEach
    void setUp() {
        workerPool = new ShardedWorkerPool(4, 16);
        meterRegistry = new SimpleMeterRegistry();
        consumer = new ProductChangeConsumer(
                new ObjectMapper(),
                productProjectionReader,
                productIndexingService,
                workerPool,
                deadLetterRecoverer,
                50,
                meterRegistry);
    }

    @AfterEach
    void tearDown() {
        workerPool.destroy();
    }

    @Test
    void coalescesDuplicateProductUpdatesInABatchAndAcknowledgesAfterBulkWrite() throws Exception {
        ProductDocument document = product(1L);
        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenReturn(Set.of(1L));
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenReturn(List.of(document));
        when(productIndexingService.bulkSync(anyList(), anyCollection()))
                .thenReturn(new BulkSyncResult(1, Map.of(), Map.of()));

        consumer.consume(List.of(record(0L, 1L), record(1L, 1L), record(2L, 1L)), acknowledgment);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> idsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(productProjectionReader, times(1)).findProductsByIds(idsCaptor.capture());
        assertThat(idsCaptor.getValue()).containsExactly(1L);

        verify(productIndexingService, times(1)).bulkSync(List.of(document), List.of());
        verify(deadLetterRecoverer, never()).accept(any(), any());
        verify(acknowledgment, times(1)).acknowledge();
        assertThat(meterRegistry.counter("search_indexer.cdc.records.coalesced_saved").count()).isEqualTo(2.0);
        assertThat(meterRegistry.counter("search_indexer.cdc.records.received").count()).isEqualTo(3.0);
    }

    @Test
    void routesSameProductIdToConsistentSingleWorkerThreadAcrossConcurrentShards() throws Exception {
        Set<Long> seenIds = ConcurrentHashMap.newKeySet();
        Map<Long, String> threadByProductId = new ConcurrentHashMap<>();

        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenAnswer(invocation -> {
                    JsonNode row = invocation.getArgument(1);
                    return row.has("id") ? Set.of(row.get("id").asLong()) : Set.of();
                });
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenAnswer(invocation -> {
                    Collection<Long> ids = invocation.getArgument(0);
                    String threadName = Thread.currentThread().getName();
                    for (Long id : ids) {
                        seenIds.add(id);
                        threadByProductId.put(id, threadName);
                    }
                    // Product 5 is deleted in MySQL; others exist
                    return ids.stream().filter(id -> id != 5L).map(this::product).toList();
                });
        when(productIndexingService.bulkSync(anyList(), anyCollection()))
                .thenAnswer(invocation -> {
                    List<ProductDocument> upserts = invocation.getArgument(0);
                    Collection<Long> deletes = invocation.getArgument(1);
                    return new BulkSyncResult(upserts.size() + deletes.size(), Map.of(), Map.of());
                });

        // Products 1 and 5 map to shard 1 (1 % 4 == 5 % 4 == 1), while 2, 3, 4 map to shards 2, 3, 0
        consumer.consume(List.of(
                record(0L, 1L),
                record(1L, 2L),
                record(2L, 3L),
                record(3L, 4L),
                record(4L, 5L)), acknowledgment);

        assertThat(seenIds).containsExactlyInAnyOrder(1L, 2L, 3L, 4L, 5L);
        assertThat(threadByProductId.get(1L)).isEqualTo(threadByProductId.get(5L));
        assertThat(threadByProductId.values().stream().distinct().count()).isGreaterThan(1);
        verify(productIndexingService).bulkSync(eq(List.of(product(1L))), eq(List.of(5L)));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void isolatesMalformedPoisonRecordToDltWithoutBlockingValidRecordsInBatch() throws Exception {
        ProductDocument document = product(1L);
        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenReturn(Set.of(1L));
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenReturn(List.of(document));
        when(productIndexingService.bulkSync(anyList(), anyCollection()))
                .thenReturn(new BulkSyncResult(1, Map.of(), Map.of()));

        ConsumerRecord<String, String> malformed = new ConsumerRecord<>(
                "product-changes", 0, 1L, "bad", "{not-valid-json");

        consumer.consume(List.of(record(0L, 1L), malformed), acknowledgment);

        verify(productIndexingService).bulkSync(List.of(document), List.of());
        verify(deadLetterRecoverer, times(1)).accept(eq(malformed), any(Exception.class));
        verify(acknowledgment).acknowledge();
    }

    @Test
    void isolatesPermanentOpenSearchPoisonProductToDltWhileIndexingHealthyProducts() throws Exception {
        ProductDocument healthy = product(1L);
        ProductDocument poison = product(5L);

        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenAnswer(invocation -> {
                    JsonNode row = invocation.getArgument(1);
                    return row.has("id") ? Set.of(row.get("id").asLong()) : Set.of();
                });
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenReturn(List.of(healthy, poison));
        when(productIndexingService.bulkSync(anyList(), anyCollection()))
                .thenReturn(new BulkSyncResult(
                        1,
                        Map.of(5L, "status=400, type=mapper_parsing_exception, reason=invalid field"),
                        Map.of()));

        ConsumerRecord<String, String> healthyRecord = record(0L, 1L);
        ConsumerRecord<String, String> poisonRecord = record(1L, 5L);

        consumer.consume(List.of(healthyRecord, poisonRecord), acknowledgment);

        verify(deadLetterRecoverer, times(1)).accept(eq(poisonRecord), any(IllegalArgumentException.class));
        verify(deadLetterRecoverer, never()).accept(eq(healthyRecord), any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void doesNotAcknowledgeBatchWhenOpenSearchWriteFailsWithIoException() throws Exception {
        ProductDocument document = product(1L);
        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenReturn(Set.of(1L));
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenReturn(List.of(document));
        doThrow(new IOException("OpenSearch unavailable"))
                .when(productIndexingService).bulkSync(anyList(), anyCollection());

        assertThatThrownBy(() -> consumer.consume(List.of(record(0L, 1L)), acknowledgment))
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(IOException.class);
        verify(deadLetterRecoverer, never()).accept(any(), any());
        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void doesNotAcknowledgeBatchWhenOpenSearchReturnsRetryableBulkFailure() throws Exception {
        ProductDocument document = product(1L);
        when(productProjectionReader.findAffectedProductIds(eq("products"), any(JsonNode.class)))
                .thenReturn(Set.of(1L));
        when(productProjectionReader.findProductsByIds(anyCollection()))
                .thenReturn(List.of(document));
        when(productIndexingService.bulkSync(anyList(), anyCollection()))
                .thenReturn(new BulkSyncResult(
                        0,
                        Map.of(),
                        Map.of(1L, "status=429, type=es_rejected_execution_exception, reason=queue full")));

        assertThatThrownBy(() -> consumer.consume(List.of(record(0L, 1L)), acknowledgment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Retryable OpenSearch bulk failures");
        verify(deadLetterRecoverer, never()).accept(any(), any());
        verify(acknowledgment, never()).acknowledge();
    }

    private ConsumerRecord<String, String> record(long offset, long productId) {
        String value = """
                {
                  "payload": {
                    "before": {"id": %d},
                    "after": {"id": %d},
                    "source": {"table": "products"},
                    "op": "u"
                  }
                }
                """.formatted(productId, productId);
        return new ConsumerRecord<>("product-changes", 0, offset, Long.toString(productId), value);
    }

    private ProductDocument product(long id) {
        return new ProductDocument(
                id,
                "Test product " + id,
                "test-product-" + id,
                "Test description",
                "TEST-" + id,
                "Test brand",
                new ProductDocument.BrandDetail(1L, "Test brand", "test-brand"),
                List.of(),
                List.of(),
                BigDecimal.ONE,
                "ACTIVE",
                false,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                null
        );
    }
}
