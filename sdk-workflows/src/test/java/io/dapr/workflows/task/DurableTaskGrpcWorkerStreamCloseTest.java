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

package io.dapr.workflows.task;

import io.dapr.durabletask.implementation.protobuf.Orchestration;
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

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What happens to an activity that is still running when its work-item stream goes away. The
 * sidecar runs the work of a lost stream again, so the worker must stop its own run of it and
 * report nothing for it. A normal close of the worker is different: work in flight finishes.
 */
class DurableTaskGrpcWorkerStreamCloseTest {

  private DurableTaskGrpcWorker worker;
  private Server server;
  private ManagedChannel channel;

  private final CountDownLatch activityStarted = new CountDownLatch(1);
  private final CountDownLatch activityInterrupted = new CountDownLatch(1);
  private final CountDownLatch releaseActivity = new CountDownLatch(1);
  private final CountDownLatch reported = new CountDownLatch(1);
  private final List<OrchestratorService.ActivityResponse> reports = new CopyOnWriteArrayList<>();
  private final AtomicReference<StreamObserver<OrchestratorService.WorkItem>> firstStream = new AtomicReference<>();
  private final AtomicInteger streams = new AtomicInteger();
  /** Hand the work item out on every stream, as a sidecar does that runs the work again. */
  private volatile boolean redeliver;

  @AfterEach
  void tearDown() throws Exception {
    releaseActivity.countDown();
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

  private void startWorker() throws Exception {
    startWorker(null, 1);
  }

  /**
   * Starts a worker whose activity blocks until it is released or interrupted, and a sidecar that
   * hands that activity out the given number of times on its first stream.
   */
  private void startWorker(ExecutorService executor, int workItems) throws Exception {
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase sidecar =
        new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            // Only the first stream hands out the work item; later streams are kept open.
            streams.incrementAndGet();
            if (!firstStream.compareAndSet(null, responseObserver) && !redeliver) {
              return;
            }
            for (int i = 0; i < workItems; i++) {
              responseObserver.onNext(OrchestratorService.WorkItem.newBuilder()
                  .setCompletionToken("token-" + i)
                  .setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
                      .setName("Blocking")
                      .setTaskId(i)
                      .setWorkflowInstance(
                          Orchestration.WorkflowInstance.newBuilder().setInstanceId("instance-1")))
                  .build());
            }
          }

