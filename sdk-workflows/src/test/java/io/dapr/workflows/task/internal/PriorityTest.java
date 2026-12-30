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

package io.dapr.workflows.task.internal;

import com.google.protobuf.Timestamp;
import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorActions;
import io.dapr.workflows.PriorityLevel;
import io.dapr.workflows.WorkflowTaskOptions;
import io.dapr.workflows.WorkflowTaskRetryPolicy;
import io.dapr.workflows.task.TaskOrchestration;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactories;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactory;
import io.dapr.workflows.task.serialization.JacksonDataConverter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the priority level a workflow sets on its activity, child workflow and detached workflow calls.
 */
class PriorityTest {

  private static final Logger logger = Logger.getLogger(PriorityTest.class.getName());
  private static final String WORKFLOW = "Parent";
  private static final Instant START = Instant.ofEpochSecond(1000);

  @Test
  void callActivitySetsTheLevelOnTheAction() {
    TaskOrchestratorResult result = run(ctx -> ctx.callActivity("Charge", null,
        WorkflowTaskOptions.withPriority(PriorityLevel.CRITICAL), Void.class), started());

    OrchestratorActions.ScheduleTaskAction action =
        find(result, OrchestratorActions.WorkflowAction::hasScheduleTask).getScheduleTask();
    assertTrue(action.hasPriority());
    assertEquals(Orchestration.PriorityLevel.PRIORITY_LEVEL_CRITICAL, action.getPriority().getPriorityLevel());
  }

  @Test
  void callChildWorkflowSetsTheLevelOnTheAction() {
    TaskOrchestratorResult result = run(ctx -> ctx.callChildWorkflow("Ship", null, "child-1",
        WorkflowTaskOptions.builder().appID("app2").priority(PriorityLevel.HIGH).build(), Void.class), started());

    OrchestratorActions.CreateChildWorkflowAction action =
        find(result, OrchestratorActions.WorkflowAction::hasCreateChildWorkflow).getCreateChildWorkflow();
    assertTrue(action.hasPriority());
    assertEquals(Orchestration.PriorityLevel.PRIORITY_LEVEL_HIGH, action.getPriority().getPriorityLevel());
  }

  @Test
  void scheduleNewDetachedWorkflowSetsTheLevelOnTheAction() {
    TaskOrchestratorResult result = run(ctx -> {
      ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1", null,
          WorkflowTaskOptions.withPriority(PriorityLevel.BACKGROUND));
      ctx.complete(null);
    }, started());

