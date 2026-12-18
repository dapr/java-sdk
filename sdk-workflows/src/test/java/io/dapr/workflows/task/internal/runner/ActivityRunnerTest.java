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
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.internal.TaskActivityExecutor;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ActivityRunnerTest {

  private static final String INSTANCE_ID = "instance-1";
  private static final String ACTIVITY_NAME = "DemoActivity";
  private static final String COMPLETION_TOKEN = "token-1";
  private static final int TASK_ID = 7;
  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String TRACE_PARENT = "00-" + TRACE_ID + "-b7ad6b7169203331-01";

  private final FakeClock clock = new FakeClock();
  private TaskActivityExecutor executor;
  private TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub sidecarClient;

  /** The span the runner made current while the activity ran, captured from inside the activity. */
  private final AtomicReference<SpanContext> spanDuringActivity = new AtomicReference<>();

  @BeforeEach
  public void setUp() {
    executor = mock(TaskActivityExecutor.class);
    sidecarClient = mock(TaskHubSidecarServiceGrpc.TaskHubSidecarServiceBlockingStub.class);
    spanDuringActivity.set(null);

    Channel channel = mock(Channel.class);
    when(channel.authority()).thenReturn("localhost:4001");
    when(sidecarClient.getChannel()).thenReturn(channel);
    when(sidecarClient.withDeadlineAfter(anyLong(), any())).thenReturn(sidecarClient);
  }

  private static Tracer tracer() {
    return SdkTracerProvider.builder()
        .addSpanProcessor(SimpleSpanProcessor.create(SpanExporter.noop()))
        .build().get("activity-runner-test");
  }

  private static OrchestratorService.WorkItem workItem(Orchestration.TraceContext traceContext) {
    OrchestratorService.ActivityRequest.Builder activityRequest = OrchestratorService.ActivityRequest.newBuilder()
        .setName(ACTIVITY_NAME)
        .setTaskId(TASK_ID)
        .setTaskExecutionId("execution-1")
        .setInput(StringValue.of("\"the input\""))
        .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId(INSTANCE_ID));

    if (traceContext != null) {
      activityRequest.setParentTraceContext(traceContext);
    }

    return OrchestratorService.WorkItem.newBuilder()
        .setCompletionToken(COMPLETION_TOKEN)
        .setActivityRequest(activityRequest)
        .build();
  }

  private ActivityRunner runner(AtomicInteger teardowns, boolean shuttingDown, boolean streamClosed) {
    return runner(teardowns, shuttingDown, () -> streamClosed);
  }

  private ActivityRunner runner(AtomicInteger teardowns, boolean shuttingDown, BooleanSupplier streamClosed) {
    ActivityRunner runner = new ActivityRunner(workItem(null), executor, sidecarClient, null,
        teardowns::incrementAndGet, () -> shuttingDown, streamClosed);
    return clock.install(runner);
  }

  private void activityReturns(String output) throws Throwable {
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      spanDuringActivity.set(Span.current().getSpanContext());
      return output;
    });
  }

  private OrchestratorService.ActivityResponse capturedResponse() {
    ArgumentCaptor<OrchestratorService.ActivityResponse> captor =
        ArgumentCaptor.forClass(OrchestratorService.ActivityResponse.class);
    verify(sidecarClient).completeActivityTask(captor.capture());

    return captor.getValue();
  }

  @Test
  public void shouldReportTheActivityResultBackToTheSidecar() throws Throwable {
    when(executor.execute(eq(ACTIVITY_NAME), eq("\"the input\""), eq("execution-1"), eq(TASK_ID),
        any(), isNull())).thenReturn("\"the output\"");

    new ActivityRunner(workItem(null), executor, sidecarClient, null).run();

    OrchestratorService.ActivityResponse response = capturedResponse();
    assertEquals(INSTANCE_ID, response.getInstanceId());
    assertEquals(TASK_ID, response.getTaskId());
    assertEquals(COMPLETION_TOKEN, response.getCompletionToken());
    assertEquals("\"the output\"", response.getResult().getValue());
    assertFalse(response.hasFailureDetails());
  }

  @Test
  public void shouldSendNoResultWhenTheActivityReturnedNull() throws Throwable {
    activityReturns(null);

    new ActivityRunner(workItem(null), executor, sidecarClient, null).run();

    OrchestratorService.ActivityResponse response = capturedResponse();
    assertFalse(response.hasResult(), "a null activity result must not be sent as an empty string");
    assertFalse(response.hasFailureDetails());
  }

  @Test
  public void shouldReportAFailingActivityAsFailureDetails() throws Throwable {
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull()))
        .thenThrow(new IllegalStateException("activity blew up"));

    new ActivityRunner(workItem(null), executor, sidecarClient, null).run();

    OrchestratorService.ActivityResponse response = capturedResponse();
    assertTrue(response.hasFailureDetails());
    assertEquals("java.lang.IllegalStateException", response.getFailureDetails().getErrorType());
    assertEquals("activity blew up", response.getFailureDetails().getErrorMessage());
    assertTrue(response.getFailureDetails().getStackTrace().getValue().startsWith("\tat "),
        "the stack trace carries the frames, with the type reported separately as the error type");
    assertFalse(response.hasResult());
  }

  @Test
  public void shouldSwallowASidecarFailureSoTheWorkerThreadSurvives() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

    ActivityRunner runner = new ActivityRunner(workItem(null), executor, sidecarClient, null);
    clock.install(runner);

    assertDoesNotThrow(runner::run, "a runner that threw would kill its worker thread");
    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(any());
  }

  @Test
  public void shouldDropTheStreamOnceTheRetriesAreSpent() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(any());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldKeepTheStreamWhenARetryDelivers() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any()))
        .thenThrow(new StatusRuntimeException(Status.INTERNAL))
        .thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient, times(2)).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldDropAResultNobodyWaitsFor() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any()))
        .thenThrow(new StatusRuntimeException(Status.ALREADY_EXISTS));
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldRetryThenDropTheStreamWhenTheCallFailsWithoutAStatus() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new IllegalStateException("call already closed"));
    AtomicInteger teardowns = new AtomicInteger();

    ActivityRunner runner = runner(teardowns, false, false);

    assertDoesNotThrow(runner::run);
    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(any());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldReportAFailureWhoseExceptionHasNoMessage() throws Throwable {
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenThrow(new IllegalStateException());
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    OrchestratorService.ActivityResponse response = capturedResponse();
    assertTrue(response.hasFailureDetails());
    assertEquals(IllegalStateException.class.getName(), response.getFailureDetails().getErrorType());
    assertEquals("", response.getFailureDetails().getErrorMessage());
    assertEquals(0, teardowns.get());
  }

  @ParameterizedTest
  @EnumSource(value = Status.Code.class,
      names = {"UNAUTHENTICATED", "PERMISSION_DENIED", "FAILED_PRECONDITION", "UNIMPLEMENTED"})
  public void shouldRetryThenDropTheStreamOnAnErrorThatMayPass(Status.Code code) throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(code.toStatus()));
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(any());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldNotRunAnActivityWhoseStreamHasClosed() throws Throwable {
    activityReturns("\"the output\"");
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, true).run();

    verify(executor, never()).execute(any(), any(), any(), anyInt(), any(), any());
    verify(sidecarClient, never()).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldNotReportAResultOnceItsStreamHasClosed() throws Throwable {
    // The stream closes while the activity runs. The sidecar runs it again, so this run's result,
    // here a failure from being interrupted, must not be taken for the new run's.
    AtomicBoolean streamClosed = new AtomicBoolean();
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      streamClosed.set(true);
      throw new InterruptedException("cancelled");
    });
    AtomicInteger teardowns = new AtomicInteger();

    ActivityRunner runner = new ActivityRunner(
        workItem(null), executor, sidecarClient, null, teardowns::incrementAndGet, () -> false, streamClosed::get);

    assertDoesNotThrow(runner::run);
    verify(sidecarClient, never()).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldDropTheStreamWhenTheReportDiesWithAnError() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new NoClassDefFoundError("gone"));
    AtomicInteger teardowns = new AtomicInteger();

    ActivityRunner runner = runner(teardowns, false, false);

    assertDoesNotThrow(runner::run);
    verify(sidecarClient).completeActivityTask(any());
    assertEquals(1, teardowns.get(), "nothing was reported, so the sidecar must run the work again");
  }

  @Test
  public void shouldNotReportAFailureForARejectedResultOnceItsStreamHasClosed() throws Throwable {
    activityReturns("\"the output\"");
    AtomicBoolean streamClosed = new AtomicBoolean();
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      streamClosed.set(true);
      throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
    });
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, streamClosed::get).run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldNotCountAStreamThatClosedDuringARetryAsDroppedByTheWorker() throws Throwable {
    activityReturns("\"the output\"");
    AtomicBoolean streamClosed = new AtomicBoolean();
    CountDownLatch firstAttempt = new CountDownLatch(1);
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      firstAttempt.countDown();
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    });
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = runner(teardowns, false, streamClosed::get);
    runner.nanoTime = System::nanoTime;
    runner.sleeper = Thread::sleep;
    runner.retryBaseMillis = 30_000;

    // The stream closes while the runner waits to retry, and the worker cancels its work.
    Thread runnerThread = Thread.currentThread();
    Thread streamCloser = new Thread(() -> {
      try {
        firstAttempt.await();
        Thread.sleep(200);
      } catch (InterruptedException e) {
        return;
      }
      streamClosed.set(true);
      runnerThread.interrupt();
    });
    streamCloser.start();
    try {
      runner.run();
    } finally {
      Thread.interrupted();
      streamCloser.join();
    }

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(0, teardowns.get(), "the stream was already closed, and not by this worker");
  }

  @Test
  public void shouldRetryAnActivityReportAnsweredAborted() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any()))
        .thenThrow(new StatusRuntimeException(Status.ABORTED))
        .thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient, times(2)).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldNotRetryAnActivityReportWithoutACompletionToken() throws Throwable {
    // A sidecar that sends no token matches an activity's result by instance and task id alone.
    // A workflow that continues as new reuses its task ids, so a second copy of a report the
    // sidecar did take could complete the next generation's activity with this result.
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicInteger teardowns = new AtomicInteger();
    OrchestratorService.WorkItem item = workItem(null).toBuilder().clearCompletionToken().build();
    ActivityRunner runner = new ActivityRunner(
        item, executor, sidecarClient, null, teardowns::incrementAndGet, () -> false, () -> false);
    clock.install(runner);

    runner.run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(1, teardowns.get(), "the stream is dropped at once, so the sidecar runs the activity again");
  }

  @ParameterizedTest
  @CsvSource({
      "false, INVALID_ARGUMENT, 2",
      "false, RESOURCE_EXHAUSTED, 2",
      "true, INVALID_ARGUMENT, 16",
      "true, RESOURCE_EXHAUSTED, 16"})
  public void shouldRetryTheFailureOfARejectedResultOnlyWithACompletionToken(
      boolean withToken, Status.Code rejection, int expectedReports) throws Throwable {
    // The result is refused, so the activity is reported as failed instead. That failure report
    // follows the same rule as any report: one attempt without a token, the whole retry budget
    // (15 attempts) with one.
    activityReturns("\"the output\"");
    Status rejected = rejection == Status.Code.RESOURCE_EXHAUSTED
        ? Status.RESOURCE_EXHAUSTED.withDescription("grpc: received message larger than max (5000000 vs. 4194304)")
        : Status.INVALID_ARGUMENT.withDescription("bad result");
    when(sidecarClient.completeActivityTask(any()))
        .thenThrow(new StatusRuntimeException(rejected))
        .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicInteger teardowns = new AtomicInteger();
    OrchestratorService.WorkItem item = withToken
        ? workItem(null)
        : workItem(null).toBuilder().clearCompletionToken().build();
    ActivityRunner runner = new ActivityRunner(
        item, executor, sidecarClient, null, teardowns::incrementAndGet, () -> false, () -> false);
    clock.install(runner);

    runner.run();

    ArgumentCaptor<OrchestratorService.ActivityResponse> reports =
        ArgumentCaptor.forClass(OrchestratorService.ActivityResponse.class);
    verify(sidecarClient, times(expectedReports)).completeActivityTask(reports.capture());
    assertTrue(reports.getAllValues().get(0).hasResult(), "the first report carries the result");
    for (OrchestratorService.ActivityResponse failure : reports.getAllValues().subList(1, expectedReports)) {
      assertFalse(failure.hasResult());
      assertEquals(rejection == Status.Code.RESOURCE_EXHAUSTED ? "ResultTooLarge" : "ReportRejected",
          failure.getFailureDetails().getErrorType());
    }
    assertEquals(1, teardowns.get(), "the failure could not be delivered, so the sidecar runs the activity again");
  }

  @Test
  public void shouldGiveTheFailureOfARejectedResultOnlyWhatTheResultLeftOfTheBudget() throws Throwable {
    // The result fails for 17.5 seconds before the sidecar rejects it, and the failure sent in its
    // place fails from then on. The report holds the stream for one budget in all, not two.
    activityReturns("\"the output\"");
    List<Long> attemptsAtMillis = new ArrayList<>();
    AtomicInteger calls = new AtomicInteger();
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      attemptsAtMillis.add(clock.millis());
      throw new StatusRuntimeException(calls.incrementAndGet() == 7
          ? Status.INVALID_ARGUMENT.withDescription("bad result")
          : Status.UNAVAILABLE);
    });
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    // The result's attempts end with the rejection at 17.5 seconds, and the failure is sent at
    // once. Its waits start again at half a second, and stop once a wait would pass 60 seconds.
    assertEquals(List.of(0L, 500L, 1500L, 3500L, 7500L, 12500L, 17500L,
        17500L, 18000L, 19000L, 21000L, 25000L, 30000L, 35000L, 40000L, 45000L, 50000L, 55000L), attemptsAtMillis);
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldDropTheStreamWhenARejectedResultLeftNoTimeToReportItsFailure() throws Throwable {
    activityReturns("\"the output\"");
    // The only attempt hangs for 9.7 of the 10 seconds, then the result is rejected.
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      clock.advanceMillis(9_700);
      throw new StatusRuntimeException(Status.INVALID_ARGUMENT.withDescription("bad result"));
    });
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = runner(teardowns, false, false);
    runner.retryBudgetMillis = 10_000;

    runner.run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(1, teardowns.get(), "the sidecar runs the activity again, and its result is rejected sooner");
  }

  @Test
  public void shouldRetryWithGrowingWaitsForTheWholeBudgetThenDropTheStream() throws Throwable {
    activityReturns("\"the output\"");
    List<Long> attemptsAtMillis = new ArrayList<>();
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      attemptsAtMillis.add(clock.millis());
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    });
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    // Waits of 0.5, 1, 2 and 4 seconds, then 5 seconds each, until a wait would pass 60 seconds.
    assertEquals(List.of(0L, 500L, 1500L, 3500L, 7500L, 12500L, 17500L, 22500L, 27500L, 32500L,
        37500L, 42500L, 47500L, 52500L, 57500L), attemptsAtMillis);
    assertEquals(1, teardowns.get(), "once the budget is spent the sidecar must run the work again");
  }

  @Test
  public void shouldCutTheLastAttemptsDeadlineToTheTimeLeft() throws Throwable {
    activityReturns("\"the output\"");
    List<Long> deadlines = new ArrayList<>();
    when(sidecarClient.withDeadlineAfter(anyLong(), any())).thenAnswer(invocation -> {
      deadlines.add(invocation.getArgument(0));
      return sidecarClient;
    });
    // Each attempt hangs until its deadline.
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      clock.advanceMillis(deadlines.get(deadlines.size() - 1));
      throw new StatusRuntimeException(Status.DEADLINE_EXCEEDED);
    });
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    // 30s, a 0.5s wait, then the 29.5s left of the 60s budget.
    assertEquals(List.of(30_000L, 29_500L), deadlines);
    assertEquals(60_000, clock.millis());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldStopRetryingWhenTheWorkerStartsClosing() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicBoolean shuttingDown = new AtomicBoolean();
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = clock.install(new ActivityRunner(
        workItem(null), executor, sidecarClient, null, teardowns::incrementAndGet, shuttingDown::get, () -> false));
    // The worker starts closing while the runner waits before its first retry.
    runner.sleeper = millis -> {
      clock.advanceMillis(millis);
      shuttingDown.set(true);
    };

    runner.run();

    verify(sidecarClient).completeActivityTask(any());
    assertTrue(clock.millis() < 500, "the wait ends early, after " + clock.millis() + " ms");
    assertEquals(0, teardowns.get(), "the stream closes with the worker, so the sidecar reruns the work");
  }

  @Test
  public void shouldKeepTheStreamWhenARetryWithinTheBudgetDelivers() throws Throwable {
    activityReturns("\"the output\"");
    StatusRuntimeException unavailable = new StatusRuntimeException(Status.UNAVAILABLE);
    when(sidecarClient.completeActivityTask(any()))
        .thenThrow(unavailable, unavailable, unavailable, unavailable, unavailable, unavailable)
        .thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    verify(sidecarClient, times(7)).completeActivityTask(any());
    assertEquals(17_500, clock.millis(), "delivered on the attempt that starts 17.5 seconds in");
    assertEquals(0, teardowns.get());
  }

  @ParameterizedTest
  @CsvSource({
      "0.0, '375, 750, 1500, 3000, 3750'",
      "1.0, '625, 1250, 2500, 5000, 6250'"})
  public void shouldMakeEachWaitUpTo25PercentShorterOrLongerAtRandom(double random, String expected)
      throws Throwable {
    // Reports that failed together, as when a sidecar restarts, must not all retry together.
    activityReturns("\"the output\"");
    List<Long> attemptsAtMillis = new ArrayList<>();
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      attemptsAtMillis.add(clock.millis());
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    });
    ActivityRunner runner = runner(new AtomicInteger(), false, false);
    runner.random = () -> random;

    runner.run();

    List<Long> waits = new ArrayList<>();
    for (int i = 1; i <= 5; i++) {
      waits.add(attemptsAtMillis.get(i) - attemptsAtMillis.get(i - 1));
    }
    assertEquals(expected, waits.toString().replaceAll("[\\[\\]]", ""));
  }

  @Test
  public void shouldStopRetryingOnceTheStreamHasClosed() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicBoolean streamClosed = new AtomicBoolean();
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = runner(teardowns, false, streamClosed::get);
    // The stream closes while the runner waits before its first retry. The sidecar runs the work
    // again, so this run's result is not wanted any more.
    runner.sleeper = millis -> {
      clock.advanceMillis(millis);
      streamClosed.set(true);
    };

    runner.run();

    verify(sidecarClient).completeActivityTask(any());
    assertTrue(clock.millis() < 500, "the wait ends early, after " + clock.millis() + " ms");
    assertEquals(0, teardowns.get(), "the stream was closed already, and not by this worker");
  }

  @ParameterizedTest
  @CsvSource({"9000, 2", "9200, 1"})
  public void shouldNotStartAnAttemptWithLessThanHalfASecondLeft(long firstAttemptMillis, int expectedAttempts)
      throws Throwable {
    activityReturns("\"the output\"");
    List<Long> deadlines = new ArrayList<>();
    when(sidecarClient.withDeadlineAfter(anyLong(), any())).thenAnswer(invocation -> {
      deadlines.add(invocation.getArgument(0));
      return sidecarClient;
    });
    // The first attempt fails after the given time; later ones hang until their deadline.
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      clock.advanceMillis(deadlines.size() == 1 ? firstAttemptMillis : deadlines.get(deadlines.size() - 1));
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    });
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = runner(teardowns, false, false);
    runner.retryBudgetMillis = 10_000;

    runner.run();

    // 9000: 1000 ms left, a 500 ms wait leaves 500 for a second attempt. 9200: it would leave 300.
    verify(sidecarClient, times(expectedAttempts)).completeActivityTask(any());
    assertTrue(deadlines.stream().allMatch(deadline -> deadline >= 500), "deadlines: " + deadlines);
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldNotStartAnAttemptWhenTheWaitRanLongAndLeftLessThanHalfASecond() throws Throwable {
    activityReturns("\"the output\"");
    List<Long> deadlines = new ArrayList<>();
    when(sidecarClient.withDeadlineAfter(anyLong(), any())).thenAnswer(invocation -> {
      deadlines.add(invocation.getArgument(0));
      return sidecarClient;
    });
    // The first attempt fails 9 of the 10 seconds in: a 500 ms wait would leave 500 ms.
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      clock.advanceMillis(9000);
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    });
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = runner(teardowns, false, false);
    runner.retryBudgetMillis = 10_000;
    // But the thread wakes late from each sleep, as on a busy machine: the wait takes 600 ms.
    runner.sleeper = millis -> clock.advanceMillis(millis * 2);

    runner.run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(List.of(10_000L), deadlines, "no attempt with the 400 ms left after the wait");
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldLeaveTheSpanOfAnActivityCancelledWithItsStreamAlone() throws Throwable {
    AtomicBoolean streamClosed = new AtomicBoolean();
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      streamClosed.set(true);
      return "\"the output\"";
    });
    List<SpanData> spans = new CopyOnWriteArrayList<>();
    Tracer tracer = SdkTracerProvider.builder()
        .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
          @Override
          public CompletableResultCode export(Collection<SpanData> exported) {
            spans.addAll(exported);
            return CompletableResultCode.ofSuccess();
          }

          @Override
          public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
          }

          @Override
          public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
          }
        }))
        .build().get("activity-runner-test");

    new ActivityRunner(workItem(null), executor, sidecarClient, tracer,
        new AtomicInteger()::incrementAndGet, () -> false, streamClosed::get).run();

    assertEquals(1, spans.size());
    assertEquals(StatusCode.UNSET, spans.get(0).getStatus().getStatusCode(),
        "an activity cancelled with its stream did not fail");
    assertTrue(spans.get(0).getEvents().isEmpty(), "no exception is recorded on the span");
  }

  @Test
  public void shouldNotReportWhenTheStreamClosesJustAsTheReportStarts() throws Throwable {
    // The worker marks the stream closed, then interrupts the work. Here both land between the
    // report's check of the stream and the moment it sets aside an interrupt the activity left.
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      Thread.currentThread().interrupt();
      return "\"the output\"";
    });
    AtomicInteger checks = new AtomicInteger();
    BooleanSupplier closedFromTheThirdCheck = () -> checks.incrementAndGet() >= 3;
    AtomicInteger teardowns = new AtomicInteger();

    try {
      runner(teardowns, false, closedFromTheThirdCheck).run();

      verify(sidecarClient, never()).completeActivityTask(any());
      assertEquals(0, teardowns.get());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void shouldNotLogAnActivityCancelledWithItsStreamAsAFailure() throws Throwable {
    AtomicBoolean streamClosed = new AtomicBoolean();
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      streamClosed.set(true);
      return "\"the output\"";
    });
    List<LogRecord> warnings = warningsLoggedWhile(runner(new AtomicInteger(), false, streamClosed::get));

    verify(sidecarClient, never()).completeActivityTask(any());
    assertTrue(warnings.isEmpty(), "a cancelled activity is expected, not a failure to warn about");
  }

  @Test
  public void shouldNotLogAReportDroppedAsTheWorkerClosesAsAFailure() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));

    List<LogRecord> warnings = warningsLoggedWhile(runner(new AtomicInteger(), true, false));

    verify(sidecarClient).completeActivityTask(any());
    assertTrue(warnings.isEmpty(), "a report dropped while the worker closes is expected: " + warnings.size());
  }

  @Test
  public void shouldWarnOfAnActivityFailureReportedWhileTheWorkerCloses() throws Throwable {
    // close() lets the work in flight finish. An activity that fails then, and whose failure the
    // sidecar takes, failed for real: the worker did not stop it.
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull()))
        .thenThrow(new IllegalStateException("broke"));

    List<LogRecord> warnings = warningsLoggedWhile(runner(new AtomicInteger(), true, false));

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(1, warnings.size());
  }

  @Test
  public void shouldNotReportAFailureCausedByTheWorkerForcingItsWorkToStop() throws Throwable {
    // close() interrupts work still running when its wait runs out. The activity restores the
    // flag and throws: that failure is the worker's doing, so it is not reported as the
    // activity's. The stream has closed with the worker, so the sidecar runs the activity again.
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted");
    });
    AtomicInteger teardowns = new AtomicInteger();

    try {
      runner(teardowns, true, false).run();

      verify(sidecarClient, never()).completeActivityTask(any());
      assertEquals(0, teardowns.get());
    } finally {
      Thread.interrupted();
    }
  }

  /** Runs the runner and returns what it logged at WARNING or above. */
  private static List<LogRecord> warningsLoggedWhile(ActivityRunner runner) {
    List<LogRecord> records = new CopyOnWriteArrayList<>();
    Handler handler = new Handler() {
      @Override
      public void publish(LogRecord logRecord) {
        if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
          records.add(logRecord);
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    Logger logger = Logger.getLogger(ActivityRunner.class.getPackage().getName());
    logger.addHandler(handler);
    try {
      runner.run();
    } finally {
      logger.removeHandler(handler);
    }
    return records;
  }

  @Test
  public void shouldRetryAnActivityReportWithACompletionToken() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, false, false).run();

    ArgumentCaptor<OrchestratorService.ActivityResponse> reports =
        ArgumentCaptor.forClass(OrchestratorService.ActivityResponse.class);
    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(reports.capture());
    assertEquals(COMPLETION_TOKEN, reports.getValue().getCompletionToken());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldReportOnAThreadTheActivityLeftInterrupted() throws Throwable {
    // As an activity does that enforces its own timeout by interrupt and restores the flag. The
    // interrupt is the activity's own business: it must not cut the report short.
    when(executor.execute(any(), any(), any(), eq(TASK_ID), any(), isNull())).thenAnswer(invocation -> {
      Thread.currentThread().interrupt();
      return "\"the output\"";
    });
    when(sidecarClient.completeActivityTask(any())).thenAnswer(invocation -> {
      assertFalse(Thread.currentThread().isInterrupted(), "an interrupted thread cancels its gRPC call at once");
      throw new StatusRuntimeException(Status.UNAVAILABLE);
    }).thenReturn(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
    AtomicInteger teardowns = new AtomicInteger();

    try {
      runner(teardowns, false, false).run();

      verify(sidecarClient, times(2)).completeActivityTask(any());
      assertEquals(0, teardowns.get());
      assertTrue(Thread.currentThread().isInterrupted(), "the flag is given back after the report");
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void shouldDropTheStreamWhenTracingFailsBeforeTheActivityRuns() throws Throwable {
    Tracer broken = mock(Tracer.class);
    when(broken.spanBuilder(any())).thenThrow(new IllegalStateException("tracer broke"));
    AtomicInteger teardowns = new AtomicInteger();
    ActivityRunner runner = new ActivityRunner(
        workItem(null), executor, sidecarClient, broken, teardowns::incrementAndGet, () -> false, () -> false);

    assertDoesNotThrow(runner::run, "a runner that threw would lose the failure in its worker thread");

    verify(sidecarClient, never()).completeActivityTask(any());
    assertEquals(1, teardowns.get());
  }

  @Test
  public void shouldNotRetryACancelledReportWhileTheWorkerCloses() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.CANCELLED));
    AtomicInteger teardowns = new AtomicInteger();

    runner(teardowns, true, false).run();

    verify(sidecarClient).completeActivityTask(any());
    assertEquals(0, teardowns.get());
  }

  @Test
  public void shouldSwallowASidecarFailureWhenTracingIsOnToo() throws Throwable {
    activityReturns("\"the output\"");
    when(sidecarClient.completeActivityTask(any())).thenThrow(new StatusRuntimeException(Status.CANCELLED));

    ActivityRunner runner = new ActivityRunner(workItem(null), executor, sidecarClient, tracer());
    clock.install(runner);

    assertDoesNotThrow(runner::run);
    verify(sidecarClient, times(FakeClock.ATTEMPTS_IN_BUDGET)).completeActivityTask(any());
  }

  @Test
  public void shouldPassThePropagatedHistoryWhenTheRequestCarriesOne() throws Throwable {
    HistoryEvents.PropagatedHistory history = HistoryEvents.PropagatedHistory.newBuilder().build();
    OrchestratorService.WorkItem item = OrchestratorService.WorkItem.newBuilder()
        .setCompletionToken(COMPLETION_TOKEN)
        .setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
            .setName(ACTIVITY_NAME)
            .setTaskId(TASK_ID)
            .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId(INSTANCE_ID))
            .setPropagatedHistory(history))
        .build();

    new ActivityRunner(item, executor, sidecarClient, null).run();

    verify(executor).execute(eq(ACTIVITY_NAME), any(), any(), eq(TASK_ID), any(), eq(history));
  }

  @Test
  public void shouldRunTheActivityInsideNoSpanWhenThereIsNoTracer() throws Throwable {
    activityReturns("\"the output\"");

    new ActivityRunner(workItem(null), executor, sidecarClient, null).run();

    assertFalse(spanDuringActivity.get().isValid(), "without a tracer the activity runs untraced");
  }

  @Test
  public void shouldRunTheActivityInsideASpanWhenATracerIsSupplied() throws Throwable {
    activityReturns("\"the output\"");

    new ActivityRunner(workItem(null), executor, sidecarClient, tracer()).run();

    assertTrue(spanDuringActivity.get().isValid(), "the activity must run inside the runner's span");
  }

  @Test
  public void shouldContinueTheTraceFromTheParentTraceContext() throws Throwable {
    Orchestration.TraceContext traceContext = Orchestration.TraceContext.newBuilder()
        .setTraceParent(TRACE_PARENT)
        .setTraceState(StringValue.of("vendor=value"))
        .build();

    activityReturns("\"the output\"");

    new ActivityRunner(workItem(traceContext), executor, sidecarClient, tracer()).run();

    assertEquals(TRACE_ID, spanDuringActivity.get().getTraceId(),
        "the span must join the trace the parent trace context names");
  }

  @Test
  public void shouldStartItsOwnTraceWhenTheParentTraceParentIsEmpty() throws Throwable {
    Orchestration.TraceContext traceContext = Orchestration.TraceContext.newBuilder()
        .setTraceParent("")
        .build();

    activityReturns("\"the output\"");

    new ActivityRunner(workItem(traceContext), executor, sidecarClient, tracer()).run();

    assertTrue(spanDuringActivity.get().isValid());
    assertNotEquals(TRACE_ID, spanDuringActivity.get().getTraceId(),
        "an empty traceparent gives nothing to continue from");
  }
}
