/*
 * Copyright 2021 The Dapr Authors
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

import com.google.protobuf.Empty;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.config.Properties;
import io.dapr.exceptions.DaprErrorDetails;
import io.dapr.exceptions.DaprException;
import io.dapr.serializer.DaprObjectSerializer;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprStateProtos;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class DaprClientBuilderTest {

  private DaprClient client;

  @AfterEach
  public void cleanup() throws Exception {
    if (client != null) {
      client.close();
      client = null;
    }
  }

  @Test
  public void build() {
    DaprObjectSerializer objectSerializer = mock(DaprObjectSerializer.class);
    when(objectSerializer.getContentType()).thenReturn("application/json");
    DaprObjectSerializer stateSerializer = mock(DaprObjectSerializer.class);
    DaprClientBuilder daprClientBuilder = new DaprClientBuilder();
    daprClientBuilder.withObjectSerializer(objectSerializer);
    daprClientBuilder.withStateSerializer(stateSerializer);
    client = daprClientBuilder.build();
    assertNotNull(client);
  }

  @Test
  public void buildWithOverrideSidecarIP() {
    DaprClientBuilder daprClientBuilder = new DaprClientBuilder();
    daprClientBuilder.withPropertyOverride(Properties.SIDECAR_IP, "unknownhost");
    client = daprClientBuilder.build();
    assertNotNull(client);
    DaprException thrown = assertThrows(DaprException.class, () -> { client.getMetadata().block(); });
    assertTrue(thrown.toString().contains("UNAVAILABLE"), thrown.toString());

  }

  @Test
  public void buildAsyncClientWithOverrideSidecarIP() throws Exception {
    DaprClientBuilder daprClientBuilder = new DaprClientBuilder();
    daprClientBuilder.withPropertyOverride(Properties.SIDECAR_IP, "unknownhost");
    try (DaprAsyncClient asyncClient = daprClientBuilder.buildAsyncClient()) {
      assertNotNull(asyncClient);
      CompletionException thrown = assertThrows(CompletionException.class,
          () -> asyncClient.getSecret("store", "key").join());
      DaprException cause = assertInstanceOf(DaprException.class, thrown.getCause());
      assertTrue(cause.toString().contains("UNAVAILABLE"), cause.toString());
    }
  }

  @Test
  public void buildAsyncClientUsesTokenResiliencyOptionsAndStateSerializer() throws Exception {
    List<String> tokens = new CopyOnWriteArrayList<>();
    AtomicReference<Boolean> hasDeadline = new AtomicReference<>();
    AtomicReference<DaprStateProtos.SaveStateRequest> saved = new AtomicReference<>();
    DaprGrpc.DaprImplBase dapr = new DaprGrpc.DaprImplBase() {
      @Override
      public void saveState(DaprStateProtos.SaveStateRequest request, StreamObserver<Empty> responseObserver) {
        hasDeadline.set(Context.current().getDeadline() != null);
        saved.set(request);
        if (tokens.size() == 1) {
          responseObserver.onError(new StatusRuntimeException(Status.UNAVAILABLE));
          return;
        }
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
      }
    };
    ServerInterceptor captureToken = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        tokens.add(headers.get(Metadata.Key.of("dapr-api-token", Metadata.ASCII_STRING_MARSHALLER)));
        return next.startCall(call, headers);
      }
    };
    DaprObjectSerializer stateSerializer = mock(DaprObjectSerializer.class);
    when(stateSerializer.getContentType()).thenReturn("text/custom");
    when(stateSerializer.serialize("value")).thenReturn("custom".getBytes());

    Server server = ServerBuilder.forPort(0).addService(dapr).intercept(captureToken).build().start();
    try (DaprAsyncClient asyncClient = new DaprClientBuilder()
        .withPropertyOverride(Properties.GRPC_ENDPOINT, "http://127.0.0.1:" + server.getPort())
        .withPropertyOverride(Properties.API_TOKEN, "my-token")
        .withResiliencyOptions(new ResiliencyOptions().setMaxRetries(1).setTimeout(Duration.ofSeconds(30)))
        .withStateSerializer(stateSerializer)
        .buildAsyncClient()) {
      asyncClient.saveState("store", "key", "value").join();
    } finally {
      server.shutdownNow();
    }

    assertEquals(List.of("my-token", "my-token"), tokens);
    assertTrue(hasDeadline.get());
    assertEquals("custom", saved.get().getStates(0).getValue().toStringUtf8());
    assertEquals("text/custom", saved.get().getStates(0).getMetadataMap().get("contentType"));
  }

  @Test
  public void noObjectSerializer() {
    assertThrows(IllegalArgumentException.class, () -> { new DaprClientBuilder().withObjectSerializer(null);});
  }

  @Test
  public void blankContentTypeInObjectSerializer() {
    assertThrows(IllegalArgumentException.class, () -> { new DaprClientBuilder().withObjectSerializer(mock(DaprObjectSerializer.class));});
  }

  @Test
  public void noStateSerializer() {
      assertThrows(IllegalArgumentException.class, () -> { new DaprClientBuilder().withStateSerializer(null);});
  }

}
