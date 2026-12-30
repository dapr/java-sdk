/*
 * Copyright 2025 The Dapr Authors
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

package io.dapr.workflows.task.worker;

import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.TaskActivityFactory;
import io.dapr.workflows.task.internal.ReconnectBackoff;
import io.dapr.workflows.task.internal.TaskActivityExecutor;
import io.dapr.workflows.task.internal.TaskOrchestrationExecutor;
import io.dapr.workflows.task.internal.WorkflowHistoryCache;
import io.dapr.workflows.task.internal.runner.ActivityRunner;
import io.dapr.workflows.task.internal.runner.DurableRunner;
import io.dapr.workflows.task.internal.runner.OrchestratorRunner;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactories;
import io.dapr.workflows.task.serialization.DataConverter;
import io.dapr.workflows.task.serialization.JacksonDataConverter;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientStreamTracer;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Task hub worker that connects to a sidecar process over gRPC to execute
 * orchestrator and activity events.
 */
public final class DurableTaskGrpcWorker implements AutoCloseable {

  private static final int DEFAULT_PORT = 4001;
  private static final Logger logger = Logger.getLogger(DurableTaskGrpcWorker.class.getPackage().getName());
  private static final Duration DEFAULT_MAXIMUM_TIMER_INTERVAL = Duration.ofDays(3);

  private final TaskOrchestrationFactories orchestrationFactories;

  private final HashMap<String, TaskActivityFactory> activityFactories = new HashMap<>();

  private final ManagedChannel managedSidecarChannel;
  private final DataConverter dataConverter;
  private final Duration maximumTimerInterval;
  private final ExecutorService workerPool;
  private final String appId; // App ID for cross-app routing
  private final Tracer tracer;

  private final TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient;
  private final boolean isExecutorServiceManaged;

  // Runners submitted to workerPool that have not finished yet. close() cannot shut down a
  // caller-supplied pool, so it waits on this count instead before the channel goes away.
  private final Object inFlightLock = new Object();
  private int inFlight = 0;

  // Per-stream cache of each instance's committed history for the stateful-history optimization,
  // or null when disabled. Reset on every reconnect and swept for idle entries by the janitor.
  private final WorkflowHistoryCache historyCache;
  private static final Duration HISTORY_SWEEP_INTERVAL = Duration.ofMinutes(1);
  private volatile ScheduledExecutorService historyJanitor;

  // A stream the sidecar ends sooner than this after it opened is reopened after a growing delay.
  private static final long SHORT_STREAM_NANOS = TimeUnit.SECONDS.toNanos(10);
  private static final long SIDECAR_RECONNECT_MAX_DELAY_MILLIS = 5_000;
  // The wait before a work item that a full executor rejected is submitted again; it doubles up
  // to the cap.
  private static final long SUBMIT_RETRY_BASE_MILLIS = 10;
  private static final long SUBMIT_RETRY_MAX_MILLIS = 500;
  private static final long EXECUTOR_FULL_LOG_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  // When the worker last logged that its executor is full.
  private volatile long executorFullLoggedAt = System.nanoTime() - EXECUTOR_FULL_LOG_INTERVAL_NANOS;

  private volatile boolean isNormalShutdown = false;
  // Set by close() when it stops waiting for the work in flight. What runs after that is left
  // behind: the sidecar runs it again, so it must report nothing, whatever it then throws.
  private volatile boolean isWorkAbandoned = false;
  // How long close() waits for the work in flight. Not final so tests can shorten it.
  private long closeWaitMillis = 60_000;
  private volatile Thread workerThread;

