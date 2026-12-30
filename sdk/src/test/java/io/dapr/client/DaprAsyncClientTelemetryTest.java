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

import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.serializer.DefaultObjectSerializer;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprSecretProtos;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

public class DaprAsyncClientTelemetryTest {

  private static final Metadata.Key<String> TRACEPARENT_KEY =
      Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

  private static final Metadata.Key<String> TRACESTATE_KEY =
      Metadata.Key.of("tracestate", Metadata.ASCII_STRING_MARSHALLER);

  private static final Metadata.Key<String> BAGGAGE_KEY =
      Metadata.Key.of("baggage", Metadata.ASCII_STRING_MARSHALLER);

  private static final Metadata.Key<byte[]> GRPC_TRACE_BIN_KEY =
      Metadata.Key.of(Headers.GRPC_TRACE_BIN, Metadata.BINARY_BYTE_MARSHALLER);

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";

  private static final String SPAN_ID = "b9c7c989f97918e1";

  private final AtomicReference<Metadata> received = new AtomicReference<>();

  private final List<Metadata> receivedByAttempt = new CopyOnWriteArrayList<>();

  private final AtomicInteger failuresLeft = new AtomicInteger();

  private ManagedChannel retryChannel;

  private Server server;

  private ManagedChannel channel;

  private DaprAsyncClient client;

  @BeforeEach
  public void setup() throws Exception {
    DaprGrpc.DaprImplBase dapr = new DaprGrpc.DaprImplBase() {
      @Override
      public void getSecret(DaprSecretProtos.GetSecretRequest request,
                            StreamObserver<DaprSecretProtos.GetSecretResponse> responseObserver) {
        if (failuresLeft.getAndDecrement() > 0) {
          responseObserver.onError(new StatusRuntimeException(Status.UNAVAILABLE));
          return;
        }
        responseObserver.onNext(DaprSecretProtos.GetSecretResponse.getDefaultInstance());
        responseObserver.onCompleted();
      }
    };
    ServerInterceptor captureMetadata = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        received.set(headers);
        receivedByAttempt.add(headers);
        return next.startCall(call, headers);
      }
    };

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName).directExecutor()
        .addService(ServerInterceptors.intercept(dapr, captureMetadata))
        .build()
        .start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    client = new DaprAsyncClientImpl(
        new GrpcChannelFacade(channel), DaprGrpc.newStub(channel), new DefaultObjectSerializer(), null, null);
    retryChannel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
  }

  @AfterEach
  public void tearDown() throws Exception {
    client.close();
    retryChannel.shutdownNow();
    server.shutdownNow();
  }

  @Test
  public void sendsTraceContextAndBaggageOfCurrentSpan() {
    SpanContext spanContext = SpanContext.create(
        TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.builder().put("congo", "t61rcWkgMzE").build());
    Context context = Context.root()
        .with(Span.wrap(spanContext))
        .with(Baggage.builder().put("tenant", "acme").build());

    CompletableFuture<?> result;
    try (Scope ignored = context.makeCurrent()) {
      result = client.getSecret("store", "key");
    }
    result.join();

    Metadata metadata = received.get();
    assertEquals("00-" + TRACE_ID + "-" + SPAN_ID + "-01", metadata.get(TRACEPARENT_KEY));
    assertEquals("congo=t61rcWkgMzE", metadata.get(TRACESTATE_KEY));
    assertEquals("tenant=acme", metadata.get(BAGGAGE_KEY));
    assertNotNull(metadata.get(GRPC_TRACE_BIN_KEY));
  }

  @Test
  public void sendsTraceContextOnEveryRetry() {
    failuresLeft.set(1);
    DaprAsyncClient retryingClient = new DaprAsyncClientImpl(
        new GrpcChannelFacade(retryChannel), DaprGrpc.newStub(retryChannel), new DefaultObjectSerializer(),
        new ResiliencyOptions().setMaxRetries(1), null);
    Context context = Context.root().with(Span.wrap(
        SpanContext.create(TRACE_ID, SPAN_ID, TraceFlags.getSampled(), TraceState.getDefault())));

    CompletableFuture<?> result;
    try (Scope ignored = context.makeCurrent()) {
      result = retryingClient.getSecret("store", "key");
    }
    result.join();

    assertEquals(2, receivedByAttempt.size());
    for (Metadata metadata : receivedByAttempt) {
      assertEquals("00-" + TRACE_ID + "-" + SPAN_ID + "-01", metadata.get(TRACEPARENT_KEY));
    }
  }

  @Test
  public void sendsNoTraceContextWithoutCurrentSpan() {
    client.getSecret("store", "key").join();

    Metadata metadata = received.get();
    assertNull(metadata.get(TRACEPARENT_KEY));
    assertNull(metadata.get(TRACESTATE_KEY));
    assertNull(metadata.get(BAGGAGE_KEY));
    assertNull(metadata.get(GRPC_TRACE_BIN_KEY));
  }
}
