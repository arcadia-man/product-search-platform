package com.productsearch.search_indexer.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.OperationType;
import org.opensearch.client.opensearch.indices.CreateIndexRequest;
import org.opensearch.client.opensearch.indices.CreateIndexResponse;
import org.opensearch.client.opensearch.indices.DeleteIndexRequest;
import org.opensearch.client.opensearch.indices.DeleteIndexResponse;
import org.opensearch.client.opensearch.indices.ExistsRequest;
import org.opensearch.client.opensearch.indices.GetAliasRequest;
import org.opensearch.client.opensearch.indices.GetAliasResponse;
import org.opensearch.client.opensearch.indices.OpenSearchIndicesClient;
import org.opensearch.client.opensearch.indices.UpdateAliasesRequest;
import org.opensearch.client.opensearch.indices.UpdateAliasesResponse;
import org.opensearch.client.opensearch.indices.get_alias.IndexAliases;
import org.opensearch.client.transport.endpoints.BooleanResponse;
import org.springframework.test.util.ReflectionTestUtils;

import com.productsearch.search_indexer.config.ShardedWorkerPool;
import com.productsearch.search_indexer.document.ProductDocument;
import com.productsearch.search_indexer.service.ProductIndexingService.BulkSyncResult;

class ProductIndexingServiceTest {

    private final ProductProjectionReader projectionReader = mock(ProductProjectionReader.class);
    private final OpenSearchClient openSearchClient = mock(OpenSearchClient.class);
    private final OpenSearchIndicesClient indicesClient = mock(OpenSearchIndicesClient.class);

    private ShardedWorkerPool workerPool;
    private ProductIndexingService indexingService;

    @BeforeEach
    void setUp() {
        workerPool = new ShardedWorkerPool(2, 8);
        when(openSearchClient.indices()).thenReturn(indicesClient);
        indexingService = new ProductIndexingService(projectionReader, openSearchClient, workerPool);
        ReflectionTestUtils.setField(indexingService, "indexName", "products");
        ReflectionTestUtils.setField(indexingService, "batchSize", 2);
    }

    @AfterEach
    void tearDown() {
        workerPool.destroy();
    }

    @Test
    void classifiesPermanentAndRetryableErrorsFromOpenSearchBulkResponse() throws Exception {
        BulkResponse response = BulkResponse.of(b -> b
                .took(5)
                .errors(true)
                .items(List.of(
                        BulkResponseItem.of(item -> item
                                .operationType(OperationType.Index)
                                .index("products")
                                .id("1")
                                .status(200)),
                        BulkResponseItem.of(item -> item
                                .operationType(OperationType.Index)
                                .index("products")
                                .id("2")
                                .status(400)
                                .error(ErrorCause.of(err -> err
                                        .type("mapper_parsing_exception")
                                        .reason("failed to parse field")))),
                        BulkResponseItem.of(item -> item
                                .operationType(OperationType.Index)
                                .index("products")
                                .id("3")
                                .status(429)
                                .error(ErrorCause.of(err -> err
                                        .type("es_rejected_execution_exception")
                                        .reason("rejected execution")))))));

        when(openSearchClient.bulk(any(BulkRequest.class))).thenReturn(response);

        BulkSyncResult result = indexingService.bulkSync(
                List.of(product(1L), product(2L), product(3L)),
                List.of());

        assertThat(result.succeededCount()).isEqualTo(1);
        assertThat(result.permanentFailures()).containsOnlyKeys(2L);
        assertThat(result.permanentFailures().get(2L)).contains("mapper_parsing_exception");
        assertThat(result.retryableFailures()).containsOnlyKeys(3L);
        assertThat(result.retryableFailures().get(3L)).contains("es_rejected_execution_exception");
        assertThat(result.hasRetryableFailures()).isTrue();
    }

    @Test
    void rebuildsAllProductsConcurrentlySwitchesAliasAndDeletesOldIndex() throws Exception {
        when(indicesClient.create(any(CreateIndexRequest.class)))
                .thenReturn(CreateIndexResponse.of(r -> r.acknowledged(true).shardsAcknowledged(true).index("tmp")));
        when(indicesClient.exists(any(ExistsRequest.class)))
                .thenReturn(new BooleanResponse(true));
        when(indicesClient.getAlias(any(GetAliasRequest.class)))
                .thenReturn(GetAliasResponse.of(r -> r.result(
                        Map.of("products-old", IndexAliases.of(a -> a.aliases(Map.of()))))));
        when(indicesClient.updateAliases(any(UpdateAliasesRequest.class)))
                .thenReturn(UpdateAliasesResponse.of(r -> r.acknowledged(true)));
        when(indicesClient.delete(any(DeleteIndexRequest.class)))
                .thenReturn(DeleteIndexResponse.of(r -> r.acknowledged(true)));

        when(projectionReader.findProductIdsAfterId(0L, 2)).thenReturn(List.of(1L, 2L));
        when(projectionReader.findProductIdsAfterId(2L, 2)).thenReturn(List.of(3L));
        when(projectionReader.findProductIdsAfterId(3L, 2)).thenReturn(List.of());
        when(projectionReader.findProductsByIds(List.of(1L, 2L))).thenReturn(List.of(product(1L), product(2L)));
        when(projectionReader.findProductsByIds(List.of(3L))).thenReturn(List.of(product(3L)));

        when(openSearchClient.bulk(any(BulkRequest.class)))
                .thenReturn(BulkResponse.of(b -> b.took(1).errors(false).items(List.of())));

        int synced = indexingService.rebuildAllProducts();

        assertThat(synced).isEqualTo(3);
        verify(openSearchClient, times(2)).bulk(any(BulkRequest.class));
        verify(indicesClient).updateAliases(any(UpdateAliasesRequest.class));
        verify(indicesClient).delete(any(DeleteIndexRequest.class));
    }

    @Test
    void cleansUpTemporaryIndexWithoutSwitchingAliasWhenBulkSyncFails() throws Exception {
        when(indicesClient.create(any(CreateIndexRequest.class)))
                .thenReturn(CreateIndexResponse.of(r -> r.acknowledged(true).shardsAcknowledged(true).index("tmp")));
        when(indicesClient.delete(any(DeleteIndexRequest.class)))
                .thenReturn(DeleteIndexResponse.of(r -> r.acknowledged(true)));
        when(projectionReader.findProductIdsAfterId(anyLong(), anyInt()))
                .thenReturn(List.of(1L))
                .thenReturn(List.of());
        when(projectionReader.findProductsByIds(List.of(1L))).thenReturn(List.of(product(1L)));
        when(openSearchClient.bulk(any(BulkRequest.class)))
                .thenThrow(new IOException("OpenSearch down"));

        assertThatThrownBy(() -> indexingService.rebuildAllProducts())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("OpenSearch down");

        verify(indicesClient, never()).updateAliases(any(UpdateAliasesRequest.class));
        verify(indicesClient, times(1)).delete(any(DeleteIndexRequest.class));
    }

    private ProductDocument product(long id) {
        return new ProductDocument(
                id,
                "Test product " + id,
                "test-product-" + id,
                "Description",
                "SKU-" + id,
                "Brand",
                new ProductDocument.BrandDetail(1L, "Brand", "brand"),
                List.of(),
                List.of(),
                BigDecimal.TEN,
                "ACTIVE",
                true,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                null
        );
    }
}