  DurableTaskGrpcWorker(DurableTaskGrpcWorkerBuilder builder) {
    this.orchestrationFactories = builder.orchestrationFactories;
    this.activityFactories.putAll(builder.activityFactories);
    this.appId = builder.appId;

    Channel sidecarGrpcChannel;
    if (builder.channel != null) {
      // The caller is responsible for managing the channel lifetime
      this.managedSidecarChannel = null;
      sidecarGrpcChannel = builder.channel;
    } else {
      // Construct our own channel using localhost + a port number
      int port = DEFAULT_PORT;
      if (builder.port > 0) {
        port = builder.port;
      }

      // Need to keep track of this channel so we can dispose it on close()
      this.managedSidecarChannel = ManagedChannelBuilder
          .forAddress("localhost", port)
          .usePlaintext()
          .build();
      sidecarGrpcChannel = this.managedSidecarChannel;
    }

    this.tracer = GlobalOpenTelemetry.getTracer("dapr-workflow");

    // The sidecar bounds work items and histories by its max request body size. A lower receive
    // limit here only makes the worker refuse, re-fetch and refuse the same work item forever.
    this.sidecarClient = TaskHubSidecarServiceGrpc.newBlockingStub(sidecarGrpcChannel)
        .withMaxInboundMessageSize(Integer.MAX_VALUE);
    this.dataConverter = builder.dataConverter != null ? builder.dataConverter : new JacksonDataConverter();
    this.maximumTimerInterval = builder.maximumTimerInterval != null ? builder.maximumTimerInterval
        : DEFAULT_MAXIMUM_TIMER_INTERVAL;

    ExecutorService rawExecutor = builder.executorService != null
        ? builder.executorService : Executors.newCachedThreadPool();
    this.workerPool = Context.taskWrapping(rawExecutor);

    this.isExecutorServiceManaged = builder.executorService == null;

    this.historyCache = builder.disableStatefulHistory ? null : new WorkflowHistoryCache(
        builder.historyCacheTtl, builder.historyCacheMaxInstances, builder.historyCacheMaxBytes);
  }

  /**
   * Establishes a gRPC connection to the sidecar and starts processing work-items
   * in the background.
   *
   * <p>This method retries continuously to establish a connection to the sidecar. If
   * a connection fails,
   * a warning log message will be written and a new connection attempt will be
   * made. This process
   * continues until either a connection succeeds or the process receives an
   * interrupt signal. </p>
   */
  public void start() {
    this.workerThread = new Thread(this::startAndBlock);
    this.workerThread.start();
  }

  /**
   * Closes the internally managed gRPC channel and executor service, if one
   * exists.
   *
   * <p>Only the internally managed GRPC Channel and Executor services are closed. If
   * any of them are supplied,
   * it is the responsibility of the supplier to take care of them.</p>
   *
   * <p>A supplied executor is not shut down, but this method still waits up to 60 seconds for
   * the orchestrations and activities this worker submitted to it to finish.</p>
   *
   */
  public void close() {
    // Set before the interrupt ends the stream: the stream loop must see a normal shutdown, which
    // lets in-flight work finish, and not a lost stream, which cancels it.
    this.isNormalShutdown = true;
    if (this.workerThread != null) {
      this.workerThread.interrupt();
    }
    this.shutDownHistoryJanitor();
    this.shutDownWorkerPool();
    this.closeSideCarChannel();
  }

