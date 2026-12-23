/*
 * Copyright 2023 The Dapr Authors
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
limitations under the License.
*/

package io.dapr.resiliency;

import io.dapr.internal.resiliency.RetryPolicy;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RetryPolicyTest {

  private static final String SUCCESS_MESSAGE = "It worked!";

  private static final RuntimeException RETRYABLE_EXCEPTION =
      new StatusRuntimeException(Status.DEADLINE_EXCEEDED);

  @Test
  public void zeroRetriesThenError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(0);
    Mono<String> action = createActionErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION);

    StepVerifier
            .create(policy.apply(action))
            .expectError(StatusRuntimeException.class)
            .verify();
    assertEquals(1, callCounter.get());
  }

  @Test
  public void zeroRetriesThenSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(0);
    Mono<String> action = createActionErrorAndReturn(callCounter, 0, RETRYABLE_EXCEPTION);

    StepVerifier
            .create(policy.apply(action))
            .expectNext(SUCCESS_MESSAGE)
            .expectComplete()
            .verify();
    assertEquals(1, callCounter.get());
  }

  @Test
  public void singleRetryPolicyWithSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(1);
    Mono<String> action = createActionErrorAndReturn(callCounter, 0, RETRYABLE_EXCEPTION);

    StepVerifier
            .create(policy.apply(action))
            .expectNext(SUCCESS_MESSAGE)
            .expectComplete()
            .verify();
    assertEquals(1, callCounter.get());
  }

  @Test
  public void twoRetriesThenSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);
    Mono<String> action = createActionErrorAndReturn(callCounter, 2, RETRYABLE_EXCEPTION);

    StepVerifier
            .create(policy.apply(action))
            .expectNext(SUCCESS_MESSAGE)
            .expectComplete()
            .verify();
    assertEquals(3, callCounter.get());
  }

  @Test
  public void threeRetriesThenError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);
    Mono<String> action = createActionErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION);

    StepVerifier
            .create(policy.apply(action))
            .expectErrorMatches(e -> Exceptions.isRetryExhausted(e))
            .verify();

    assertEquals(4, callCounter.get());
  }

  @Test
  public void notRetryableException() {
    AtomicInteger callCounter = new AtomicInteger();
    RuntimeException exception = new ArithmeticException();
    RetryPolicy policy = new RetryPolicy(3);
    Mono<String> action = createActionErrorAndReturn(callCounter, Integer.MAX_VALUE, exception);

    StepVerifier
            .create(policy.apply(action))
            .expectError(ArithmeticException.class)
            .verify();

    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureZeroRetriesThenError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(0);

    CompletableFuture<String> result = policy.apply(
        createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION), Function.identity());

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(RETRYABLE_EXCEPTION, e.getCause());
    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureTwoRetriesThenSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, 2, RETRYABLE_EXCEPTION), Function.identity());

    assertEquals(SUCCESS_MESSAGE, result.join());
    assertEquals(3, callCounter.get());
  }

  @Test
  public void futureThreeRetriesThenError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result = policy.apply(
        createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION), Function.identity());

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(RETRYABLE_EXCEPTION, e.getCause());
    assertEquals(4, callCounter.get());
  }

  @Test
  public void futureRetriesWaitForTheBackoff() {
    List<Long> attempts = new CopyOnWriteArrayList<>();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result = policy.apply(() -> {
      attempts.add(System.nanoTime());
      return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
    }, Function.identity());
    assertThrows(CompletionException.class, result::join);

    // Lowest delay of each retry: 500 ms, 1 s and 2 s with a jitter of 50%, never below 500 ms.
    long[] minimumMillis = {500, 500, 1000};
    assertEquals(minimumMillis.length + 1, attempts.size());
    for (int i = 0; i < minimumMillis.length; i++) {
      long waited = TimeUnit.NANOSECONDS.toMillis(attempts.get(i + 1) - attempts.get(i));
      assertTrue(waited >= minimumMillis[i], "retry " + (i + 1) + " waited " + waited + " ms");
    }
  }

  @Test
  public void futureUnlimitedRetriesThenSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(-1);

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, 5, RETRYABLE_EXCEPTION), Function.identity());

    assertEquals(SUCCESS_MESSAGE, result.join());
    assertEquals(6, callCounter.get());
  }

  @Test
  public void futureCancelledStopsRetries() throws Exception {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result = policy.apply(
        createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION), Function.identity());
    assertTrue(result.cancel(false));
    // The first retry waits at most 750 ms.
    Thread.sleep(1000);

    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureRetryThrowsError() {
    AtomicInteger callCounter = new AtomicInteger();
    Error error = new LinkageError("missing class");
    RetryPolicy policy = new RetryPolicy(1);

    CompletableFuture<String> result = policy.apply(() -> {
      if (callCounter.incrementAndGet() == 1) {
        return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
      }
      throw error;
    }, Function.identity());

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(error, e.getCause());
    assertEquals(2, callCounter.get());
  }

  @Test
  public void futureNotRetryableException() {
    AtomicInteger callCounter = new AtomicInteger();
    RuntimeException exception = new ArithmeticException();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, exception), Function.identity());

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(exception, e.getCause());
    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureActionThrows() {
    RuntimeException exception = new ArithmeticException();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result = policy.apply(() -> {
      throw exception;
    }, Function.identity());

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(exception, e.getCause());
  }

  @Test
  public void futureActionThrowsRetryableError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(1);

    CompletableFuture<String> result = policy.apply(() -> {
      if (callCounter.incrementAndGet() == 1) {
        throw RETRYABLE_EXCEPTION;
      }
      return CompletableFuture.completedFuture(SUCCESS_MESSAGE);
    }, Function.identity());

    assertEquals(SUCCESS_MESSAGE, result.join());
    assertEquals(2, callCounter.get());
  }

  @Test
  public void futureWaitingForRetryFailsWithItsErrorOnClose() throws Exception {
    CountDownLatch thirdAttempt = new CountDownLatch(3);
    RetryPolicy policy = new RetryPolicy(3);
    CompletableFuture<String> result = policy.apply(() -> {
      thirdAttempt.countDown();
      return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
    }, Function.identity());
    assertTrue(thirdAttempt.await(10, TimeUnit.SECONDS));
    // Lets the third attempt fail, so that the future waits for its retry.
    Thread.sleep(200);

    policy.close();

    // The third retry waits at least 1000 ms.
    assertSame(RETRYABLE_EXCEPTION, result.handle((value, e) -> e).get(700, TimeUnit.MILLISECONDS));
  }

  @Test
  public void futureRetryInProgressFinishesAfterClose() throws Exception {
    CountDownLatch retryStarted = new CountDownLatch(1);
    AtomicInteger callCounter = new AtomicInteger();
    CompletableFuture<String> retry = new CompletableFuture<>();
    RetryPolicy policy = new RetryPolicy(-1);
    CompletableFuture<String> result = policy.apply(() -> {
      if (callCounter.incrementAndGet() == 1) {
        return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
      }
      retryStarted.countDown();
      return retry;
    }, Function.identity());
    assertTrue(retryStarted.await(5, TimeUnit.SECONDS));

    policy.close();

    assertThrows(TimeoutException.class, () -> result.get(200, TimeUnit.MILLISECONDS));
    retry.complete(SUCCESS_MESSAGE);
    assertEquals(SUCCESS_MESSAGE, result.get(5, TimeUnit.SECONDS));
  }

  @Test
  public void futureCallbackThatBlocksDoesNotBlockClose() {
    CountDownLatch release = new CountDownLatch(1);
    RetryPolicy policy = new RetryPolicy(3);
    CompletableFuture<String> result = policy.apply(
        () -> CompletableFuture.failedFuture(RETRYABLE_EXCEPTION), Function.identity());
    result.whenComplete((value, error) -> {
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });

    try {
      assertTimeoutPreemptively(Duration.ofSeconds(5), policy::close);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void futureInProgressFailsWithoutBackoffAfterClose() {
    CompletableFuture<String> attempt = new CompletableFuture<>();
    RetryPolicy policy = new RetryPolicy(3);
    CompletableFuture<String> result = policy.apply(() -> attempt, Function.identity());

    policy.close();
    attempt.completeExceptionally(RETRYABLE_EXCEPTION);

    assertTrue(result.isDone());
    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(RETRYABLE_EXCEPTION, e.getCause());
  }

  @Test
  public void futureIsNotRetriedAfterClose() throws Exception {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(-1);
    policy.close();

    CompletableFuture<String> result = policy.apply(
        createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION), Function.identity());

    assertSame(RETRYABLE_EXCEPTION, result.handle((value, e) -> e).get(5, TimeUnit.SECONDS));
    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureCancelledCancelsTheRetryInProgress() throws Exception {
    CountDownLatch retryStarted = new CountDownLatch(1);
    AtomicInteger callCounter = new AtomicInteger();
    CompletableFuture<String> retry = new CompletableFuture<>();
    RetryPolicy policy = new RetryPolicy(-1);

    CompletableFuture<String> result = policy.apply(() -> {
      if (callCounter.incrementAndGet() == 1) {
        return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
      }
      retryStarted.countDown();
      return retry;
    }, Function.identity());
    assertTrue(retryStarted.await(5, TimeUnit.SECONDS));
    result.cancel(false);

    assertThrows(CancellationException.class, () -> retry.get(5, TimeUnit.SECONDS));
    assertEquals(2, callCounter.get());
  }

  @Test
  public void futureCompletedWhileAnAttemptStartsCancelsIt() throws Exception {
    CompletableFuture<CompletableFuture<String>> resultHolder = new CompletableFuture<>();
    AtomicInteger callCounter = new AtomicInteger();
    CompletableFuture<String> retry = new CompletableFuture<>();
    RetryPolicy policy = new RetryPolicy(-1);

    CompletableFuture<String> result = policy.apply(() -> {
      if (callCounter.incrementAndGet() == 1) {
        return CompletableFuture.failedFuture(RETRYABLE_EXCEPTION);
      }
      resultHolder.join().complete("other");
      return retry;
    }, Function.identity());
    resultHolder.complete(result);

    assertEquals("other", result.get(5, TimeUnit.SECONDS));
    assertThrows(CancellationException.class, () -> retry.get(5, TimeUnit.SECONDS));
  }

  @Test
  public void futureCancelsTheAttemptBeforeRunningCallbacks() {
    List<Consumer<CompletableFuture<String>>> completions = List.of(
        future -> future.cancel(false),
        future -> future.complete("other"),
        future -> future.completeExceptionally(new ArithmeticException()),
        future -> future.completeAsync(() -> "other", Runnable::run),
        future -> future.completeAsync(() -> {
          throw new ArithmeticException();
        }, Runnable::run),
        future -> future.obtrudeValue("other"),
        future -> future.obtrudeException(new ArithmeticException()));
    for (Consumer<CompletableFuture<String>> completion : completions) {
      CompletableFuture<String> attempt = new CompletableFuture<>();
      AtomicBoolean attemptCancelled = new AtomicBoolean();
      CompletableFuture<String> result = new RetryPolicy(3).apply(() -> attempt, Function.identity());
      result.whenComplete((value, error) -> attemptCancelled.set(attempt.isCancelled()));

      completion.accept(result);

      assertTrue(attemptCancelled.get());
    }
  }

  @Test
  public void futureKeepsTheValueGivenByTheCaller() {
    CompletableFuture<String> result = new RetryPolicy(3).apply(() -> new CompletableFuture<>(), Function.identity());

    assertTrue(result.complete("other"));

    assertEquals("other", result.join());
  }

  @Test
  public void futureStillCompletesAfterANullError() throws Exception {
    CompletableFuture<String> attempt = new CompletableFuture<>();
    CompletableFuture<String> result = new RetryPolicy(3).apply(() -> attempt, Function.identity());

    assertThrows(NullPointerException.class, () -> result.completeExceptionally(null));
    assertThrows(NullPointerException.class, () -> result.completeAsync(null));
    assertThrows(NullPointerException.class, () -> result.obtrudeException(null));
    attempt.complete(SUCCESS_MESSAGE);

    assertEquals(SUCCESS_MESSAGE, result.get(5, TimeUnit.SECONDS));
  }

  @Test
  public void futureCompletedAsyncCancelsTheAttempt() {
    CompletableFuture<String> attempt = new CompletableFuture<>();
    CompletableFuture<String> result = new RetryPolicy(3).apply(() -> attempt, Function.identity());

    result.completeAsync(() -> "other");

    assertThrows(CancellationException.class, () -> attempt.get(5, TimeUnit.SECONDS));
    assertEquals("other", result.join());
  }

  private static Supplier<CompletableFuture<String>> createFutureErrorAndReturn(
      AtomicInteger callCounter,
      int firstErrors,
      RuntimeException error) {
    return () -> {
      if (callCounter.incrementAndGet() <= firstErrors) {
        return CompletableFuture.failedFuture(error);
      }
      return CompletableFuture.completedFuture(SUCCESS_MESSAGE);
    };
  }

  private static Mono<String> createActionErrorAndReturn(
      AtomicInteger callCounter,
      int firstErrors,
      RuntimeException error) {
    return Mono.fromRunnable(() -> {
      if (callCounter.incrementAndGet() <= firstErrors) {
        throw error;
      }
    }).thenReturn(SUCCESS_MESSAGE);
  }
}
