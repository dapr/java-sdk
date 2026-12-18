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

package io.dapr.internal.resiliency;

import io.dapr.config.Properties;
import io.dapr.exceptions.DaprException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Retry policy for SDK communication to Dapr API.
 */
public final class RetryPolicy {

  private static final int MIN_BACKOFF_MILLIS = 500;

  private static final int MAX_BACKOFF_SECONDS = 5;

  private final int maxRetries;

  private final Retry retrySpec;

  public RetryPolicy() {
    this(null);
  }

  public RetryPolicy(Integer maxRetries) {
    this.maxRetries = maxRetries != null ? maxRetries : Properties.MAX_RETRIES.get();
    this.retrySpec = buildRetrySpec(this.maxRetries);
  }

  /**
   * Applies the retry policy to an expected Mono action.
   * @param response Response
   * @param <T> Type expected for the action's response
   * @return action with retry
   */
  public <T> Mono<T> apply(Mono<T> response) {
    if (this.retrySpec == null) {
      return response;
    }

    return response.retryWhen(retrySpec)
        .onErrorMap(throwable -> findDaprException(throwable));
  }

  /**
   * Applies the retry policy to an expected Flux action.
   * @param response Response
   * @param <T> Type expected for the action's response
   * @return action with retry
   */
  public <T> Flux<T> apply(Flux<T> response) {
    if (this.retrySpec == null) {
      return response;
    }

    return response.retryWhen(retrySpec)
        .onErrorMap(throwable -> findDaprException(throwable));
  }

  /**
   * Applies the retry policy to an action that returns a future.
   *
   * <p>Retries the same errors as the Reactor variants, with the same backoff: none when retries are
   * unlimited, otherwise exponential from 500 ms up to 5 s with jitter.
   *
   * <p>Completing or cancelling the returned future stops any pending retry.
   *
   * @param action Starts one attempt of the action.
   * @param <T> Type expected for the action's response
   * @return future that completes with the first successful attempt or with the last error
   */
  public <T> CompletableFuture<T> apply(Supplier<CompletableFuture<T>> action) {
    CompletableFuture<T> result = new CompletableFuture<>();
    attempt(action, 0, result);
    return result;
  }

  private <T> void attempt(Supplier<CompletableFuture<T>> action, int retry, CompletableFuture<T> result) {
    if (result.isDone()) {
      return;
    }

    CompletableFuture<T> future;
    try {
      future = action.get();
    } catch (Throwable e) {
      result.completeExceptionally(e);
      return;
    }

    future.whenComplete((value, error) -> {
      if (error == null) {
        result.complete(value);
        return;
      }

      Throwable cause = (error instanceof CompletionException) && (error.getCause() != null)
          ? error.getCause() : error;
      boolean retriesLeft = (maxRetries < 0) || (retry < maxRetries);
      if (!retriesLeft || !isRetryableGrpcError(cause)) {
        result.completeExceptionally(cause);
        return;
      }

      CompletableFuture.delayedExecutor(backoffMillis(retry), TimeUnit.MILLISECONDS)
          .execute(() -> attempt(action, retry + 1, result));
    });
  }

  /**
   * Same delay as Reactor's {@code Retry.backoff(...).maxBackoff(...)} with its default jitter of 0.5,
   * and no delay for {@code Retry.indefinitely()}.
   */
  private long backoffMillis(int retry) {
    if (maxRetries < 0) {
      return 0;
    }

    long minBackoff = MIN_BACKOFF_MILLIS;
    long maxBackoff = Duration.ofSeconds(MAX_BACKOFF_SECONDS).toMillis();
    long nextBackoff = retry >= 30 ? maxBackoff : Math.min(minBackoff << retry, maxBackoff);
    long jitterOffset = nextBackoff / 2;
    long lowBound = Math.max(minBackoff - nextBackoff, -jitterOffset);
    long highBound = Math.min(maxBackoff - nextBackoff, jitterOffset);
    long jitter = highBound == lowBound ? 0 : ThreadLocalRandom.current().nextLong(lowBound, highBound + 1);
    return nextBackoff + jitter;
  }

  private static Retry buildRetrySpec(int maxRetries) {
    if (maxRetries == 0) {
      return null;
    }

    if (maxRetries < 0) {
      return Retry.indefinitely()
          .filter(throwable -> isRetryableGrpcError(throwable));
    }

    return Retry.backoff(maxRetries, Duration.ofMillis(MIN_BACKOFF_MILLIS))
        .maxBackoff(Duration.ofSeconds(MAX_BACKOFF_SECONDS))
        .filter(throwable -> isRetryableGrpcError(throwable));
  }

  private static boolean isRetryableGrpcError(Throwable throwable) {
    Status grpcStatus = findGrpcStatusCode(throwable);
    if (grpcStatus == null) {
      return false;
    }

    switch (grpcStatus.getCode()) {
      case DEADLINE_EXCEEDED:
      case UNAVAILABLE:
        return true;
      default:
        return false;
    }
  }

  private static Status findGrpcStatusCode(Throwable throwable) {
    while (throwable != null) {
      if (throwable instanceof StatusRuntimeException) {
        return ((StatusRuntimeException) throwable).getStatus();
      }

      throwable = throwable.getCause();
    }
    return null;
  }

  private static Throwable findDaprException(Throwable throwable) {
    Throwable original = throwable;
    while (throwable != null) {
      if (throwable instanceof DaprException) {
        return throwable;
      }

      throwable = throwable.getCause();
    }
    return original;
  }
}
