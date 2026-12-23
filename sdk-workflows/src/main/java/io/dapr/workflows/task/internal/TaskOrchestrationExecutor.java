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

package io.dapr.workflows.task.internal;

import com.google.protobuf.StringValue;
import com.google.protobuf.Timestamp;
import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorActions;
import io.dapr.durabletask.implementation.protobuf.OrchestratorActions.ScheduleTaskAction.Builder;
import io.dapr.workflows.WorkflowContext;
import io.dapr.workflows.WorkflowTaskOptions;
import io.dapr.workflows.WorkflowTaskRetryContext;
import io.dapr.workflows.WorkflowTaskRetryHandler;
import io.dapr.workflows.WorkflowTaskRetryPolicy;
import io.dapr.workflows.task.Task;
import io.dapr.workflows.task.TaskOrchestration;
import io.dapr.workflows.task.exception.CompositeTaskFailedException;
import io.dapr.workflows.task.exception.NonDeterministicOrchestratorException;
import io.dapr.workflows.task.exception.TaskCanceledException;
import io.dapr.workflows.task.exception.TaskFailedException;
import io.dapr.workflows.task.exception.VersionNotRegisteredException;
import io.dapr.workflows.task.exception.WorkflowFailureDetails;
import io.dapr.workflows.task.history.PropagatedHistory;
import io.dapr.workflows.task.history.PropagatedHistoryException;
import io.dapr.workflows.task.interruption.ContinueAsNewInterruption;
import io.dapr.workflows.task.interruption.OrchestratorBlockedException;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactories;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactory;
import io.dapr.workflows.task.serialization.DataConverter;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.logging.Logger;

public final class TaskOrchestrationExecutor {

  private static final String EMPTY_STRING = "";

  // Sentinel fireAt used for synthetic "wait indefinitely" external-event timers.
  // Recognized exactly (to the nanosecond) by every SDK and by the backend.
  static final Instant EXTERNAL_EVENT_INDEFINITE_FIRE_AT =
      Instant.parse("9999-12-31T23:59:59.999999999Z");
  private static final Timestamp EXTERNAL_EVENT_INDEFINITE_FIRE_AT_TIMESTAMP =
      Timestamp.newBuilder()
          .setSeconds(EXTERNAL_EVENT_INDEFINITE_FIRE_AT.getEpochSecond())
          .setNanos(EXTERNAL_EVENT_INDEFINITE_FIRE_AT.getNano())
          .build();

  // Applied to every CreateTimerAction built from the user-facing CreateTimer API.
  private static final Consumer<OrchestratorActions.CreateTimerAction.Builder> CREATE_TIMER_ORIGIN_SETTER =
      b -> b.setCreateTimer(HistoryEvents.TimerOriginCreateTimer.getDefaultInstance());

  // True iff fireAt is exactly the indefinite-wait sentinel. Timestamp.equals compares
  // seconds+nanos, so this preserves the required nanosecond-level fidelity.
  private static boolean isSentinelFireAt(Timestamp fireAt) {
    return fireAt != null && fireAt.equals(EXTERNAL_EVENT_INDEFINITE_FIRE_AT_TIMESTAMP);
  }

  // Pending action is an optional (synthetic, indefinite) external-event timer iff all three hold:
  // (1) it is a CreateTimer action; (2) origin is ExternalEvent; (3) fireAt equals the sentinel.
  private static boolean isOptionalExternalEventTimerAction(OrchestratorActions.WorkflowAction action) {
    if (action == null || !action.hasCreateTimer()) {
      return false;
    }
    OrchestratorActions.CreateTimerAction ct = action.getCreateTimer();
    return ct.hasExternalEvent() && ct.hasFireAt() && isSentinelFireAt(ct.getFireAt());
  }

  // History event is an optional external-event timer iff origin is ExternalEvent AND fireAt is sentinel.
  private static boolean isOptionalExternalEventTimerCreatedEvent(HistoryEvents.TimerCreatedEvent tc) {
    return tc != null && tc.hasExternalEvent() && tc.hasFireAt() && isSentinelFireAt(tc.getFireAt());
  }

  private final TaskOrchestrationFactories orchestrationFactories;
  private final DataConverter dataConverter;
  private final Logger logger;
  private final Duration maximumTimerInterval;
  private final String appId;

  /**
   * Creates a new TaskOrchestrationExecutor.
   *
   * @param orchestrationFactories map of orchestration names to their factories
   * @param dataConverter          converter for serializing/deserializing data
   * @param maximumTimerInterval   maximum duration for timer intervals
   * @param logger                 logger for orchestration execution
   * @param appId                  application ID for cross-app routing
   */
  public TaskOrchestrationExecutor(
      TaskOrchestrationFactories orchestrationFactories,
      DataConverter dataConverter,
      Duration maximumTimerInterval,
      Logger logger,
      String appId) {
    this.orchestrationFactories = orchestrationFactories;
    this.dataConverter = dataConverter;
    this.maximumTimerInterval = maximumTimerInterval;
    this.logger = logger;
    this.appId = appId; // extracted from router
  }

  /**
   * Executes the orchestration with the given past and new events.
   *
   * @param pastEvents list of past history events
   * @param newEvents  list of new history events
   * @return the result of the orchestrator execution
   */
  public TaskOrchestratorResult execute(List<HistoryEvents.HistoryEvent> pastEvents,
                                        List<HistoryEvents.HistoryEvent> newEvents) {
    return execute(pastEvents, newEvents, null);
  }

  /**
   * Executes the orchestration with the given past and new events, plus optional propagated history.
   *
   * @param pastEvents        list of past history events
   * @param newEvents         list of new history events
   * @param propagatedHistory propagated history from a parent workflow, or null
   * @return the result of the orchestrator execution
   */
  public TaskOrchestratorResult execute(List<HistoryEvents.HistoryEvent> pastEvents,
                                        List<HistoryEvents.HistoryEvent> newEvents,
                                        @Nullable HistoryEvents.PropagatedHistory propagatedHistory) {
    ContextImplTask context = new ContextImplTask(pastEvents, newEvents, null);

    boolean completed = false;
    try {
      if (propagatedHistory != null) {
        context.propagatedHistory = PropagatedHistory.fromProto(propagatedHistory);
      }
      // Play through the history events until either we've played through everything
      // or we receive a yield signal
      while (context.processNextEvent()) {
        /* no method body */
      }
      completed = true;
      logger.finest("The orchestrator execution completed normally");
    } catch (VersionNotRegisteredException versionNotRegisteredException) {
      logger.warning("The orchestrator version is not registered: " + versionNotRegisteredException.toString());
      context.setVersionNotRegistered();
    } catch (OrchestratorBlockedException orchestratorBlockedException) {
      logger.fine("The orchestrator has yielded and will await for new events.");
    } catch (ContinueAsNewInterruption continueAsNewInterruption) {
      logger.fine("The orchestrator has continued as new.");
      context.complete(null);
    } catch (PropagatedHistoryException propagatedHistoryException) {
      logger.warning("The orchestrator failed parsing propagated history: " + propagatedHistoryException);
      context.fail(new WorkflowFailureDetails(propagatedHistoryException));
    } catch (Exception e) {
      // The orchestrator threw an unhandled exception - fail it
      // TODO: What's the right way to log this?
      logger.warning("The orchestrator failed with an unhandled exception: " + e);
      if (context.detachedReplayFailure == null) {
        context.fail(new WorkflowFailureDetails(e));
      }
    }

    if (context.detachedReplayFailure != null) {
      // Checked on every exit, because workflow code can catch the failure and complete, continue as new or wait.
      // Only the failure is sent. The other pending actions can repeat ones history already has, which the
      // runtime rejects, or hold a completion made before the recorded detached workflow was checked.
      context.pendingActions.clear();
      context.isComplete = false;
      context.continuedAsNew = false;
      context.fail(new WorkflowFailureDetails(context.detachedReplayFailure));
    } else if ((context.continuedAsNew && !context.isComplete) || (completed
        && context.pendingActionsOnlyObsoleteEventTimers() && !context.waitingForEvents())) {
      // There are no further actions for the orchestrator to take so auto-complete the orchestration.
      // Timers guarding already-resolved event waits no longer represent
      // work; counting them left the workflow RUNNING until the timer fired.
      context.complete(null);
    }

    return new TaskOrchestratorResult(context.pendingActions.values(),
        context.getCustomStatus(),
        context.versionName,
        context.encounteredPatches);
  }

  private class ContextImplTask implements WorkflowContext {

    private String orchestratorName;
    private final List<String> encounteredPatches = new ArrayList<>();
    private String rawInput;
    private String instanceId;
    private Instant currentInstant;
    private boolean isComplete;
    private boolean isSuspended;
    private boolean isReplaying = true;
    private int newUuidCounter;
    private int defaultDetachedWorkflowCounter;
    private int detachedCallIndex;
    private NonDeterministicOrchestratorException detachedReplayFailure;
    private final List<HistoryEvents.HistoryEvent> recordedDetachedEvents = new ArrayList<>();
    private final Set<Integer> retiredDetachedEventIds = new HashSet<>();
    private String appId;

    // LinkedHashMap to maintain insertion order when returning the list of pending actions
    private final Map<Integer, OrchestratorActions.WorkflowAction> pendingActions = new LinkedHashMap<>();
    private final Map<Integer, TaskRecord<?>> openTasks = new HashMap<>();
    private final Map<String, Queue<TaskRecord<?>>> outstandingEvents = new LinkedHashMap<>();
    private final List<HistoryEvents.HistoryEvent> unprocessedEvents = new LinkedList<>();
    private final Queue<HistoryEvents.HistoryEvent> eventsWhileSuspended = new ArrayDeque<>();
    private final DataConverter dataConverter = TaskOrchestrationExecutor.this.dataConverter;
    private final Duration maximumTimerInterval = TaskOrchestrationExecutor.this.maximumTimerInterval;
    private final Logger logger = TaskOrchestrationExecutor.this.logger;
    private final OrchestrationHistoryIterator historyEventPlayer;
    private int sequenceNumber;
    private boolean continuedAsNew;
    private Object continuedAsNewInput;
    private boolean preserveUnprocessedEvents;
    private Object customStatus;
    private final Map<String, Boolean> appliedPatches = new HashMap<>();
    private final Map<String, Boolean> historyPatches = new HashMap<>();

