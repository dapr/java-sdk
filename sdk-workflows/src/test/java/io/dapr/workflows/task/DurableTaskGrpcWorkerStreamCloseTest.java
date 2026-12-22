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
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientStreamTracer;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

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
  private final AtomicInteger activityRuns = new AtomicInteger();
  private final List<OrchestratorService.ActivityResponse> reports = new CopyOnWriteArrayList<>();
  private final AtomicReference<StreamObserver<OrchestratorService.WorkItem>> firstStream = new AtomicReference<>();
  private final AtomicInteger streams = new AtomicInteger();
  /** Hand the work item out on every stream, as a sidecar does that runs the work again. */
  private volatile boolean redeliver;
  /** Whether the activity restores the interrupt flag when it is interrupted. */
  private volatile boolean restoreInterrupt = true;
  /** Added to the worker's channel when set. */
  private volatile ClientInterceptor channelInterceptor;
  /** Whether the sidecar is reached over a socket, through gRPC's network transport. */
  private volatile boolean overTheNetwork;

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

    if (overTheNetwork) {
      server = NettyServerBuilder.forPort(0).addService(sidecar).build().start();
      ManagedChannelBuilder<?> channelBuilder =
          ManagedChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext();
      if (channelInterceptor != null) {
        channelBuilder.intercept(channelInterceptor);
      }
      channel = channelBuilder.build();
    } else {
      String serverName = InProcessServerBuilder.generateName();
      server = InProcessServerBuilder.forName(serverName).directExecutor().addService(sidecar).build().start();
      InProcessChannelBuilder channelBuilder = InProcessChannelBuilder.forName(serverName).directExecutor();
      if (channelInterceptor != null) {
        channelBuilder.intercept(channelInterceptor);
      }
      channel = channelBuilder.build();
    }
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
              activityRuns.incrementAndGet();
              activityStarted.countDown();
              try {
                releaseActivity.await();
              } catch (InterruptedException e) {
                activityInterrupted.countDown();
                if (restoreInterrupt) {
                  Thread.currentThread().interrupt();
                }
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
  void workItemRejectedBecauseTheWorkerClosesIsNotLoggedAsAnExecutorShutDown() throws Exception {
    // close() can shut the executor down between the worker's own check and its submit. The
    // rejection that follows belongs to an ordinary close.
    ExecutorService delegate = Executors.newCachedThreadPool();
    List<LogRecord> severe = new CopyOnWriteArrayList<>();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord logRecord) {
        if (logRecord.getLevel().intValue() >= Level.SEVERE.intValue()) {
          severe.add(logRecord);
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    Logger workerLogger = Logger.getLogger(DurableTaskGrpcWorker.class.getPackage().getName());
    java.lang.reflect.Field isNormalShutdown = DurableTaskGrpcWorker.class.getDeclaredField("isNormalShutdown");
    isNormalShutdown.setAccessible(true);
    Thread closer = new Thread(() -> worker.close());
    ExecutorService closesOnTheFirstSubmission = gatedExecutor(delegate, submission -> {
      if (submission == 1) {
        closer.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
          while (!isNormalShutdown.getBoolean(worker) && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
        } catch (IllegalAccessException e) {
          throw new IllegalStateException(e);
        }
        delegate.shutdown();
      }
    });
    workerLogger.addHandler(handler);
    try {
      startWorker(closesOnTheFirstSubmission, 1);
      closer.join(TimeUnit.SECONDS.toMillis(10));
      java.lang.reflect.Field workerThread = DurableTaskGrpcWorker.class.getDeclaredField("workerThread");
      workerThread.setAccessible(true);
      ((Thread) workerThread.get(worker)).join(TimeUnit.SECONDS.toMillis(10));
      worker = null;

      assertFalse(closer.isAlive(), "close() should have returned");
      assertTrue(severe.isEmpty(), () -> "an ordinary close logged: " + severe.get(0).getMessage());
    } finally {
      workerLogger.removeHandler(handler);
      delegate.shutdownNow();
    }
  }

  @Test
  void activityThatSwallowsTheInterruptOfAForcedCloseReportsNothing() throws Exception {
    // close() interrupts the work still running once its wait runs out. An activity that wraps
    // the interrupt in its own exception, and does not restore the flag, then fails because of
    // the worker. The stream is gone and the sidecar runs the activity again, but the channel is
    // the caller's and still open: a report of that failure would reach the sidecar.
    restoreInterrupt = false;
    startWorker();
    assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");
    java.lang.reflect.Field closeWait = DurableTaskGrpcWorker.class.getDeclaredField("closeWaitMillis");
    closeWait.setAccessible(true);
    closeWait.setLong(worker, 200);

    worker.close();
    worker = null;

    assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS), "close() stops the work it waited for in vain");
    assertFalse(reported.await(1, TimeUnit.SECONDS),
        "the failure is the worker's doing, and would be taken for the activity's own");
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
  void cancelledWorkLeavesNoInterruptOnItsThread() throws Exception {
    // Cancelling the work of a lost stream interrupts the thread that runs it. An executor that
    // does not clear the flag between tasks, as a ForkJoinPool does not, would pass it on to the
    // next task on that thread, which would then fail at its first wait.
    AtomicReference<Boolean> leftInterrupted = new AtomicReference<>();
    CountDownLatch ran = new CountDownLatch(1);
    ThreadPoolExecutor executor = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
      @Override
      protected void afterExecute(Runnable work, Throwable failure) {
        leftInterrupted.set(Thread.currentThread().isInterrupted());
        ran.countDown();
      }
    };
    try {
      startWorker(executor, 1);
      assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");

      firstStream.get().onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());
      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS), "the running activity is cancelled");
      assertTrue(ran.await(10, TimeUnit.SECONDS), "the cancelled run should have ended");
      assertFalse(leftInterrupted.get(), "the cancelled run left its thread interrupted");
    } finally {
      executor.shutdownNow();
    }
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
  void workItemTheExecutorRejectsIsSubmittedAgainOnTheSameStream() throws Exception {
    // A supplied executor that is full rejects a task. It costs neither the worker, whose thread
    // would serve no workflow again, nor the stream, whose running work would be cancelled.
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService rejectsFirst = gatedExecutor(delegate, submission -> {
      if (submission == 1) {
        throw new RejectedExecutionException("queue is full");
      }
    });
    try {
      releaseActivity.countDown();
      startWorker(rejectsFirst, 1);

      assertTrue(reported.await(20, TimeUnit.SECONDS), "the work item runs once the executor takes it");
      assertEquals("\"done\"", reports.get(0).getResult().getValue());
      assertEquals(1, streams.get(), "the stream stays open");
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void workItemTheExecutorRejectsIsNotDroppedAfterGrpcRetriedTheCall() throws Exception {
    // gRPC retries a call on a new attempt when the sidecar never processed the first one, and
    // closes the first attempt's stream. The call goes on, so a work item it brings must still wait
    // for room in a full executor, and not be dropped as if the stream had ended.
    channelInterceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        if (method.equals(TaskHubSidecarServiceGrpc.getGetWorkItemsMethod())) {
          // What gRPC does when it retries a call: the tracers of the first attempt are closed,
          // and the call goes on with a new attempt, which has tracers of its own.
          ClientStreamTracer.StreamInfo info =
              ClientStreamTracer.StreamInfo.newBuilder().setCallOptions(callOptions).build();
          for (ClientStreamTracer.Factory factory : callOptions.getStreamTracerFactories()) {
            factory.newClientStreamTracer(info, new Metadata())
                .streamClosed(Status.UNAVAILABLE.withDescription("the sidecar refused the first attempt"));
          }
        }
        return next.newCall(method, callOptions);
      }
    };
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService rejectsFirst = gatedExecutor(delegate, submission -> {
      if (submission == 1) {
        throw new RejectedExecutionException("queue is full");
      }
    });
    try {
      releaseActivity.countDown();
      startWorker(rejectsFirst, 1);

      assertTrue(reported.await(10, TimeUnit.SECONDS), "the work item runs once the executor takes it");
      assertEquals("\"done\"", reports.get(0).getResult().getValue());
      assertEquals(1, streams.get(), "the stream stays open");
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void workItemOfAStreamThatEndedWhileTheWorkerWaitedForRoomIsNotSubmitted() throws Exception {
    // The executor rejects the work item. While the worker waits to try again, the sidecar ends
    // the stream, and the executor makes room. The sidecar runs that work item again, so the
    // worker must not start a run of its own.
    CountDownLatch callClosed = new CountDownLatch(1);
    ClientStreamTracer.Factory toldOfTheClose = new ClientStreamTracer.Factory() {
      @Override
      public ClientStreamTracer newClientStreamTracer(ClientStreamTracer.StreamInfo info, Metadata headers) {
        return new ClientStreamTracer() {
          @Override
          public void streamClosed(Status status) {
            callClosed.countDown();
          }
        };
      }
    };
    channelInterceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        if (!method.equals(TaskHubSidecarServiceGrpc.getGetWorkItemsMethod())) {
          return next.newCall(method, callOptions);
        }
        // Told after the worker's own tracer, which comes first in the call's options.
        return next.newCall(method, callOptions.withStreamTracerFactory(toldOfTheClose));
      }
    };
    // The worker logs that the executor is full after it has checked the stream and before it
    // waits: the sidecar ends the stream there.
    AtomicBoolean endedWhileWaiting = new AtomicBoolean();
    Handler endsTheStream = new Handler() {
      @Override
      public void publish(LogRecord logRecord) {
        String message = logRecord.getMessage();
        if (message != null && message.startsWith("The executor of the Durable Task worker is full")
            && endedWhileWaiting.compareAndSet(false, true)) {
          firstStream.get().onCompleted();
          try {
            callClosed.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    Logger workerLogger = Logger.getLogger(DurableTaskGrpcWorker.class.getPackage().getName());
    ExecutorService delegate = Executors.newCachedThreadPool();
    AtomicInteger submissions = new AtomicInteger();
    ExecutorService hasRoomOnTheSecondTry = gatedExecutor(delegate, submission -> {
      submissions.set(submission);
      if (submission == 1) {
        throw new RejectedExecutionException("queue is full");
      }
    });
    workerLogger.addHandler(endsTheStream);
    try {
      startWorker(hasRoomOnTheSecondTry, 1);

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (streams.get() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, streams.get(), "the worker reconnects");
      assertTrue(endedWhileWaiting.get(), "the sidecar should have ended the stream while the worker waited");
      assertEquals(0, callClosed.getCount(), "the transport should have closed the call");
      assertEquals(1, submissions.get(), "the work item of the ended stream is not submitted again");
      assertEquals(1, activityStarted.getCount(), "the work item of the ended stream does not run");
    } finally {
      workerLogger.removeHandler(endsTheStream);
      delegate.shutdownNow();
    }
  }

  @Test
  void waitForRoomInAFullExecutorEndsWhenTheSidecarEndsTheStream() throws Exception {
    // The worker waits for room for the third work item, and reads nothing meanwhile. The
    // executor never makes room: the first activity runs until it is stopped. The sidecar then
    // ends the stream and runs its work again elsewhere, so the worker must stop waiting, cancel
    // the stream's work and reconnect.
    ThreadPoolExecutor bounded = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    CountDownLatch waitingForRoom = new CountDownLatch(1);
    ExecutorService full = gatedExecutor(bounded, submission -> {
      // The third submission is rejected; the fourth is the worker trying it again.
      if (submission == 4) {
        waitingForRoom.countDown();
      }
    });
    try {
      startWorker(full, 3);
      assertTrue(waitingForRoom.await(10, TimeUnit.SECONDS), "the worker should be waiting for room");

      firstStream.get().onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());

      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS),
          "the worker stops waiting and cancels the work of the ended stream");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (streams.get() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, streams.get(), "the worker reconnects");
      assertTrue(reports.isEmpty(), "the cancelled work reports nothing");
    } finally {
      bounded.shutdownNow();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void waitForRoomEndsWhenTheSidecarEndsTheStreamWithWorkItemsStillUnread(boolean cleanly) throws Exception {
    // As above, over a socket, and with work items the worker has not read yet when the sidecar
    // ends the stream. gRPC passes the end to the call only once those are read, and the worker
    // reads none while it waits. The running activity ends only when it is stopped, so the
    // executor never makes room: the worker must see the end some other way.
    overTheNetwork = true;
    ThreadPoolExecutor bounded = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    CountDownLatch waitingForRoom = new CountDownLatch(1);
    ExecutorService full = gatedExecutor(bounded, submission -> {
      // The third submission is rejected; the fourth is the worker trying it again.
      if (submission == 4) {
        waitingForRoom.countDown();
      }
    });
    try {
      startWorker(full, 20);
      assertTrue(waitingForRoom.await(10, TimeUnit.SECONDS), "the worker should be waiting for room");

      if (cleanly) {
        firstStream.get().onCompleted();
      } else {
        firstStream.get().onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());
      }

      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS),
          "the worker stops waiting and cancels the work of the ended stream");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (streams.get() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, streams.get(), "the worker reconnects");
      assertTrue(reports.isEmpty(), "the work of the ended stream reports nothing");
    } finally {
      bounded.shutdownNow();
    }
  }

  @Test
  void workOfAStreamTheWorkerEndsAfterAnUnexpectedFailureReportsNothing() throws Exception {
    // The executor fails the second work item with something other than a rejection. The worker
    // then ends the stream, and the sidecar runs its work again. The first activity finishes just
    // as the stream ends, before the loop has cancelled the stream's work: it must not report.
    CountDownLatch firstWorkDone = new CountDownLatch(1);
    ThreadPoolExecutor delegate = new ThreadPoolExecutor(
        2, 2, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
      @Override
      protected void afterExecute(Runnable work, Throwable failure) {
        firstWorkDone.countDown();
      }
    };
    ExecutorService failsTheSecond = gatedExecutor(delegate, submission -> {
      if (submission == 2) {
        throw new IllegalStateException("the executor broke");
      }
    });
    // The worker logs the failure after it has ended the stream and before it cleans up: the
    // first activity finishes there.
    AtomicBoolean finishedThere = new AtomicBoolean();
    Handler finishesTheActivity = new Handler() {
      @Override
      public void publish(LogRecord logRecord) {
        String message = logRecord.getMessage();
        if (message != null && message.startsWith("Unexpected failure handling work items")
            && finishedThere.compareAndSet(false, true)) {
          releaseActivity.countDown();
          try {
            firstWorkDone.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    Logger workerLogger = Logger.getLogger(DurableTaskGrpcWorker.class.getPackage().getName());
    workerLogger.addHandler(finishesTheActivity);
    try {
      startWorker(failsTheSecond, 2);

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (streams.get() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, streams.get(), "the worker reconnects");
      assertTrue(finishedThere.get(), "the first activity should have finished as the stream ended");
      assertEquals(0, firstWorkDone.getCount(), "the first activity's run should have ended");
      assertTrue(reports.isEmpty(), "the work of the stream the worker ended reports nothing");
    } finally {
      workerLogger.removeHandler(finishesTheActivity);
      delegate.shutdownNow();
    }
  }

  @Test
  void workerReconnectsAfterItsExecutorThrowsAnError() throws Exception {
    // A process at its thread limit, such as a container's pids limit: the executor cannot start a
    // thread for the work item. The worker must not end for it, or it serves no workflow again.
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService failsTheFirst = gatedExecutor(delegate, submission -> {
      if (submission == 1) {
        throw new OutOfMemoryError("unable to create native thread");
      }
    });
    try {
      redeliver = true;
      releaseActivity.countDown();
      startWorker(failsTheFirst, 1);

      assertTrue(reported.await(20, TimeUnit.SECONDS), "the worker reconnects and runs the work item again");
      assertEquals("\"done\"", reports.get(0).getResult().getValue());
      assertEquals(2, streams.get(), "the stream the error ended is opened again");
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void errorFromTheExecutorDoesNotHoldUpClose() throws Exception {
    // The work item the executor failed to take never runs, so it must not count as in flight:
    // close() waits for what does.
    CountDownLatch failed = new CountDownLatch(1);
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService failsTheFirst = gatedExecutor(delegate, submission -> {
      if (submission == 1) {
        failed.countDown();
        throw new OutOfMemoryError("unable to create native thread");
      }
    });
    try {
      startWorker(failsTheFirst, 1);
      assertTrue(failed.await(10, TimeUnit.SECONDS), "the executor should have failed the work item");
      java.lang.reflect.Field closeWait = DurableTaskGrpcWorker.class.getDeclaredField("closeWaitMillis");
      closeWait.setAccessible(true);
      closeWait.setLong(worker, 5_000);

      long startedAt = System.nanoTime();
      worker.close();
      worker = null;
      long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
      assertTrue(closeMillis < 2_000,
          "close() waited " + closeMillis + " ms for a work item the executor never took");
      assertEquals(0, activityRuns.get());
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void workItemThatStartedBeforeTheExecutorFailedIsCancelled() throws Exception {
    // The executor hands the task to a thread, then fails. The stream ends for the failure and the
    // sidecar runs the work item again, so the copy already running must stop, or it runs twice.
    ExecutorService delegate = Executors.newCachedThreadPool();
    AtomicInteger submissions = new AtomicInteger();
    ExecutorService failsAfterStarting = new AbstractExecutorService() {
      @Override
      public void execute(Runnable command) {
        delegate.execute(command);
        if (submissions.incrementAndGet() == 1) {
          try {
            activityStarted.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          throw new OutOfMemoryError("unable to create native thread");
        }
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
      startWorker(failsAfterStarting, 1);

      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS),
          "the activity that started before the failure must be cancelled with its stream");
      assertFalse(reported.await(1, TimeUnit.SECONDS), "the cancelled run reports nothing");
    } finally {
      delegate.shutdownNow();
    }
  }

  @Test
  void workItemTheExecutorQueuedBeforeItFailedDoesNotHoldBackClose() throws Exception {
    // A ThreadPoolExecutor with no thread left queues the task, then fails to start a thread for
    // it. The queued copy runs once a thread is free. Counted out of the in-flight work both by the
    // failure and by that run, it would leave close() blind to the next work item, still running.
    CountDownLatch releaseThread = new CountDownLatch(1);
    AtomicBoolean failNext = new AtomicBoolean();
    ThreadPoolExecutor delegate = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
      @Override
      public void execute(Runnable command) {
        super.execute(command);
        if (failNext.compareAndSet(true, false)) {
          throw new OutOfMemoryError("unable to create native thread");
        }
      }
    };
    // The only thread is busy until the worker has dealt with the failure.
    delegate.execute(() -> {
      try {
        releaseThread.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    failNext.set(true);
    Handler freesTheThread = new Handler() {
      @Override
      public void publish(LogRecord logRecord) {
        String message = logRecord.getMessage();
        if (message != null && message.startsWith("Unexpected failure handling work items")) {
          releaseThread.countDown();
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    Logger workerLogger = Logger.getLogger(DurableTaskGrpcWorker.class.getPackage().getName());
    workerLogger.addHandler(freesTheThread);
    try {
      redeliver = true;
      startWorker(delegate, 1);
      // The executor runs in order: the queued copy has had its turn once the second has started.
      assertTrue(activityStarted.await(20, TimeUnit.SECONDS), "the worker reconnects and runs the work item again");
      assertEquals(2, streams.get());

      CountDownLatch closed = new CountDownLatch(1);
      Thread closer = new Thread(() -> {
        worker.close();
        closed.countDown();
      });
      closer.start();
      assertFalse(closed.await(1, TimeUnit.SECONDS), "close() waits for the activity still running");
      releaseActivity.countDown();

      assertTrue(reported.await(10, TimeUnit.SECONDS), "the activity close() waited for reports");
      assertEquals("\"done\"", reports.get(0).getResult().getValue());
      assertEquals(1, activityRuns.get(), "the copy queued before the failure does not run");
      assertTrue(closed.await(10, TimeUnit.SECONDS));
      worker = null;
    } finally {
      workerLogger.removeHandler(freesTheThread);
      delegate.shutdownNow();
    }
  }

  @Test
  void nothingIsCancelledWhileAFullExecutorMakesRoom() throws Exception {
    // One thread and room for one more in its queue: the third work item does not fit until the
    // first is done. Under a steady backlog, dropping the stream for it would cancel the running
    // work every time, and nothing would ever finish.
    ThreadPoolExecutor bounded = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    try {
      startWorker(bounded, 3);
      assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the first activity should have started");
      assertFalse(activityInterrupted.await(500, TimeUnit.MILLISECONDS),
          "the running activity is left alone while the worker waits for room");

      releaseActivity.countDown();

      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (reports.size() < 3 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(3, reports.size(), "each work item runs once and reports");
      for (OrchestratorService.ActivityResponse report : reports) {
        assertEquals("\"done\"", report.getResult().getValue());
      }
      assertEquals(1, activityInterrupted.getCount(), "nothing was cancelled");
      assertEquals(1, streams.get(), "the stream stays open");
    } finally {
      bounded.shutdownNow();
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

  @Test
  void workIsCancelledWhenItsExecutorIsShutDownUnderIt() throws Exception {
    // The executor accepted the running activity, then its owner shut it down. The next work item
    // is rejected and the worker stops; the stream has closed, so the sidecar runs the activity
    // again, and this worker's copy must stop and report nothing.
    ExecutorService executor = Executors.newCachedThreadPool();
    try {
      startWorker(executor, 1);
      assertTrue(activityStarted.await(10, TimeUnit.SECONDS), "the activity should have started");

      executor.shutdown();
      firstStream.get().onNext(OrchestratorService.WorkItem.newBuilder()
          .setCompletionToken("token-next")
          .setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
              .setName("Blocking")
              .setTaskId(8)
              .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId("instance-1")))
          .build());

      assertTrue(activityInterrupted.await(10, TimeUnit.SECONDS),
          "the activity of the closed stream must be cancelled, or it runs twice at once");
      assertFalse(reported.await(1, TimeUnit.SECONDS), "the cancelled run reports nothing");
      assertEquals(1, streams.get());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void workOfAStreamTheWorkerDroppedReportsNothingBeforeTheLoopHasCleanedUp() throws Exception {
    // "Lost" cannot be reported and has no completion token, so its runner drops the stream at
    // once. "Late" finishes just after. The loop thread is held up handing out a third work item,
    // so it has not cleaned up the stream yet: "Late" must see the stream closed all the same.
    CountDownLatch lostDropped = new CountDownLatch(1);
    CountDownLatch releaseLate = new CountDownLatch(1);
    CountDownLatch releaseLoop = new CountDownLatch(1);
    List<Integer> delivered = new CopyOnWriteArrayList<>();
    ExecutorService delegate = Executors.newCachedThreadPool();
    ExecutorService holdsTheThirdSubmission = gatedExecutor(delegate, submission -> {
      if (submission == 3) {
        try {
          releaseLoop.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new RejectedExecutionException(e);
        }
      }
    });

    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase sidecar =
        new TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase() {
          @Override
          public void getWorkItems(OrchestratorService.GetWorkItemsRequest request,
              StreamObserver<OrchestratorService.WorkItem> responseObserver) {
            if (streams.incrementAndGet() != 1) {
              return;
            }
            ((ServerCallStreamObserver<OrchestratorService.WorkItem>) responseObserver)
                .setOnCancelHandler(lostDropped::countDown);
            responseObserver.onNext(activityWithoutToken("Lost", 1));
            responseObserver.onNext(activityWithoutToken("Late", 2));
            responseObserver.onNext(activityWithoutToken("Late", 3));
          }

          @Override
          public void completeActivityTask(OrchestratorService.ActivityResponse request,
              StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
            if (request.getTaskId() == 1) {
              responseObserver.onError(Status.UNAVAILABLE.withDescription("sidecar is gone").asRuntimeException());
              return;
            }
            delivered.add(request.getTaskId());
            responseObserver.onNext(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
            responseObserver.onCompleted();
          }
        };
    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName).directExecutor().addService(sidecar).build().start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    worker = new DurableTaskGrpcWorkerBuilder()
        .grpcChannel(channel)
        .withExecutorService(holdsTheThirdSubmission)
        .addActivity(activity("Lost", () -> "lost"))
        .addActivity(activity("Late", () -> {
          releaseLate.await();
          return "late";
        }))
        .build();
    try {
      worker.start();

      assertTrue(lostDropped.await(10, TimeUnit.SECONDS), "the result of Lost cannot be delivered");
      releaseLate.countDown();
      Thread.sleep(1000);

      assertFalse(delivered.contains(2), "Late belongs to a stream the worker dropped: " + delivered);
    } finally {
      releaseLoop.countDown();
      delegate.shutdownNow();
    }
  }

  private static OrchestratorService.WorkItem activityWithoutToken(String name, int taskId) {
    return OrchestratorService.WorkItem.newBuilder()
        .setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
            .setName(name)
            .setTaskId(taskId)
            .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId("instance-1")))
        .build();
  }

  /** What an activity does, allowed to throw so it can wait. */
  private interface ActivityBody {
    Object run() throws Exception;
  }

  private static TaskActivityFactory activity(String name, ActivityBody body) {
    return new TaskActivityFactory() {
      @Override
      public String getName() {
        return name;
      }

      @Override
      public TaskActivity create() {
        return ctx -> {
          try {
            return body.run();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
      }
    };
  }

  /**
   * An executor that hands each task to {@code delegate} after running {@code gate} with the
   * number of the submission, counting from 1. The gate may throw to reject the task.
   */
  private static ExecutorService gatedExecutor(ExecutorService delegate, IntConsumer gate) {
    AtomicInteger submissions = new AtomicInteger();
    return new AbstractExecutorService() {
      @Override
      public void execute(Runnable command) {
        gate.accept(submissions.incrementAndGet());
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
  }
}
