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

import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorker;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorkerBuilder;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Worker-level tests for reporting a work item's result, driven through the real
 * {@link DurableTaskGrpcWorker} against an in-process fake sidecar. The sidecar that dispatched a
 * work item waits for its result for as long as the work-item stream is open, so a result the
 * worker cannot deliver must end in the stream being dropped, never in the result being lost
 * silently.
 */
class DurableTaskGrpcWorkerReportRetryTest {

  /** The two kinds of work item, which report through different RPCs. */
  enum Kind {
    ACTIVITY,
    WORKFLOW
  }

  private DurableTaskGrpcWorker worker;
  private Server server;
  private ManagedChannel channel;

  @AfterEach
  void tearDown() throws Exception {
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

  /**
   * A sidecar that hands out one work item on its first work-item stream and answers each report
   * of its result with the status chosen for that attempt.
   */
  private static final class FakeSidecar extends TaskHubSidecarServiceGrpc.TaskHubSidecarServiceImplBase {
    private final Kind kind;
    private final IntFunction<Status> statusForAttempt;

    /** Hand the work item out on every stream, as a sidecar does that runs the work again. */
    volatile boolean redeliver;
    /**
     * The work item's completion token. Without one a failed report is not retried, so the stream
     * is dropped at once: a token would make every drop wait out the 60 second retry budget.
     */
    volatile String completionToken = "token-1";

    final AtomicInteger streams = new AtomicInteger();
    final AtomicInteger reports = new AtomicInteger();
    final List<OrchestratorService.ActivityResponse> activityResponses = new CopyOnWriteArrayList<>();
    final List<OrchestratorService.WorkflowResponse> workflowResponses = new CopyOnWriteArrayList<>();
    /** When each stream was opened, and when the worker dropped it. */
    final List<Long> openedAtNanos = new CopyOnWriteArrayList<>();
    final List<Long> droppedAtNanos = new CopyOnWriteArrayList<>();
    final CountDownLatch firstStreamCancelled = new CountDownLatch(1);
    final CountDownLatch reconnected = new CountDownLatch(2);
    final CountDownLatch delivered = new CountDownLatch(1);

    FakeSidecar(Kind kind, IntFunction<Status> statusForAttempt) {
      this.kind = kind;
      this.statusForAttempt = statusForAttempt;
    }

    @Override
    public void getWorkItems(OrchestratorService.GetWorkItemsRequest request,
        StreamObserver<OrchestratorService.WorkItem> responseObserver) {
      openedAtNanos.add(System.nanoTime());
      reconnected.countDown();
      // Unless it redelivers, only the first stream hands out the work item. Every stream is kept open.
      if (streams.incrementAndGet() != 1 && !redeliver) {
        return;
      }
      ((ServerCallStreamObserver<OrchestratorService.WorkItem>) responseObserver)
          .setOnCancelHandler(() -> {
            droppedAtNanos.add(System.nanoTime());
            firstStreamCancelled.countDown();
          });

      OrchestratorService.WorkItem.Builder workItem = OrchestratorService.WorkItem.newBuilder()
          .setCompletionToken(completionToken);
      if (kind == Kind.ACTIVITY) {
        workItem.setActivityRequest(OrchestratorService.ActivityRequest.newBuilder()
            .setName("DemoActivity")
            .setTaskId(7)
            .setWorkflowInstance(Orchestration.WorkflowInstance.newBuilder().setInstanceId("instance-1")));
      } else {
        workItem.setWorkflowRequest(OrchestratorService.WorkflowRequest.newBuilder()
            .setInstanceId("instance-1")
            .addNewEvents(HistoryEvents.HistoryEvent.newBuilder()
                .setEventId(-1)
                .setExecutionStarted(HistoryEvents.ExecutionStartedEvent.newBuilder()
                    .setName("DemoWorkflow")
                    .setWorkflowInstance(
                        Orchestration.WorkflowInstance.newBuilder().setInstanceId("instance-1")))));
      }
      responseObserver.onNext(workItem.build());
    }

    @Override
    public void completeActivityTask(OrchestratorService.ActivityResponse request,
        StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
      activityResponses.add(request);
      answer(responseObserver);
    }

    @Override
    public void completeOrchestratorTask(OrchestratorService.WorkflowResponse request,
        StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
      workflowResponses.add(request);
      answer(responseObserver);
    }

    private void answer(StreamObserver<OrchestratorService.CompleteTaskResponse> responseObserver) {
      Status status = statusForAttempt.apply(reports.incrementAndGet());
      if (!status.isOk()) {
        responseObserver.onError(status.asRuntimeException());
        return;
      }
      responseObserver.onNext(OrchestratorService.CompleteTaskResponse.getDefaultInstance());
      responseObserver.onCompleted();
      delivered.countDown();
    }
  }

  private FakeSidecar startWorker(Kind kind, IntFunction<Status> statusForAttempt) throws Exception {
    return startWorker(new FakeSidecar(kind, statusForAttempt));
  }

  private FakeSidecar startWorker(FakeSidecar sidecar) throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    server = InProcessServerBuilder.forName(serverName).directExecutor().addService(sidecar).build().start();
    channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    // Neither the activity nor the workflow is registered: the worker then reports a failure
    // result, which goes through the same report as a successful one.
    worker = new DurableTaskGrpcWorkerBuilder().grpcChannel(channel).build();
    worker.start();
    return sidecar;
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void failedReportIsNotDeliveredSoTheStreamIsDroppedAndReconnected(Kind kind) throws Exception {
    // Without a completion token the report gets one attempt; the retries of a report with one
    // are tested on the runners, against a clock that does not need the 60 seconds to pass.
    FakeSidecar sidecar = new FakeSidecar(kind, attempt -> Status.UNAVAILABLE.withDescription("sidecar is gone"));
    sidecar.completionToken = "";
    startWorker(sidecar);

    assertTrue(sidecar.firstStreamCancelled.await(10, TimeUnit.SECONDS),
        "a result that cannot be delivered must drop the work-item stream so the sidecar reruns the work");
    assertEquals(1, sidecar.reports.get());

    assertTrue(sidecar.reconnected.await(30, TimeUnit.SECONDS),
        "the worker must open a new work-item stream after dropping the old one");
    assertEquals(1, sidecar.reports.get(), "the abandoned result is not reported again");
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void retryThatSucceedsDoesNotDropTheStream(Kind kind) throws Exception {
    FakeSidecar sidecar = startWorker(kind,
        attempt -> attempt < 3 ? Status.UNAVAILABLE.withDescription("sidecar is restarting") : Status.OK);

    assertTrue(sidecar.delivered.await(10, TimeUnit.SECONDS), "the third attempt delivers the result");
    assertEquals(3, sidecar.reports.get());

    // A drop would follow the last report at once; give it time to show.
    assertFalse(sidecar.firstStreamCancelled.await(1, TimeUnit.SECONDS),
        "a delivered result must leave the work-item stream open");
    assertEquals(1, sidecar.streams.get());
    assertEquals(3, sidecar.reports.get());
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void resultNobodyWaitsForIsNeitherRetriedNorDropsTheStream(Kind kind) throws Exception {
    CountDownLatch rejected = new CountDownLatch(1);
    FakeSidecar sidecar = startWorker(kind, attempt -> {
      rejected.countDown();
      return Status.NOT_FOUND.withDescription("no such instance");
    });

    assertTrue(rejected.await(10, TimeUnit.SECONDS), "the worker reports the result");

    // Longer than both retry delays together (0.5s and 1s), so a retry or a drop would show.
    assertFalse(sidecar.firstStreamCancelled.await(2500, TimeUnit.MILLISECONDS),
        "a result for work that is gone must not take down the stream other work shares");
    assertEquals(1, sidecar.reports.get(), "a result nobody waits for is not retried");
    assertEquals(1, sidecar.streams.get());
  }

  /** The failure the worker reported in its second report, in place of the result it first sent. */
  private static Orchestration.TaskFailureDetails failureReportedInstead(FakeSidecar sidecar, Kind kind)
      throws Exception {
    assertTrue(sidecar.delivered.await(10, TimeUnit.SECONDS), "the failure is reported in place of the result");
    assertEquals(2, sidecar.reports.get(), "the rejected result is not sent again");

    Orchestration.TaskFailureDetails failure;
    if (kind == Kind.ACTIVITY) {
      OrchestratorService.ActivityResponse response = sidecar.activityResponses.get(1);
      assertEquals("token-1", response.getCompletionToken());
      assertEquals(7, response.getTaskId());
      assertFalse(response.hasResult());
      failure = response.getFailureDetails();
    } else {
      OrchestratorService.WorkflowResponse response = sidecar.workflowResponses.get(1);
      assertEquals("token-1", response.getCompletionToken());
      assertEquals(1, response.getActionsCount());
      assertEquals(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED,
          response.getActions(0).getCompleteWorkflow().getWorkflowStatus());
      failure = response.getActions(0).getCompleteWorkflow().getFailureDetails();
    }

    assertFalse(sidecar.firstStreamCancelled.await(1, TimeUnit.SECONDS),
        "a result that would be rejected on every run must not drop the stream to run it again");
    return failure;
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void resultTheSidecarRejectsAsTooLargeIsReportedAsAFailure(Kind kind) throws Exception {
    FakeSidecar sidecar = startWorker(kind, attempt -> attempt == 1
        ? Status.RESOURCE_EXHAUSTED.withDescription("grpc: received message larger than max (5000000 vs. 4194304)")
        : Status.OK);

    Orchestration.TaskFailureDetails failure = failureReportedInstead(sidecar, kind);
    assertEquals("ResultTooLarge", failure.getErrorType());
    assertTrue(failure.getErrorMessage().contains("5000000 vs. 4194304"),
        "the failure names the sizes: " + failure.getErrorMessage());
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void resultTheSidecarRejectsAsInvalidIsReportedAsAFailure(Kind kind) throws Exception {
    FakeSidecar sidecar = startWorker(kind,
        attempt -> attempt == 1 ? Status.INVALID_ARGUMENT.withDescription("bad action") : Status.OK);

    Orchestration.TaskFailureDetails failure = failureReportedInstead(sidecar, kind);
    assertEquals("ReportRejected", failure.getErrorType());
    assertTrue(failure.getErrorMessage().contains("INVALID_ARGUMENT: bad action"),
        "the failure names the code and message: " + failure.getErrorMessage());
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void streamIsDroppedWhenTheFailureOfARejectedResultIsRejectedToo(Kind kind) throws Exception {
    FakeSidecar sidecar = startWorker(kind, attempt -> Status.OUT_OF_RANGE.withDescription("bad id"));

    assertTrue(sidecar.firstStreamCancelled.await(10, TimeUnit.SECONDS),
        "with nothing left to report, the stream is dropped so the sidecar reruns the work");
    assertEquals(2, sidecar.reports.get(), "the result, then its failure, each sent once");
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void refusalThatMayPassIsRetriedWithTheSameResult(Kind kind) throws Exception {
    // As after a token rotation: one call is refused, the next goes through.
    FakeSidecar sidecar = startWorker(kind,
        attempt -> attempt == 1 ? Status.UNAUTHENTICATED.withDescription("token expired") : Status.OK);

    assertTrue(sidecar.delivered.await(10, TimeUnit.SECONDS), "the second attempt delivers the result");
    assertEquals(2, sidecar.reports.get());
    if (kind == Kind.ACTIVITY) {
      assertEquals(sidecar.activityResponses.get(0), sidecar.activityResponses.get(1));
    } else {
      assertEquals(sidecar.workflowResponses.get(0), sidecar.workflowResponses.get(1));
    }
  }

  @ParameterizedTest
  @EnumSource(Kind.class)
  void otherResourceExhaustedIsRetriedWithTheSameResult(Kind kind) throws Exception {
    FakeSidecar sidecar = startWorker(kind,
        attempt -> attempt == 1 ? Status.RESOURCE_EXHAUSTED.withDescription("too many requests") : Status.OK);

    assertTrue(sidecar.delivered.await(10, TimeUnit.SECONDS), "the second attempt delivers the result");
    assertEquals(2, sidecar.reports.get());
    if (kind == Kind.ACTIVITY) {
      assertEquals(sidecar.activityResponses.get(0), sidecar.activityResponses.get(1));
    } else {
      assertEquals(sidecar.workflowResponses.get(0), sidecar.workflowResponses.get(1));
    }
  }

  @Test
  void reconnectsAfterDroppedStreamsWaitLongerEachTime() throws Exception {
    // The sidecar runs the work again on every new stream and never takes its result, so every
    // stream ends in a drop.
    FakeSidecar sidecar = new FakeSidecar(Kind.ACTIVITY, attempt -> Status.UNAVAILABLE.withDescription("gone"));
    sidecar.redeliver = true;
    sidecar.completionToken = "";
    startWorker(sidecar);

    // Three drops, each at the first failed report, then waits of up to 1s, 2s and 4s.
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
    while (sidecar.openedAtNanos.size() < 4 && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(sidecar.openedAtNanos.size() >= 4, "the worker reconnects after each drop");

    // Each wait is between half of and the whole of its step.
    long[] minimumMillis = {450, 950, 1900};
    for (int i = 0; i < minimumMillis.length; i++) {
      long waitedMillis = TimeUnit.NANOSECONDS.toMillis(
          sidecar.openedAtNanos.get(i + 1) - sidecar.droppedAtNanos.get(i));
      assertTrue(waitedMillis >= minimumMillis[i],
          "reconnect " + (i + 1) + " came after " + waitedMillis + " ms, expected at least " + minimumMillis[i]);
    }
  }
}