    private String orchestratorVersionName;

    private String versionName;

    private PropagatedHistory propagatedHistory;

    public ContextImplTask(List<HistoryEvents.HistoryEvent> pastEvents,
                           List<HistoryEvents.HistoryEvent> newEvents,
                           @Nullable PropagatedHistory propagatedHistory) {
      this.historyEventPlayer = new OrchestrationHistoryIterator(pastEvents, newEvents);
      this.propagatedHistory = propagatedHistory;
      Set<Integer> seenDetachedEventIds = new HashSet<>();
      for (HistoryEvents.HistoryEvent e : pastEvents) {
        // A repeated event ID is a duplicate left by a worker that sent the spawn twice. Only the first
        // one stands for a call.
        if (e.hasDetachedWorkflowInstanceCreated() && seenDetachedEventIds.add(e.getEventId())) {
          this.recordedDetachedEvents.add(e);
        }
      }
      // A retried partial dispatch records an earlier spawn after a later one.
      this.recordedDetachedEvents.sort(Comparator.comparingInt(HistoryEvents.HistoryEvent::getEventId));
    }

    @Override
    public String getName() {
      // TODO: Throw if name is null
      return this.orchestratorName;
    }

    private void setName(String name) {
      // TODO: Throw if name is not null
      this.orchestratorName = name;
    }

    private void setInput(String rawInput) {
      this.rawInput = rawInput;
    }

    @Override
    public <T> T getInput(Class<T> targetType) {
      if (this.rawInput == null || this.rawInput.length() == 0) {
        return null;
      }

      return this.dataConverter.deserialize(this.rawInput, targetType);
    }

    @Override
    public String getInstanceId() {
      // TODO: Throw if instance ID is null
      return this.instanceId;
    }

    private void setInstanceId(String instanceId) {
      // TODO: Throw if instance ID is not null
      this.instanceId = instanceId;
    }

    @Override
    public String getAppId() {
      return this.appId;
    }

    @Override
    public Optional<PropagatedHistory> getPropagatedHistory() {
      return Optional.ofNullable(this.propagatedHistory);
    }

    private void setAppId(String appId) {
      this.appId = appId;
    }

    private boolean hasSourceAppId() {
      return this.appId != null && !this.appId.isEmpty();
    }

    private boolean hasTargetAppId(WorkflowTaskOptions options) {
      return options != null && options.hasAppID();
    }

    @Override
    public Instant getCurrentInstant() {
      // TODO: Throw if instant is null
      return this.currentInstant;
    }

    private void setCurrentInstant(Instant instant) {
      // This will be set multiple times as the orchestration progresses
      this.currentInstant = instant;
    }

    private String getCustomStatus() {
      return this.customStatus != null ? this.dataConverter.serialize(this.customStatus) : EMPTY_STRING;
    }

    @Override
    public void setCustomStatus(Object customStatus) {
      this.customStatus = customStatus;
    }

    @Override
    public void clearCustomStatus() {
      this.setCustomStatus(null);
    }

    @Override
    public org.slf4j.Logger getLogger() {
      if (this.isReplaying()) {
        return org.slf4j.helpers.NOPLogger.NOP_LOGGER;
      }

      return org.slf4j.LoggerFactory.getLogger(this.getName());
    }

    @Override
    public boolean isReplaying() {
      return this.isReplaying;
    }

    private void setDoneReplaying() {
      this.isReplaying = false;
    }

    public <V> Task<V> completedTask(V value) {
      CompletableTask<V> task = new CompletableTask<>();
      task.complete(value);
      return task;
    }

    @Override
    public <V> Task<List<V>> allOf(List<Task<V>> tasks) {
      Helpers.throwIfArgumentNull(tasks, "tasks");

      CompletableFuture<V>[] futures = tasks.stream()
          .map(t -> t.future)
          .toArray((IntFunction<CompletableFuture<V>[]>) CompletableFuture[]::new);

      Function<Void, List<V>> resultPath = x -> {
        List<V> results = new ArrayList<>(futures.length);

        // All futures are expected to be completed at this point
        for (CompletableFuture<V> cf : futures) {
          try {
            results.add(cf.get());
          } catch (Exception ex) {
            results.add(null);
          }
        }
        return results;
      };

      Function<Throwable, ? extends List<V>> exceptionPath = throwable -> {
        ArrayList<Exception> exceptions = new ArrayList<>(futures.length);
        for (CompletableFuture<V> cf : futures) {
          try {
            cf.get();
          } catch (ExecutionException ex) {
            exceptions.add((Exception) ex.getCause());
          } catch (Exception ex) {
            exceptions.add(ex);
          }
        }
        throw new CompositeTaskFailedException(
            String.format(
                "%d out of %d tasks failed with an exception. See the exceptions list for details.",
                exceptions.size(),
                futures.length),
            exceptions);
      };
      CompletableFuture<List<V>> future = CompletableFuture.allOf(futures)
          .thenApply(resultPath)
          .exceptionally(exceptionPath);

      return new CompoundTask<>(tasks, future);
    }

    @Override
    public Task<Task<?>> anyOf(List<Task<?>> tasks) {
      Helpers.throwIfArgumentNull(tasks, "tasks");

      CompletableFuture<?>[] futures = tasks.stream()
          .map(t -> t.future)
          .toArray((IntFunction<CompletableFuture<?>[]>) CompletableFuture[]::new);

      CompletableFuture<Task<?>> future = CompletableFuture.anyOf(futures).thenApply(x -> {
        // Return the first completed task in the list. Unlike the implementation in other languages,
        // this might not necessarily be the first task that completed, so calling code shouldn't make
        // assumptions about this. Note that changing this behavior later could be breaking.
        for (Task<?> task : tasks) {
          if (task.isDone()) {
            return task;
          }
        }

        // Should never get here
        return completedTask(null);
      });

      return new CompoundTask(tasks, future);
    }

    @Override
    public <V> Task<V> callActivity(
        String name,
        @Nullable Object input,
        @Nullable WorkflowTaskOptions options,
        Class<V> returnType) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(name, "name");
      Helpers.throwIfArgumentNull(returnType, "returnType");

      if (input instanceof WorkflowTaskOptions) {
        throw new IllegalArgumentException("WorkflowTaskOptions cannot be used as an input. "
            + "Did you call the wrong method overload?");
      }

      String serializedInput = this.dataConverter.serialize(input);
      // Stable taskExecutionId identifies the logical activity call (reused across
      // every retry attempt and carried on retry-delay timers).
      final String taskExecutionId = newUuid().toString();
      Builder scheduleTaskBuilder = OrchestratorActions.ScheduleTaskAction.newBuilder().setName(name)
          .setTaskExecutionId(taskExecutionId);
      if (serializedInput != null) {
        scheduleTaskBuilder.setInput(StringValue.of(serializedInput));
      }

      // Set history propagation scope if specified
      if (options != null && options.hasHistoryPropagationScope()) {
        scheduleTaskBuilder.setHistoryPropagationScope(
            options.getHistoryPropagationScope().toProto());
      }
      if (options != null && options.hasPriority()) {
        scheduleTaskBuilder.setPriority(options.getPriority().toProto());
      }

      TaskFactory<V> taskFactory = () -> {
        int id = this.sequenceNumber++;
        OrchestratorActions.WorkflowAction.Builder actionBuilder = OrchestratorActions.WorkflowAction
            .newBuilder()
            .setId(id)
            .setScheduleTask(scheduleTaskBuilder);
        if (hasSourceAppId() && hasTargetAppId(options)) {
          String targetAppId = options.getAppId();
          actionBuilder.setRouter(Orchestration.TaskRouter.newBuilder()
              .setSourceAppID(this.appId)
              .setTargetAppID(targetAppId)
              .build());
          this.logger.fine(() -> String.format(
              "cross app routing detected: source=%s, target=%s",
              this.appId, targetAppId));
        }
        this.pendingActions.put(id, actionBuilder.build());

        if (!this.isReplaying) {
          this.logger.fine(() -> String.format(
              "%s: calling activity '%s' (#%d) with serialized input: %s",
              this.instanceId,
              name,
              id,
              serializedInput != null ? serializedInput : "(null)"));
        }

        CompletableTask<V> task = new CompletableTask<>();
        TaskRecord<V> record = new TaskRecord<>(task, name, returnType);
        this.openTasks.put(id, record);
        return task;
      };

      Consumer<OrchestratorActions.CreateTimerAction.Builder> retryTimerOriginSetter = b -> b.setActivityRetry(
          HistoryEvents.TimerOriginActivityRetry.newBuilder()
              .setTaskExecutionId(taskExecutionId).build());

      return this.createAppropriateTask(taskFactory, options, retryTimerOriginSetter);
    }

    @Override
    public boolean isPatched(String patchName) {
      var isPatched = this.checkPatch(patchName);
      if (isPatched) {
        this.encounteredPatches.add(patchName);
      }

      return isPatched;
    }

    public boolean checkPatch(String patchName) {
      if (this.appliedPatches.containsKey(patchName)) {
        return this.appliedPatches.get(patchName);
      }

      if (this.historyPatches.containsKey(patchName)) {
        this.appliedPatches.put(patchName, true);
        return true;
      }

      if (this.isReplaying) {
        this.appliedPatches.put(patchName, false);
        return false;
      }
      this.appliedPatches.put(patchName, true);
      return true;
    }

