package ru.bank.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TokenBucketTest {

    private static final double NO_REFILL = 0.0;

    private ExecutorService executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private static int consumeUntilDenied(TokenBucket bucket, int maxAttempts) {
        int granted = 0;
        while (granted < maxAttempts && bucket.tryConsume()) {
            granted++;
        }
        return granted;
    }

    @Test
    void newBucketGrantsExactlyItsCapacity() {
        TokenBucket bucket = new TokenBucket(3, NO_REFILL);

        assertThat(consumeUntilDenied(bucket, 10)).isEqualTo(3);
    }

    @Test
    void exhaustedBucketKeepsDenyingRequests() {
        TokenBucket bucket = new TokenBucket(1, NO_REFILL);
        bucket.tryConsume();

        assertThat(bucket.tryConsume()).isFalse();
        assertThat(bucket.tryConsume()).isFalse();
    }

    @Test
    void bucketWithZeroCapacityDeniesEverything() {
        TokenBucket bucket = new TokenBucket(0, 1000);

        assertThat(bucket.tryConsume()).isFalse();
    }

    @Test
    void consumedTokenIsRefilledAfterSomeTime() {
        TokenBucket bucket = new TokenBucket(1, 1000);
        bucket.tryConsume();

        await().atMost(Duration.ofSeconds(2)).until(bucket::tryConsume);
    }

    @Test
    void refillNeverExceedsCapacity() {
        TokenBucket bucket = new TokenBucket(2, 2);
        consumeUntilDenied(bucket, 10);

        await().pollDelay(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(3)).until(() -> true);

        assertThat(consumeUntilDenied(bucket, 10)).isEqualTo(2);
    }

    @Test
    void concurrentConsumersNeverGetMoreThanCapacity() throws Exception {
        int capacity = 50;
        int threads = 16;
        int attemptsPerThread = 20;
        TokenBucket bucket = new TokenBucket(capacity, NO_REFILL);
        AtomicInteger granted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        executor = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                for (int attempt = 0; attempt < attemptsPerThread; attempt++) {
                    if (bucket.tryConsume()) {
                        granted.incrementAndGet();
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : futures) {
            future.get();
        }

        assertThat(granted.get()).isEqualTo(capacity);
    }
}
