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
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.exception.WorkflowFailureDetails;
import io.dapr.workflows.task.internal.TaskActivityExecutor;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;

import javax.annotation.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public class ActivityRunner extends DurableRunner {
  private static final Logger logger = Logger.getLogger(ActivityRunner.class.getPackage().getName());

  private final OrchestratorService.ActivityRequest activityRequest;
  private final TaskActivityExecutor taskActivityExecutor;
  // The sidecar took the activity's result or failure.
  private volatile boolean resultDelivered;

  /**
   * Constructor.
   *
   * <p> This class executes the activity requests</p>
   *
   * @param workItem             work item to be executed
   * @param taskActivityExecutor executor for the activity
   * @param sidecarClient        sidecar client to communicate with the sidecar
   * @param tracer               tracer to be used for tracing
   */
  public ActivityRunner(
      OrchestratorService.WorkItem workItem,
      TaskActivityExecutor taskActivityExecutor,
      TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
      @Nullable Tracer tracer) {
    this(workItem, taskActivityExecutor, sidecarClient, tracer, null, null, null);
  }

  /**
   * Constructor.
   *
   * @param workItem             work item to be executed
   * @param taskActivityExecutor executor for the activity
   * @param sidecarClient        sidecar client to communicate with the sidecar
   * @param tracer               tracer to be used for tracing
   * @param teardownStream       drops the work-item stream this item arrived on, so the sidecar
   *                             cancels and redelivers its pending items. Invoked when the result
   *                             cannot be delivered. May be null.
   * @param isShuttingDown       whether the worker is closing. May be null.
   * @param isStreamClosed       whether the stream this item arrived on has closed, so that the
   *                             sidecar runs the activity again. May be null.
   */
  public ActivityRunner(
      OrchestratorService.WorkItem workItem,
      TaskActivityExecutor taskActivityExecutor,
      TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient,
      @Nullable Tracer tracer,
      @Nullable Runnable teardownStream,
      @Nullable BooleanSupplier isShuttingDown,
      @Nullable BooleanSupplier isStreamClosed) {
    super(workItem, sidecarClient, tracer, teardownStream, isShuttingDown, isStreamClosed);
    this.activityRequest = workItem.getActivityRequest();
    this.taskActivityExecutor = taskActivityExecutor;
  }

  @Override
  public void run() {
    if (isStreamClosed()) {
      return;
    }
    try {
      if (tracer != null) {
        runWithTracing();
      } else {
        runWithoutTracing();
      }
    } catch (Throwable e) {
      // What fails outside the activity and its report, such as setting up the span.
      logger.log(Level.WARNING, "Failed to run activity task.", e);
      abandonIfUnreported(e);
    }
  }

  private void runWithTracing() {
    Context parentContext = extractTraceContext();

    Span span = tracer.spanBuilder("activity:" + activityRequest.getName())
        .setParent(parentContext)
        .setSpanKind(SpanKind.INTERNAL)
        .setAttribute("durabletask.task.instance_id",
            activityRequest.getWorkflowInstance().getInstanceId())
        .setAttribute("durabletask.task.id", activityRequest.getTaskId())
        .setAttribute("durabletask.activity.name", activityRequest.getName())
        .startSpan();

    try (Scope scope = span.makeCurrent()) {
      executeActivity();
    } catch (Throwable e) {
      if (!logIfCancelled()) {
        logger.log(Level.WARNING, "Failed to complete activity task.", e);
        span.setStatus(StatusCode.ERROR, "Failed to complete activity task");
        span.recordException(e);
      }
      abandonIfUnreported(e);
    } finally {
      span.end();
    }
  }

  private void runWithoutTracing() {
    try {
      executeActivity();
    } catch (Throwable e) {
      if (!logIfCancelled()) {
        logger.log(Level.WARNING, "Failed to complete activity task.", e);
      }
      abandonIfUnreported(e);
    }
  }

  /**
   * An activity whose stream closed, or whose worker is closing, is stopped on purpose and run
   * again by the sidecar: that is no failure to warn about. One whose failure reached the sidecar
   * failed for real, even while the worker closes.
   *
   * @return whether the activity was stopped with its stream or worker
   */
  private boolean logIfCancelled() {
    if (this.resultDelivered || (!isStreamClosed() && !isShuttingDown())) {
      return false;
    }
    logger.log(Level.FINE, "Activity ''{0}'' of instance ''{1}'' was stopped with its work-item stream.",
        new Object[] {activityRequest.getName(), activityRequest.getWorkflowInstance().getInstanceId()});
    return true;
  }

  private void executeActivity() throws Throwable {
    String output = null;
    Orchestration.TaskFailureDetails failureDetails = null;
    Throwable failureException = null;
    try {
      output = taskActivityExecutor.execute(
          activityRequest.getName(),
          activityRequest.getInput().getValue(),
          activityRequest.getTaskExecutionId(),
          activityRequest.getTaskId(),
          activityRequest.getParentTraceContext().getTraceParent(),
          activityRequest.hasPropagatedHistory()
              ? activityRequest.getPropagatedHistory() : null);
    } catch (Throwable e) {
      failureDetails = Orchestration.TaskFailureDetails.newBuilder()
          .setErrorType(e.getClass().getName())
          .setErrorMessage(e.getMessage() != null ? e.getMessage() : "")
          .setStackTrace(StringValue.of(WorkflowFailureDetails.getFullStackTrace(e)))
          .build();
      failureException = e;
    }

    OrchestratorService.ActivityResponse.Builder responseBuilder = OrchestratorService.ActivityResponse
        .newBuilder()
        .setInstanceId(activityRequest.getWorkflowInstance().getInstanceId())
        .setTaskId(activityRequest.getTaskId())
        .setCompletionToken(workItem.getCompletionToken());

    if (output != null) {
      responseBuilder.setResult(StringValue.of(output));
    }

    if (failureDetails != null) {
      responseBuilder.setFailureDetails(failureDetails);
    }

    OrchestratorService.ActivityResponse response = responseBuilder.build();
    RuntimeException reportFailure = report(
        String.format("result of activity '%s#%d' of instance '%s'",
            activityRequest.getName(), activityRequest.getTaskId(),
            activityRequest.getWorkflowInstance().getInstanceId()),
        response.getSerializedSize(),
        client -> client.completeActivityTask(response),
        (client, tooLarge) -> client.completeActivityTask(
            response.toBuilder().clearResult().setFailureDetails(tooLarge).build()));
    if (reportFailure != null) {
      throw reportFailure;
    }
    this.resultDelivered = true;

    if (failureException != null) {
      throw failureException;
    }
  }

  private Context extractTraceContext() {
    if (!activityRequest.hasParentTraceContext()) {
      return Context.current();
    }

    Orchestration.TraceContext traceContext = activityRequest.getParentTraceContext();
    String traceParent = traceContext.getTraceParent();

    if (traceParent.isEmpty()) {
      return Context.current();
    }

    Map<String, String> carrier = new HashMap<>();
    carrier.put("traceparent", traceParent);
    if (traceContext.hasTraceState()) {
      carrier.put("tracestate", traceContext.getTraceState().getValue());
    }

    TextMapGetter<Map<String, String>> getter = new TextMapGetter<>() {
      @Override
      public Iterable<String> keys(Map<String, String> carrier) {
        return carrier.keySet();
      }

      @Override
      public String get(Map<String, String> carrier, String key) {
        return carrier.get(key);
      }
    };

    return W3CTraceContextPropagator.getInstance()
        .extract(Context.current(), carrier, getter);
  }
}
