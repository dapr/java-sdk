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
 * limitations under the License.
 */

package io.dapr.workflows.task;

import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorker;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorkerBuilder;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that DurableTaskGrpcWorker auto-heals (reconnects) when the gRPC
 * connection to the sidecar drops with UNAVAILABLE or CANCELLED status.
 *
 * @see <a href="https://github.com/dapr/java-sdk/issues/1652">Issue #1652</a>
 */
class DurableTaskGrpcWorkerReconnectTest {

  private DurableTaskGrpcWorker worker;
  private Server server;
  private ManagedChannel channel;

  @AfterEach
  void tearDown() throws Exception {
    if (worker != null) {
      worker.close();
    }
    if (channel != null) {
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
    if (server != null) {
      server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void workerReconnectsAfterUnavailableError() throws Exception {
    int requiredCalls = 3;
    CountDownLatch latch = new CountDownLatch(requiredCalls);
    AtomicInteger callCount = new AtomicInteger(0);

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(
              OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            callCount.incrementAndGet();
            latch.countDown();
            // Simulate sidecar being unavailable
            responseObserver.onError(Status.UNAVAILABLE
                .withDescription("Sidecar is unavailable")
                .asRuntimeException());
          }
        })
        .build()
        .start();

    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

    worker = new DurableTaskGrpcWorkerBuilder()
        .grpcChannel(channel)
        .build();
    worker.start();

    // The worker should retry multiple times after UNAVAILABLE errors.
    // With a 5-second retry delay, we wait long enough for at least 3 attempts.
    boolean reached = latch.await(30, TimeUnit.SECONDS);
    assertTrue(reached,
        "Expected at least " + requiredCalls + " getWorkItems calls (reconnect attempts), but got " + callCount.get());
  }

  @Test
  void workerReconnectsAfterCancelledError() throws Exception {
    int requiredCalls = 2;
    CountDownLatch latch = new CountDownLatch(requiredCalls);
    AtomicInteger callCount = new AtomicInteger(0);

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(
              OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            callCount.incrementAndGet();
            latch.countDown();
            // Simulate connection cancelled (e.g., sidecar restart)
            responseObserver.onError(Status.CANCELLED
                .withDescription("Connection cancelled")
                .asRuntimeException());
          }
        })
        .build()
        .start();

    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

    worker = new DurableTaskGrpcWorkerBuilder()
        .grpcChannel(channel)
        .build();
    worker.start();

    boolean reached = latch.await(30, TimeUnit.SECONDS);
    assertTrue(reached,
        "Expected at least " + requiredCalls + " getWorkItems calls after CANCELLED, but got " + callCount.get());
  }

  @Test
  void workerReconnectsAfterStreamEndsNormally() throws Exception {
    int requiredCalls = 2;
    CountDownLatch latch = new CountDownLatch(requiredCalls);
    AtomicInteger callCount = new AtomicInteger(0);

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(
              OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            callCount.incrementAndGet();
            latch.countDown();
            // Simulate stream ending normally (server completes without sending items)
            responseObserver.onCompleted();
          }
        })
        .build()
        .start();

    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

    worker = new DurableTaskGrpcWorkerBuilder()
        .grpcChannel(channel)
        .build();
    worker.start();

    // A stream that ends at once is reopened after a delay of at most a second the first time.
    boolean reached = latch.await(10, TimeUnit.SECONDS);
    assertTrue(reached,
        "Expected at least " + requiredCalls + " getWorkItems calls after normal stream end, but got " + callCount.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void streamTheSidecarEndsAtOnceIsReopenedAfterAGrowingDelay(boolean cleanly) throws Exception {
    // A sidecar that is starting, stopping or overloaded can end each stream as soon as it opens.
    // Reopening at once would spin; a fixed delay would wait long for a sidecar that is back.
    List<Long> openedAtNanos = new CopyOnWriteArrayList<>();
    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(
              OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            openedAtNanos.add(System.nanoTime());
            if (cleanly) {
              responseObserver.onCompleted();
            } else {
              responseObserver.onError(Status.UNAVAILABLE.withDescription("starting").asRuntimeException());
            }
          }
        })
        .build()
        .start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    worker = new DurableTaskGrpcWorkerBuilder().grpcChannel(channel).build();
    worker.start();

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (openedAtNanos.size() < 4 && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(openedAtNanos.size() >= 4, "the worker keeps reconnecting: " + openedAtNanos.size());

    // Waits of up to 1, 2 and 4 seconds, each at least half of that.
    long[] minimumMillis = {450, 950, 1900};
    long[] maximumMillis = {1500, 2500, 4500};
    for (int i = 0; i < minimumMillis.length; i++) {
      long waitedMillis = TimeUnit.NANOSECONDS.toMillis(openedAtNanos.get(i + 1) - openedAtNanos.get(i));
      assertTrue(waitedMillis >= minimumMillis[i] && waitedMillis <= maximumMillis[i],
          "reconnect " + (i + 1) + " came after " + waitedMillis + " ms, expected "
              + minimumMillis[i] + " to " + maximumMillis[i]);
    }
  }

  @Test
  void workerStopsCleanlyOnClose() throws Exception {
    CountDownLatch firstCallLatch = new CountDownLatch(1);

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName)
        .directExecutor()
        .addService(new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(
              OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            firstCallLatch.countDown();
            // Keep stream open (simulate connected state)
            // The worker should be interrupted by close()
          }
        })
        .build()
        .start();

    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();

    worker = new DurableTaskGrpcWorkerBuilder()
        .grpcChannel(channel)
        .build();
    worker.start();

    // Wait for the worker to connect
    assertTrue(firstCallLatch.await(10, TimeUnit.SECONDS), "Worker should have connected");

    // Close should stop the worker cleanly without hanging
    worker.close();
    worker = null; // prevent double-close in tearDown
  }
}
