package com.productsearch.product_service.controller;

import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.productsearch.product_service.dto.ProductResponse;
import com.productsearch.product_service.dto.ProductSearchRequest;
import com.productsearch.product_service.dto.ProductSuggestionsResponse;
import com.productsearch.product_service.service.ProductOpenSearchService;
import com.productsearch.product_service.service.ProductSearchService;
import com.productsearch.product_service.service.ProductSuggestionService;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/products")
public class ProductController {

    private final ProductSearchService productSearchService;
    private final ProductSuggestionService productSuggestionService;
    private final ProductOpenSearchService productOpenSearchService;
    private final MeterRegistry meterRegistry;

    public ProductController(
            ProductSearchService productSearchService,
            ProductSuggestionService productSuggestionService,
            ProductOpenSearchService productOpenSearchService) {
        this(productSearchService, productSuggestionService, productOpenSearchService, new SimpleMeterRegistry());
    }

    @Autowired
    public ProductController(
            ProductSearchService productSearchService,
            ProductSuggestionService productSuggestionService,
            ProductOpenSearchService productOpenSearchService,
            MeterRegistry meterRegistry) {
        this.productSearchService = productSearchService;
        this.productSuggestionService = productSuggestionService;
        this.productOpenSearchService = productOpenSearchService;
        this.meterRegistry = meterRegistry;
    }

    @GetMapping("/search/db")
    public Page<ProductResponse> searchProducts(
            @Valid @ModelAttribute ProductSearchRequest request,
            @PageableDefault(
                    size = 20,
                    sort = "createdAt",
                    direction = Sort.Direction.DESC
            ) Pageable pageable
    ) {
        return timed("product.search.duration", "db", () -> productSearchService.search(request, pageable));
    }

    @GetMapping({"/suggestions", "/suggestions/db"})
    public ProductSuggestionsResponse getSuggestions(
            @RequestParam("q") String keyword) {
        return timed("product.suggestions.duration", "db", () -> productSuggestionService.getSuggestions(keyword));
    }

    @GetMapping({"/search/os", "/search"})
    public Page<ProductResponse> searchOpenSearch(
            @Valid @ModelAttribute ProductSearchRequest request,
            @PageableDefault(
                    size = 20,
                    sort = "createdAt",
                    direction = Sort.Direction.DESC
            ) Pageable pageable
    ) {
        return timed("product.search.duration", "os", () -> productOpenSearchService.search(request, pageable));
    }

    @GetMapping("/suggestions/os")
    public ProductSuggestionsResponse getOpenSearchSuggestions(
            @RequestParam("q") String keyword) {
        return timed("product.suggestions.duration", "os", () -> productOpenSearchService.getSuggestions(keyword));
    }

    private <T> T timed(String metricName, String engine, Supplier<T> action) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "success";
        try {
            return action.get();
        } catch (RuntimeException ex) {
            outcome = "error";
            throw ex;
        } finally {
            sample.stop(Timer.builder(metricName)
                    .tag("engine", engine)
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }
}
