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

import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorActions;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.internal.TaskActivityExecutor;
import io.dapr.workflows.task.internal.TaskOrchestrationExecutor;
import io.dapr.workflows.task.internal.TaskOrchestratorResult;
import io.dapr.workflows.task.internal.WorkflowHistoryCache;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactories;
import io.dapr.workflows.task.serialization.JacksonDataConverter;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The ways a work item can end without its result reaching the sidecar, other than the sidecar
 * answering with an error. Each must end in the work-item stream being dropped, so the sidecar
 * runs the work again, and never in a runner that waits with no end or gives up in silence.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class DurableRunnerReportTest {

  private static final Logger logger = Logger.getLogger(DurableRunnerReportTest.class.getName());
  private static final String INSTANCE_ID = "instance-1";

  /** A sidecar that takes every call and never answers it. */
  private static final class SilentSidecar extends TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase {
    final AtomicInteger activityReports = new AtomicInteger();
    final AtomicInteger workflowReports = new AtomicInteger();
    final AtomicInteger historyFetches = new AtomicInteger();

    @Override
    public void completeActivityTask(OrchestratorService.ActivityResponse request,
        StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
      activityReports.incrementAndGet();
    }

    @Override
    public void completeOrchestratorTask(OrchestratorService.WorkflowResponse request,
        StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
      workflowReports.incrementAndGet();
    }

    @Override
    public void getInstanceHistory(OrchestratorService.GetInstanceHistoryRequest request,
        StreamObserver<OrchestratorService.GetInstanceHistoryResponse> responseObserver) {
      historyFetches.incrementAndGet();
    }
  }

  private final SilentSidecar sidecar = new SilentSidecar();
  private final FakeClock clock = new FakeClock();
  private final AtomicInteger teardowns = new AtomicInteger();
  private Server server;
  private ManagedChannel channel;
  private TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient;

  @BeforeEach
  void setUp() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName).directExecutor().addService(sidecar).build().start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    sidecarClient = TaskHubSidecarServiceGrpc.newBlockingStub(channel);
  }

  @AfterEach
  void tearDown() throws Exception {
    channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
  }

  private static OrchestratorService.WorkItem activityWorkItem() {
    return OrchestratorService.WorkItem.newBuilder()
        .setCompletionToken("token-1")
        .setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
            .setName("DemoActivity")
            .setTaskId(7)
            .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId(INSTANCE_ID)))
        .build();
  }

  private static OrchestratorService.WorkItem workflowWorkItem(OrchestratorService.WorkflowRequest.Builder request) {
    return workflowWorkItem(request, "token-1");
  }

  private static OrchestratorService.WorkItem workflowWorkItem(
      OrchestratorService.WorkflowRequest.Builder request, String completionToken) {
    return OrchestratorService.WorkItem.newBuilder()
        .setCompletionToken(completionToken)
        .setWorkflowRequest(request
            .setInstanceId(INSTANCE_ID)
            .addNewEvents(HistoryEvents.HistoryEvent.newBuilder()
                .setEventId(-1)
                .setExecutionStarted(HistoryEvents.ExecutionStartedEvent.newBuilder()
                    .setName("DemoWorkflow")
                    .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId(INSTANCE_ID)))))
        .build();
  }

  // Nothing is registered, so the work ends in a failure result, reported like any other.
  private static TaskOrchestrationExecutor orchestrationExecutor() {
    return new TaskOrchestrationExecutor(
        new TaskOrchestrationFactories(), new JacksonDataConverter(), Duration.ofDays(3), logger, null);
  }

  @Test
  void activityReportThatHangsIsRetriedThenTheStreamIsDropped() {
    ActivityRunner runner = new ActivityRunner(
        activityWorkItem(),
        new TaskActivityExecutor(new HashMap<>(), new JacksonDataConverter(), logger),
        sidecarClient, null, teardowns::incrementAndGet, () -> false, () -> false);
    runner.rpcTimeoutMillis = 200;
    runner.retryBaseMillis = 10;
    runner.retryBudgetMillis = 2_000;

    runner.run();

    // Attempts of up to 200 ms with short waits between them, within a 2 second budget: about 8,
    // fewer when a loaded machine is slow to start the first call.
    assertTrue(sidecar.activityReports.get() >= 3, "attempts: " + sidecar.activityReports.get());
    assertEquals(1, teardowns.get());
  }

  @Test
  void workflowReportThatHangsIsRetriedThenTheStreamIsDropped() {
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        orchestrationExecutor(), sidecarClient, null, null, teardowns::incrementAndGet, () -> false, () -> false);
    runner.rpcTimeoutMillis = 200;
    runner.retryBaseMillis = 10;
    runner.retryBudgetMillis = 1_000;

    runner.run();

    // Attempts of up to 200 ms with short waits between them, within a 1 second budget.
    assertTrue(sidecar.workflowReports.get() >= 3, "attempts: " + sidecar.workflowReports.get());
    assertEquals(1, teardowns.get());
  }

  @Test
  void historyFetchThatHangsDropsTheStream() {
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()
            .setCachedHistory(OrchestratorService.CachedHistory.newBuilder().setEventCount(5))),
        orchestrationExecutor(), sidecarClient, null, new WorkflowHistoryCache(null, 0, 0),
        teardowns::incrementAndGet, () -> false, () -> false);
    runner.rpcTimeoutMillis = 200;
    runner.retryBaseMillis = 10;

    runner.run();

    assertEquals(1, sidecar.historyFetches.get());
    assertEquals(0, sidecar.workflowReports.get(), "a turn without its history is never reported");
    assertEquals(1, teardowns.get());
  }

  @Test
  void workflowTurnThatThrowsIsReportedAsAFailedWorkflow() {
    // As when a workflow sets a custom status that cannot be serialized: the same on every run,
    // so running the turn again would only repeat it, and drop every other work item's stream.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenThrow(new IllegalStateException("executor broke"));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client =
        mock(TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub.class);
    when(client.withDeadlineAfter(anyLong(), any())).thenReturn(client);
    when(client.getChannel()).thenReturn(channel);
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false);

    assertDoesNotThrow(runner::run, "a runner that threw would lose the failure in its worker thread");

    ArgumentCaptor<OrchestratorService.WorkflowResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client).completeOrchestratorTask(captor.capture());
    OrchestratorService.WorkflowResponse response = captor.getValue();
    assertEquals(INSTANCE_ID, response.getInstanceId());
    assertEquals("token-1", response.getCompletionToken());
    assertEquals(1, response.getActionsCount());
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED,
        response.getActions(0).getCompleteWorkflow().getWorkflowStatus());
    assertEquals(IllegalStateException.class.getName(),
        response.getActions(0).getCompleteWorkflow().getFailureDetails().getErrorType());
    assertEquals("executor broke",
        response.getActions(0).getCompleteWorkflow().getFailureDetails().getErrorMessage());
    assertEquals(0, teardowns.get());
  }

  @Test
  void workflowTurnThatRanOutOfMemoryRunsAgainHereAndReports() {
    // Running out of memory says nothing about the workflow: once other work has freed memory,
    // the turn may pass.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any()))
        .thenThrow(new OutOfMemoryError("heap"))
        .thenReturn(new TaskOrchestratorResult(List.of(scheduleTask()), "", null, null));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    OrchestratorRunner runner = clock.install(new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false));

    assertDoesNotThrow(runner::run);

    verify(executor, times(2)).execute(any(), any(), any());
    assertEquals(750, clock.millis(), "it runs again after the first reconnect-style wait");
    ArgumentCaptor<OrchestratorService.WorkflowResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client).completeOrchestratorTask(captor.capture());
    assertTrue(captor.getValue().getActions(0).hasScheduleTask(), "the turn of the run that passed is reported");
    assertEquals(0, teardowns.get());
  }

  @Test
  void workflowTurnThatKeepsRunningOutOfMemoryFailsTheWorkflowAfterTwoMinutesAndKeepsTheStream() {
    // Dropping the stream for it would cancel every other work item of the worker, on every run,
    // for as long as the turn runs out of memory. Failing it within seconds would fail a healthy
    // workflow while another one holds the memory.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    List<Long> runsAtMillis = new ArrayList<>();
    when(executor.execute(any(), any(), any())).thenAnswer(invocation -> {
      runsAtMillis.add(clock.millis());
      throw new OutOfMemoryError("heap");
    });
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    OrchestratorRunner runner = clock.install(new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false));

    assertDoesNotThrow(runner::run);

    // The waits of a reconnect: steps of 1, 2, 4, 8 and 16 seconds, then 30 each, at three
    // quarters of the step with this clock. The run that fails 2 minutes in is the last.
    assertEquals(List.of(0L, 750L, 2250L, 5250L, 11250L, 23250L, 45750L, 68250L, 90750L, 113250L, 135750L),
        runsAtMillis);
    ArgumentCaptor<OrchestratorService.WorkflowResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client).completeOrchestratorTask(captor.capture());
    OrchestratorActions.CompleteWorkflowAction failure = captor.getValue().getActions(0).getCompleteWorkflow();
    assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED, failure.getWorkflowStatus());
    assertEquals(OutOfMemoryError.class.getName(), failure.getFailureDetails().getErrorType());
    assertEquals(0, teardowns.get());
  }

  @Test
  void workflowTurnWaitingToRunAgainStopsWhenItsStreamCloses() {
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenThrow(new OutOfMemoryError("heap"));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    AtomicBoolean streamClosed = new AtomicBoolean();
    OrchestratorRunner runner = clock.install(new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, streamClosed::get));
    runner.sleeper = millis -> {
      clock.advanceMillis(millis);
      streamClosed.set(true);
    };

    assertDoesNotThrow(runner::run);

    verify(executor).execute(any(), any(), any());
    verify(client, never()).completeOrchestratorTask(any());
    assertEquals(0, teardowns.get(), "the sidecar runs the turn again, as for any work of a closed stream");
  }

  private static OrchestratorActions.WorkflowAction scheduleTask() {
    return OrchestratorActions.WorkflowAction.newBuilder()
        .setScheduleTask(OrchestratorActions.ScheduleTaskAction.newBuilder())
        .build();
  }

  @Test
  void workflowTurnIsNotReportedOnceItsStreamHasClosed() {
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        orchestrationExecutor(), sidecarClient, null, null, teardowns::incrementAndGet, () -> false, () -> true);

    runner.run();

    assertEquals(0, sidecar.workflowReports.get());
    assertEquals(0, teardowns.get());
  }

  /** A workflow turn whose report the sidecar answers with the given status, every time. */
  private TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub runTurnAnswered(
      String completionToken, Status status) {
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client =
        mock(TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub.class);
    when(client.withDeadlineAfter(anyLong(), any())).thenReturn(client);
    when(client.getChannel()).thenReturn(channel);
    when(client.completeOrchestratorTask(any())).thenThrow(new StatusRuntimeException(status));
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder(), completionToken),
        orchestrationExecutor(), client, null, null, teardowns::incrementAndGet, () -> false, () -> false);
    clock.install(runner);

    runner.run();
    return client;
  }

  @Test
  void workflowReportWithoutACompletionTokenIsNotRetried() {
    // A sidecar that sends no token matches a report by instance alone, so a retry of a report it
    // did take could be applied to the workflow's next turn. The turn runs again from history.
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = runTurnAnswered("", Status.UNAVAILABLE);

    verify(client).completeOrchestratorTask(any());
    assertEquals(1, teardowns.get(), "the stream is dropped at once, so the sidecar runs the turn again");
  }

  @Test
  void workflowReportWithACompletionTokenIsRetried() {
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client =
        runTurnAnswered("token-1", Status.UNAVAILABLE);

    verify(client, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeOrchestratorTask(any());
    assertEquals(1, teardowns.get());
  }

  @Test
  void workflowReportAnsweredAbortedIsNeitherRetriedNorDropsTheStream() {
    // The sidecar dispatches that turn again itself.
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = runTurnAnswered("token-1", Status.ABORTED);

    verify(client).completeOrchestratorTask(any());
    assertEquals(0, teardowns.get());
  }

  private TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub mockClient() {
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client =
        mock(TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub.class);
    when(client.withDeadlineAfter(anyLong(), any())).thenReturn(client);
    when(client.getChannel()).thenReturn(channel);
    return client;
  }

  @Test
  void historyFetchThatFailsWithoutAStatusDropsTheStreamAndDoesNotFailTheWorkflow() {
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    when(client.getInstanceHistory(any())).thenThrow(new IllegalStateException("call already closed"));
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()
            .setCachedHistory(OrchestratorService.CachedHistory.newBuilder().setEventCount(5))),
        orchestrationExecutor(), client, null, new WorkflowHistoryCache(null, 0, 0),
        teardowns::incrementAndGet, () -> false, () -> false);

    assertDoesNotThrow(runner::run);

    verify(client, never()).completeOrchestratorTask(any());
    assertEquals(1, teardowns.get());
  }

  @ParameterizedTest
  @ValueSource(classes = {ExceptionInInitializerError.class, NoClassDefFoundError.class})
  void workflowWhoseClassCannotBeLoadedIsReportedAsAFailedWorkflow(Class<? extends Error> errorType)
      throws Exception {
    // A static initializer that throws gives ExceptionInInitializerError on the first turn and
    // NoClassDefFoundError on every later one. A rerun on this worker fails the same way, and each
    // drop of the stream would cancel every other work item on it.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any()))
        .thenThrow(errorType.getDeclaredConstructor(String.class).newInstance("static init failed"));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false);

    assertDoesNotThrow(runner::run);

    ArgumentCaptor<OrchestratorService.WorkflowResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client).completeOrchestratorTask(captor.capture());
    assertEquals(errorType.getName(),
        captor.getValue().getActions(0).getCompleteWorkflow().getFailureDetails().getErrorType());
    assertEquals(0, teardowns.get());
  }

  @Test
  void workflowTurnThatDiesWithAnErrorOfItsOwnCodeIsReportedAsAFailedWorkflow() {
    // An assertion in workflow code fails the same way on every run, like an exception.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenThrow(new AssertionError("workflow assertion"));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false);

    assertDoesNotThrow(runner::run);

    ArgumentCaptor<OrchestratorService.WorkflowResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client).completeOrchestratorTask(captor.capture());
    assertEquals(AssertionError.class.getName(),
        captor.getValue().getActions(0).getCompleteWorkflow().getFailureDetails().getErrorType());
    assertEquals(0, teardowns.get());
  }

  @Test
  void turnDispatchedAgainAfterAnAbortedReportRunsCleanlyWithItsOwnToken() {
    // The sidecar answers ABORTED to a turn report and dispatches the turn again with a new
    // token. The worker still holds the instance's history from the first dispatch.
    List<HistoryEvents.HistoryEvent> history = List.of(
        HistoryEvents.HistoryEvent.newBuilder().setEventId(1).build(),
        HistoryEvents.HistoryEvent.newBuilder().setEventId(2).build());
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenReturn(new TaskOrchestratorResult(
        List.of(OrchestratorActions.WorkflowAction.newBuilder()
            .setScheduleTask(OrchestratorActions.ScheduleTaskAction.newBuilder())
            .build()),
        "", null, null));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    when(client.completeOrchestratorTask(any()))
        .thenThrow(new StatusRuntimeException(Status.ABORTED))
        .thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    WorkflowHistoryCache cache = new WorkflowHistoryCache(null, 0, 0);

    cache.noteDispatch(INSTANCE_ID, "token-1");
    new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder().addAllPastEvents(history), "token-1"),
        executor, client, null, cache, teardowns::incrementAndGet, () -> false, () -> false).run();

    verify(client).completeOrchestratorTask(any());
    assertEquals(0, teardowns.get());

    // The second dispatch comes as a delta against the history the worker kept.
    cache.noteDispatch(INSTANCE_ID, "token-2");
    new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()
            .setCachedHistory(OrchestratorService.CachedHistory.newBuilder().setEventCount(2)), "token-2"),
        executor, client, null, cache, teardowns::incrementAndGet, () -> false, () -> false).run();

    ArgumentCaptor<OrchestratorService.WorkflowResponse> reports =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client, times(2)).completeOrchestratorTask(reports.capture());
    assertEquals("token-1", reports.getAllValues().get(0).getCompletionToken());
    assertEquals("token-2", reports.getAllValues().get(1).getCompletionToken(),
        "the second dispatch reports once, with its own token; the first report is not sent again");
    verify(executor, times(2)).execute(eq(history), any(), any());
    verify(client, never()).getInstanceHistory(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  void turnOfAStreamThatClosedDoesNotWriteTheHistoryCache() {
    // The stream closes while the turn runs. The next stream starts with an empty cache, and a
    // write from the old stream's turn would be taken as the new stream's history.
    AtomicBoolean streamClosed = new AtomicBoolean();
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenAnswer(invocation -> {
      streamClosed.set(true);
      return new TaskOrchestratorResult(
          List.of(OrchestratorActions.WorkflowAction.newBuilder()
              .setScheduleTask(OrchestratorActions.ScheduleTaskAction.newBuilder())
              .build()),
          "", null, null);
    });
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    WorkflowHistoryCache cache = new WorkflowHistoryCache(null, 0, 0);
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()
            .addPastEvents(HistoryEvents.HistoryEvent.newBuilder().setEventId(1)), ""),
        executor, client, null, cache, teardowns::incrementAndGet, () -> false, streamClosed::get);

    runner.run();

    assertNull(cache.get(INSTANCE_ID));
    verify(client, never()).completeOrchestratorTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  void turnOfAnEarlierStreamDoesNotWriteOverTheHistoryCacheOfTheNext() {
    // The turn finds its stream open. Before it writes, the worker starts the next stream, and a
    // dispatch of the instance there caches its history. Without a completion token (daprd 1.17
    // and 1.18) the two dispatches look alike, and after a continue-as-new the old prefix can have
    // the length the next delta expects.
    WorkflowHistoryCache cache = new WorkflowHistoryCache(null, 0, 0);
    List<HistoryEvents.HistoryEvent> nextStreams =
        List.of(HistoryEvents.HistoryEvent.newBuilder().setEventId(2).build());
    AtomicBoolean nextStreamStarted = new AtomicBoolean();
    BooleanSupplier isStreamClosed = () -> {
      // What the worker does once the turn has looked.
      if (nextStreamStarted.compareAndSet(false, true)) {
        cache.reset();
        cache.noteDispatch(INSTANCE_ID, "");
        cache.put(INSTANCE_ID, nextStreams);
      }
      return false;
    };
    cache.noteDispatch(INSTANCE_ID, "");
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder(), ""),
        orchestrationExecutor(), mockClient(), null, cache, teardowns::incrementAndGet, () -> false, isStreamClosed);

    runner.updateHistoryCache(INSTANCE_ID,
        List.of(HistoryEvents.HistoryEvent.newBuilder().setEventId(1).build()),
        new TaskOrchestratorResult(List.of(scheduleTask()), "", null, null));

    assertTrue(nextStreamStarted.get());
    assertEquals(nextStreams, cache.get(INSTANCE_ID));
  }

  @Test
  void failedTurnInPlaceOfATooLargeOneCarriesNoVersion() {
    // The version's patch names may be what made the turn too large. Kept, they would make the
    // failure too large as well, and the turn would be run again and again instead of failing.
    TaskOrchestrationExecutor executor = mock(TaskOrchestrationExecutor.class);
    when(executor.execute(any(), any(), any())).thenReturn(new TaskOrchestratorResult(
        List.of(OrchestratorActions.WorkflowAction.newBuilder()
            .setScheduleTask(OrchestratorActions.ScheduleTaskAction.newBuilder())
            .build()),
        "", "v2", List.of("patch-1", "patch-2")));
    TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub client = mockClient();
    when(client.completeOrchestratorTask(any()))
        .thenThrow(new StatusRuntimeException(Status.RESOURCE_EXHAUSTED
            .withDescription("grpc: received message larger than max (5000000 vs. 4194304)")))
        .thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    OrchestratorRunner runner = new OrchestratorRunner(
        workflowWorkItem(OrchestratorService.WorkflowRequest.newBuilder()),
        executor, client, null, null, teardowns::incrementAndGet, () -> false, () -> false);

    runner.run();

    ArgumentCaptor<OrchestratorService.WorkflowResponse> reports =
        ArgumentCaptor.forClass(OrchestratorService.WorkflowResponse.class);
    verify(client, times(2)).completeOrchestratorTask(reports.capture());
    assertTrue(reports.getAllValues().get(0).hasVersion());
    OrchestratorService.WorkflowResponse failure = reports.getAllValues().get(1);
    assertEquals("ResultTooLarge",
        failure.getActions(0).getCompleteWorkflow().getFailureDetails().getErrorType());
    assertFalse(failure.hasVersion(), "the failure must not carry what may have made the turn too large");
    assertEquals(0, teardowns.get());
  }
}
