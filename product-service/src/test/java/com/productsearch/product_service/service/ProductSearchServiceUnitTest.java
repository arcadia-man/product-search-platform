package com.productsearch.product_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import com.productsearch.product_service.dto.ProductResponse;
import com.productsearch.product_service.dto.ProductSearchRequest;
import com.productsearch.product_service.entity.Brand;
import com.productsearch.product_service.entity.Product;
import com.productsearch.product_service.repository.ProductRepository;

class ProductSearchServiceUnitTest {

    private ProductRepository productRepository;
    private ProductSearchService service;

    @BeforeEach
    void setUp() {
        productRepository = mock(ProductRepository.class);
        service = new ProductSearchService(productRepository);
    }

    @Test
    void sanitizesSortFieldsTrimsFiltersClampsPageSizeAndMapsEntity() {
        Product entity = sampleEntity();
        when(productRepository.searchProducts(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(entity), PageRequest.of(0, 100), 1));

        ProductSearchRequest req = new ProductSearchRequest(
                "  iphone  ", "   ", " Apple ", 1L, " Electronics ", 2L,
                " APL-IP16 ", "  ", " A18 ", BigDecimal.TEN, BigDecimal.valueOf(100000), true);

        Pageable unsafePageable = PageRequest.of(0, 500, Sort.by(
                Sort.Order.desc("DROP_TABLE_INJECTION"),
                Sort.Order.asc("price")));

        Page<ProductResponse> result = service.search(req, unsafePageable);

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(productRepository).searchProducts(
                eq("iphone"),
                isNull(),
                eq("Apple"),
                eq(1L),
                eq("Electronics"),
                eq(2L),
                eq("APL-IP16"),
                isNull(),
                eq("A18"),
                eq(BigDecimal.TEN),
                eq(BigDecimal.valueOf(100000)),
                eq(true),
                pageableCaptor.capture());

        Pageable normalized = pageableCaptor.getValue();
        assertThat(normalized.getPageSize()).isEqualTo(100);
        assertThat(normalized.getSort().getOrderFor("DROP_TABLE_INJECTION")).isNull();
        assertThat(normalized.getSort().getOrderFor("price")).isNotNull();
        assertThat(normalized.getSort().getOrderFor("price").getDirection()).isEqualTo(Sort.Direction.ASC);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).name()).isEqualTo("iPhone 16");
        assertThat(result.getContent().get(0).brand()).isEqualTo("Apple");
    }

    @Test
    void defaultsSortToCreatedAtDescWhenAllSortFieldsAreDisallowed() {
        when(productRepository.searchProducts(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Page.empty());

        ProductSearchRequest emptyReq = new ProductSearchRequest(
                null, null, null, null, null, null, null, null, null, null, null, null);

        service.search(emptyReq, PageRequest.of(0, 20, Sort.by("unknownField")));

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(productRepository).searchProducts(
                isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                pageableCaptor.capture());

        Sort.Order createdAtOrder = pageableCaptor.getValue().getSort().getOrderFor("createdAt");
        assertThat(createdAtOrder).isNotNull();
        assertThat(createdAtOrder.getDirection()).isEqualTo(Sort.Direction.DESC);
    }

    private Product sampleEntity() {
        Brand brand = new Brand();
        brand.setId(1L);
        brand.setName("Apple");
        brand.setSlug("apple");

        Product product = new Product();
        product.setId(1L);
        product.setName("iPhone 16");
        product.setSlug("iphone-16");
        product.setDescription("Flagship smartphone");
        product.setSku("APL-IP16");
        product.setBrand(brand);
        product.setPrice(BigDecimal.valueOf(79999));
        product.setStatus("ACTIVE");
        product.setCategories(Set.of());
        product.setVariants(Set.of());
        product.setPrices(Set.of());
        product.setAttributes(Set.of());
        product.setComponents(Set.of());
        product.setCreatedAt(LocalDateTime.now());
        product.setUpdatedAt(LocalDateTime.now());
        return product;
    }
}