    OrchestratorActions.CreateDetachedWorkflowAction action =
        find(result, OrchestratorActions.WorkflowAction::hasCreateDetachedWorkflow).getCreateDetachedWorkflow();
    assertTrue(action.hasPriority());
    assertEquals(Orchestration.PriorityLevel.PRIORITY_LEVEL_BACKGROUND, action.getPriority().getPriorityLevel());
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_COMPLETED,
        find(result, OrchestratorActions.WorkflowAction::hasCompleteWorkflow).getCompleteWorkflow()
            .getWorkflowStatus(), "a priority level is not one of the options a detached workflow rejects");
  }

  @Test
  void callsWithoutALevelLeaveItUnset() {
    TaskOrchestratorResult result = run(ctx -> {
      ctx.callActivity("Charge", null, WorkflowTaskOptions.withAppID("app2"), Void.class);
      ctx.callChildWorkflow("Ship", null, "child-1", null, Void.class);
      ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
    }, started());

    assertFalse(find(result, OrchestratorActions.WorkflowAction::hasScheduleTask).getScheduleTask().hasPriority());
    assertFalse(find(result, OrchestratorActions.WorkflowAction::hasCreateChildWorkflow).getCreateChildWorkflow()
        .hasPriority());
    assertFalse(find(result, OrchestratorActions.WorkflowAction::hasCreateDetachedWorkflow)
        .getCreateDetachedWorkflow().hasPriority());
  }

  @Test
  void aRetriedActivityKeepsItsLevel() {
    WorkflowTaskOptions options = WorkflowTaskOptions.builder()
        .retryPolicy(new WorkflowTaskRetryPolicy(3, Duration.ofSeconds(1)))
        .priority(PriorityLevel.LOW)
        .build();
    TaskOrchestration orchestration = ctx -> ctx.callActivity("Charge", null, options, Void.class).await();

    String taskExecutionId = find(run(orchestration, started()), OrchestratorActions.WorkflowAction::hasScheduleTask)
        .getScheduleTask().getTaskExecutionId();
    Instant retryAt = START.plusSeconds(1);
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started());
    past.add(event(0, START).setTaskScheduled(HistoryEvents.TaskScheduledEvent.newBuilder()
        .setName("Charge").setTaskExecutionId(taskExecutionId)).build());
    past.add(event(-1, START).setTaskFailed(HistoryEvents.TaskFailedEvent.newBuilder()
        .setTaskScheduledId(0)
        .setFailureDetails(Orchestration.TaskFailureDetails.newBuilder().setErrorType("Error").build()))
        .build());
    past.add(event(1, START).setTimerCreated(HistoryEvents.TimerCreatedEvent.newBuilder()
        .setFireAt(timestamp(retryAt))
        .setActivityRetry(HistoryEvents.TimerOriginActivityRetry.newBuilder().setTaskExecutionId(taskExecutionId)))
        .build());
    past.add(event(-1, retryAt).setWorkflowStarted(HistoryEvents.WorkflowStartedEvent.getDefaultInstance()).build());
    past.add(event(-1, retryAt).setTimerFired(HistoryEvents.TimerFiredEvent.newBuilder()
        .setTimerId(1).setFireAt(timestamp(retryAt))).build());

    OrchestratorActions.WorkflowAction retry =
        find(run(orchestration, past), OrchestratorActions.WorkflowAction::hasScheduleTask);
    assertEquals(2, retry.getId(), "the second attempt");
    assertEquals(Orchestration.PriorityLevel.PRIORITY_LEVEL_LOW,
        retry.getScheduleTask().getPriority().getPriorityLevel());
  }

  private static OrchestratorActions.WorkflowAction find(TaskOrchestratorResult result,
      Predicate<OrchestratorActions.WorkflowAction> predicate) {
    List<OrchestratorActions.WorkflowAction> found = result.getActions().stream().filter(predicate).toList();
    assertEquals(1, found.size(), "expected one matching action in " + result.getActions());
    return found.get(0);
  }

  private static List<HistoryEvents.HistoryEvent> started() {
    return List.of(
        event(-1, START).setWorkflowStarted(HistoryEvents.WorkflowStartedEvent.getDefaultInstance()).build(),
        event(-1, START).setExecutionStarted(HistoryEvents.ExecutionStartedEvent.newBuilder()
            .setName(WORKFLOW)
            .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId("parent-1")))
            .build());
  }

  private static HistoryEvents.HistoryEvent.Builder event(int eventId, Instant at) {
    return HistoryEvents.HistoryEvent.newBuilder().setEventId(eventId).setTimestamp(timestamp(at));
  }

  private static Timestamp timestamp(Instant at) {
    return Timestamp.newBuilder().setSeconds(at.getEpochSecond()).setNanos(at.getNano()).build();
  }

  private static TaskOrchestratorResult run(TaskOrchestration orchestration,
      List<HistoryEvents.HistoryEvent> pastEvents) {
    TaskOrchestrationFactories factories = new TaskOrchestrationFactories();
    factories.addOrchestration(new TaskOrchestrationFactory() {
      @Override
      public String getName() {
        return WORKFLOW;
      }

      @Override
      public TaskOrchestration create() {
        return orchestration;
      }

      @Override
      public String getVersionName() {
        return null;
      }

      @Override
      public Boolean isLatestVersion() {
        return false;
      }
    });
    return new TaskOrchestrationExecutor(factories, new JacksonDataConverter(), Duration.ofDays(3), logger, null)
        .execute(pastEvents, List.of());
  }
}
