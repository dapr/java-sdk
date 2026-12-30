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

package io.dapr.workflows.task.internal.runner;

import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.trace.Tracer;

import javax.annotation.Nullable;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public abstract class DurableRunner implements Runnable {
  private static final Logger logger = Logger.getLogger(DurableRunner.class.getPackage().getName());
  public final TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient;
  public final OrchestratorService.WorkItem workItem;
  @Nullable
  public final Tracer tracer;

  /** The error type of a work item failed because the sidecar rejected its result as too large. */
  public static final String RESULT_TOO_LARGE_ERROR_TYPE = "ResultTooLarge";

  /** The error type of a work item failed because the sidecar rejected its result as invalid. */
  public static final String REPORT_REJECTED_ERROR_TYPE = "ReportRejected";

  /**
   * How long a report is retried, from the start of its first attempt, before the stream is
   * dropped. A failure sent in place of a rejected result has only what the result left. It spans
   * the outages a retry is for: a sidecar restarting, a load balancer failing over. Dropping the
   * stream reruns every work item on it, side effects included.
   */
  public static final long REPORT_RETRY_BUDGET_MILLIS = 60_000;

  // How often a wait between attempts checks whether the worker is closing or the stream closed.
  private static final long POLL_MILLIS = 100;
  // An attempt is not started with less of the budget left than this.
  private static final long MIN_ATTEMPT_MILLIS = 500;

  // Not final so tests can change them.
  // How long one call to the sidecar may take.
  long rpcTimeoutMillis = 30_000;
  // The wait before the first retry of a report. It doubles with each retry, up to the cap, and
  // each wait is made 25% shorter or longer at random so reports that failed together do not
  // retry together.
  long retryBaseMillis = 500;
  long retryMaxDelayMillis = 5_000;
  long retryBudgetMillis = REPORT_RETRY_BUDGET_MILLIS;
  LongSupplier nanoTime = System::nanoTime;
  Sleeper sleeper = Thread::sleep;
  DoubleSupplier random = () -> ThreadLocalRandom.current().nextDouble();

  /** Waits between attempts; replaced in tests. */
  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  @Nullable
  private final Runnable teardownStream;
  @Nullable
  private final BooleanSupplier isShuttingDown;
  @Nullable
  private final BooleanSupplier isStreamClosed;
  // A report was started, and it ended: the result was delivered or its failure dealt with.
  private volatile boolean reportStarted;
  private volatile boolean reportSettled;

  /**
   * Constructs a new instance of the DurableRunner.
   *
   * @param workItem      the work item to be executed
   * @param sidecarClient the sidecar client used to communicate with the durable task sidecar
   * @param tracer        the tracer used for tracing operations; can be null if tracing is not required
   */
  public DurableRunner(OrchestratorService.WorkItem workItem,
                       TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
                       @Nullable Tracer tracer) {
    this(workItem, sidecarClient, tracer, null, null, null);
  }

  /**
   * Constructs a new instance of the DurableRunner.
   *
   * @param workItem       the work item to be executed
   * @param sidecarClient  the sidecar client used to communicate with the durable task sidecar
   * @param tracer         the tracer used for tracing operations; can be null if tracing is not required
   * @param teardownStream drops the work-item stream this item arrived on, so the sidecar cancels
   *                       and redelivers its pending items; can be null
   * @param isShuttingDown whether the worker is closing; can be null, which means it is not
   * @param isStreamClosed whether the work-item stream this item arrived on has closed, in which
   *                       case the sidecar runs the work again and no result must be reported
   *                       for this run; can be null, which means it has not
   */
  public DurableRunner(OrchestratorService.WorkItem workItem,
                       TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
                       @Nullable Tracer tracer,
                       @Nullable Runnable teardownStream,
                       @Nullable BooleanSupplier isShuttingDown,
                       @Nullable BooleanSupplier isStreamClosed) {
    this.workItem = workItem;
    this.sidecarClient = sidecarClient;
    this.tracer = tracer;
    this.teardownStream = teardownStream;
    this.isShuttingDown = isShuttingDown;
    this.isStreamClosed = isStreamClosed;
  }

  /**
   * Whether the work-item stream this item arrived on has closed. The sidecar then runs the work
   * again, so this run is abandoned: its result is not wanted, and reporting it could be taken
   * for the result of the new run.
   */
  protected boolean isStreamClosed() {
    return this.isStreamClosed != null && this.isStreamClosed.getAsBoolean();
  }

  /**
   * Drops the work-item stream this item arrived on, if the worker supplied a way to.
   */
  protected void teardownStream() {
    // A stream that has closed already was not dropped by this work item.
    if (this.teardownStream != null && !isStreamClosed()) {
      this.teardownStream.run();
    }
  }

  /**
   * The sidecar client with a deadline, so a call the sidecar never answers fails instead of
   * holding this runner, and the result it carries, forever.
   */
  protected TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClientWithDeadline() {
    return this.sidecarClient.withDeadlineAfter(this.rpcTimeoutMillis, TimeUnit.MILLISECONDS);
  }

  /**
   * Whether the worker is closing. Its streams end with it, so the sidecar runs their work again.
   */
  protected boolean isShuttingDown() {
    return this.isShuttingDown != null && this.isShuttingDown.getAsBoolean();
  }

  /**
   * Whether a report of this work item's result has been started.
   */
  protected boolean isReportStarted() {
    return this.reportStarted;
  }

  /**
   * Handles a failure that ended the work item without its report having ended. Nothing will
   * reach the sidecar for it, so the stream is dropped for the sidecar to run the work again. A
   * failure after the report ended changes nothing: the report dealt with the result.
   */
  protected void abandonIfUnreported(Throwable failure) {
    if (this.reportSettled || isStreamClosed()) {
      return;
    }
    logger.log(Level.SEVERE,
        "A work item failed before its result could be reported; "
            + "dropping the work-item stream so the sidecar runs the work again.", failure);
    this.teardownStream();
  }

  /**
   * Reports a work item's result to the sidecar.
   *
   * <p>The sidecar that dispatched the work item waits for its result for as long as the
   * work-item stream stays open, and only this worker holds the result. So no report is given up
   * while a workflow may still wait for it:</p>
   * <ul>
   *   <li>NOT_FOUND and ALREADY_EXISTS mean the task or instance is gone and nobody waits: the
   *   result is logged and dropped.</li>
   *   <li>INVALID_ARGUMENT, OUT_OF_RANGE and a message over the sidecar's size limit mean the
   *   result itself is bad and would be refused however often the work ran: the work is reported
   *   as failed instead, with the error type {@value #REPORT_REJECTED_ERROR_TYPE} or
   *   {@value #RESULT_TOO_LARGE_ERROR_TYPE}.</li>
   *   <li>Anything else may pass on a later attempt: it is retried, and if the result still cannot
   *   be delivered the stream is dropped, so the sidecar cancels the work and runs it again.</li>
   * </ul>
   *
   * @param what        describes the report, for logs
   * @param resultSize  the size of the result message in bytes
   * @param send        makes the call to the sidecar, on the client it is given, which carries the
   *                    deadline of the attempt
   * @param sendFailure makes the call that reports the work as failed with the given details
   * @return null when the result was delivered, otherwise the error that stopped it
   */
  @Nullable
  protected RuntimeException report(
      String what, int resultSize,
      Consumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub> send,
      BiConsumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub, Orchestration.TaskFailureDetails>
          sendFailure) {
    this.reportStarted = true;
    RuntimeException failure = reportResult(what, resultSize, send, sendFailure);
    this.reportSettled = true;
    return failure;
  }

  @Nullable
  private RuntimeException reportResult(
      String what, int resultSize,
      Consumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub> send,
      BiConsumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub, Orchestration.TaskFailureDetails>
          sendFailure) {
    if (isStreamClosed()) {
      logger.log(Level.INFO,
          "The work-item stream closed before the {0} was ready; the sidecar runs the work again.", what);
      return Status.CANCELLED.withDescription("the work-item stream closed").asRuntimeException();
    }
    // An interrupt left behind by the work itself (an activity that times itself out and restores
    // the flag) would cancel every call made on this thread at once. It is not about the report:
    // set it aside and give it back afterwards. An interrupt that arrives from here on is the
    // worker cancelling this work, and does stop the report.
    boolean wasInterrupted = Thread.interrupted();
    try {
      // The interrupt just set aside may be the worker cancelling this work: it marks the stream
      // closed before it interrupts, so look again. close() does the same before it forces its
      // work to stop, which covers work that swallowed the interrupt. An interrupt seen while the
      // worker closes is taken as the worker's doing too.
      if (isStreamClosed() || (wasInterrupted && isShuttingDown())) {
        logger.log(Level.INFO,
            "The work-item stream closed before the {0} was sent; the sidecar runs the work again.", what);
        return Status.CANCELLED.withDescription("the work-item stream closed").asRuntimeException();
      }
      return reportOrFail(what, resultSize, send, sendFailure);
    } finally {
      if (wasInterrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @Nullable
  private RuntimeException reportOrFail(
      String what, int resultSize,
      Consumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub> send,
      BiConsumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub, Orchestration.TaskFailureDetails>
          sendFailure) {
    // The result and the failure sent in its place share one budget, so a report holds the
    // stream for no longer than that, whatever the sidecar answers.
    long startedAt = this.nanoTime.getAsLong();
    RuntimeException failure = deliver(what, send, startedAt);
    if (!isRejectedResult(failure) || isStreamClosed()) {
      return failure;
    }

    Status status = Status.fromThrowable(failure);
    Orchestration.TaskFailureDetails details = Orchestration.TaskFailureDetails.newBuilder()
        .setErrorType(isTooLarge(status) ? RESULT_TOO_LARGE_ERROR_TYPE : REPORT_REJECTED_ERROR_TYPE)
        .setErrorMessage(isTooLarge(status)
            ? String.format("The %s is %d bytes, which the sidecar rejected as too large: %s",
                what, resultSize, status.getDescription())
            : String.format("The sidecar rejected the %s: %s: %s",
                what, status.getCode(), status.getDescription()))
        .build();
    RuntimeException failureOfFailure =
        deliver("failure of the " + what, client -> sendFailure.accept(client, details), startedAt);
    if (isRejectedResult(failureOfFailure)) {
      // Not even the failure is accepted. Nothing more can be reported, so let the sidecar run
      // the work again; the reconnect delay grows while this repeats.
      logger.log(Level.SEVERE,
          String.format("The sidecar at %s rejected the failure of the %s too; "
              + "dropping the work-item stream so the sidecar runs the work again.",
              this.getSidecarAddress(), what), failureOfFailure);
      this.teardownStream();
      return failureOfFailure;
    }
    return failureOfFailure != null ? failureOfFailure : failure;
  }

  /**
   * Whether a report that failed may be sent again: only when its work item carried a completion
   * token. A report the sidecar did take, but whose answer was lost, is then sent twice. A sidecar
   * that sends no token cannot tell the copy apart: it matches a turn by instance alone and an
   * activity by instance and task id, which a workflow that continues as new uses again. The copy
   * could then be taken for the next turn's report or the next generation's activity result.
   * Without a token the stream is dropped on the first failure and the work runs again.
   */
  private boolean canRetryReport() {
    return !this.workItem.getCompletionToken().isEmpty();
  }

  /**
   * Whether the sidecar, by answering a report with this status, takes it on itself to dispatch
   * the work again. The report is then neither retried nor a reason to drop the stream.
   */
  protected boolean isRedispatchedBySidecar(Status status) {
    return false;
  }

  /**
   * Whether the sidecar refused the result for what it is, so that sending it again is pointless.
   */
  private static boolean isRejectedResult(@Nullable RuntimeException failure) {
    if (failure == null) {
      return false;
    }
    Status status = Status.fromThrowable(failure);
    return status.getCode() == Status.Code.INVALID_ARGUMENT
        || status.getCode() == Status.Code.OUT_OF_RANGE
        || isTooLarge(status);
  }

  private static boolean isTooLarge(Status status) {
    // The text is gRPC's own, for a message over the receiver's size limit. Any other
    // RESOURCE_EXHAUSTED (a quota, a full queue) may pass on a later attempt.
    return status.getCode() == Status.Code.RESOURCE_EXHAUSTED
        && status.getDescription() != null
        && status.getDescription().contains("larger than max");
  }

  /**
   * Makes one call to the sidecar, with retries. A report that may be sent again (see
   * {@link #canRetryReport}) is retried after a wait that starts at {@link #retryBaseMillis} and
   * doubles up to {@link #retryMaxDelayMillis}, each wait 25% shorter or longer at random, for as
   * long as {@link #retryBudgetMillis} allows from {@code startedAt}. Each attempt's deadline is
   * cut to the time left, and no attempt starts with less than half a second left. When the
   * budget is spent the stream is dropped. Retries stop when the worker starts closing or the
   * stream closes: the sidecar then runs the work again anyway.
   *
   * @param startedAt when the report's first attempt started, by {@link #nanoTime}
   * @return null when the call went through, otherwise the error that stopped it
   */
  @Nullable
  private RuntimeException deliver(
      String what, Consumer<TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub> send, long startedAt) {
    boolean canRetry = canRetryReport();
    if (canRetry && millisLeft(startedAt) < MIN_ATTEMPT_MILLIS) {
      // The rejected result took the time.
      logger.log(Level.SEVERE, String.format(
          "No time is left to deliver the %s to the sidecar at %s; "
              + "dropping the work-item stream so the sidecar runs the work again.",
          what, this.getSidecarAddress()));
      this.teardownStream();
      return Status.DEADLINE_EXCEEDED.withDescription("no time left to deliver the " + what).asRuntimeException();
    }
    long delayMillis = this.retryBaseMillis;
    for (int attempt = 1; ; attempt++) {
      long timeoutMillis = canRetry
          ? Math.min(this.rpcTimeoutMillis, millisLeft(startedAt))
          : this.rpcTimeoutMillis;
      try {
        send.accept(this.sidecarClient.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS));
        return null;
      } catch (RuntimeException e) {
        // A failure that carries no gRPC status maps to UNKNOWN, which is retried.
        Status status = Status.fromThrowable(e);
        if (isShuttingDown() || isStreamClosed()) {
          // The stream is closed or closing, so the sidecar redelivers the work anyway.
          logger.log(Level.INFO,
              "The work-item stream is closing; dropped the {0} for the sidecar to redeliver.", what);
          return e;
        }
        if (status.getCode() == Status.Code.NOT_FOUND || status.getCode() == Status.Code.ALREADY_EXISTS) {
          logger.log(Level.WARNING,
              String.format("The sidecar at %s no longer waits for the %s; dropping it.",
                  this.getSidecarAddress(), what), e);
          return e;
        }
        if (isRejectedResult(e)) {
          logger.log(Level.WARNING,
              String.format("The sidecar at %s rejected the %s.", this.getSidecarAddress(), what), e);
          return e;
        }
        if (isRedispatchedBySidecar(status)) {
          logger.log(Level.WARNING,
              String.format("The sidecar at %s did not take the %s and dispatches the work again: %s",
                  this.getSidecarAddress(), what, status));
          return e;
        }

        // Retry only when the wait still leaves time for a useful attempt.
        long waitMillis = (long) (delayMillis * (0.75 + 0.5 * this.random.getAsDouble()));
        if (!canRetry || millisLeft(startedAt) - waitMillis < MIN_ATTEMPT_MILLIS) {
          return giveUp(what, attempt, e);
        }
        logger.log(Level.WARNING,
            String.format("Retrying the %s in %d ms (attempt %d failed): %s", what, waitMillis, attempt, status));
        boolean interrupted = !waitBeforeRetry(waitMillis);
        if (isShuttingDown() || isStreamClosed()) {
          logger.log(Level.INFO,
              "The work-item stream is closing; dropped the {0} for the sidecar to redeliver.", what);
          return e;
        }
        if (interrupted || millisLeft(startedAt) < MIN_ATTEMPT_MILLIS) {
          return giveUp(what, attempt, e);
        }
        delayMillis = Math.min(delayMillis * 2, this.retryMaxDelayMillis);
      }
    }
  }

  private RuntimeException giveUp(String what, int attempt, RuntimeException failure) {
    logger.log(Level.SEVERE,
        String.format("Failed to deliver the %s to the sidecar at %s after %d attempt(s); "
            + "dropping the work-item stream so the sidecar runs the work again.",
            what, this.getSidecarAddress(), attempt), failure);
    this.teardownStream();
    return failure;
  }

  private long millisLeft(long startedAt) {
    return this.retryBudgetMillis - TimeUnit.NANOSECONDS.toMillis(this.nanoTime.getAsLong() - startedAt);
  }

  /**
   * Waits before a retry, and stops early when the worker starts closing or the stream closes.
   *
   * @return false when the wait was interrupted
   */
  boolean waitBeforeRetry(long millis) {
    long endsAt = this.nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(millis);
    try {
      while (!isShuttingDown() && !isStreamClosed()) {
        long leftMillis = TimeUnit.NANOSECONDS.toMillis(endsAt - this.nanoTime.getAsLong());
        if (leftMillis <= 0) {
          break;
        }
        this.sleeper.sleep(Math.min(leftMillis, POLL_MILLIS));
      }
      return true;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  protected String getSidecarAddress() {
    return this.sidecarClient.getChannel().authority();
  }

  protected void logException(StatusRuntimeException e) {
    if (e.getStatus().getCode() == Status.Code.UNAVAILABLE) {
      logger.log(Level.WARNING,
          "The sidecar at address {0} is unavailable while completing the activity task.",
          this.sidecarClient.getChannel().authority());
    } else if (e.getStatus().getCode() == Status.Code.CANCELLED) {
      logger.log(Level.WARNING,
          "Durable Task worker has disconnected from {0} while completing the activity task.",
          this.sidecarClient.getChannel().authority());
    } else {
      logger.log(Level.WARNING, "Unexpected failure completing the activity task at {0}.",
          this.sidecarClient.getChannel().authority());
    }
  }
}