          @Override
          public void completeActivityTask(OrchestratorService.ActivityResponse request,
              StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
            reports.add(request);
            responseObserver.onNext(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
            responseObserver.onCompleted();
            reported.countDown();
          }
        };

    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName).directExecutor().addService(sidecar).build().start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    DurableTaskGrpcWorkerBuilder builder = new DurableTaskGrpcWorkerBuilder().grpcChannel(channel);
    if (executor != null) {
      builder.withExecutorService(executor);
    }
    worker = builder
        .addActivity(new TaskActivityFactory() {
          @Override
          public String getName() {
            return "Blocking";
          }

          @Override
          public TaskActivity create() {
            return ctx -> {
              activityStarted.countDown();
              try {
                releaseActivity.await();
              } catch (InterruptedException e) {
                activityInterrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
              }
              return "done";
            };
          }
        })
        .build();
    worker.start();
  }

  @Test
  void activityIsCancelledAndNotReportedWhenItsStreamCloses() throws Exception {
    startWorker();
    assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");

    // The sidecar goes away under the running activity, and will run it again elsewhere.
    firstStream.get().onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());

    assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS),
        "an activity whose stream closed must be cancelled, or it runs twice at once");
    assertFalse(reported.await(1, TimeUnit.SECONDS),
        "the cancelled run must report nothing: its failure could be taken for the new run's result");
  }

  @Test
  void activityInFlightFinishesAndReportsWhenTheWorkerCloses() throws Exception {
    startWorker();
    assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");

    Thread closer = new Thread(() -> worker.close());
    closer.start();
    // Give close() time to end the stream while the activity still runs.
    assertFalse(activityInterrupted.await(1, TimeUnit.SECONDS),
        "a normal close lets the work in flight finish");
    releaseActivity.countDown();

    assertTrue(reported.await(10, TimeUnit.SECONDS), "the finished activity reports its result");
    assertEquals("\"done\"", reports.get(0).getResult().getValue());
    closer.join(TimeUnit.SECONDS.toMillis(10));
    worker = null;
  }

  @Test
  void activityInFlightIsNotCancelledWhenTheWorkerThreadIsInterrupted() throws Exception {
    // Interrupting the worker's thread is the documented way to stop startAndBlock(). Like
    // close(), it stops the worker and not the work already in flight.
    startWorker();
    assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");

    java.lang.reflect.Field field = DurableTaskGrpcWorker.class.getDeclaredField("workerThread");
    field.setAccessible(true);
    ((Thread) field.get(worker)).interrupt();

    assertFalse(activityInterrupted.await(2, TimeUnit.SECONDS),
        "stopping the worker lets the work in flight finish");
    releaseActivity.countDown();
    assertTrue(reported.await(10, TimeUnit.SECONDS), "the finished activity reports its result");
  }

  @Test
  void workCancelledBeforeItStartsDoesNotHoldUpClose() throws Exception {
    // One thread: the first activity runs and the second waits behind it when the stream closes.
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      startWorker(executor, 2);
      assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the first activity should have started");

      firstStream.get().onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());
      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS), "the running activity is cancelled");

      // close() waits for the work it still counts as in flight, for up to a minute.
      long startedAt = System.nanoTime();
      worker.close();
      worker = null;
      long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
      assertTrue(closeMillis < 20_000,
          "close() waited " + closeMillis + " ms for work that was cancelled and will never run");
      assertTrue(reports.isEmpty(), "neither cancelled activity reports a result");
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void workerReconnectsAndRunsTheWorkAgainWhenItsExecutorRejectsATask() throws Exception {
    // A supplied executor that is full rejects a task. That must cost one stream, not the worker:
    // a worker whose thread has ended serves no workflow again until the process restarts.
    AtomicInteger submissions = new AtomicInteger();
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService rejectsFirst = new AbstractExecutorService() {
      @Override
      public void execute(Runnable command) {
        if (submissions.incrementAndGet() == 1) {
          throw new RejectedExecutionException("queue is full");
        }
        delegate.execute(command);
      }

      @Override
      public void shutdown() {
        delegate.shutdown();
      }

      @Override
      public List<Runnable> shutdownNow() {
        return delegate.shutdownNow();
      }

      @Override
      public boolean isShutdown() {
        return delegate.isShutdown();
      }

      @Override
      public boolean isTerminated() {
        return delegate.isTerminated();
      }

      @Override
      public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
      }
    };
    try {
      redeliver = true;
      releaseActivity.countDown();
      startWorker(rejectsFirst, 1);

      assertTrue(reported.await(20, TimeUnit.SECONDS),
          "the worker reconnects, and the work the sidecar hands out again runs and reports");
      assertEquals("\"done\"", reports.get(0).getResult().getValue());
      assertTrue(streams.get() >= 2, "the stream of the rejected work item was closed and a new one opened");
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void workerStopsWhenItsSuppliedExecutorHasBeenShutDown() throws Exception {
    // An executor its owner shut down will never take a task again. Reconnecting would only take
    // work from the sidecar and give it back, again and again.
    ExecutorService executor = Executors.newCachedThreadPool();
    executor.shutdown();
    redeliver = true;
    startWorker(executor, 1);

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (streams.get() < 1 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(1, streams.get());
    // A reconnect after a drop waits at most 1 second the first time.
    Thread.sleep(3000);
    assertEquals(1, streams.get(), "the worker must not reconnect to hand out work it cannot run");
  }
}
