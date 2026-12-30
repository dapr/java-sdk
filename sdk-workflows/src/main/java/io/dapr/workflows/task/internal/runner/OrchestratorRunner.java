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

import com.google.protobuf.StringValue;
import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorActions;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.exception.WorkflowFailureDetails;
import io.dapr.workflows.task.internal.ReconnectBackoff;
import io.dapr.workflows.task.internal.TaskOrchestrationExecutor;
import io.dapr.workflows.task.internal.TaskOrchestratorResult;
import io.dapr.workflows.task.internal.WorkflowHistoryCache;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.trace.Tracer;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public class OrchestratorRunner extends DurableRunner {
  private static final Logger logger = Logger.getLogger(OrchestratorRunner.class.getPackage().getName());

  /**
   * For how long, from its first run, a turn that runs out of memory is run here again before its
   * workflow is failed: long enough for the memory other work holds to be freed.
   */
  static final long OUT_OF_MEMORY_RERUN_MILLIS = 120_000;

  private final OrchestratorService.WorkflowRequest orchestratorRequest;
  private final TaskOrchestrationExecutor taskOrchestrationExecutor;
  @Nullable
  private final WorkflowHistoryCache historyCache;
  // The stream the cache served when this work item arrived: a write after it moved on is refused.
  private final long cacheGeneration;

  /**
   * Constructs a new instance of the OrchestratorRunner class.
   *
   * @param workItem                  The work item containing details about the orchestrator task to be executed.
   * @param taskOrchestrationExecutor The executor responsible for running task orchestration logic.
   * @param sidecarClient             The gRPC stub for communication with the Task Hub sidecar service.
   * @param tracer                    An optional tracer used for distributed tracing, can be null.
   * @param historyCache              The per-stream committed-history cache for stateful-history
   *                                  delta work items, or null when the optimization is disabled.
   */
  public OrchestratorRunner(
      OrchestratorService.WorkItem workItem,
      TaskOrchestrationExecutor taskOrchestrationExecutor,
      TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
      @Nullable Tracer tracer,
      @Nullable WorkflowHistoryCache historyCache) {

    this(workItem, taskOrchestrationExecutor, sidecarClient, tracer, historyCache, null);
  }

  /**
   * Constructs a new instance of the OrchestratorRunner class.
   *
   * @param workItem                  The work item containing details about the orchestrator task to be executed.
   * @param taskOrchestrationExecutor The executor responsible for running task orchestration logic.
   * @param sidecarClient             The gRPC stub for communication with the Task Hub sidecar service.
   * @param tracer                    An optional tracer used for distributed tracing, can be null.
   * @param historyCache              The per-stream committed-history cache for stateful-history
   *                                  delta work items, or null when the optimization is disabled.
   * @param teardownStream            Drops the work-item stream this item arrived on, so the sidecar
   *                                  cancels and redelivers its pending items. Invoked when the
   *                                  history cannot be resolved. May be null.
   */
  public OrchestratorRunner(
      OrchestratorService.WorkItem workItem,
      TaskOrchestrationExecutor taskOrchestrationExecutor,
      TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
      @Nullable Tracer tracer,
      @Nullable WorkflowHistoryCache historyCache,
      @Nullable Runnable teardownStream) {

    this(workItem, taskOrchestrationExecutor, sidecarClient, tracer, historyCache, teardownStream, null, null);
  }

  /**
   * Constructs a new instance of the OrchestratorRunner class.
   *
   * @param workItem                  The work item containing details about the orchestrator task to be executed.
   * @param taskOrchestrationExecutor The executor responsible for running task orchestration logic.
   * @param sidecarClient             The gRPC stub for communication with the Task Hub sidecar service.
   * @param tracer                    An optional tracer used for distributed tracing, can be null.
   * @param historyCache              The per-stream committed-history cache for stateful-history
   *                                  delta work items, or null when the optimization is disabled.
   * @param teardownStream            Drops the work-item stream this item arrived on, so the sidecar
   *                                  cancels and redelivers its pending items. Invoked when the
   *                                  history cannot be resolved or the result cannot be delivered.
   *                                  May be null.
   * @param isShuttingDown            Whether the worker is closing. May be null.
   * @param isStreamClosed            Whether the stream this item arrived on has closed, so that
   *                                  the sidecar runs the turn again. May be null.
   */
  public OrchestratorRunner(
      OrchestratorService.WorkItem workItem,
      TaskOrchestrationExecutor taskOrchestrationExecutor,
      TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
      @Nullable Tracer tracer,
      @Nullable WorkflowHistoryCache historyCache,
      @Nullable Runnable teardownStream,
      @Nullable BooleanSupplier isShuttingDown,
      @Nullable BooleanSupplier isStreamClosed) {

    super(workItem, sidecarClient, tracer, teardownStream, isShuttingDown, isStreamClosed);
    this.orchestratorRequest = workItem.getWorkflowRequest();
    this.taskOrchestrationExecutor = taskOrchestrationExecutor;
    this.historyCache = historyCache;
    this.cacheGeneration = historyCache != null ? historyCache.generation() : 0;
  }

  @Override
  public void run() {
    try {
      long startedAt = this.nanoTime.getAsLong();
      // The waits grow as the worker's reconnects do: from about a second, doubling to 30.
      ReconnectBackoff rerunBackoff = new ReconnectBackoff(this.nanoTime, this.random, 0);
      for (int run = 1; ; run++) {
        try {
          runTurn();
          return;
        } catch (Throwable e) {
          if (isReportStarted() || isStreamClosed()) {
            throw e;
          }
          long ranForMillis = TimeUnit.NANOSECONDS.toMillis(this.nanoTime.getAsLong() - startedAt);
          if (!mayPassOnRerun(e) || ranForMillis >= OUT_OF_MEMORY_RERUN_MILLIS) {
            reportFailedTurn(e);
            return;
          }
          long delayMillis = rerunBackoff.nextDelayMillis();
          logger.log(Level.WARNING, String.format(
              "The turn of instance '%s' failed on run %d; running it again in %d ms.",
              orchestratorRequest.getInstanceId(), run, delayMillis), e);
          if (!waitBeforeRetry(delayMillis)) {
            throw e;
          }
          if (isShuttingDown() || isStreamClosed()) {
            // The stream ends with the worker, or has ended: the sidecar runs the turn again.
            return;
          }
        }
      }
    } catch (Throwable e) {
      abandonIfUnreported(e);
    }
  }

  /**
   * Whether a failure comes from the state of this process and not from the workflow: memory ran
   * out. The turn may pass on another run, once other work has freed memory, so it runs again
   * here, for {@link #OUT_OF_MEMORY_RERUN_MILLIS}, before the workflow is failed for it. Here and
   * not by dropping the stream, which would cancel every other work item of this worker each
   * time. A stack overflow is the workflow's own doing, and so is a class that cannot be loaded (a
   * static initializer that throws, a missing dependency): it fails the same way on every run.
   */
  private static boolean mayPassOnRerun(Throwable failure) {
    return failure instanceof VirtualMachineError && !(failure instanceof StackOverflowError);
  }

  /**
   * The sidecar answers ABORTED for a turn it then dispatches again itself.
   */
  @Override
  protected boolean isRedispatchedBySidecar(Status status) {
    return status.getCode() == Status.Code.ABORTED;
  }

  /**
   * Reports the workflow as failed after its turn threw. The executor already fails a workflow
   * whose code throws; this covers what escapes it, such as a custom status that cannot be
   * serialized. Such a failure repeats on every run, so running the turn again would not help, and
   * dropping the stream for it would cancel every other work item of this worker each time. That
   * goes for an {@link Error} of the workflow's own code too, such as a failed assertion or a
   * class that cannot be loaded, and for a turn that still runs out of memory on its last run.
   */
  private void reportFailedTurn(Throwable failure) {
    String instanceId = orchestratorRequest.getInstanceId();
    logger.log(Level.WARNING,
        String.format("The turn of instance '%s' failed; reporting the workflow as failed.", instanceId), failure);
    forgetHistory(instanceId);

    Orchestration.TaskFailureDetails failureDetails = Orchestration.TaskFailureDetails.newBuilder()
        .setErrorType(failure.getClass().getName())
        .setErrorMessage(failure.getMessage() != null ? failure.getMessage() : "")
        .setStackTrace(StringValue.of(WorkflowFailureDetails.getFullStackTrace(failure)))
        .build();
    OrchestratorService.WorkflowResponse turn = OrchestratorService.WorkflowResponse.newBuilder()
        .setInstanceId(instanceId)
        .setCompletionToken(workItem.getCompletionToken())
        .build();
    OrchestratorService.WorkflowResponse response = failedTurn(turn, failureDetails);
    report(
        String.format("failure of instance '%s'", instanceId),
        response.getSerializedSize(),
        client -> client.completeOrchestratorTask(response),
        (client, rejected) -> client.completeOrchestratorTask(failedTurn(turn, rejected)));
  }

  private void runTurn() {
    if (isStreamClosed()) {
      return;
    }
    String instanceId = orchestratorRequest.getInstanceId();

    List<HistoryEvents.HistoryEvent> pastEvents;
    try {
      pastEvents = resolvePastEvents(instanceId);
    } catch (StatusRuntimeException e) {
      // The cache-miss fallback fetch failed and there is no per-item NACK. Abandon this work item
      // rather than completing the turn with an incomplete history, and drop the stream it arrived
      // on: the sidecar cancels this stream's pending items and redelivers them promptly, as a
      // full-history send on the next (cold) stream. Without the teardown, redelivery would have to
      // wait for the work item's lease to lapse.
      logException(e);
      teardownStream();
      return;
    } catch (RuntimeException e) {
      // Any other failure of the fetch says as little about the workflow: run the turn again.
      logger.log(Level.WARNING,
          String.format("Failed to fetch the history of instance '%s'; "
              + "dropping the work-item stream so the sidecar runs the turn again.", instanceId), e);
      teardownStream();
      return;
    }

    TaskOrchestratorResult taskOrchestratorResult = taskOrchestrationExecutor.execute(
        pastEvents,
        orchestratorRequest.getNewEventsList(),
        orchestratorRequest.hasPropagatedHistory()
            ? orchestratorRequest.getPropagatedHistory() : null);

    updateHistoryCache(instanceId, pastEvents, taskOrchestratorResult);

    var versionBuilder = Orchestration.WorkflowVersion.newBuilder();

    if (StringUtils.isNotEmpty(taskOrchestratorResult.getVersion())) {
      versionBuilder.setName(taskOrchestratorResult.getVersion());
    }

    if (taskOrchestratorResult.getPatches() != null) {
      versionBuilder.addAllPatches(taskOrchestratorResult.getPatches());
    }

    OrchestratorService.WorkflowResponse response = OrchestratorService.WorkflowResponse.newBuilder()
        .setInstanceId(orchestratorRequest.getInstanceId())
        .addAllActions(taskOrchestratorResult.getActions())
        .setCustomStatus(StringValue.of(taskOrchestratorResult.getCustomStatus()))
        .setCompletionToken(workItem.getCompletionToken())
        .setVersion(versionBuilder)
        .build();

    RuntimeException reportFailure = report(
        String.format("completion of instance '%s'", orchestratorRequest.getInstanceId()),
        response.getSerializedSize(),
        client -> client.completeOrchestratorTask(response),
        (client, tooLarge) -> {
          forgetHistory(instanceId);
          client.completeOrchestratorTask(failedTurn(response, tooLarge));
        });
    if (reportFailure == null) {
      logger.log(Level.FINEST,
          "Completed orchestrator request for instance: {0}",
          orchestratorRequest.getInstanceId());
    }
  }

  /**
   * Replaces a turn's actions with one that completes the workflow as failed. The action takes the
   * lowest id of the actions it replaces, or 0; the sidecar copies the id of a completion action
   * and does not check it.
   */
  private static OrchestratorService.WorkflowResponse failedTurn(
      OrchestratorService.WorkflowResponse response, Orchestration.TaskFailureDetails failureDetails) {
    int id = response.getActionsList().stream()
        .mapToInt(OrchestratorActions.WorkflowAction::getId)
        .min()
        .orElse(0);
    // The custom status and the version (its patch names) go too: either may be what made the
    // turn too large.
    return response.toBuilder()
        .clearActions()
        .setCustomStatus(StringValue.of(""))
        .clearVersion()
        .addActions(OrchestratorActions.WorkflowAction.newBuilder()
            .setId(id)
            .setCompleteWorkflow(OrchestratorActions.CompleteWorkflowAction.newBuilder()
                .setWorkflowStatus(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED)
                .setFailureDetails(failureDetails)))
        .build();
  }

  private void forgetHistory(String instanceId) {
    if (this.historyCache != null) {
      this.historyCache.forgetIfCurrent(instanceId, workItem.getCompletionToken(), this.cacheGeneration);
    }
  }

  /**
   * Reconstructs the full committed history to replay. For a full send it is simply the request's
   * pastEvents; for a delta send (cachedHistory) it is the cached prefix plus the delta, falling
   * back to a GetInstanceHistory fetch on any cache miss.
   */
  List<HistoryEvents.HistoryEvent> resolvePastEvents(String instanceId) {
    if (this.historyCache == null || !orchestratorRequest.hasCachedHistory()) {
      return orchestratorRequest.getPastEventsList();
    }

    List<HistoryEvents.HistoryEvent> cached = this.historyCache.get(instanceId);
    int expected = orchestratorRequest.getCachedHistory().getEventCount();
    if (cached != null && cached.size() == expected) {
      List<HistoryEvents.HistoryEvent> full =
          new ArrayList<>(cached.size() + orchestratorRequest.getPastEventsCount());
      full.addAll(cached);
      full.addAll(orchestratorRequest.getPastEventsList());
      return full;
    }

    // Cache miss: recover the full committed history from the sidecar. NewEvents is applied on
    // top of this by the executor, so only the committed past is needed here.
    OrchestratorService.GetInstanceHistoryResponse historyResponse = sidecarClientWithDeadline().getInstanceHistory(
        OrchestratorService.GetInstanceHistoryRequest.newBuilder().setInstanceId(instanceId).build());
    return historyResponse.getEventsList();
  }

  /**
   * Refreshes the per-stream cache after a turn so the next turn can be served as a delta. Caches
   * only the committed history just replayed (never the not-yet-committed NewEvents), and drops the
   * entry once the instance ends. A CompleteWorkflow action covers completed/failed/terminated/
   * continued-as-new; a TerminateWorkflow action targets a different instance and is deliberately
   * not treated as a reset.
   *
   * <p>Skipped when this dispatch has been superseded (a redelivery, or a dispatch on a
   * reconnected stream while this runner was still executing): the sidecar discards the stale
   * response by completion token, but the cache write would otherwise overwrite the newer
   * dispatch's prefix and poison the next delta reconstruction. The length check does not always
   * catch this: after a continue-as-new the stale prefix can have the same length as the good
   * one. The check and the write are one step in the cache, so the worker cannot start the next
   * stream, or note a newer dispatch, between them.</p>
   */
  void updateHistoryCache(
      String instanceId,
      List<HistoryEvents.HistoryEvent> pastEvents,
      TaskOrchestratorResult result) {
    // A turn whose stream has closed must not write: the next stream starts with an empty cache.
    if (this.historyCache == null || isStreamClosed()) {
      return;
    }

    boolean ended = result.getActions().stream()
        .anyMatch(OrchestratorActions.WorkflowAction::hasCompleteWorkflow);
    if (ended) {
      forgetHistory(instanceId);
    } else {
      this.historyCache.putIfCurrent(instanceId, workItem.getCompletionToken(), this.cacheGeneration, pastEvents);
    }
  }
}
