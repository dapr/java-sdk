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

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION));

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(RETRYABLE_EXCEPTION, e.getCause());
    assertEquals(1, callCounter.get());
  }

  @Test
  public void futureTwoRetriesThenSuccess() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, 2, RETRYABLE_EXCEPTION));

    assertEquals(SUCCESS_MESSAGE, result.join());
    assertEquals(3, callCounter.get());
  }

  @Test
  public void futureThreeRetriesThenError() {
    AtomicInteger callCounter = new AtomicInteger();
    RetryPolicy policy = new RetryPolicy(3);

    CompletableFuture<String> result =
        policy.apply(createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, RETRYABLE_EXCEPTION));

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
    });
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
        policy.apply(createFutureErrorAndReturn(callCounter, 5, RETRYABLE_EXCEPTION));

    assertEquals(SUCCESS_MESSAGE, result.join());
    assertEquals(6, callCounter.get());
  }

  @Test
  public void futureCancelledStopsRetries() throws Exception {
    AtomicInteger callCounter = new AtomicInteger();
    CompletableFuture<String> firstAttempt = new CompletableFuture<>();
    RetryPolicy policy = new RetryPolicy(-1);

    CompletableFuture<String> result = policy.apply(() -> {
      callCounter.incrementAndGet();
      return firstAttempt;
    });
    assertTrue(result.cancel(false));
    firstAttempt.completeExceptionally(RETRYABLE_EXCEPTION);
    Thread.sleep(200);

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
    });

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
        policy.apply(createFutureErrorAndReturn(callCounter, Integer.MAX_VALUE, exception));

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
    });

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertSame(exception, e.getCause());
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