  /**
   * Establishes a gRPC connection to the sidecar and starts processing work-items
   * on the current thread.
   * This method call blocks indefinitely, or until the current thread is
   * interrupted.
   *
   * <p>Use can alternatively use the {@link #start} method to run orchestration
   * processing in a background thread.</p>
   *
   * <p>This method retries continuously to establish a connection to the sidecar. If
   * a connection fails,
   * a warning log message will be written and a new connection attempt will be
   * made. This process
   * continues until either a connection succeeds or the process receives an
   * interrupt signal.</p>
   */
  public void startAndBlock() {
    this.workerThread = Thread.currentThread();
    logger.log(Level.INFO, "Durable Task worker is connecting to sidecar at {0}.", this.getSidecarAddress());

    TaskOrchestrationExecutor taskOrchestrationExecutor = new TaskOrchestrationExecutor(
        this.orchestrationFactories,
        this.dataConverter,
        this.maximumTimerInterval,
        logger,
        this.appId);
    TaskActivityExecutor taskActivityExecutor = new TaskActivityExecutor(
        this.activityFactories,
        this.dataConverter,
        logger);

    this.startHistoryJanitor();

    // After the worker dropped its stream, because the same work may fail the same way again.
    ReconnectBackoff dropBackoff = new ReconnectBackoff(DurableRunner.REPORT_RETRY_BUDGET_MILLIS);
    // After the sidecar ended the stream with an error, or soon after it opened. Capped low: once
    // the sidecar is back, the worker must be too.
    ReconnectBackoff sidecarBackoff = new ReconnectBackoff(0, SIDECAR_RECONNECT_MAX_DELAY_MILLIS);

    while (!this.isNormalShutdown && !Thread.currentThread().isInterrupted()) {
      // Set when this worker dropped the stream itself, because a work item could not be finished.
      AtomicBoolean droppedByWorker = new AtomicBoolean();
      // The work items of this stream that are still running, and whether the stream has closed
      // under them. The sidecar runs a closed stream's work again, so what still runs here is
      // cancelled: left alone, the same activity would run twice at once.
      Set<Runnable> streamWork = ConcurrentHashMap.newKeySet();
      AtomicBoolean streamClosed = new AtomicBoolean();
      BooleanSupplier isStreamClosed = () -> streamClosed.get() || this.isWorkAbandoned;
      // Set once the GetWorkItems call has ended, as far as the transport knows. The loop hears of
      // the end only when it next reads the stream, which it does not while it waits for room in
      // a full executor.
      AtomicBoolean callEnded = new AtomicBoolean();
      BooleanSupplier isStreamGone = () -> isStreamClosed.getAsBoolean() || callEnded.get();
      boolean failed = false;
      boolean executorShutDown = false;
      dropBackoff.streamOpened();
      sidecarBackoff.streamOpened();
      final long streamOpenedAt = System.nanoTime();
      try {
        // Each iteration establishes a fresh work-item stream. Start it cold: the sidecar drops
        // the previous stream's warm set, so any histories cached from it are no longer in sync.
        if (this.historyCache != null) {
          this.historyCache.reset();
        }

        // Advertise the stateful-history capability so the sidecar can send deltas instead of the
        // full history on each turn. Absent it, the sidecar always sends the full history.
        OrchestratorService.GetWorkItemsRequest.Builder requestBuilder = OrchestratorService.GetWorkItemsRequest
            .newBuilder()
            .addCapabilities(OrchestratorService.WorkerCapability.WORKER_CAPABILITY_HEALTH_PING);
        if (this.historyCache != null) {
          requestBuilder.addCapabilities(OrchestratorService.WorkerCapability.WORKER_CAPABILITY_STATEFUL_HISTORY);
        }
        OrchestratorService.GetWorkItemsRequest getWorkItemsRequest = requestBuilder.build();

        // Scope this stream to a cancellable gRPC context so a work item whose committed history
        // cannot be resolved, or whose result cannot be reported, can drop the stream it arrived
        // on. The sidecar then cancels and redelivers that stream's pending items straight away
        // rather than waiting out the lease.
        io.grpc.Context.CancellableContext streamContext = io.grpc.Context.current().withCancellation();
        try {
          Iterator<OrchestratorService.WorkItem> workItemStream;
          io.grpc.Context previousContext = streamContext.attach();
          try {
            // Started while streamContext is current, so the RPC inherits its cancellation.
            workItemStream = this.sidecarClient
                .withInterceptors(trackCallEnd(callEnded))
                .getWorkItems(getWorkItemsRequest);
          } finally {
            streamContext.detach(previousContext);
          }

          // Bound to this stream, so a late failure from a superseded connection is a no-op
          // instead of killing whichever stream happens to be current.
          Runnable teardownStream = () -> {
            droppedByWorker.set(true);
            // Marked closed before the sidecar can see it go: from then on it may run the work
            // again, and no other work of this stream may report.
            streamClosed.set(true);
            streamContext.cancel(Status.CANCELLED
                .withDescription("worker dropped the work-item stream so the sidecar redelivers its work")
                .asRuntimeException());
          };

          while (workItemStream.hasNext()) {
            if (this.isNormalShutdown || Thread.currentThread().isInterrupted()) {
              break;
            }
            OrchestratorService.WorkItem workItem = workItemStream.next();
            OrchestratorService.WorkItem.RequestCase requestType = workItem.getRequestCase();

            if (requestType == OrchestratorService.WorkItem.RequestCase.WORKFLOWREQUEST) {
              OrchestratorService.WorkflowRequest orchestratorRequest = workItem.getWorkflowRequest();
              logger.log(Level.FINEST, "Processing orchestrator request for instance: {0}",
                  orchestratorRequest.getInstanceId());

              if (this.historyCache != null) {
                this.historyCache.noteDispatch(
                    orchestratorRequest.getInstanceId(), workItem.getCompletionToken());
              }
              this.submitTracked(
                  new OrchestratorRunner(workItem, taskOrchestrationExecutor, sidecarClient, tracer,
                      historyCache, teardownStream, () -> this.isNormalShutdown, isStreamClosed),
                  streamWork, isStreamGone);
            } else if (requestType == OrchestratorService.WorkItem.RequestCase.ACTIVITYREQUEST) {
              OrchestratorService.ActivityRequest activityRequest = workItem.getActivityRequest();

              logger.log(Level.INFO,
                  String.format("Processing activity request: %s for instance: %s, gRPC thread context: %s",
                      activityRequest.getName(),
                      activityRequest.getWorkflowInstance().getInstanceId(),
                      Context.current()));

              this.submitTracked(new ActivityRunner(workItem, taskActivityExecutor, sidecarClient, tracer,
                  teardownStream, () -> this.isNormalShutdown, isStreamClosed), streamWork, isStreamGone);

            } else if (requestType == OrchestratorService.WorkItem.RequestCase.HEALTHPING) {
              continue;
            } else {
              logger.log(Level.WARNING,
                  "Received and dropped an unknown '{0}' work-item from the sidecar.",
                  requestType);
            }
          }
        } finally {
          // Closing the context below ends the call, if it has not ended. Unless the worker is
          // stopping, the stream is marked closed first, as teardownStream does: once the sidecar
          // sees it go, it may run the stream's work again, which the cleanup below cancels.
          if (!this.isNormalShutdown && !Thread.currentThread().isInterrupted()) {
            streamClosed.set(true);
          }
          // Releases this context's cancellation listener on its parent; without it the reconnect
          // loop would accumulate one per iteration.
          streamContext.close();
        }
      } catch (StatusRuntimeException e) {
        failed = true;
        if (droppedByWorker.get()) {
          logger.log(Level.FINE, "Durable Task worker dropped its work-item stream to {0}.",
              this.getSidecarAddress());
        } else if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
          logger.log(Level.INFO, "The sidecar at address {0} is unavailable. Will continue retrying.",
              this.getSidecarAddress());
        } else if (e.getStatus().getCode() == Status.Code.CANCELLED) {
          logger.log(Level.INFO, "Durable Task worker has disconnected from {0}.", this.getSidecarAddress());
        } else {
          logger.log(Level.WARNING,
              String.format("Unexpected failure connecting to %s", this.getSidecarAddress()), e);
        }
      } catch (Throwable e) {
        // Anything else, such as an executor that has been shut down rejecting a work item, or an
        // Error such as an executor that cannot start a thread at the process's thread limit. The
        // stream is closed by now, so the sidecar runs its work again. Only a shutdown ends this
        // loop: a worker whose thread has ended serves no workflow again. An executor its owner
        // shut down is one: it will never take a task again. The stream's work is cancelled first.
        if (this.isNormalShutdown) {
          // close() shut the executor down between submitTracked's check and the submit.
          logger.log(Level.FINE, "Worker is closing; dropped a work item for the sidecar to redeliver.");
        } else if (this.workerPool.isShutdown()) {
          logger.log(Level.SEVERE,
              "The executor of the Durable Task worker has been shut down; the worker stops taking work items.", e);
          executorShutDown = true;
        } else {
          failed = true;
          droppedByWorker.set(true);
          logger.log(Level.SEVERE,
              String.format("Unexpected failure handling work items from %s; "
                  + "closed the work-item stream so the sidecar runs its work again.",
                  this.getSidecarAddress()), e);
        }
      }

      // Read before the work is cancelled: from here on the stream is closed, whoever closed it.
      final boolean dropped = droppedByWorker.get();
      dropBackoff.streamEnded(dropped);
      sidecarBackoff.streamEnded(false);
      final boolean endedEarly = System.nanoTime() - streamOpenedAt < SHORT_STREAM_NANOS;
      if (this.isNormalShutdown || Thread.currentThread().isInterrupted()) {
        // The worker is being stopped, by close() or by an interrupt of this thread. The work in
        // flight is left to finish and report; close() waits for it.
        break;
      }
      streamClosed.set(true);
      for (Runnable cancelWork : streamWork) {
        cancelWork.run();
      }
      if (executorShutDown) {
        break;
      }
      if (!failed && !dropped && !endedEarly) {
        // The sidecar ended a stream that had served for a while: open the next one at once.
        continue;
      }

      // Any other stream is reopened after a growing delay, never at once. One this worker
      // dropped: if the result that could not be reported fails the same way every time, a
      // fixed delay would rerun the work in a hot loop. One the sidecar ended with an error, or
      // soon after it opened, cleanly or not: a sidecar that does so every time would otherwise
      // have the worker reconnect in a tight loop.
      long delayMillis;
      if (dropped) {
        delayMillis = dropBackoff.nextDelayMillis();
        logger.log(Level.WARNING,
            String.format("Closed the work-item stream to %s because its work could not be finished "
                + "(%d in a row); reconnecting in %d ms.",
                this.getSidecarAddress(), dropBackoff.consecutiveDrops(), delayMillis));
      } else {
        delayMillis = sidecarBackoff.nextDelayMillis();
        logger.log(Level.INFO,
            String.format("The work-item stream to %s ended (%d in a row); reconnecting in %d ms.",
                this.getSidecarAddress(), sidecarBackoff.consecutiveDrops(), delayMillis));
      }
      try {
        Thread.sleep(delayMillis);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        break;
      }

      // After repeated connection failures, gRPC's default exponential backoff
      // (1s → up to 120s) can outrun this retry loop: the channel is mid-backoff
      // when the next getWorkItems call fires, so it fast-fails with UNAVAILABLE
      // instead of attempting reconnection. Short-circuit the backoff timer so the
      // retry interval is bounded by this loop, not by the channel's internal state.
      Channel ch = this.sidecarClient.getChannel();
      if (ch instanceof ManagedChannel) {
        ((ManagedChannel) ch).resetConnectBackoff();
      }
    }
  }

  /**
   * Stops the current worker's listen loop, preventing any new orchestrator or
   * activity events from being processed.
   */
  public void stop() {
    this.close();
  }

  private void closeSideCarChannel() {
    if (this.managedSidecarChannel != null) {
      try {
        this.managedSidecarChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        // Best effort. Also note that AutoClose documentation recommends NOT having
        // close() methods throw InterruptedException:
        // https://docs.oracle.com/javase/7/docs/api/java/lang/AutoCloseable.html
      }
    }
  }

  private void startHistoryJanitor() {
    if (this.historyCache == null || this.historyJanitor != null) {
      return;
    }
    ScheduledExecutorService janitor = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "dapr-workflow-history-janitor");
      thread.setDaemon(true);
      return thread;
    });
    long sweepSeconds = HISTORY_SWEEP_INTERVAL.getSeconds();
    janitor.scheduleWithFixedDelay(this.historyCache::sweepExpired, sweepSeconds, sweepSeconds, TimeUnit.SECONDS);
    this.historyJanitor = janitor;
  }

  private void shutDownHistoryJanitor() {
    ScheduledExecutorService janitor = this.historyJanitor;
    if (janitor != null) {
      janitor.shutdownNow();
      this.historyJanitor = null;
    }
  }

  /**
   * Runs a work item on the worker pool, counted as in flight until it ends, and adds to
   * {@code streamWork} a way to cancel it for as long as it has not ended.
   */
  private void submitTracked(Runnable runner, Set<Runnable> streamWork, BooleanSupplier isStreamGone) {
    // Whoever claims the work item first, its run, its cancellation or a failure to submit it, gives
    // back its place in the in-flight count. A work item claimed before it starts never runs.
    AtomicBoolean claimed = new AtomicBoolean();
    AtomicReference<Future<?>> workRef = new AtomicReference<>();
    Runnable cancel = () -> {
      if (claimed.compareAndSet(false, true)) {
        this.finishTracked();
      }
      workRef.get().cancel(true);
    };
    // Cancelled as itself, not through what the executor returns for it: an executor that fails
    // after it queued or even started the task returns nothing.
    FutureTask<Void> work = new FutureTask<>(() -> {
      if (!claimed.compareAndSet(false, true)) {
        return;
      }
      try {
        runner.run();
      } finally {
        this.finishTracked();
        streamWork.remove(cancel);
      }
    }, null);
    workRef.set(work);
    Runnable task = () -> {
      work.run();
      // The cancel interrupts the thread that runs the work. Not every executor clears the flag
      // before its next task on that thread: a ForkJoinPool does not.
      if (work.isCancelled()) {
        Thread.interrupted();
      }
    };
    synchronized (this.inFlightLock) {
      // close() sets isNormalShutdown before it drains, so a work item that arrives after the
      // drain started is dropped here instead of running against a channel about to close. It
      // was never completed, so the sidecar redelivers it.
      if (this.isNormalShutdown) {
        logger.log(Level.INFO, "Worker is closing; dropped a work item for the sidecar to redeliver.");
        return;
      }
      this.inFlight++;
    }
    try {
      // Added before the submit: whatever fails after it, the loop's cleanup can stop the work.
      streamWork.add(cancel);
      if (this.submitWhenThereIsRoom(task, isStreamGone) == null) {
        streamWork.remove(cancel);
        if (claimed.compareAndSet(false, true)) {
          this.finishTracked();
        }
        logger.log(Level.FINE, "Dropped a work item: its stream has ended or the worker is closing, "
            + "so the sidecar runs it again.");
      }
    } catch (Throwable e) {
      // An executor can fail after it queued the task, as a ThreadPoolExecutor does that cannot
      // start a thread for it, or even after it started it. Claimed here, the task does nothing if
      // it runs later. Unless the worker is stopping, the loop then ends the stream and cancels its
      // work, this task too if it has started, and the sidecar runs the work item again.
      if (claimed.compareAndSet(false, true)) {
        this.finishTracked();
      }
      throw e;
    }
  }

  /**
   * Submits a work item to the worker pool. A caller's bounded executor that is full rejects it:
   * the worker then submits it again after a short wait that grows, and reads no more work items
   * meanwhile, so the backlog waits in the sidecar. Dropping the stream instead would cancel the
   * stream's running work, and under a steady backlog nothing would ever finish.
   *
   * @param isStreamGone whether the stream has closed, or its call has ended
   * @return the submitted work, or null when the worker started closing, its thread was
   *     interrupted or the stream went away while it waited: the sidecar runs the work item again
   * @throws RejectedExecutionException when the executor has been shut down
   */
  @Nullable
  private Future<?> submitWhenThereIsRoom(Runnable task, BooleanSupplier isStreamGone) {
    long waitMillis = SUBMIT_RETRY_BASE_MILLIS;
    // A work item of a stream that has ended is not started, whether or not the executor has
    // room: the sidecar runs it again. Checked before each attempt, as the stream can end while
    // the worker waits, and the executor can have room by the next attempt.
    while (!this.isNormalShutdown && !isStreamGone.getAsBoolean()) {
      try {
        return this.workerPool.submit(task);
      } catch (RejectedExecutionException e) {
        if (this.workerPool.isShutdown()) {
          throw e;
        }
        if (this.isNormalShutdown || isStreamGone.getAsBoolean()) {
          return null;
        }
        long now = System.nanoTime();
        if (now - this.executorFullLoggedAt >= EXECUTOR_FULL_LOG_INTERVAL_NANOS) {
          this.executorFullLoggedAt = now;
          logger.log(Level.WARNING,
              "The executor of the Durable Task worker is full; it waits for room before it takes more work items.");
        }
        try {
          Thread.sleep(waitMillis);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          return null;
        }
        waitMillis = Math.min(waitMillis * 2, SUBMIT_RETRY_MAX_MILLIS);
      }
    }
    return null;
  }

  /**
   * Keeps {@code callEnded} set once a call has ended, as far as the transport knows. A blocking
   * call's own listener runs only when its thread next reads, but a stream tracer is told on the
   * transport's thread. gRPC closes a call that has work items it sent still unread only once they
   * are read, but tells a tracer of the trailers that end it as soon as they arrive, on the
   * network transport. A connection lost without trailers is told only by the close.
   *
   * <p>A tracer is told of one attempt of the call. gRPC closes an attempt the sidecar did not take
   * and goes on with a new one, made after the first has closed, so a new attempt clears the flag.
   * None is made once a work item has arrived.</p>
   */
  private static ClientInterceptor trackCallEnd(AtomicBoolean callEnded) {
    ClientStreamTracer.Factory tracers = new ClientStreamTracer.Factory() {
      @Override
      public ClientStreamTracer newClientStreamTracer(ClientStreamTracer.StreamInfo info, Metadata headers) {
        callEnded.set(false);
        return new ClientStreamTracer() {
          @Override
          public void inboundTrailers(Metadata trailers) {
            callEnded.set(true);
          }

          @Override
          public void streamClosed(Status status) {
            callEnded.set(true);
          }
        };
      }
    };
    return new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return next.newCall(method, callOptions.withStreamTracerFactory(tracers));
      }
    };
  }

  private void finishTracked() {
    synchronized (this.inFlightLock) {
      this.inFlight--;
      if (this.inFlight == 0) {
        this.inFlightLock.notifyAll();
      }
    }
  }

  private void awaitInFlight(Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    synchronized (this.inFlightLock) {
      while (this.inFlight > 0) {
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remainingMillis <= 0) {
          logger.log(Level.WARNING,
              "Closing with {0} orchestrations or activities still running on the supplied executor.",
              this.inFlight);
          return;
        }
        try {
          this.inFlightLock.wait(remainingMillis);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  private void shutDownWorkerPool() {
    if (this.isExecutorServiceManaged) {
      if (!this.isNormalShutdown) {
        logger.log(Level.WARNING,
            "ExecutorService shutdown initiated unexpectedly. No new tasks will be accepted");
      }

      this.workerPool.shutdown();
      try {
        if (!this.workerPool.awaitTermination(this.closeWaitMillis, TimeUnit.MILLISECONDS)) {
          // Set before the interrupt: work that fails because of it must not report the failure
          // as its own, and work that swallows the interrupt leaves no trace of it to go by.
          this.isWorkAbandoned = true;
          this.workerPool.shutdownNow();
        }
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
      }
    } else {
      this.awaitInFlight(Duration.ofMillis(this.closeWaitMillis));
      // What still runs on the caller's executor goes on after close() returns: nothing of it
      // may reach the sidecar.
      this.isWorkAbandoned = true;
    }
  }

  private String getSidecarAddress() {
    return this.sidecarClient.getChannel().authority();
  }

  /**
   * Extracts trace context from the ActivityRequest's ParentTraceContext field
   * and creates an OpenTelemetry Context with the parent span set.
   *
   * @param activityRequest The activity request containing the parent trace context
   * @return A Context with the parent span set, or the current context if no trace context is present
   */
  private Context extractTraceContext(OrchestratorService.ActivityRequest activityRequest) {
    if (!activityRequest.hasParentTraceContext()) {
      logger.log(Level.FINE, "No parent trace context in activity request");
      return Context.current();
    }

    Orchestration.TraceContext traceContext = activityRequest.getParentTraceContext();
    String traceParent = traceContext.getTraceParent();

    if (traceParent.isEmpty()) {
      logger.log(Level.FINE, "Empty traceparent in activity request");
      return Context.current();
    }

    logger.log(Level.INFO,
        String.format("Extracting trace context from ActivityRequest: traceparent=%s", traceParent));

    // Use W3CTraceContextPropagator to extract the trace context
    Map<String, String> carrier = new HashMap<>();
    carrier.put("traceparent", traceParent);
    if (traceContext.hasTraceState()) {
      carrier.put("tracestate", traceContext.getTraceState().getValue());
    }

    TextMapGetter<Map<String, String>> getter = new TextMapGetter<Map<String, String>>() {
      @Override
      public Iterable<String> keys(Map<String, String> carrier) {
        return carrier.keySet();
      }

      @Override
      public String get(Map<String, String> carrier, String key) {
        return carrier.get(key);
      }
    };


    Context extractedContext = W3CTraceContextPropagator.getInstance()
        .extract(Context.current(), carrier, getter);

    logger.log(Level.INFO,
        String.format("Extracted trace context: %s", extractedContext));

    return extractedContext;
  }
}
