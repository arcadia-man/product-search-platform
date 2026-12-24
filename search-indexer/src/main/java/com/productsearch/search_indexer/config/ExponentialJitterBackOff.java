package com.productsearch.search_indexer.config;

import java.util.concurrent.ThreadLocalRandom;

import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

final class ExponentialJitterBackOff implements BackOff {

    private final long initialInterval;
    private final long maxInterval;
    private final double multiplier;
    private final long maxRetries;

    ExponentialJitterBackOff(long initialInterval, long maxInterval, double multiplier, long maxRetries) {
        if (initialInterval < 1 || maxInterval < initialInterval || multiplier < 1 || maxRetries < 0) {
            throw new IllegalArgumentException("Invalid CDC retry backoff configuration");
        }
        this.initialInterval = initialInterval;
        this.maxInterval = maxInterval;
        this.multiplier = multiplier;
        this.maxRetries = maxRetries;
    }

    @Override
    public BackOffExecution start() {
        return new BackOffExecution() {
            private long currentInterval = initialInterval;
            private long retries;

            @Override
            public long nextBackOff() {
                if (retries >= maxRetries) {
                    return STOP;
                }
                retries++;

                long lowerBound = Math.max(1, currentInterval / 2);
                long upperBound = Math.min(maxInterval, (long) Math.ceil(currentInterval * 1.5));
                long delay = ThreadLocalRandom.current().nextLong(lowerBound, upperBound + 1);
                currentInterval = Math.min(maxInterval, (long) Math.ceil(currentInterval * multiplier));
                return delay;
            }
        };
    }
}
