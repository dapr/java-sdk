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
import io.dapr.workflows.WorkflowContext;
import io.dapr.workflows.WorkflowTaskOptions;
import io.dapr.workflows.WorkflowTaskRetryPolicy;
import io.dapr.workflows.task.TaskOrchestration;
import io.dapr.workflows.task.exception.NonDeterministicOrchestratorException;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactories;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactory;
import io.dapr.workflows.task.serialization.JacksonDataConverter;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

/**
 * Unit tests for detached workflows scheduled from a workflow, in TaskOrchestrationExecutor.
 */
class DetachedWorkflowTest {

  private static final Logger logger = Logger.getLogger(DetachedWorkflowTest.class.getName());
  private static final String WORKFLOW = "Parent";

  @Test
  void schedulesDetachedWorkflowAndReturnsItsInstanceId() {
    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached", "in", "detached-1", Instant.ofEpochSecond(2000), null));
      ctx.complete("done");
    }, started("parent-1"), List.of());

    assertEquals(List.of("detached-1"), ids);
    List<OrchestratorActions.WorkflowAction> actions = new ArrayList<>(result.getActions());
    assertEquals(2, actions.size(), "the spawn must be sent together with the completion");
    assertEquals(0, actions.get(0).getId());
    OrchestratorActions.CreateDetachedWorkflowAction spawn = actions.get(0).getCreateDetachedWorkflow();
    assertEquals("Detached", spawn.getName());
    assertEquals("detached-1", spawn.getInstanceId());
    assertEquals("\"in\"", spawn.getInput().getValue());
    assertEquals(2000, spawn.getScheduledStartTimestamp().getSeconds());
    assertFalse(actions.get(0).hasRouter());
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_COMPLETED,
        actions.get(1).getCompleteWorkflow().getWorkflowStatus());
  }

  @Test
  void generatesDefaultInstanceIdsFromACounterThatExplicitIdsDoNotAdvance() {
    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached", null, "explicit"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached", 7));
    }, started("parent-1"), List.of());

    assertEquals(List.of("parent-1-0", "explicit", "parent-1-1"), ids);
    assertEquals(ids, spawnedInstanceIds(result));
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_COMPLETED,
        completion(result).getWorkflowStatus(), "a workflow that ends on a detached spawn must still complete");
  }

  @Test
  void routesToTheTargetApp() {
    List<HistoryEvents.HistoryEvent> events = new ArrayList<>(started("parent-1"));
    events.set(1, events.get(1).toBuilder()
        .setRouter(Orchestration.TaskRouter.newBuilder().setSourceAppID("app1").build())
        .build());

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Detached", null, null, null, WorkflowTaskOptions.withAppID("app2"));
    }, events, List.of());

    Orchestration.TaskRouter router = result.getActions().iterator().next().getRouter();
    assertEquals("app1", router.getSourceAppID());
    assertEquals("app2", router.getTargetAppID());
  }

  @Test
  void rejectsBlankInstanceIdAndRetryOptions() {
    WorkflowTaskRetryPolicy policy = WorkflowTaskRetryPolicy.newBuilder()
        .setMaxNumberOfAttempts(2)
        .setFirstRetryInterval(Duration.ofSeconds(1))
        .build();

    TaskOrchestratorResult blank = run(null,
        ctx -> ctx.scheduleNewDetachedWorkflow("Detached", null, " "), started("parent-1"), List.of());
    TaskOrchestratorResult retry = run(null,
        ctx -> ctx.scheduleNewDetachedWorkflow("Detached", null, null, null, new WorkflowTaskOptions(policy)),
        started("parent-1"), List.of());

    for (TaskOrchestratorResult result : List.of(blank, retry)) {
      assertEquals(IllegalArgumentException.class.getName(), completion(result).getFailureDetails().getErrorType());
      assertEquals(List.of(), spawnedInstanceIds(result));
    }
  }

  @Test
  void rejectsOptionsPassedAsInputAndHistoryPropagation() {
    TaskOrchestratorResult optionsAsInput = run(null,
        ctx -> ctx.scheduleNewDetachedWorkflow("Detached", WorkflowTaskOptions.withAppID("app2")),
        started("parent-1"), List.of());
    TaskOrchestratorResult propagation = run(null,
        ctx -> ctx.scheduleNewDetachedWorkflow("Detached", null, null, null, WorkflowTaskOptions.propagateLineage()),
        started("parent-1"), List.of());

    for (TaskOrchestratorResult result : List.of(optionsAsInput, propagation)) {
      assertEquals(IllegalArgumentException.class.getName(), completion(result).getFailureDetails().getErrorType());
      assertEquals(List.of(), spawnedInstanceIds(result));
    }
  }

  @Test
  void setsOnlyTheSourceAppWhenNoTargetAppIsGiven() {
    Level level = logger.getLevel();
    logger.setLevel(Level.FINE);
    try {
      List<HistoryEvents.HistoryEvent> events = new ArrayList<>(started("parent-1"));
      events.set(1, events.get(1).toBuilder()
          .setRouter(Orchestration.TaskRouter.newBuilder().setSourceAppID("app1").build())
          .build());
      TaskOrchestratorResult result = run(null,
          ctx -> ctx.scheduleNewDetachedWorkflow("Detached"), events, List.of());

      Orchestration.TaskRouter router = result.getActions().iterator().next().getRouter();
      assertEquals("app1", router.getSourceAppID());
      assertFalse(router.hasTargetAppID());
    } finally {
      logger.setLevel(level);
    }
  }

  @Test
  void contextsWithoutDetachedWorkflowSupportThrow() {
    WorkflowContext ctx = mock(WorkflowContext.class, CALLS_REAL_METHODS);

    assertThrows(UnsupportedOperationException.class, () -> ctx.scheduleNewDetachedWorkflow("Detached"));
    assertThrows(UnsupportedOperationException.class, () -> ctx.scheduleNewDetachedWorkflow("Detached", 1));
    assertThrows(UnsupportedOperationException.class, () -> ctx.scheduleNewDetachedWorkflow("Detached", 1, "id"));
  }

  // Histories written before indefinite external event waits scheduled a timer have no event for that
  // timer, so the recorded spawn sits one event ID lower than the replayed call. The wait itself takes
  // ID 0, the timer ID 1.
  @Test
  void replayMatchesASpawnRecordedBeforeAnOptionalTimerExisted() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(1, "detached-1"));

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.waitForExternalEvent("signal", Duration.ofSeconds(-1), String.class);
      ctx.scheduleNewDetachedWorkflow("Detached", null, "detached-1");
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertEquals(List.of(), spawnedInstanceIds(result));
    assertTrue(result.getActions().stream().anyMatch(a -> a.getScheduleTask().getName().equals("After")));
    assertFalse(result.getActions().stream().anyMatch(OrchestratorActions.WorkflowAction::hasCompleteWorkflow));
  }

  @Test
  void replayRetiresTheSpawnRecordedInHistory() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(0, "detached-1"));

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Detached", null, "detached-1");
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    List<OrchestratorActions.WorkflowAction> actions = new ArrayList<>(result.getActions());
    assertEquals(1, actions.size());
    assertEquals("After", actions.get(0).getScheduleTask().getName());
  }

  // A rerun replays the original history under a new instance ID. Spawns already in history must return
  // their recorded IDs and must not be sent again; a spawn past the recorded ones is new.
  @Test
  void rerunUnderNewInstanceIdReturnsRecordedInstanceIds() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("rerun"));
    past.add(detachedCreated(0, "original-0"));
    past.add(detachedCreated(1, "explicit-original"));

    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.clear();
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached", null, "explicit-new"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertEquals(List.of("original-0", "explicit-original", "rerun-1"), ids);
    assertEquals(List.of("rerun-1"), spawnedInstanceIds(result));
    assertTrue(result.getActions().stream().noneMatch(OrchestratorActions.WorkflowAction::hasCompleteWorkflow),
        "the replay must not fail the workflow");
  }

  @Test
  void failsWhenHistoryRecordsASpawnTheCodeDoesNotMake() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(0, "detached-1"));

    TaskOrchestratorResult result = run(null,
        ctx -> ctx.callActivity("After", null, String.class).await(), past, List.of());

    assertNonDeterministic(result, "detached-1");
  }

  @Test
  void failsWhenHistoryRecordsADifferentInstanceId() {
    // The event is in new events: one in past events would make the call return "recorded" instead.
    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Detached", null, "scheduled");
      ctx.callActivity("After", null, String.class).await();
    }, started("parent-1"), List.of(detachedCreated(0, "recorded")));

    assertNonDeterministic(result, "recorded");
    assertTrue(completion(result).getFailureDetails().getErrorMessage().contains("scheduled"));
    assertEquals(List.of(), spawnedInstanceIds(result), "a spawn that history contradicts must not be sent");
  }

  @Test
  void failsOnAContradictedSpawnWhileAwaitingATaskWithARetryPolicy() {
    WorkflowTaskRetryPolicy policy = WorkflowTaskRetryPolicy.newBuilder()
        .setMaxNumberOfAttempts(2)
        .setFirstRetryInterval(Duration.ofSeconds(1))
        .build();

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Detached", null, "scheduled");
      ctx.callActivity("After", null, new WorkflowTaskOptions(policy), String.class).await();
    }, started("parent-1"), List.of(detachedCreated(0, "recorded")));

    assertNonDeterministic(result, "recorded");
  }

  @Test
  void failsWhenHistoryRecordsADifferentWorkflowName() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(0, "detached-1").toBuilder()
        .setDetachedWorkflowInstanceCreated(HistoryEvents.DetachedWorkflowInstanceCreatedEvent.newBuilder()
            .setInstanceId("detached-1")
            .setName("Notify")
            .build())
        .build());
    past.add(HistoryEvents.HistoryEvent.newBuilder()
        .setEventId(1)
        .setTimestamp(Timestamp.newBuilder().setSeconds(1000).build())
        .setTaskScheduled(HistoryEvents.TaskScheduledEvent.newBuilder().setName("After").build())
        .build());

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertNonDeterministic(result, "Notify");
    assertTrue(completion(result).getFailureDetails().getErrorMessage().contains("Audit"));
    // The activity is already in history: sending it again would get the whole turn rejected.
    assertEquals(1, result.getActions().size(), "only the failure must be sent");
  }

  @Test
  void failsOnADifferentWorkflowNameEvenAfterTheWorkflowCompleted() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(0, "detached-1").toBuilder()
        .setDetachedWorkflowInstanceCreated(HistoryEvents.DetachedWorkflowInstanceCreatedEvent.newBuilder()
            .setInstanceId("detached-1")
            .setName("Notify")
            .build())
        .build());

    TaskOrchestratorResult result = run(null, ctx -> {
      ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
      ctx.complete("done");
    }, past, List.of());

    assertNonDeterministic(result, "Notify");
    assertEquals(1, result.getActions().size(), "only the failure must be sent");
  }

  @Test
  void failsWhenWorkflowCodeCatchesTheReplayFailureAndCompletes() {
    TaskOrchestratorResult result = run(null, ctx -> {
      try {
        ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
        ctx.callActivity("After", null, String.class).await();
      } catch (Exception e) {
        // Swallowed on purpose: the replay failure must still fail the workflow.
      }
      ctx.complete("done");
    }, renamedSpawnThenActivity(), List.of());

    assertNonDeterministic(result, "Notify");
    assertEquals(1, result.getActions().size(), "only the failure must be sent");
  }

  @Test
  void failsWhenWorkflowCodeCatchesTheReplayFailureAndWaits() {
    TaskOrchestratorResult result = run(null, ctx -> {
      try {
        ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
        ctx.callActivity("After", null, String.class).await();
      } catch (Exception e) {
        // Swallowed on purpose: the replay failure must still fail the workflow.
      }
      ctx.callActivity("Fallback", null, String.class).await();
    }, renamedSpawnThenActivity(), List.of());

    assertNonDeterministic(result, "Notify");
    assertEquals(1, result.getActions().size(), "only the failure must be sent");
  }

  @Test
  void failsWhenWorkflowCodeCatchesTheReplayFailureAndContinuesAsNew() {
    TaskOrchestratorResult result = run(null, ctx -> {
      try {
        ctx.scheduleNewDetachedWorkflow("Audit", null, "detached-1");
        ctx.callActivity("After", null, String.class).await();
      } catch (Exception e) {
        // Swallowed on purpose: the replay failure must still fail the workflow.
      }
      ctx.continueAsNew(null);
    }, renamedSpawnThenActivity(), List.of());

    assertNonDeterministic(result, "Notify");
    assertEquals(1, result.getActions().size(), "only the failure must be sent");
    assertEquals(0, completion(result).getCarryoverEventsCount());
  }

  @Test
  void keepsACallNewWhenItsEventIsMissingFromHistory() {
    // The first spawn's dispatch failed, so only the second one (event ID 1) was recorded.
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(1, "parent-1-1"));

    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.clear();
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertEquals(List.of("parent-1-0", "parent-1-1"), ids);
    assertEquals(List.of("parent-1-0"), spawnedInstanceIds(result));
  }

  @Test
  void ignoresADuplicateEventForTheSameEventId() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("rerun"));
    past.add(detachedCreated(0, "original-0"));
    past.add(detachedCreated(0, "duplicate"));
    past.add(detachedCreated(1, "original-1"));

    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.clear();
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertEquals(List.of("original-0", "original-1"), ids);
    assertStillRunning(result);
  }

  @Test
  void matchesRecordedSpawnsByEventIdWhenHistoryHasThemOutOfOrder() {
    // A retried partial dispatch records the first spawn after the second.
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("rerun"));
    past.add(detachedCreated(1, "original-1"));
    past.add(detachedCreated(0, "original-0"));

    List<String> ids = new ArrayList<>();
    TaskOrchestratorResult result = run(null, ctx -> {
      ids.clear();
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ids.add(ctx.scheduleNewDetachedWorkflow("Detached"));
      ctx.callActivity("After", null, String.class).await();
    }, past, List.of());

    assertEquals(List.of("original-0", "original-1"), ids);
    assertStillRunning(result);
  }

  private static void assertStillRunning(TaskOrchestratorResult result) {
    assertTrue(result.getActions().stream().noneMatch(OrchestratorActions.WorkflowAction::hasCompleteWorkflow),
        "the workflow must not complete");
    assertEquals(List.of(), spawnedInstanceIds(result), "every recorded spawn must be retired");
  }

  private static void assertNonDeterministic(TaskOrchestratorResult result, String recordedInstanceId) {
    OrchestratorActions.CompleteWorkflowAction completion = completion(result);
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED, completion.getWorkflowStatus());
    assertEquals(NonDeterministicOrchestratorException.class.getName(),
        completion.getFailureDetails().getErrorType());
    assertTrue(completion.getFailureDetails().getErrorMessage().contains(recordedInstanceId));
  }

  private static OrchestratorActions.CompleteWorkflowAction completion(TaskOrchestratorResult result) {
    return result.getActions().stream()
        .filter(OrchestratorActions.WorkflowAction::hasCompleteWorkflow)
        .findFirst()
        .orElseThrow(() -> new AssertionError("expected the workflow to complete"))
        .getCompleteWorkflow();
  }

  private static List<String> spawnedInstanceIds(TaskOrchestratorResult result) {
    return result.getActions().stream()
        .filter(OrchestratorActions.WorkflowAction::hasCreateDetachedWorkflow)
        .map(action -> action.getCreateDetachedWorkflow().getInstanceId())
        .collect(Collectors.toList());
  }

  private static List<HistoryEvents.HistoryEvent> started(String instanceId) {
    Timestamp timestamp = Timestamp.newBuilder().setSeconds(1000).build();
    return List.of(
        HistoryEvents.HistoryEvent.newBuilder()
            .setEventId(-1)
            .setTimestamp(timestamp)
            .setWorkflowStarted(HistoryEvents.WorkflowStartedEvent.newBuilder().build())
            .build(),
        HistoryEvents.HistoryEvent.newBuilder()
            .setEventId(-1)
            .setTimestamp(timestamp)
            .setExecutionStarted(HistoryEvents.ExecutionStartedEvent.newBuilder()
                .setName(WORKFLOW)
                .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId(instanceId).build())
                .build())
            .build());
  }

  /** History of a spawn of workflow "Notify" as "detached-1", then activity "After". */
  private static List<HistoryEvents.HistoryEvent> renamedSpawnThenActivity() {
    List<HistoryEvents.HistoryEvent> past = new ArrayList<>(started("parent-1"));
    past.add(detachedCreated(0, "detached-1").toBuilder()
        .setDetachedWorkflowInstanceCreated(HistoryEvents.DetachedWorkflowInstanceCreatedEvent.newBuilder()
            .setInstanceId("detached-1")
            .setName("Notify")
            .build())
        .build());
    past.add(HistoryEvents.HistoryEvent.newBuilder()
        .setEventId(1)
        .setTimestamp(Timestamp.newBuilder().setSeconds(1000).build())
        .setTaskScheduled(HistoryEvents.TaskScheduledEvent.newBuilder().setName("After").build())
        .build());
    return past;
  }

  private static HistoryEvents.HistoryEvent detachedCreated(int eventId, String instanceId) {
    return HistoryEvents.HistoryEvent.newBuilder()
        .setEventId(eventId)
        .setTimestamp(Timestamp.newBuilder().setSeconds(1000).build())
        .setDetachedWorkflowInstanceCreated(HistoryEvents.DetachedWorkflowInstanceCreatedEvent.newBuilder()
            .setInstanceId(instanceId)
            .build())
        .build();
  }

  private static TaskOrchestratorResult run(String appId, TaskOrchestration orchestration,
      List<HistoryEvents.HistoryEvent> pastEvents, List<HistoryEvents.HistoryEvent> newEvents) {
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
    return new TaskOrchestrationExecutor(factories, new JacksonDataConverter(), Duration.ofDays(3), logger, appId)
        .execute(pastEvents, newEvents);
  }
}
