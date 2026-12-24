package com.productsearch.search_indexer.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ShardedWorkerPoolTest {

    @Test
    void validatesWorkerThreadsAndQueueCapacity() {
        assertThatThrownBy(() -> new ShardedWorkerPool(0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShardedWorkerPool(65, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShardedWorkerPool(4, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void executesSameShardTasksSequentiallyWhileRunningDistinctShardsConcurrently() {
        ShardedWorkerPool pool = new ShardedWorkerPool(4, 8);
        try {
            List<Integer> laneZeroOrder = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger laneZeroConcurrentActive = new AtomicInteger(0);
            AtomicInteger maxObservedLaneZeroConcurrent = new AtomicInteger(0);
            Set<String> distinctThreads = ConcurrentHashMap.newKeySet();

            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int step = i;
                futures.add(pool.submitShard(pool.shardFor(4L), () -> {
                    int concurrent = laneZeroConcurrentActive.incrementAndGet();
                    maxObservedLaneZeroConcurrent.accumulateAndGet(concurrent, Math::max);
                    Thread.sleep(5);
                    laneZeroOrder.add(step);
                    distinctThreads.add(Thread.currentThread().getName());
                    laneZeroConcurrentActive.decrementAndGet();
                }));
            }

            for (long key = 1; key <= 3; key++) {
                futures.add(pool.submitShard(pool.shardFor(key), () -> {
                    Thread.sleep(5);
                    distinctThreads.add(Thread.currentThread().getName());
                }));
            }

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();

            assertThat(maxObservedLaneZeroConcurrent.get()).isEqualTo(1);
            assertThat(laneZeroOrder).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
            assertThat(distinctThreads).hasSize(4);
        } finally {
            pool.destroy();
        }
    }
}
