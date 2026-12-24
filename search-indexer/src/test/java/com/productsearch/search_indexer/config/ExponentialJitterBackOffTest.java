package com.productsearch.search_indexer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.util.backoff.BackOffExecution;

class ExponentialJitterBackOffTest {

    @Test
    void growsRetryDelayWithJitterAndStopsAfterConfiguredRetries() {
        BackOffExecution execution = new ExponentialJitterBackOff(100, 250, 2, 4).start();

        assertThat(execution.nextBackOff()).isBetween(50L, 150L);
        assertThat(execution.nextBackOff()).isBetween(100L, 250L);
        assertThat(execution.nextBackOff()).isBetween(125L, 250L);
        assertThat(execution.nextBackOff()).isBetween(125L, 250L);
        assertThat(execution.nextBackOff()).isEqualTo(BackOffExecution.STOP);
    }

    @Test
    void rejectsInvalidRetryConfiguration() {
        assertThatThrownBy(() -> new ExponentialJitterBackOff(0, 100, 2, 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExponentialJitterBackOff(100, 50, 2, 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExponentialJitterBackOff(100, 200, 0.5, 3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