    @Override
    public void continueAsNew(Object input, boolean preserveUnprocessedEvents) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);

      this.continuedAsNew = true;
      this.continuedAsNewInput = input;
      this.preserveUnprocessedEvents = preserveUnprocessedEvents;

      // The ContinueAsNewInterruption exception allows the orchestration to complete immediately and return back
      // to the sidecar.
      // We can send the current set of actions back to the worker and wait for new events to come in.
      // This is *not* an exception - it's a normal part of orchestrator control flow.
      throw new ContinueAsNewInterruption(
          "The orchestrator invoked continueAsNew. This Throwable should never be caught by user code.");
    }

    @Override
    public UUID newUuid() {
      final int version = 5;
      final String hashV5 = "SHA-1";
      final String dnsNameSpace = "9e952958-5e33-4daf-827f-2fa12937b875";
      final String name = new StringBuilder(this.instanceId)
          .append("-")
          .append(this.currentInstant)
          .append("-")
          .append(this.newUuidCounter).toString();
      this.newUuidCounter++;
      return UuidGenerator.generate(version, hashV5, UUID.fromString(dnsNameSpace), name);
    }

    @Override
    public void sendEvent(String instanceId, String eventName, Object eventData) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNullOrWhiteSpace(instanceId, "instanceId");

      int id = this.sequenceNumber++;
      String serializedEventData = this.dataConverter.serialize(eventData);
      Orchestration.WorkflowInstance.Builder orchestrationInstanceBuilder =
          Orchestration.WorkflowInstance.newBuilder()
            .setInstanceId(instanceId);
      OrchestratorActions.SendEventAction.Builder builder = OrchestratorActions
          .SendEventAction.newBuilder().setInstance(orchestrationInstanceBuilder)
          .setName(eventName);
      if (serializedEventData != null) {
        builder.setData(StringValue.of(serializedEventData));
      }
      OrchestratorActions.WorkflowAction.Builder actionBuilder = OrchestratorActions.WorkflowAction.newBuilder()
          .setId(id)
          .setSendEvent(builder);

      this.pendingActions.put(id, actionBuilder.build());

      if (!this.isReplaying) {
        this.logger.fine(() -> String.format(
            "%s: sending event '%s' (#%d) with serialized event data: %s",
            this.instanceId,
            eventName,
            id,
            serializedEventData != null ? serializedEventData : "(null)"));
      }
    }

    @Override
    public <V> Task<V> callChildWorkflow(
        String name,
        @Nullable Object input,
        @Nullable String instanceId,
        @Nullable WorkflowTaskOptions options,
        Class<V> returnType) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(name, "name");
      Helpers.throwIfArgumentNull(returnType, "returnType");

      if (input instanceof WorkflowTaskOptions) {
        throw new IllegalArgumentException("WorkflowTaskOptions cannot be used as an input. "
            + "Did you call the wrong method overload?");
      }

      String serializedInput = this.dataConverter.serialize(input);
      OrchestratorActions.CreateChildWorkflowAction.Builder createSubOrchestrationActionBuilder =
          OrchestratorActions.CreateChildWorkflowAction
          .newBuilder().setName(name);
      if (serializedInput != null) {
        createSubOrchestrationActionBuilder.setInput(StringValue.of(serializedInput));
      }

      if (instanceId == null) {
        instanceId = this.newUuid().toString();
      }
      createSubOrchestrationActionBuilder.setInstanceId(instanceId);

      // Set history propagation scope if specified
      if (options != null && options.hasHistoryPropagationScope()) {
        createSubOrchestrationActionBuilder.setHistoryPropagationScope(
            options.getHistoryPropagationScope().toProto());
      }
      if (options != null && options.hasPriority()) {
        createSubOrchestrationActionBuilder.setPriority(options.getPriority().toProto());
      }

      TaskFactory<V> taskFactory = () -> {
        int id = this.sequenceNumber++;
        OrchestratorActions.WorkflowAction.Builder actionBuilder = OrchestratorActions.WorkflowAction
            .newBuilder()
            .setId(id)
            .setCreateChildWorkflow(createSubOrchestrationActionBuilder);

        // Set router on the OrchestratorAction for cross-app routing
        if (hasSourceAppId()) {
          Orchestration.TaskRouter.Builder actionRouterBuilder = Orchestration.TaskRouter.newBuilder()
              .setSourceAppID(this.appId);
          if (hasTargetAppId(options)) {
            actionRouterBuilder.setTargetAppID(options.getAppId());
            this.logger.fine(() -> String.format(
                "cross app sub-orchestration routing detected: source=%s, target=%s",
                this.appId, options.getAppId()));
          }
          actionBuilder.setRouter(actionRouterBuilder.build());
        }

        this.pendingActions.put(id, actionBuilder.build());

        if (!this.isReplaying) {
          this.logger.fine(() -> String.format(
              "%s: calling sub-orchestration '%s' (#%d) with serialized input: %s",
              this.instanceId,
              name,
              id,
              serializedInput != null ? serializedInput : "(null)"));
        }

        CompletableTask<V> task = new CompletableTask<>();
        TaskRecord<V> record = new TaskRecord<>(task, name, returnType);
        this.openTasks.put(id, record);
        return task;
      };

      // First-child rule: capture the instance ID of the first scheduled child and
      // reuse it on every retry-delay timer produced by this call.
      final String firstChildInstanceId = instanceId;
      Consumer<OrchestratorActions.CreateTimerAction.Builder> retryTimerOriginSetter = b -> b.setChildWorkflowRetry(
          HistoryEvents.TimerOriginChildWorkflowRetry.newBuilder()
              .setInstanceId(firstChildInstanceId).build());

      return this.createAppropriateTask(taskFactory, options, retryTimerOriginSetter);
    }

    @Override
    public String scheduleNewDetachedWorkflow(
        String name,
        @Nullable Object input,
        @Nullable String instanceId,
        @Nullable Instant startTime,
        @Nullable WorkflowTaskOptions options) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNullOrWhiteSpace(name, "name");

      if (input instanceof WorkflowTaskOptions) {
        throw new IllegalArgumentException("WorkflowTaskOptions cannot be used as an input. "
            + "Did you call the wrong method overload?");
      }
      if (instanceId != null && instanceId.isBlank()) {
        throw new IllegalArgumentException("instanceId must not be empty. Pass null to generate one.");
      }
      if (options != null
          && (options.hasRetryPolicy() || options.hasRetryHandler() || options.hasHistoryPropagationScope())) {
        throw new IllegalArgumentException("Detached workflows do not support retries or history propagation.");
      }

      if (instanceId == null) {
        instanceId = this.instanceId + "-" + this.defaultDetachedWorkflowCounter++;
      }
      // On replay this spawn already happened, so return the instance ID recorded in history instead of the
      // one computed above. They differ when this workflow was rerun, because a rerun replays under a new
      // instance ID.
      //
      // A recorded spawn whose event ID is still ahead of this call belongs to a later call: the spawn in
      // between is missing from history because its dispatch failed and is being retried, so this call is
      // still new.
      boolean replayed = this.detachedCallIndex < this.recordedDetachedEvents.size()
          && this.recordedDetachedEvents.get(this.detachedCallIndex).getEventId() <= this.sequenceNumber;
      if (replayed) {
        instanceId = this.recordedDetachedEvents.get(this.detachedCallIndex)
            .getDetachedWorkflowInstanceCreated().getInstanceId();
      }

      OrchestratorActions.CreateDetachedWorkflowAction.Builder createDetachedBuilder =
          OrchestratorActions.CreateDetachedWorkflowAction.newBuilder().setName(name).setInstanceId(instanceId);
      String serializedInput = this.dataConverter.serialize(input);
      if (serializedInput != null) {
        createDetachedBuilder.setInput(StringValue.of(serializedInput));
      }
      if (startTime != null) {
        createDetachedBuilder.setScheduledStartTimestamp(DataConverter.getTimestampFromInstant(startTime));
      }
      if (options != null && options.hasPriority()) {
        createDetachedBuilder.setPriority(options.getPriority().toProto());
      }

      int id = this.sequenceNumber++;
      OrchestratorActions.WorkflowAction.Builder actionBuilder = OrchestratorActions.WorkflowAction
          .newBuilder()
          .setId(id)
          .setCreateDetachedWorkflow(createDetachedBuilder);
      if (hasSourceAppId()) {
        Orchestration.TaskRouter.Builder actionRouterBuilder = Orchestration.TaskRouter.newBuilder()
            .setSourceAppID(this.appId);
        if (hasTargetAppId(options)) {
          actionRouterBuilder.setTargetAppID(options.getAppId());
        }
        actionBuilder.setRouter(actionRouterBuilder.build());
      }
      this.pendingActions.put(id, actionBuilder.build());
      // Advanced only once the spawn is queued, so a call that throws does not shift later calls
      // onto the wrong recorded ID.
      if (replayed) {
        this.detachedCallIndex++;
      }

      if (!this.isReplaying) {
        final String detachedInstanceId = instanceId;
        this.logger.fine(() -> String.format(
            "%s: scheduling detached workflow '%s' (#%d) with instance ID '%s'",
            this.instanceId, name, id, detachedInstanceId));
      }
      return instanceId;
    }

    private <V> Task<V> createAppropriateTask(
        TaskFactory<V> taskFactory,
        WorkflowTaskOptions options,
        Consumer<OrchestratorActions.CreateTimerAction.Builder> retryTimerOriginSetter) {
      // Retry policies and retry handlers will cause us to return a RetriableTask<V>
      if (options != null && (options.hasRetryPolicy() || options.hasRetryHandler())) {
        return new RetriableTask<V>(this, taskFactory, options.getRetryPolicy(), options.getRetryHandler(),
            retryTimerOriginSetter);
      } else {
        // Return a single vanilla task without any wrapper
        return taskFactory.create();
      }
    }

    public <V> Task<V> waitForExternalEvent(String name, Duration timeout, Class<V> dataType) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(name, "name");
      Helpers.throwIfArgumentNull(dataType, "dataType");

      int id = this.sequenceNumber++;

      CompletableTask<V> eventTask = new ExternalEventTask<>(name, id, timeout);

      // Check for a previously received event with the same name
      for (HistoryEvents.HistoryEvent e : this.unprocessedEvents) {
        HistoryEvents.EventRaisedEvent existing = e.getEventRaised();
        if (name.equalsIgnoreCase(existing.getName())) {
          String rawEventData = existing.getInput().getValue();
          V data = this.dataConverter.deserialize(rawEventData, dataType);
          eventTask.complete(data);
          this.unprocessedEvents.remove(e);
          return eventTask;
        }
      }

      boolean isInfiniteTimeout = Helpers.isInfiniteTimeout(timeout);

      // Immediately cancel the task and return if the timeout is zero.
      if (!isInfiniteTimeout && timeout.isZero()) {
        eventTask.cancel();
        return eventTask;
      }

      // Add this task to the list of tasks waiting for an external event.
      TaskRecord<V> record = new TaskRecord<>(eventTask, name, dataType);
      Queue<TaskRecord<?>> eventQueue = this.outstandingEvents.computeIfAbsent(name, k -> new LinkedList<>());
      eventQueue.add(record);

      final String eventName = name;
      Runnable onTimerFired = () -> {
        if (!eventTask.isDone()) {
          // Book-keeping - remove the task record for the canceled task
          eventQueue.removeIf(t -> t.task == eventTask);
          if (eventQueue.isEmpty()) {
            this.outstandingEvents.remove(eventName);
          }

          eventTask.cancel();
        }
      };

      if (isInfiniteTimeout) {
        // Indefinite wait: emit a synthetic "optional" CreateTimer with the sentinel
        // fireAt so the backend has a record of this instance parked on a named event.
        // This timer never fires in practice and may be dropped on replay of pre-upgrade
        // histories that lack it (see dropOptionalExternalEventTimerAt).
        this.createOptionalExternalEventTimer(name).future.thenRun(onTimerFired);
      } else {
        // Finite timeout: emit a regular timer chain annotated with ExternalEvent origin.
        // If the timer expires and the external event task hasn't yet completed, we'll cancel the task.
        Instant finalFireAt = this.currentInstant.plus(timeout);
        new TimerTask(name, finalFireAt,
            b -> b.setExternalEvent(HistoryEvents.TimerOriginExternalEvent.newBuilder()
                .setName(eventName).build())).future.thenRun(onTimerFired);
      }

      return eventTask;
    }

    private void handleTaskScheduled(HistoryEvents.HistoryEvent e) {
      int taskId = e.getEventId();

      HistoryEvents.TaskScheduledEvent taskScheduled = e.getTaskScheduled();

      // The history shows that this orchestrator created a durable task in a previous execution.
      // We can therefore remove it from the map of pending actions. If we can't find the pending
      // action, then we assume a non-deterministic code violation in the orchestrator.
      OrchestratorActions.WorkflowAction taskAction = this.pendingActions.get(taskId);
      if (taskAction == null || !taskAction.hasScheduleTask()) {
        // Tolerate histories from before WaitForExternalEvent started emitting a synthetic
        // timer for indefinite timeouts: drop the optional pending timer (if any) and retry.
        if (this.dropOptionalExternalEventTimerAt(taskId)) {
          taskAction = this.pendingActions.get(taskId);
        }
      }
      if (taskAction == null || !taskAction.hasScheduleTask()) {
        String message = String.format(
            "Non-deterministic orchestrator detected: a history event scheduling an activity task with sequence "
               + "ID %d and name '%s' was replayed but the current orchestrator implementation didn't actually "
               + "schedule this task. Was a change made to the orchestrator code after this instance "
               + "had already started running?",
            taskId,
            taskScheduled.getName());
        throw new NonDeterministicOrchestratorException(message);
      }
      this.pendingActions.remove(taskId);
    }

    @SuppressWarnings("unchecked")
    private void handleTaskCompleted(HistoryEvents.HistoryEvent e) {
      HistoryEvents.TaskCompletedEvent completedEvent = e.getTaskCompleted();
      int taskId = completedEvent.getTaskScheduledId();
      TaskRecord<?> record = this.openTasks.remove(taskId);
      if (record == null) {
        this.logger.warning("Discarding a potentially duplicate TaskCompleted event with ID = " + taskId);
        return;
      }

      String rawResult = completedEvent.getResult().getValue();

      if (!this.isReplaying) {
        // TODO: Structured logging
        // TODO: Would it make more sense to put this log in the activity executor?
        this.logger.fine(() -> String.format(
            "%s: Activity '%s' (#%d) completed with serialized output: %s",
            this.instanceId,
            record.getTaskName(),
            taskId,
            rawResult != null ? rawResult : "(null)"));

      }
      CompletableTask task = record.getTask();
      try {
        Object result = this.dataConverter.deserialize(rawResult, record.getDataType());
        task.complete(result);
      } catch (Exception ex) {
        task.completeExceptionally(ex);
      }
    }

    private void handleTaskFailed(HistoryEvents.HistoryEvent e) {
      HistoryEvents.TaskFailedEvent failedEvent = e.getTaskFailed();
      int taskId = failedEvent.getTaskScheduledId();
      TaskRecord<?> record = this.openTasks.remove(taskId);
      if (record == null) {
        // TODO: Log a warning about a potential duplicate task completion event
        return;
      }

      WorkflowFailureDetails details = new WorkflowFailureDetails(failedEvent.getFailureDetails());

      if (!this.isReplaying) {
        // TODO: Log task failure, including the number of bytes in the result
      }

      CompletableTask<?> task = record.getTask();
      TaskFailedException exception = new TaskFailedException(
          record.taskName,
          taskId,
          details);
      task.completeExceptionally(exception);
    }

    @SuppressWarnings("unchecked")
    private void handleEventRaised(HistoryEvents.HistoryEvent e) {
      HistoryEvents.EventRaisedEvent eventRaised = e.getEventRaised();
      String eventName = eventRaised.getName();

      Queue<TaskRecord<?>> outstandingEventQueue = this.outstandingEvents.get(eventName);
      if (outstandingEventQueue == null) {
        // No code is waiting for this event. Buffer it in case user-code waits for it later.
        this.unprocessedEvents.add(e);
        return;
      }

      // Signal the first waiter in the queue with this event payload.
      TaskRecord<?> matchingTaskRecord = outstandingEventQueue.remove();
      if (outstandingEventQueue.isEmpty()) {
        this.outstandingEvents.remove(eventName);
      }
      String rawResult = eventRaised.getInput().getValue();
      CompletableTask task = matchingTaskRecord.getTask();
      try {
        Object result = this.dataConverter.deserialize(
            rawResult,
            matchingTaskRecord.getDataType());
        task.complete(result);
      } catch (Exception ex) {
        task.completeExceptionally(ex);
      }
    }

    private void handleEventWhileSuspended(HistoryEvents.HistoryEvent historyEvent) {
      if (historyEvent.getEventTypeCase() != HistoryEvents.HistoryEvent.EventTypeCase.EXECUTIONSUSPENDED) {
        eventsWhileSuspended.offer(historyEvent);
      }
    }

    private void handleExecutionSuspended(HistoryEvents.HistoryEvent historyEvent) {
      this.isSuspended = true;
    }

    private void handleExecutionResumed(HistoryEvents.HistoryEvent historyEvent) {
      this.isSuspended = false;
      while (!eventsWhileSuspended.isEmpty()) {
        this.processEvent(eventsWhileSuspended.poll());
      }
    }

    public Task<Void> createTimer(Duration duration) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(duration, "duration");

      Instant finalFireAt = this.currentInstant.plus(duration);
      return createTimer("", finalFireAt);
    }

    @Override
    public Task<Void> createTimer(ZonedDateTime zonedDateTime) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(zonedDateTime, "zonedDateTime");

      Instant finalFireAt = zonedDateTime.toInstant();
      return createTimer("", finalFireAt);
    }

    public Task<Void> createTimer(String name, Duration duration) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(duration, "duration");
      Helpers.throwIfArgumentNull(name, "name");

      Instant finalFireAt = this.currentInstant.plus(duration);
      return createTimer(name, finalFireAt);
    }

    @Override
    public Task<Void> createTimer(String name, ZonedDateTime zonedDateTime) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);
      Helpers.throwIfArgumentNull(zonedDateTime, "zonedDateTime");
      Helpers.throwIfArgumentNull(name, "name");

      Instant finalFireAt = zonedDateTime.toInstant();
      return createTimer(name, finalFireAt);
    }

    private Task<Void> createTimer(String name, Instant finalFireAt) {
      return new TimerTask(name, finalFireAt, CREATE_TIMER_ORIGIN_SETTER);
    }

    // Used by RetriableTask to emit retry-delay timers with the appropriate origin
    // (ActivityRetry or ChildWorkflowRetry).
    private Task<Void> createRetryTimer(
        String name,
        Duration delay,
        Consumer<OrchestratorActions.CreateTimerAction.Builder> originSetter) {
      Instant finalFireAt = this.currentInstant.plus(delay);
      return new TimerTask(name, finalFireAt, originSetter);
    }

    // Single-action optional (indefinite) external-event timer. The sentinel fireAt
    // is recognized by the backend and by every SDK; this timer is never expected to fire.
    private CompletableTask<Void> createOptionalExternalEventTimer(String eventName) {
      int id = this.sequenceNumber++;
      OrchestratorActions.CreateTimerAction timerAction = OrchestratorActions.CreateTimerAction.newBuilder()
          .setName(eventName)
          .setFireAt(EXTERNAL_EVENT_INDEFINITE_FIRE_AT_TIMESTAMP)
          .setExternalEvent(HistoryEvents.TimerOriginExternalEvent.newBuilder().setName(eventName).build())
          .build();
      this.pendingActions.put(id, OrchestratorActions.WorkflowAction.newBuilder()
          .setId(id)
          .setCreateTimer(timerAction)
          .build());

      if (!this.isReplaying) {
        logger.finer(() -> String.format(
            "Creating optional indefinite external-event timer with id: %d, name: %s", id, eventName));
      }

      CompletableTask<Void> timerTask = new CompletableTask<>();
      TaskRecord<Void> record = new TaskRecord<>(timerTask, "(timer)", Void.class);
      this.openTasks.put(id, record);
      return timerTask;
    }

    private CompletableTask<Void> createInstantTimer(
        String name,
        int id,
        Instant fireAt,
        Consumer<OrchestratorActions.CreateTimerAction.Builder> originSetter) {
      Timestamp ts = DataConverter.getTimestampFromInstant(fireAt);
      OrchestratorActions.CreateTimerAction.Builder ctBuilder = OrchestratorActions.CreateTimerAction
          .newBuilder()
          .setName(name)
          .setFireAt(ts);
      originSetter.accept(ctBuilder);
      this.pendingActions.put(id, OrchestratorActions.WorkflowAction.newBuilder()
          .setId(id)
          .setCreateTimer(ctBuilder)
          .build());

      if (!this.isReplaying) {
        logger.finer(() -> String.format("Creating Instant Timer with id: %s, fireAt: %s ", id, fireAt));
      }

      CompletableTask<Void> timerTask = new CompletableTask<>();
      TaskRecord<Void> record = new TaskRecord<>(timerTask, "(timer)", Void.class);
      this.openTasks.put(id, record);
      return timerTask;
    }

    // Drops an optional external-event timer at sequence id {@code atId} and shifts
    // every pending action / pending task with id > atId down by one. Returns true if
    // an optional timer was removed. Lets replay tolerate pre-upgrade histories that
    // lack the synthetic timer emitted by indefinite WaitForExternalEvent calls.
    private boolean dropOptionalExternalEventTimerAt(int atId) {
      OrchestratorActions.WorkflowAction action = this.pendingActions.get(atId);
      if (!isOptionalExternalEventTimerAction(action)) {
        return false;
      }

      this.pendingActions.remove(atId);
      this.openTasks.remove(atId);

      // Shift pending actions with id > atId down by one. Rebuild the LinkedHashMap
      // so insertion order (used when emitting the actions list) stays consistent.
      LinkedHashMap<Integer, OrchestratorActions.WorkflowAction> newPending = new LinkedHashMap<>();
      for (Map.Entry<Integer, OrchestratorActions.WorkflowAction> entry : this.pendingActions.entrySet()) {
        int id = entry.getKey();
        OrchestratorActions.WorkflowAction act = entry.getValue();
        if (id > atId) {
          newPending.put(id - 1, act.toBuilder().setId(id - 1).build());
        } else {
          newPending.put(id, act);
        }
      }
      this.pendingActions.clear();
      this.pendingActions.putAll(newPending);

      // Shift open tasks similarly (HashMap, order irrelevant).
      List<Integer> taskIds = new ArrayList<>();
      for (Integer id : this.openTasks.keySet()) {
        if (id > atId) {
          taskIds.add(id);
        }
      }
      Collections.sort(taskIds);
      for (Integer id : taskIds) {
        TaskRecord<?> t = this.openTasks.remove(id);
        this.openTasks.put(id - 1, t);
      }

      this.sequenceNumber--;
      return true;
    }

    private void handleTimerCreated(HistoryEvents.HistoryEvent e) {
      int timerEventId = e.getEventId();
      if (timerEventId == -100) {
        // Infrastructure timer used by the dispatcher to break transactions into multiple batches
        return;
      }

      HistoryEvents.TimerCreatedEvent timerCreatedEvent = e.getTimerCreated();

      // Asymmetric case: pending action is an optional external-event timer but the
      // incoming TimerCreated is something else (e.g. pre-patch code emitted a normal
      // CreateTimer at this slot). Drop the optional timer and shift so the match
      // succeeds on retry. If both sides are optional, fall through to normal matching.
      OrchestratorActions.WorkflowAction pending = this.pendingActions.get(timerEventId);
      if (pending != null
          && isOptionalExternalEventTimerAction(pending)
          && !isOptionalExternalEventTimerCreatedEvent(timerCreatedEvent)) {
        this.dropOptionalExternalEventTimerAt(timerEventId);
      }

      // The history shows that this orchestrator created a durable timer in a previous execution.
      // We can therefore remove it from the map of pending actions. If we can't find the pending
      // action, then we assume a non-deterministic code violation in the orchestrator.
      OrchestratorActions.WorkflowAction timerAction = this.pendingActions.remove(timerEventId);
      if (timerAction == null || !timerAction.hasCreateTimer()) {
        String message = String.format(
            "Non-deterministic orchestrator detected: a history event creating a timer with ID %d and "
               + "fire-at time %s was replayed but the current orchestrator implementation didn't actually create "
               + "this timer. Was a change made to the orchestrator code after this instance "
               + "had already started running?",
            timerEventId,
            DataConverter.getInstantFromTimestamp(timerCreatedEvent.getFireAt()));
        throw new NonDeterministicOrchestratorException(message);
      }
    }

    public void handleTimerFired(HistoryEvents.HistoryEvent e) {
      HistoryEvents.TimerFiredEvent timerFiredEvent = e.getTimerFired();
      int timerEventId = timerFiredEvent.getTimerId();
      TaskRecord<?> record = this.openTasks.remove(timerEventId);
      if (record == null) {
        // TODO: Log a warning about a potential duplicate timer fired event
        return;
      }

      if (!this.isReplaying) {
        this.logger.finer(() ->
            String.format("Firing timer by completing task: %s expected fire at time: %s", timerEventId,
                Instant.ofEpochSecond(timerFiredEvent.getFireAt().getSeconds(),
                    timerFiredEvent.getFireAt().getNanos())));
      }

      CompletableTask<?> task = record.getTask();
      task.complete(null);
    }

    private void handleSubOrchestrationCreated(HistoryEvents.HistoryEvent e) {
      int taskId = e.getEventId();
      HistoryEvents.ChildWorkflowInstanceCreatedEvent subOrchestrationInstanceCreated =
          e.getChildWorkflowInstanceCreated();
      OrchestratorActions.WorkflowAction taskAction = this.pendingActions.get(taskId);
      if (taskAction == null || !taskAction.hasCreateChildWorkflow()) {
        // Tolerate pre-upgrade histories that lack a synthetic optional timer emitted
        // by indefinite WaitForExternalEvent calls.
        if (this.dropOptionalExternalEventTimerAt(taskId)) {
          taskAction = this.pendingActions.get(taskId);
        }
      }
      if (taskAction == null || !taskAction.hasCreateChildWorkflow()) {
        String message = String.format(
            "Non-deterministic orchestrator detected: a history event scheduling an sub-orchestration task "
               + "with sequence ID %d and name '%s' was replayed but the current orchestrator implementation didn't "
               + "actually schedule this task. Was a change made to the orchestrator code after this instance had "
               + "already started running?",
            taskId,
            subOrchestrationInstanceCreated.getName());
        throw new NonDeterministicOrchestratorException(message);
      }
      this.pendingActions.remove(taskId);
    }

    private void handleDetachedWorkflowCreated(HistoryEvents.HistoryEvent e) {
      int taskId = e.getEventId();
      // A second event for an event ID that already matched is a duplicate, see the constructor.
      if (this.retiredDetachedEventIds.contains(taskId)) {
        return;
      }
      String recordedInstanceId = e.getDetachedWorkflowInstanceCreated().getInstanceId();
      // Empty in histories written before the name was recorded.
      String recordedName = e.getDetachedWorkflowInstanceCreated().getName();
      OrchestratorActions.WorkflowAction taskAction = this.pendingActions.get(taskId);
      if (taskAction == null || !taskAction.hasCreateDetachedWorkflow()) {
        // Tolerate pre-upgrade histories that lack a synthetic optional timer emitted
        // by indefinite WaitForExternalEvent calls.
        if (this.dropOptionalExternalEventTimerAt(taskId)) {
          taskAction = this.pendingActions.get(taskId);
        }
      }
      boolean scheduled = taskAction != null && taskAction.hasCreateDetachedWorkflow();
      // On replay the instance ID always matches, because the call returned the recorded one. The name is
      // what still tells a changed call apart.
      if (scheduled
          && taskAction.getCreateDetachedWorkflow().getInstanceId().equals(recordedInstanceId)
          && (recordedName.isEmpty() || taskAction.getCreateDetachedWorkflow().getName().equals(recordedName))) {
        this.pendingActions.remove(taskId);
        this.retiredDetachedEventIds.add(taskId);
        return;
      }

      if (scheduled) {
        // History contradicts this spawn, so it must not be sent.
        this.pendingActions.remove(taskId);
      }
      this.detachedReplayFailure = new NonDeterministicOrchestratorException(String.format(
          "Non-deterministic orchestrator detected: a history event scheduling a detached workflow with "
              + "sequence ID %d, name '%s' and instance ID '%s' was replayed but the current orchestrator "
              + "implementation %s. "
              + "Was a change made to the orchestrator code after this instance had already started running?",
          taskId,
          recordedName,
          recordedInstanceId,
          scheduled
              ? "scheduled workflow '" + taskAction.getCreateDetachedWorkflow().getName() + "' with instance ID '"
                  + taskAction.getCreateDetachedWorkflow().getInstanceId() + "' instead"
              : "didn't actually schedule this detached workflow"));
      throw this.detachedReplayFailure;
    }

    private void handleSubOrchestrationCompleted(HistoryEvents.HistoryEvent e) {
      HistoryEvents.ChildWorkflowInstanceCompletedEvent subOrchestrationInstanceCompletedEvent =
          e.getChildWorkflowInstanceCompleted();
      int taskId = subOrchestrationInstanceCompletedEvent.getTaskScheduledId();
      TaskRecord<?> record = this.openTasks.remove(taskId);
      if (record == null) {
        this.logger.warning("Discarding a potentially duplicate SubOrchestrationInstanceCompleted "
            + "event with ID = " + taskId);
        return;
      }
      String rawResult = subOrchestrationInstanceCompletedEvent.getResult().getValue();

      if (!this.isReplaying) {
        // TODO: Structured logging
        // TODO: Would it make more sense to put this log in the activity executor?
        this.logger.fine(() -> String.format(
            "%s: Sub-orchestrator '%s' (#%d) completed with serialized output: %s",
            this.instanceId,
            record.getTaskName(),
            taskId,
            rawResult != null ? rawResult : "(null)"));

      }
      CompletableTask task = record.getTask();
      try {
        Object result = this.dataConverter.deserialize(rawResult, record.getDataType());
        task.complete(result);
      } catch (Exception ex) {
        task.completeExceptionally(ex);
      }
    }

    private void handleSubOrchestrationFailed(HistoryEvents.HistoryEvent e) {
      HistoryEvents.ChildWorkflowInstanceFailedEvent subOrchestrationInstanceFailedEvent =
          e.getChildWorkflowInstanceFailed();
      int taskId = subOrchestrationInstanceFailedEvent.getTaskScheduledId();
      TaskRecord<?> record = this.openTasks.remove(taskId);
      if (record == null) {
        // TODO: Log a warning about a potential duplicate task completion event
        return;
      }

      WorkflowFailureDetails details =
          new WorkflowFailureDetails(subOrchestrationInstanceFailedEvent.getFailureDetails());

      if (!this.isReplaying) {
        // TODO: Log task failure, including the number of bytes in the result
      }

      CompletableTask<?> task = record.getTask();
      TaskFailedException exception = new TaskFailedException(
          record.taskName,
          taskId,
          details);
      task.completeExceptionally(exception);
    }

    private void handleExecutionTerminated(HistoryEvents.HistoryEvent e) {
      HistoryEvents.ExecutionTerminatedEvent executionTerminatedEvent = e.getExecutionTerminated();
      this.completeInternal(executionTerminatedEvent.getInput().getValue(), null,
          Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_TERMINATED);
    }

    @Override
    public void complete(Object output) {
      if (this.continuedAsNew) {
        this.completeInternal(this.continuedAsNewInput,
            Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_CONTINUED_AS_NEW);
      } else {
        this.completeInternal(output, Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_COMPLETED);
      }
    }

    public void fail(WorkflowFailureDetails failureDetails) {
      // TODO: How does a parent orchestration use the output to construct an exception?
      this.completeInternal(null, failureDetails,
          Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED);
    }

    private void completeInternal(Object output, Orchestration.OrchestrationStatus runtimeStatus) {
      String resultAsJson = TaskOrchestrationExecutor.this.dataConverter.serialize(output);
      this.completeInternal(resultAsJson, null, runtimeStatus);
    }

    private void completeInternal(
        @Nullable String rawOutput,
        @Nullable WorkflowFailureDetails failureDetails,
        Orchestration.OrchestrationStatus runtimeStatus) {
      Helpers.throwIfOrchestratorComplete(this.isComplete);


      OrchestratorActions.CompleteWorkflowAction.Builder builder = OrchestratorActions.CompleteWorkflowAction
          .newBuilder();
      builder.setWorkflowStatus(runtimeStatus);

      if (rawOutput != null) {
        builder.setResult(StringValue.of(rawOutput));
      }

      if (failureDetails != null) {
        builder.setFailureDetails(failureDetails.toProto());
      }

      if (this.continuedAsNew && this.preserveUnprocessedEvents) {
        addCarryoverEvents(builder);
      }

      if (!this.isReplaying) {
        // TODO: Log completion, including the number of bytes in the output
      }

      int id = this.sequenceNumber++;
      OrchestratorActions.WorkflowAction.Builder actionBuilder = OrchestratorActions.WorkflowAction
          .newBuilder()
          .setId(id)
          .setCompleteWorkflow(builder.build());

      // Add router to completion action for cross-app routing back to parent
      if (hasSourceAppId()) {
        actionBuilder.setRouter(
            Orchestration.TaskRouter.newBuilder()
                .setSourceAppID(this.appId)
                .build());
      }

      this.pendingActions.put(id, actionBuilder.build());
      this.isComplete = true;
    }

    private void addCarryoverEvents(OrchestratorActions.CompleteWorkflowAction.Builder builder) {
      // Add historyEvent in the unprocessedEvents buffer
      // Add historyEvent in the new event list that haven't been added to the buffer.
      // We don't check the event in the pass event list to avoid duplicated events.
      Set<HistoryEvents.HistoryEvent> externalEvents = new HashSet<>(this.unprocessedEvents);
      List<HistoryEvents.HistoryEvent> newEvents = this.historyEventPlayer.getNewEvents();
      int currentHistoryIndex = this.historyEventPlayer.getCurrentHistoryIndex();

      // Only add events that haven't been processed to the carryOverEvents
      // currentHistoryIndex will point to the first unprocessed event
      for (int i = currentHistoryIndex; i < newEvents.size(); i++) {
        HistoryEvents.HistoryEvent historyEvent = newEvents.get(i);
        if (historyEvent.getEventTypeCase() == HistoryEvents.HistoryEvent.EventTypeCase.EVENTRAISED) {
          externalEvents.add(historyEvent);
        }
      }

      externalEvents.forEach(builder::addCarryoverEvents);
    }

    private boolean waitingForEvents() {
      return this.outstandingEvents.size() > 0;
    }

    /**
     * Returns true when every remaining pending action is a CreateTimer
     * guarding an external-event wait. With no event waiters outstanding,
     * such timers are obsolete and must not block implicit completion.
     */
    private boolean pendingActionsOnlyObsoleteEventTimers() {
      for (OrchestratorActions.WorkflowAction action : this.pendingActions.values()) {
        // A detached workflow is fire-and-forget: nothing comes back for it, so it must not keep
        // the workflow from completing.
        if (action.hasCreateDetachedWorkflow()) {
          continue;
        }
        if (!action.hasCreateTimer() || !action.getCreateTimer().hasExternalEvent()) {
          return false;
        }
      }
      return true;
    }

    private boolean processNextEvent() {
      return this.historyEventPlayer.moveNext();
    }

    private void processEvent(HistoryEvents.HistoryEvent e) {
      boolean overrideSuspension = e.getEventTypeCase()
          == HistoryEvents.HistoryEvent.EventTypeCase.EXECUTIONRESUMED
          || e.getEventTypeCase() == HistoryEvents.HistoryEvent.EventTypeCase.EXECUTIONTERMINATED;
      if (this.isSuspended && !overrideSuspension) {
        this.handleEventWhileSuspended(e);
      } else {
        this.logger.fine(() -> this.instanceId + ": Processing event: " + e.getEventTypeCase());
        switch (e.getEventTypeCase()) {
          case WORKFLOWSTARTED:
            Instant instant = DataConverter.getInstantFromTimestamp(e.getTimestamp());
            this.setCurrentInstant(instant);

            if (StringUtils.isNotEmpty(e.getWorkflowStarted().getVersion().getName())) {
              this.orchestratorVersionName = e.getWorkflowStarted().getVersion().getName();
            }
            for (var patch : e.getWorkflowStarted().getVersion().getPatchesList()) {
              this.historyPatches.put(patch, true);
            }

            this.logger.fine(() -> this.instanceId + ": Workflow orchestrator started");
            break;
          case WORKFLOWCOMPLETED:
            // No action needed
            this.logger.fine(() -> this.instanceId + ": Workflow orchestrator completed");
            break;
          case EXECUTIONSTARTED:
            HistoryEvents.ExecutionStartedEvent executionStarted = e.getExecutionStarted();
            this.setName(executionStarted.getName());
            this.setInput(executionStarted.getInput().getValue());
            this.setInstanceId(executionStarted.getWorkflowInstance().getInstanceId());
            this.logger.fine(() -> this.instanceId + ": Workflow execution started");
            // For cross-app suborchestrations, if the router has a target, use that as our appID
            // since that's where we're actually executing
            if (e.hasRouter()) {
              Orchestration.TaskRouter router = e.getRouter();
              if (router.hasTargetAppID()) {
                this.setAppId(router.getTargetAppID());
              } else {
                this.setAppId(router.getSourceAppID());
              }
            }

            var versionName = "";
            if (!StringUtils.isEmpty(this.orchestratorVersionName)) {
              versionName = this.orchestratorVersionName;
            }

            // Create and invoke the workflow orchestrator
            TaskOrchestrationFactory factory = TaskOrchestrationExecutor.this.orchestrationFactories
                .getOrchestrationFactory(executionStarted.getName(), versionName);

            if (factory == null) {
              // Try getting the default orchestrator
              factory = TaskOrchestrationExecutor.this.orchestrationFactories
                  .getOrchestrationFactory("*");
            }
            // TODO: Throw if the factory is null (orchestration by that name doesn't exist)
            if (factory == null) {
              throw new IllegalStateException("No factory found for orchestrator: " + executionStarted.getName());
            }

            this.versionName = factory.getVersionName();

            TaskOrchestration orchestrator = factory.create();
            orchestrator.run(this);
            break;
          case EXECUTIONCOMPLETED:
            this.logger.fine(() -> this.instanceId + ": Workflow execution completed");
            break;
          case EXECUTIONTERMINATED:
            this.handleExecutionTerminated(e);
            break;
          case EXECUTIONSTALLED:
            this.logger.fine(() -> this.instanceId + ": Workflow execution stalled");
            break;
          case TASKSCHEDULED:
            this.handleTaskScheduled(e);
            break;
          case TASKCOMPLETED:
            this.handleTaskCompleted(e);
            break;
          case TASKFAILED:
            this.handleTaskFailed(e);
            break;
          case TIMERCREATED:
            this.handleTimerCreated(e);
            break;
          case TIMERFIRED:
            this.handleTimerFired(e);
            break;
          case CHILDWORKFLOWINSTANCECREATED:
            this.handleSubOrchestrationCreated(e);
            break;
          case CHILDWORKFLOWINSTANCECOMPLETED:
            this.handleSubOrchestrationCompleted(e);
            break;
          case DETACHEDWORKFLOWINSTANCECREATED:
            this.handleDetachedWorkflowCreated(e);
            break;
          case CHILDWORKFLOWINSTANCEFAILED:
            this.handleSubOrchestrationFailed(e);
            break;
          case EVENTRAISED:
            this.handleEventRaised(e);
            break;
          case EXECUTIONSUSPENDED:
            this.handleExecutionSuspended(e);
            break;
          case EXECUTIONRESUMED:
            this.handleExecutionResumed(e);
            break;
          default:
            throw new IllegalStateException("Don't know how to handle history type " + e.getEventTypeCase());
        }
      }
    }

    public void setVersionNotRegistered() {
      this.pendingActions.clear();

      OrchestratorActions.CompleteWorkflowAction.Builder builder = OrchestratorActions.CompleteWorkflowAction
          .newBuilder();
      builder.setWorkflowStatus(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_STALLED);

      int id = this.sequenceNumber++;
      OrchestratorActions.WorkflowAction action = OrchestratorActions.WorkflowAction.newBuilder()
          .setId(id)
          .setCompleteWorkflow(builder.build())
          .build();
      this.pendingActions.put(id, action);

    }

    private class TaskRecord<V> {
      private final CompletableTask<V> task;
      private final String taskName;
      private final Class<V> dataType;

      public TaskRecord(CompletableTask<V> task, String taskName, Class<V> dataType) {
        this.task = task;
        this.taskName = taskName;
        this.dataType = dataType;
      }

      public CompletableTask<V> getTask() {
        return this.task;
      }

      public String getTaskName() {
        return this.taskName;
      }

      public Class<V> getDataType() {
        return this.dataType;
      }
    }

    private class OrchestrationHistoryIterator {
      private final List<HistoryEvents.HistoryEvent> pastEvents;
      private final List<HistoryEvents.HistoryEvent> newEvents;

      private List<HistoryEvents.HistoryEvent> currentHistoryList;
      private int currentHistoryIndex;

      public OrchestrationHistoryIterator(List<HistoryEvents.HistoryEvent> pastEvents,
                                          List<HistoryEvents.HistoryEvent> newEvents) {
        this.pastEvents = pastEvents;
        this.newEvents = newEvents;
        this.currentHistoryList = pastEvents;
      }

      public boolean moveNext() {
        if (this.currentHistoryList == pastEvents && this.currentHistoryIndex >= pastEvents.size()) {
          // Move forward to the next list
          this.currentHistoryList = this.newEvents;
          this.currentHistoryIndex = 0;

          ContextImplTask.this.setDoneReplaying();
        }

        if (this.currentHistoryList == this.newEvents && this.currentHistoryIndex >= this.newEvents.size()) {
          // We're done enumerating the history
          return false;
        }

        // Process the next event in the history
        HistoryEvents.HistoryEvent next = this.currentHistoryList.get(this.currentHistoryIndex++);
        ContextImplTask.this.processEvent(next);
        return true;
      }

      List<HistoryEvents.HistoryEvent> getNewEvents() {
        return this.newEvents;
      }

      int getCurrentHistoryIndex() {
        return this.currentHistoryIndex;
      }
    }

    private class TimerTask extends CompletableTask<Void> {
      private Instant finalFireAt;
      private final Consumer<OrchestratorActions.CreateTimerAction.Builder> originSetter;
      CompletableTask<Void> task;

      public TimerTask(
          String name,
          Instant finalFireAt,
          Consumer<OrchestratorActions.CreateTimerAction.Builder> originSetter) {
        super();
        this.originSetter = originSetter;
        CompletableTask<Void> firstTimer = createTimerTask(name, finalFireAt);
        CompletableFuture<Void> timerChain = createTimerChain(name, finalFireAt, firstTimer.future);
        this.task = new CompletableTask<>(timerChain);
        this.finalFireAt = finalFireAt;
      }

      // For a short timer (less than maximumTimerInterval), once the currentFuture completes,
      // we must have reached finalFireAt, so we return and no more sub-timers are created. For a long timer
      // (more than maximumTimerInterval), once a given currentFuture completes, we check if we have not yet
      // reached finalFireAt. If that is the case, we create a new sub-timer task and make a recursive call on
      // that new sub-timer task so that once it completes, another sub-timer task is created
      // if necessary. Otherwise, we return and no more sub-timers are created.
      private CompletableFuture<Void> createTimerChain(String name, Instant finalFireAt,
                                                       CompletableFuture<Void> currentFuture) {
        return currentFuture.thenRun(() -> {
          Instant currentInstsanceMinusNanos = currentInstant.minusNanos(currentInstant.getNano());
          Instant finalFireAtMinusNanos = finalFireAt.minusNanos(finalFireAt.getNano());
          if (currentInstsanceMinusNanos.compareTo(finalFireAtMinusNanos) >= 0) {
            return;
          }
          Task<Void> nextTimer = createTimerTask(name + "-next", finalFireAt);
          createTimerChain(name, finalFireAt, nextTimer.future);
        });
      }

      private CompletableTask<Void> createTimerTask(String name, Instant finalFireAt) {
        CompletableTask<Void> nextTimer;
        Duration remainingTime = Duration.between(currentInstant, finalFireAt);
        if (remainingTime.compareTo(maximumTimerInterval) > 0) {
          Instant nextFireAt = currentInstant.plus(maximumTimerInterval);
          nextTimer = createInstantTimer(name, sequenceNumber++, nextFireAt, this.originSetter);
        } else {
          nextTimer = createInstantTimer(name, sequenceNumber++, finalFireAt, this.originSetter);
        }
        nextTimer.setParentTask(this);
        return nextTimer;
      }

      private void handleSubTimerSuccess() {
        // check if it is the last timer
        Instant currentInstantMinusNanos = currentInstant.minusNanos(currentInstant.getNano());
        Instant finalFireAtMinusNanos = finalFireAt.minusNanos(finalFireAt.getNano());
        if (currentInstantMinusNanos.compareTo(finalFireAtMinusNanos) >= 0) {
          this.complete(null);
        }
      }

      @Override
      public Void await() {
        return this.task.await();
      }

    }

    private class ExternalEventTask<V> extends CompletableTask<V> {
      private final String eventName;
      private final Duration timeout;
      private final int taskId;

      public ExternalEventTask(String eventName, int taskId, Duration timeout) {
        this.eventName = eventName;
        this.taskId = taskId;
        this.timeout = timeout;
      }

      // TODO: Shouldn't this be throws TaskCanceledException?
      @Override
      protected void handleException(Throwable e) {
        // Cancellation is caused by user-specified timeouts
        if (e instanceof CancellationException) {
          String message = String.format(
              "Timeout of %s expired while waiting for an event named '%s' (ID = %d).",
              this.timeout,
              this.eventName,
              this.taskId);
          throw new TaskCanceledException(message, this.eventName, this.taskId);
        }

        super.handleException(e);
      }
    }

    // Task implementation that implements a retry policy
    private class RetriableTask<V> extends CompletableTask<V> {
      private final WorkflowTaskRetryPolicy policy;
      private final WorkflowTaskRetryHandler handler;
      private final WorkflowContext context;
      private final Instant firstAttempt;
      private final TaskFactory<V> taskFactory;
      private final Consumer<OrchestratorActions.CreateTimerAction.Builder> retryTimerOriginSetter;

      private WorkflowFailureDetails lastFailure;
      private Duration totalRetryTime;
      private Instant startTime;
      private int attemptNumber;
      private Task<V> childTask;

      public RetriableTask(
          WorkflowContext context,
          TaskFactory<V> taskFactory,
          WorkflowTaskRetryPolicy policy,
          WorkflowTaskRetryHandler handler,
          Consumer<OrchestratorActions.CreateTimerAction.Builder> retryTimerOriginSetter) {
        this.context = context;
        this.taskFactory = taskFactory;
        this.policy = policy;
        this.handler = handler;
        this.retryTimerOriginSetter = retryTimerOriginSetter;
        this.firstAttempt = context.getCurrentInstant();
        this.totalRetryTime = Duration.ZERO;
        this.createChildTask(taskFactory);
      }

      // Every RetriableTask will have a CompletableTask as a child task.
      private void createChildTask(TaskFactory<V> taskFactory) {
        CompletableTask<V> childTask = (CompletableTask<V>) taskFactory.create();
        this.setChildTask(childTask);
        childTask.setParentTask(this);
      }

      public void setChildTask(Task<V> childTask) {
        this.childTask = childTask;
      }

      public Task<V> getChildTask() {
        return this.childTask;
      }

      void handleChildSuccess(V result) {
        this.complete(result);
      }

      void handleChildException(Throwable ex) {
        tryRetry((TaskFailedException) ex);
      }

      void init() {
        this.startTime = this.startTime == null ? this.context.getCurrentInstant() : this.startTime;
        this.attemptNumber++;
      }

      public void tryRetry(TaskFailedException ex) {
        this.lastFailure = ex.getErrorDetails();
        if (!this.shouldRetry()) {
          this.completeExceptionally(ex);
          return;
        }

        // Overflow/runaway retry protection
        if (this.attemptNumber == Integer.MAX_VALUE) {
          this.completeExceptionally(ex);
          return;
        }

        Duration delay = this.getNextDelay();
        if (!delay.isZero() && !delay.isNegative()) {
          // Use a durable timer to create the delay between retries, annotated with
          // the appropriate retry origin (ActivityRetry or ChildWorkflowRetry).
          ContextImplTask.this.createRetryTimer(getName() + "-retry", delay,
              this.retryTimerOriginSetter).await();
        }

        this.totalRetryTime = Duration.between(this.startTime, this.context.getCurrentInstant());
        this.createChildTask(this.taskFactory);
        this.await();
      }

      @Override
      public V await() {
        this.init();
        // when awaiting the first child task, we will continue iterating over the history until a result is found
        // for that task. If the result is an exception, the child task will invoke "handleChildException" on this
        // object, which awaits a timer, *re-sets the current child task to correspond to a retry of this task*,
        // and then awaits that child.
        // This logic continues until either the operation succeeds, or are our retry quota is met.
        // At that point, we break the `await()` on the child task.
        // Therefore, once we return from the following `await`,
        // we just need to await again on the *current* child task to obtain the result of this task
        try {
          this.getChildTask().await();
        } catch (OrchestratorBlockedException ex) {
          throw ex;
        } catch (NonDeterministicOrchestratorException ex) {
          if (ContextImplTask.this.detachedReplayFailure != null) {
            throw ex;
          }
        } catch (Exception ignored) {
          // ignore the exception from previous child tasks.
          // Only needs to return result from the last child task, which is on next line.
        }
        // Always return the last child task result.
        return this.getChildTask().await();
      }

      private boolean shouldRetry() {
        if (this.lastFailure.isNonRetriable()) {
          logger.warning("Not performing any retries because the error is non retriable");

          return false;
        }

        if (this.policy == null && this.handler == null) {
          // We should never get here, but if we do, returning false is the natural behavior.
          return false;
        }

        WorkflowTaskRetryContext retryContext = new WorkflowTaskRetryContext(
            this.context,
            this.attemptNumber,
            this.lastFailure,
            this.totalRetryTime);

        // These must default to true if not provided, so it is possible to use only one of them at a time
        boolean shouldRetryBasedOnPolicy = this.policy != null ? this.shouldRetryBasedOnPolicy() : true;
        boolean shouldRetryBasedOnHandler = this.handler != null ? this.handler.handle(retryContext) : true;

        // Only log when not replaying, so only the current attempt is logged and not all previous attempts.
        if (!this.context.isReplaying()) {
          if (this.policy != null) {
            logger.fine(() -> String.format("shouldRetryBasedOnPolicy: %s", shouldRetryBasedOnPolicy));
          }

          if (this.handler != null) {
            logger.fine(() -> String.format("shouldRetryBasedOnHandler: %s", shouldRetryBasedOnHandler));
          }
        }

        return shouldRetryBasedOnPolicy && shouldRetryBasedOnHandler;
      }

      private boolean shouldRetryBasedOnPolicy() {
        // Only log when not replaying, so only the current attempt is logged and not all previous attempts.
        if (!this.context.isReplaying()) {
          logger.fine(() -> String.format("Retry Policy: %d retries out of total %d performed ", this.attemptNumber,
              this.policy.getMaxNumberOfAttempts()));
        }

        if (this.attemptNumber >= this.policy.getMaxNumberOfAttempts()) {
          // Max number of attempts exceeded
          return false;
        }

        // Duration.ZERO is interpreted as no maximum timeout
        Duration retryTimeout = this.policy.getRetryTimeout();
        if (retryTimeout.compareTo(Duration.ZERO) > 0) {
          Instant retryExpiration = this.firstAttempt.plus(retryTimeout);
          if (this.context.getCurrentInstant().compareTo(retryExpiration) >= 0) {
            // Max retry timeout exceeded
            return false;
          }
        }

        // Keep retrying
        return true;
      }

      private Duration getNextDelay() {
        if (this.policy != null) {
          long maxDelayInMillis = this.policy.getMaxRetryInterval().toMillis();

          long nextDelayInMillis;
          try {
            nextDelayInMillis = Math.multiplyExact(
                this.policy.getFirstRetryInterval().toMillis(),
                (long) Helpers.powExact(this.policy.getBackoffCoefficient(), this.attemptNumber));
          } catch (ArithmeticException overflowException) {
            if (maxDelayInMillis > 0) {
              return this.policy.getMaxRetryInterval();
            } else {
              // If no maximum is specified, just throw
              throw new ArithmeticException("The retry policy calculation resulted in an arithmetic "
                  + "overflow and no max retry interval was configured.");
            }
          }

          // NOTE: A max delay of zero or less is interpreted to mean no max delay
          if (nextDelayInMillis > maxDelayInMillis && maxDelayInMillis > 0) {
            return this.policy.getMaxRetryInterval();
          } else {
            return Duration.ofMillis(nextDelayInMillis);
          }
        }

        // If there's no declarative retry policy defined, then the custom code retry handler
        // is responsible for implementing any delays between retry attempts.
        return Duration.ZERO;
      }
    }

    private class CompoundTask<V, U> extends CompletableTask<U> {

      List<Task<V>> subTasks;

      CompoundTask(List<Task<V>> subtasks, CompletableFuture<U> future) {
        super(future);
        this.subTasks = subtasks;
      }

      @Override
      public U await() {
        this.initSubTasks();
        return super.await();
      }

      private void initSubTasks() {
        for (Task<V> subTask : this.subTasks) {
          if (subTask instanceof RetriableTask) {
            ((RetriableTask<V>) subTask).init();
          }
        }
      }
    }

    private class CompletableTask<V> extends Task<V> {
      private Task<V> parentTask;

      public CompletableTask() {
        this(new CompletableFuture<>());
      }

      CompletableTask(CompletableFuture<V> future) {
        super(future);
      }

      public void setParentTask(Task<V> parentTask) {
        this.parentTask = parentTask;
      }

      public Task<V> getParentTask() {
        return this.parentTask;
      }

      @Override
      public V await() {
        do {
          // If the future is done, return its value right away
          if (this.future.isDone()) {
            try {
              return this.future.get();
            } catch (ExecutionException e) {
              // rethrow if it's ContinueAsNewInterruption
              if (e.getCause() instanceof ContinueAsNewInterruption) {
                throw (ContinueAsNewInterruption) e.getCause();
              }
              this.handleException(e.getCause());
            } catch (Exception e) {
              this.handleException(e);
            }
          }
        } while (processNextEvent());

        // There's no more history left to replay and the current task is still not completed. This is normal.
        // The OrchestratorBlockedException exception allows us to yield the current thread back to the executor so
        // that we can send the current set of actions back to the worker and wait for new events to come in.
        // This is *not* an exception - it's a normal part of orchestrator control flow.
        throw new OrchestratorBlockedException(
            "The orchestrator is blocked and waiting for new inputs. "
                + "This Throwable should never be caught by user code.");
      }

      private boolean processNextEvent() {
        try {
          return ContextImplTask.this.processNextEvent();
        } catch (OrchestratorBlockedException | ContinueAsNewInterruption exception) {
          throw exception;
        } catch (NonDeterministicOrchestratorException exception) {
          // A detached spawn that history contradicts must fail the workflow rather than be ignored.
          if (ContextImplTask.this.detachedReplayFailure != null) {
            throw exception;
          }
        } catch (Exception e) {
          // ignore
          //
          // We ignore the exception. Any Durable Task exceptions thrown here can be obtained when calling
          //{code#future.get()} in the implementation of 'await'. We defer to that loop to handle the exception.
          //
        }
        // Any exception happen we return true so that we will enter to the do-while block for the last time.
        return true;
      }

      @Override
      public <U> CompletableTask<U> thenApply(Function<V, U> fn) {
        CompletableFuture<U> newFuture = this.future.thenApply(fn);
        return new CompletableTask<>(newFuture);
      }

      @Override
      public Task<Void> thenAccept(Consumer<V> fn) {
        CompletableFuture<Void> newFuture = this.future.thenAccept(fn);
        return new CompletableTask<>(newFuture);
      }

      protected void handleException(Throwable e) {
        if (e instanceof TaskFailedException) {
          throw (TaskFailedException) e;
        }

        if (e instanceof CompositeTaskFailedException) {
          throw (CompositeTaskFailedException) e;
        }

        if (e instanceof DataConverter.DataConverterException) {
          throw (DataConverter.DataConverterException) e;
        }

        throw new RuntimeException("Unexpected failure in the task execution", e);
      }

      @Override
      public boolean isDone() {
        return this.future.isDone();
      }

      public boolean complete(V value) {
        Task<V> parentTask = this.getParentTask();
        boolean result = this.future.complete(value);
        if (parentTask instanceof RetriableTask) {
          // notify parent task
          ((RetriableTask<V>) parentTask).handleChildSuccess(value);
        }
        if (parentTask instanceof TimerTask) {
          // notify parent task
          ((TimerTask) parentTask).handleSubTimerSuccess();
        }
        return result;
      }

      private boolean cancel() {
        return this.future.cancel(true);
      }

      public boolean completeExceptionally(Throwable ex) {
        Task<V> parentTask = this.getParentTask();
        boolean result = this.future.completeExceptionally(ex);
        if (parentTask instanceof RetriableTask) {
          // notify parent task
          ((RetriableTask<V>) parentTask).handleChildException(ex);
        }
        return result;
      }
    }
  }

  @FunctionalInterface
  private interface TaskFactory<V> {
    Task<V> create();
  }
}
