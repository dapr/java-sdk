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

import com.google.protobuf.Empty;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.exceptions.DaprException;
import io.dapr.serializer.DefaultObjectSerializer;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprStateProtos;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the client against a real gRPC server that controls when and how each call ends.
 */
public class DaprAsyncClientLifecycleTest {

  private static final String STORE = "store";

  private final AtomicInteger attempts = new AtomicInteger();

  private final CountDownLatch started = new CountDownLatch(1);

  private final CountDownLatch cancelled = new CountDownLatch(1);

  /** What the server does with a request. By default, it never answers. */
  private volatile ServerAction action = (attempt, call) -> { };

  private Server server;

  private ManagedChannel channel;

  private DaprAsyncClient client;

  @BeforeEach
  public void setup() throws Exception {
    MethodDescriptor<DaprStateProtos.DeleteStateRequest, Empty> method = DaprGrpc.getDeleteStateMethod();
    ServerCallHandler<DaprStateProtos.DeleteStateRequest, Empty> handler = (call, headers) -> {
      call.request(1);
      return new ServerCall.Listener<DaprStateProtos.DeleteStateRequest>() {
        @Override
        public void onHalfClose() {
          int attempt = attempts.incrementAndGet();
          started.countDown();
          action.run(attempt, call);
        }

        @Override
        public void onCancel() {
          cancelled.countDown();
        }
      };
    };
    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .addService(ServerServiceDefinition.builder(DaprGrpc.SERVICE_NAME).addMethod(method, handler).build())
        .build()
        .start();
    channel = InProcessChannelBuilder.forName(serverName).build();
    client = new DaprAsyncClientImpl(new GrpcChannelFacade(channel), DaprGrpc.newStub(channel),
        new DefaultObjectSerializer(), new ResiliencyOptions().setMaxRetries(-1), null);
  }

  @AfterEach
  public void tearDown() {
    channel.shutdownNow();
    server.shutdownNow();
  }

  @Test
  public void cancellingTheFutureCancelsTheCall() throws Exception {
    CompletableFuture<Void> result = client.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));

    result.cancel(false);

    assertTrue(cancelled.await(5, TimeUnit.SECONDS));
  }

  @Test
  public void callIsCancelledWhileACallbackBlocks() throws Exception {
    CompletableFuture<Void> result = client.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));
    CompletableFuture<Boolean> cancelledInCallback = result.handle((value, error) -> {
      try {
        return cancelled.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    });

    result.cancel(false);

    assertTrue(cancelledInCallback.join());
  }

  @Test
  public void completingTheFutureCancelsTheCall() throws Exception {
    CompletableFuture<Void> result = client.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));

    result.complete(null);

    assertTrue(cancelled.await(5, TimeUnit.SECONDS));
  }

  @Test
  public void errorAfterTheResponseFailsTheFuture() throws Exception {
    action = (attempt, call) -> respond(call, Status.ABORTED);

    Throwable error = client.deleteState(STORE, "key").handle((value, e) -> e).get(5, TimeUnit.SECONDS);

    assertEquals("ABORTED", assertInstanceOf(DaprException.class, error).getErrorCode());
  }

  @Test
  public void retryableErrorAfterTheResponseIsRetried() throws Exception {
    action = (attempt, call) -> respond(call, attempt == 1 ? Status.UNAVAILABLE : Status.OK);

    client.deleteState(STORE, "key").get(5, TimeUnit.SECONDS);

    assertEquals(2, attempts.get());
  }

  @Test
  public void closeStopsUnlimitedRetries() throws Exception {
    action = (attempt, call) -> call.close(Status.UNAVAILABLE, new Metadata());
    CompletableFuture<Void> result = client.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));

    client.close();

    Throwable error = result.handle((value, e) -> e).get(5, TimeUnit.SECONDS);
    assertEquals("UNAVAILABLE", assertInstanceOf(DaprException.class, error).getErrorCode());
  }

  @Test
  public void closeFailsCallsWaitingForRetryWithTheirError() throws Exception {
    DaprAsyncClient backoffClient = new DaprAsyncClientImpl(new GrpcChannelFacade(channel), DaprGrpc.newStub(channel),
        new DefaultObjectSerializer(), new ResiliencyOptions().setMaxRetries(3), null);
    action = (attempt, call) -> call.close(Status.DEADLINE_EXCEEDED, new Metadata());
    CompletableFuture<Void> result = backoffClient.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));
    // Lets the error reach the client, which then waits at least 500 ms before the retry.
    Thread.sleep(200);

    backoffClient.close();

    Throwable error = result.handle((value, e) -> e).get(5, TimeUnit.SECONDS);
    assertEquals("DEADLINE_EXCEEDED", assertInstanceOf(DaprException.class, error).getErrorCode());
    assertEquals(1, attempts.get());
  }

  @Test
  public void callAfterCloseFails() throws Exception {
    client.close();

    Throwable error = client.deleteState(STORE, "key").handle((value, e) -> e).get(5, TimeUnit.SECONDS);

    assertEquals("UNAVAILABLE", assertInstanceOf(DaprException.class, error).getErrorCode());
  }

  @Test
  public void callInProgressFinishesAfterClose() throws Exception {
    CountDownLatch closed = new CountDownLatch(1);
    action = (attempt, call) -> {
      try {
        closed.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      respond(call, Status.OK);
    };
    CompletableFuture<Void> result = client.deleteState(STORE, "key");
    assertTrue(started.await(5, TimeUnit.SECONDS));

    client.close();
    closed.countDown();

    result.get(5, TimeUnit.SECONDS);
  }

  private static void respond(ServerCall<?, Empty> call, Status status) {
    call.sendHeaders(new Metadata());
    call.sendMessage(Empty.getDefaultInstance());
    call.close(status, new Metadata());
  }

  private interface ServerAction {
    void run(int attempt, ServerCall<?, Empty> call);
  }
}
