/*
 * Copyright 2026 The Dapr Authors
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

package io.dapr.client;

import io.dapr.exceptions.DaprException;
import io.dapr.internal.exceptions.DaprHttpException;
import io.dapr.internal.grpc.DaprClientGrpcInterceptors;
import io.dapr.internal.opentelemetry.OpenTelemetryContext;
import io.dapr.internal.resiliency.RetryPolicy;
import io.dapr.v1.DaprGrpc;
import io.grpc.Metadata;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.StreamObserver;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.util.context.ContextView;

import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Turns async gRPC calls to the Dapr sidecar into Reactor types or futures, with the client's interceptors and
 * retry policy.
 */
final class DaprGrpcCalls {

  private final DaprGrpc.DaprStub asyncStub;

  private final DaprClientGrpcInterceptors grpcInterceptors;

  private final RetryPolicy retryPolicy;

  DaprGrpcCalls(
      DaprGrpc.DaprStub asyncStub, DaprClientGrpcInterceptors grpcInterceptors, RetryPolicy retryPolicy) {
    this.asyncStub = asyncStub;
    this.grpcInterceptors = grpcInterceptors;
    this.retryPolicy = retryPolicy;
  }

  /**
   * Populates GRPC client with interceptors, without a Reactor context.
   *
   * @return Client after adding interceptors.
   */
  DaprGrpc.DaprStub intercept() {
    return this.grpcInterceptors.intercept(this.asyncStub);
  }

  /**
   * Populates GRPC client with interceptors for telemetry.
   *
   * @param context Reactor's context.
   * @return Client after adding interceptors.
   */
  DaprGrpc.DaprStub intercept(ContextView context) {
    return this.grpcInterceptors.intercept(this.asyncStub, context);
  }

  /**
   * Populates GRPC client with interceptors for telemetry.
   *
   * @param context Reactor's context.
   * @param metadataConsumer Consumer of gRPC metadata.
   * @return Client after adding interceptors.
   */
  DaprGrpc.DaprStub intercept(ContextView context, Consumer<Metadata> metadataConsumer) {
    return this.grpcInterceptors.intercept(this.asyncStub, context, metadataConsumer);
  }

  <T> Mono<T> createMono(Consumer<StreamObserver<T>> consumer) {
    return this.createMono(null, consumer);
  }

  <T> Mono<T> createMono(Metadata metadata, Consumer<StreamObserver<T>> consumer) {
    return retryPolicy.apply(
        Mono.create(sink -> DaprException.wrap(() -> consumer.accept(
            createStreamObserver(sink, metadata))).run()));
  }

  <T> Flux<T> createFlux(Consumer<StreamObserver<T>> consumer) {
    return this.createFlux(null, consumer);
  }

  <T> Flux<T> createFlux(Metadata metadata, Consumer<StreamObserver<T>> consumer) {
    return retryPolicy.apply(
        Flux.create(sink -> DaprException.wrap(() -> consumer.accept(createStreamObserver(sink, metadata))).run()));
  }

  /**
   * Stops retrying the calls made with {@link #createFuture}. Those that wait for a retry fail at once.
   * Attempts in progress are left to finish.
   */
  void close() {
    this.retryPolicy.close();
  }

  /**
   * Runs a unary gRPC call and returns its response as a future.
   *
   * <p>The W3C trace context and baggage of the current OpenTelemetry context are read once, on the
   * calling thread, and sent with every attempt. Completing or cancelling the returned future stops
   * any pending retry and cancels the active gRPC call.
   *
   * @param call Starts the call on the intercepted stub, reporting to the given observer.
   * @param mapper Converts the response into the result.
   * @param <T> Type of the response.
   * @param <R> Type of the result.
   * @return Future with the result, failed with a {@link DaprException} on error.
   */
  <T, R> CompletableFuture<R> createFuture(
      BiConsumer<DaprGrpc.DaprStub, StreamObserver<T>> call, Function<T, R> mapper) {
    ContextView context = OpenTelemetryContext.current();
    CompletableFuture<T> response = retryPolicy.apply(() -> {
      CompletableFuture<T> future = new CompletableFuture<>();
      try {
        call.accept(intercept(context), createStreamObserver(future));
      } catch (Exception e) {
        future.completeExceptionally(DaprException.propagate(e));
      }
      return future;
    });
    // Not thenApply: it would hand a CompletionException to the callbacks instead of the DaprException.
    CompletableFuture<R> result = new CompletableFuture<>();
    response.whenComplete((value, error) -> {
      if (error != null) {
        result.completeExceptionally(error);
        return;
      }
      try {
        result.complete(mapper.apply(value));
      } catch (Exception e) {
        result.completeExceptionally(DaprException.propagate(e));
      } catch (Throwable e) {
        result.completeExceptionally(e);
      }
    });
    result.whenComplete((value, error) -> response.cancel(false));
    return result;
  }

  private <T> StreamObserver<T> createStreamObserver(CompletableFuture<T> future) {
    return new ClientResponseObserver<Object, T>() {
      private T response;

      @Override
      public void beforeStart(ClientCallStreamObserver<Object> call) {
        future.whenComplete((value, error) -> {
          if (future.isCancelled()) {
            call.cancel("The future of the call was completed or cancelled.", null);
          }
        });
      }

      @Override
      public void onNext(T value) {
        // The call can still fail after sending its response, so the future waits for the final status.
        this.response = value;
      }

      @Override
      public void onError(Throwable t) {
        future.completeExceptionally(
            DaprException.propagate(DaprHttpException.fromGrpcExecutionException(null, t)));
      }

      @Override
      public void onCompleted() {
        future.complete(this.response);
      }
    };
  }

  private <T> StreamObserver<T> createStreamObserver(MonoSink<T> sink, Metadata grpcMetadata) {
    return new StreamObserver<T>() {
      @Override
      public void onNext(T value) {
        sink.success(value);
      }

      @Override
      public void onError(Throwable t) {
        sink.error(DaprException.propagate(DaprHttpException.fromGrpcExecutionException(grpcMetadata, t)));
      }

      @Override
      public void onCompleted() {
        sink.success();
      }
    };
  }

  private <T> StreamObserver<T> createStreamObserver(FluxSink<T> sink, final Metadata grpcMetadata) {
    return new StreamObserver<T>() {
      @Override
      public void onNext(T value) {
        sink.next(value);
      }

      @Override
      public void onError(Throwable t) {
        sink.error(DaprException.propagate(DaprHttpException.fromGrpcExecutionException(grpcMetadata, t)));
      }

      @Override
      public void onCompleted() {
        sink.complete();
      }
    };
  }
}
