package com.productsearch.search_indexer.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

class ProductProjectionReaderUnitTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private JdbcTemplate jdbcTemplate;
    private NamedParameterJdbcTemplate namedParameterJdbcTemplate;
    private ProductProjectionReader reader;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        namedParameterJdbcTemplate = mock(NamedParameterJdbcTemplate.class);
        reader = new ProductProjectionReader(jdbcTemplate, namedParameterJdbcTemplate);
    }

    @Test
    void resolvesDirectProductIdWithoutDatabaseQueries() throws Exception {
        Set<Long> direct = reader.findAffectedProductIds("products", objectMapper.readTree("{\"id\": 42}"));
        assertThat(direct).containsExactly(42L);

        for (String childTable : List.of(
                "product_variants", "product_prices", "product_categories",
                "product_components", "product_attributes")) {
            Set<Long> resolved = reader.findAffectedProductIds(
                    childTable, objectMapper.readTree("{\"product_id\": 99}"));
            assertThat(resolved).containsExactly(99L);
        }

        verifyNoInteractions(jdbcTemplate, namedParameterJdbcTemplate);
    }

    @Test
    void resolvesIndirectRelatedEntityTablesViaJdbcLookup() throws Exception {
        when(jdbcTemplate.queryForList(anyString(), eq(Long.class), any()))
                .thenReturn(List.of(10L, 20L));

        for (String indirectTable : List.of("inventory", "brands", "categories", "components", "warehouses")) {
            String field = "inventory".equals(indirectTable) ? "variant_id" : "id";
            Set<Long> resolved = reader.findAffectedProductIds(
                    indirectTable, objectMapper.readTree("{\"" + field + "\": 5}"));
            assertThat(resolved).containsExactlyInAnyOrder(10L, 20L);
        }

        verify(jdbcTemplate, org.mockito.Mockito.times(5)).queryForList(anyString(), eq(Long.class), eq(5L));
    }

    @Test
    void rejectsUnsupportedTableOrNonNumericIdAndHandlesNullRows() throws Exception {
        assertThat(reader.findAffectedProductIds("products", null)).isEmpty();
        assertThat(reader.findAffectedProductIds("products", objectMapper.readTree("null"))).isEmpty();

        assertThatThrownBy(() -> reader.findAffectedProductIds("unknown_table", objectMapper.readTree("{\"id\": 1}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported CDC table");

        assertThatThrownBy(() -> reader.findAffectedProductIds("products", objectMapper.readTree("{\"id\": \"abc\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid numeric CDC field");
    }

    @Test
    void returnsEmptyListWithoutQueryingWhenFindProductsByIdsIsEmpty() {
        assertThat(reader.findProductsByIds(List.of())).isEmpty();
        verifyNoInteractions(jdbcTemplate, namedParameterJdbcTemplate);
    }
}
