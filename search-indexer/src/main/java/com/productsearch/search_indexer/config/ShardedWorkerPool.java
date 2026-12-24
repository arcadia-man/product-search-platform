package com.productsearch.search_indexer.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bounded sharded worker pool providing fixed parallelism and strict per-key serialization.
 * Each lane owns a single worker thread and a bounded queue so tasks for the same productId
 * never race concurrently while backpressure prevents unbounded memory growth.
 */
@Component
public class ShardedWorkerPool implements DisposableBean {

    private final List<ThreadPoolExecutor> lanes;

    public ShardedWorkerPool(
            @Value("${search-indexer.worker-threads:4}") int workerThreads,
            @Value("${search-indexer.worker-queue-capacity:32}") int queueCapacity) {
        if (workerThreads < 1 || workerThreads > 64) {
            throw new IllegalArgumentException("search-indexer.worker-threads must be between 1 and 64");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("search-indexer.worker-queue-capacity must be at least 1");
        }

        List<ThreadPoolExecutor> created = new ArrayList<>(workerThreads);
        for (int i = 0; i < workerThreads; i++) {
            int laneIndex = i;
            ThreadFactory threadFactory = namedThreadFactory("indexer-worker-" + laneIndex);
            ThreadPoolExecutor lane = new ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(queueCapacity),
                    threadFactory,
                    (task, executor) -> {
                        if (executor.isShutdown()) {
                            throw new RejectedExecutionException("Worker lane is shut down");
                        }
                        try {
                            executor.getQueue().put(task);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RejectedExecutionException("Interrupted while waiting for worker capacity", e);
                        }
                    });
            created.add(lane);
        }
        this.lanes = List.copyOf(created);
    }

    public int workerCount() {
        return lanes.size();
    }

    public int queuedTaskCount() {
        int total = 0;
        for (ThreadPoolExecutor lane : lanes) {
            total += lane.getQueue().size();
        }
        return total;
    }

    public int activeThreadCount() {
        int total = 0;
        for (ThreadPoolExecutor lane : lanes) {
            total += lane.getActiveCount();
        }
        return total;
    }

    public int shardFor(long key) {
        return Math.floorMod(key, lanes.size());
    }

    public CompletableFuture<Void> submitShard(int shardIndex, ThrowingRunnable task) {
        int lane = Math.floorMod(shardIndex, lanes.size());
        return CompletableFuture.runAsync(() -> {
            try {
                task.run();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, lanes.get(lane));
    }

    public <T> CompletableFuture<T> supplyShard(int shardIndex, Callable<T> task) {
        int lane = Math.floorMod(shardIndex, lanes.size());
        return CompletableFuture.supplyAsync(() -> {
            try {
                return task.call();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, lanes.get(lane));
    }

    @Override
    public void destroy() {
        for (ThreadPoolExecutor lane : lanes) {
            lane.shutdown();
        }
        for (ThreadPoolExecutor lane : lanes) {
            try {
                if (!lane.awaitTermination(10, TimeUnit.SECONDS)) {
                    lane.shutdownNow();
                }
            } catch (InterruptedException e) {
                lane.shutdownNow();
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static ThreadFactory namedThreadFactory(String name) {
        AtomicInteger counter = new AtomicInteger(0);
        return runnable -> {
            Thread thread = new Thread(runnable, name + "-" + counter.incrementAndGet());
            thread.setDaemon(false);
            return thread;
        };
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }
}
