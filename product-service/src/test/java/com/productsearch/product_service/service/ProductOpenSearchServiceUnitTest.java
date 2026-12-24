package com.productsearch.product_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.client.opensearch.core.search.TotalHitsRelation;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;

import com.productsearch.product_service.dto.ProductResponse;
import com.productsearch.product_service.dto.ProductSearchRequest;
import com.productsearch.product_service.dto.ProductSuggestionsResponse;

class ProductOpenSearchServiceUnitTest {

    private OpenSearchClient openSearchClient;
    private ProductOpenSearchService service;

    @BeforeEach
    void setUp() {
        openSearchClient = mock(OpenSearchClient.class);
        service = new ProductOpenSearchService(openSearchClient);
        ReflectionTestUtils.setField(service, "indexName", "products");
    }

    @Test
    void buildsCaseInsensitiveFiltersClampsPageSizeAndMapsResults() throws Exception {
        ProductResponse sample = sampleProduct(1L, "iPhone 16", "Apple", "Electronics", "APL-IP16");
        SearchResponse<ProductResponse> osResponse = SearchResponse.searchResponseOf(sr -> sr
                .took(4)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).skipped(0).failed(0))
                .hits(h -> h
                        .total(t -> t.value(101).relation(TotalHitsRelation.Eq))
                        .hits(Hit.of(hit -> hit.index("products").id("1").source(sample)))));

        when(openSearchClient.search(any(SearchRequest.class), eq(ProductResponse.class))).thenReturn(osResponse);

        ProductSearchRequest req = new ProductSearchRequest(
                "apple", null, "apple", null, "electronics", null,
                "apl-ip16", null, null, BigDecimal.valueOf(100), BigDecimal.valueOf(90000), true);

        Page<ProductResponse> result = service.search(
                req,
                PageRequest.of(1, 500, Sort.by(Sort.Order.asc("price"))));

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(openSearchClient).search(captor.capture(), eq(ProductResponse.class));

        SearchRequest captured = captor.getValue();
        assertThat(captured.index()).containsExactly("products");
        assertThat(captured.size()).isEqualTo(100);
        assertThat(captured.from()).isEqualTo(100);
        assertThat(captured.sort().get(0).field().order()).isEqualTo(SortOrder.Asc);

        List<Query> filters = captured.query().bool().filter();
        assertThat(filters).anyMatch(q -> q.isTerm() && Boolean.TRUE.equals(q.term().caseInsensitive()));
        assertThat(result.getSize()).isEqualTo(100);
        assertThat(result.getTotalElements()).isEqualTo(101);
        assertThat(result.getContent()).containsExactly(sample);
    }

    @Test
    void throwsRuntimeExceptionWhenOpenSearchSearchFails() throws Exception {
        when(openSearchClient.search(any(SearchRequest.class), eq(ProductResponse.class)))
                .thenThrow(new IOException("Connection refused"));

        ProductSearchRequest emptyReq = new ProductSearchRequest(
                null, null, null, null, null, null, null, null, null, null, null, null);

        assertThatThrownBy(() -> service.search(emptyReq, PageRequest.of(0, 20)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("OpenSearch query failed");
    }

    @Test
    void returnsEmptySuggestionsWithoutCallingOpenSearchForBlankKeyword() throws Exception {
        ProductSuggestionsResponse response = service.getSuggestions("   ");

        assertThat(response.suggestions()).isEmpty();
        verify(openSearchClient, never()).search(any(SearchRequest.class), eq(ProductResponse.class));
    }

    @Test
    void buildsCaseInsensitiveSuggestionWildcardsDeduplicatesAndCapsAtTen() throws Exception {
        ProductResponse p1 = sampleProduct(1L, "Apple iPhone 16", "Apple", "Electronics", "APL-IP16");
        ProductResponse p2 = sampleProduct(2L, "Apple AirPods Pro", "Apple", "Apple Audio", "APL-APP2");
        SearchResponse<ProductResponse> osResponse = SearchResponse.searchResponseOf(sr -> sr
                .took(3)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).skipped(0).failed(0))
                .hits(h -> h
                        .total(t -> t.value(2).relation(TotalHitsRelation.Eq))
                        .hits(List.of(
                                Hit.of(hit -> hit.index("products").id("1").source(p1)),
                                Hit.of(hit -> hit.index("products").id("2").source(p2))))));

        when(openSearchClient.search(any(SearchRequest.class), eq(ProductResponse.class))).thenReturn(osResponse);

        ProductSuggestionsResponse result = service.getSuggestions("app");

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(openSearchClient).search(captor.capture(), eq(ProductResponse.class));
        List<Query> shouldClauses = captor.getValue().query().bool().should();
        assertThat(shouldClauses.stream().filter(Query::isWildcard))
                .isNotEmpty()
                .allSatisfy(q -> assertThat(q.wildcard().caseInsensitive()).isTrue());

        assertThat(result.suggestions()).hasSizeLessThanOrEqualTo(10);
        assertThat(result.suggestions().stream().filter(s -> "brand".equals(s.key()) && "Apple".equals(s.value())))
                .hasSize(1);
        assertThat(result.suggestions()).anyMatch(s -> "sku".equals(s.key()) && "APL-APP2".equals(s.value()));
    }

    @Test
    void returnsEmptySuggestionsWhenOpenSearchThrowsIoException() throws Exception {
        when(openSearchClient.search(any(SearchRequest.class), eq(ProductResponse.class)))
                .thenThrow(new IOException("Timeout"));

        ProductSuggestionsResponse result = service.getSuggestions("apple");

        assertThat(result.suggestions()).isEmpty();
    }

    private ProductResponse sampleProduct(Long id, String name, String brand, String category, String sku) {
        return new ProductResponse(
                id,
                name,
                name.toLowerCase().replace(" ", "-"),
                "Official " + brand + " flagship hardware",
                sku,
                brand,
                new ProductResponse.BrandDto(1L, brand, brand.toLowerCase()),
                List.of(category),
                List.of(new ProductResponse.CategoryDto(1L, category, category.toLowerCase())),
                BigDecimal.valueOf(79999),
                "ACTIVE",
                true,
                List.of(),
                List.of(),
                List.of(new ProductResponse.AttributeDto(1L, "Edition", "AppleCare Ready")),
                List.of(),
                LocalDateTime.now(),
                LocalDateTime.now()
        );
    }
}
