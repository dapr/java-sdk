/*
 * Copyright 2023 The Dapr Authors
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

package io.dapr.workflows.client;

import com.google.protobuf.StringValue;
import com.google.protobuf.Timestamp;
import io.dapr.config.Properties;
import io.dapr.durabletask.implementation.protobuf.HistoryEvents;
import io.dapr.durabletask.implementation.protobuf.HistoryEvents.HistoryEvent;
import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.durabletask.implementation.protobuf.OrchestratorService.ListInstanceIDsResponse;
import io.dapr.durabletask.implementation.protobuf.WorkflowScheduleOuterClass;
import io.dapr.workflows.PriorityLevel;
import io.dapr.workflows.Workflow;
import io.dapr.workflows.WorkflowContext;
import io.dapr.workflows.WorkflowStub;
import io.dapr.workflows.task.client.DurableTaskClient;
import io.dapr.workflows.task.client.DurableTaskGrpcClientBuilder;
import io.dapr.workflows.task.client.NewOrchestrationInstanceOptions;
import io.dapr.workflows.task.client.OrchestrationMetadata;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.opentelemetry.api.trace.Tracer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DaprWorkflowClientTest {

  private static Constructor<DaprWorkflowClient> constructor;
  private DaprWorkflowClient client;
  private DurableTaskClient mockInnerClient;
  private ManagedChannel mockGrpcChannel;

  public static class TestWorkflow implements Workflow {
    @Override
    public WorkflowStub create() {
      return WorkflowContext::getInstanceId;
    }
  }

  @BeforeAll
  public static void beforeAll() {
    constructor =
        Constructor.class.cast(Arrays.stream(DaprWorkflowClient.class.getDeclaredConstructors())
            .filter(c -> c.getParameters().length == 2
                && c.getParameterTypes()[0] == DurableTaskClient.class)
            .map(c -> {
              c.setAccessible(true);
              return c;
            }).findFirst().get());
  }

  @BeforeEach
  public void setUp() throws Exception {
    mockInnerClient = mock(DurableTaskClient.class);
    mockGrpcChannel = mock(ManagedChannel.class);

    when(mockGrpcChannel.shutdown()).thenReturn(mockGrpcChannel);

    client = constructor.newInstance(mockInnerClient, mockGrpcChannel);
  }

  @Test
  public void EmptyConstructor() {
    assertDoesNotThrow(() -> new DaprWorkflowClient());
  }

  @Test
  public void tracerConstructorPassesTracerToDurableTaskClientBuilder() throws Exception {
    Tracer tracer = mock(Tracer.class);

    try (MockedConstruction<DurableTaskGrpcClientBuilder> construction =
        mockConstruction(DurableTaskGrpcClientBuilder.class, (builder, context) -> {
          when(builder.grpcChannel(any())).thenReturn(builder);
          when(builder.tracer(any())).thenReturn(builder);
          when(builder.build()).thenReturn(mockInnerClient);
        })) {
      new DaprWorkflowClient(new Properties(), tracer).close();

      DurableTaskGrpcClientBuilder builder = construction.constructed().get(0);
      verify(builder, times(1)).tracer(tracer);
    }
  }

  @Test
  public void nullTracerIsNotPassedToDurableTaskClientBuilder() throws Exception {
    try (MockedConstruction<DurableTaskGrpcClientBuilder> construction =
        mockConstruction(DurableTaskGrpcClientBuilder.class, (builder, context) -> {
          when(builder.grpcChannel(any())).thenReturn(builder);
          when(builder.build()).thenReturn(mockInnerClient);
        })) {
      new DaprWorkflowClient(new Properties(), (Tracer) null).close();

      DurableTaskGrpcClientBuilder builder = construction.constructed().get(0);
      verify(builder, never()).tracer(any());
    }
  }

  @Test
  public void scheduleNewWorkflowWithArgName() {
    String expectedName = TestWorkflow.class.getCanonicalName();

    client.scheduleNewWorkflow(TestWorkflow.class);

    verify(mockInnerClient, times(1)).scheduleNewOrchestrationInstance(expectedName);
  }

  @Test
  public void scheduleNewWorkflowWithArgsNameInput() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    Object expectedInput = new Object();

    client.scheduleNewWorkflow(TestWorkflow.class, expectedInput);

    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(expectedName, expectedInput);
  }

  @Test
  public void scheduleNewWorkflowWithArgsNameInputInstance() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    Object expectedInput = new Object();
    String expectedInstanceId = "myTestInstance123";

    client.scheduleNewWorkflow(TestWorkflow.class, expectedInput, expectedInstanceId);

    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(expectedName, expectedInput, expectedInstanceId);
  }

  @Test
  public void scheduleNewWorkflowThrowsWhenInstanceAlreadyExists() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    Object expectedInput = new Object();
    String expectedInstanceId = "duplicateInstance";
    StatusRuntimeException grpcException = new StatusRuntimeException(
        Status.ALREADY_EXISTS.withDescription(
            "an active workflow with ID 'duplicateInstance' already exists"));
    when(mockInnerClient.scheduleNewOrchestrationInstance(expectedName, expectedInput, expectedInstanceId))
        .thenThrow(grpcException);

    WorkflowInstanceAlreadyExistsException exception = assertThrows(WorkflowInstanceAlreadyExistsException.class,
        () -> client.scheduleNewWorkflow(TestWorkflow.class, expectedInput, expectedInstanceId));

    assertEquals(expectedInstanceId, exception.getInstanceId());
    assertSame(grpcException, exception.getCause());
  }

  @Test
  public void scheduleNewWorkflowThrowsWhenInstanceAlreadyExistsOnLegacyRuntime() {
    // Runtimes that predate the AlreadyExists status code report the collision
    // as UNKNOWN with only the message identifying the failure.
    String expectedName = TestWorkflow.class.getCanonicalName();
    String expectedInstanceId = "duplicateInstance";
    StatusRuntimeException grpcException = new StatusRuntimeException(
        Status.UNKNOWN.withDescription(
            "failed to create workflow instance: an active workflow with ID 'duplicateInstance' already exists"));
    when(mockInnerClient.scheduleNewOrchestrationInstance(expectedName, null, expectedInstanceId))
        .thenThrow(grpcException);

    WorkflowInstanceAlreadyExistsException exception = assertThrows(WorkflowInstanceAlreadyExistsException.class,
        () -> client.scheduleNewWorkflow(TestWorkflow.class, null, expectedInstanceId));

    assertEquals(expectedInstanceId, exception.getInstanceId());
    assertSame(grpcException, exception.getCause());
  }

  @Test
  public void scheduleNewWorkflowWithOptionsThrowsWhenInstanceAlreadyExists() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    String expectedInstanceId = "duplicateInstance";
    NewWorkflowOptions options = new NewWorkflowOptions().setInstanceId(expectedInstanceId);
    StatusRuntimeException grpcException = new StatusRuntimeException(
        Status.ALREADY_EXISTS.withDescription(
            "an active workflow with ID 'duplicateInstance' already exists"));
    when(mockInnerClient.scheduleNewOrchestrationInstance(eq(expectedName), any(NewOrchestrationInstanceOptions.class)))
        .thenThrow(grpcException);

    WorkflowInstanceAlreadyExistsException exception = assertThrows(WorkflowInstanceAlreadyExistsException.class,
        () -> client.scheduleNewWorkflow(TestWorkflow.class, options));

    assertEquals(expectedInstanceId, exception.getInstanceId());
    assertSame(grpcException, exception.getCause());

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor =
        ArgumentCaptor.forClass(NewOrchestrationInstanceOptions.class);
    verify(mockInnerClient, times(1)).scheduleNewOrchestrationInstance(eq(expectedName), captor.capture());
    assertEquals(expectedInstanceId, captor.getValue().getInstanceId());
  }

  @Test
  public void scheduleNewWorkflowRethrowsUnknownErrorsWithoutCollisionMessage() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    StatusRuntimeException grpcException = new StatusRuntimeException(
        Status.UNKNOWN.withDescription("failed to create workflow instance: state store unreachable"));
    when(mockInnerClient.scheduleNewOrchestrationInstance(expectedName, null, "myInstance"))
        .thenThrow(grpcException);

    StatusRuntimeException exception = assertThrows(StatusRuntimeException.class,
        () -> client.scheduleNewWorkflow(TestWorkflow.class, null, "myInstance"));

    assertSame(grpcException, exception);
  }

  @Test
  public void scheduleNewWorkflowRethrowsUnrelatedGrpcErrors() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    StatusRuntimeException grpcException = new StatusRuntimeException(
        Status.UNAVAILABLE.withDescription("sidecar unavailable"));
    when(mockInnerClient.scheduleNewOrchestrationInstance(expectedName, null, "myInstance"))
        .thenThrow(grpcException);

    StatusRuntimeException exception = assertThrows(StatusRuntimeException.class,
        () -> client.scheduleNewWorkflow(TestWorkflow.class, null, "myInstance"));

    assertSame(grpcException, exception);
  }

  @Test
  public void scheduleNewWorkflowWithNewWorkflowOption() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    Instant expectedStartTime = Instant.now();
    Object expectedInput = new Object();
    NewWorkflowOptions newWorkflowOptions = new NewWorkflowOptions();
    newWorkflowOptions.setInput(expectedInput).setStartTime(expectedStartTime);

    mockInnerClient.scheduleNewOrchestrationInstance(any(String.class), any(NewOrchestrationInstanceOptions.class));
    client.scheduleNewWorkflow(TestWorkflow.class, newWorkflowOptions);

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor = ArgumentCaptor.forClass(
        NewOrchestrationInstanceOptions.class
    );

    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(eq(expectedName), captor.capture());

    assertEquals(expectedStartTime, captor.getValue().getStartTime());
    assertEquals(expectedInput, captor.getValue().getInput());
    assertFalse(captor.getValue().isEnforceUniqueInstanceId());
  }

  @Test
  public void scheduleNewWorkflowWithEnforceUniqueInstanceId() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    String expectedInstanceId = "uniqueInstance";
    NewWorkflowOptions newWorkflowOptions = new NewWorkflowOptions()
        .setInstanceId(expectedInstanceId)
        .setEnforceUniqueInstanceId(true);

    client.scheduleNewWorkflow(TestWorkflow.class, newWorkflowOptions);

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor = ArgumentCaptor.forClass(
        NewOrchestrationInstanceOptions.class
    );

    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(eq(expectedName), captor.capture());

    assertEquals(expectedInstanceId, captor.getValue().getInstanceId());
    assertTrue(captor.getValue().isEnforceUniqueInstanceId());
  }

  @Test
  public void terminateWorkflow() {
    String expectedArgument = "TestWorkflowInstanceId";

    client.terminateWorkflow(expectedArgument, null);
    verify(mockInnerClient, times(1)).terminate(expectedArgument, null);
  }

  @Test
  public void getInstanceMetadata() {

    // Arrange
    String instanceId = "TestWorkflowInstanceId";

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(instanceId);
    when(expectedMetadata.getName()).thenReturn("WorkflowName");
    when(expectedMetadata.getRuntimeStatus()).thenReturn(WorkflowRuntimeStatus.RUNNING);
    when(mockInnerClient.getInstanceMetadata(instanceId, true)).thenReturn(expectedMetadata);

    // Act
    WorkflowState metadata = client.getWorkflowState(instanceId, true);

    // Assert
    verify(mockInnerClient, times(1)).getInstanceMetadata(instanceId, true);
    assertNotEquals(metadata, null);
    assertEquals(metadata.getWorkflowId(), expectedMetadata.getInstanceId());
    assertEquals(metadata.getName(), expectedMetadata.getName());
    assertEquals(metadata.isRunning(), expectedMetadata.isRunning());
    assertEquals(metadata.isCompleted(), expectedMetadata.isCompleted());
  }

  @Test
  public void waitForInstanceStart() throws TimeoutException {

    // Arrange
    String instanceId = "TestWorkflowInstanceId";
    Duration timeout = Duration.ofSeconds(10);

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(instanceId);
    when(mockInnerClient.waitForInstanceStart(instanceId, timeout, true)).thenReturn(expectedMetadata);

    // Act
    WorkflowState result = client.waitForWorkflowStart(instanceId, timeout, true);

    // Assert
    verify(mockInnerClient, times(1)).waitForInstanceStart(instanceId, timeout, true);
    assertNotEquals(result, null);
    assertEquals(result.getWorkflowId(), expectedMetadata.getInstanceId());
  }

  @Test
  public void waitForInstanceCompletion() throws TimeoutException {

    // Arrange
    String instanceId = "TestWorkflowInstanceId";
    Duration timeout = Duration.ofSeconds(10);

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(instanceId);
    when(mockInnerClient.waitForInstanceCompletion(instanceId, timeout, true)).thenReturn(expectedMetadata);

    // Act
    WorkflowState result = client.waitForWorkflowCompletion(instanceId, timeout, true);

    // Assert
    verify(mockInnerClient, times(1)).waitForInstanceCompletion(instanceId, timeout, true);
    assertNotEquals(result, null);
    assertEquals(result.getWorkflowId(), expectedMetadata.getInstanceId());
  }

  @Test
  public void raiseEvent() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedEventName = "TestEventName";
    Object expectedEventPayload = new Object();
    client.raiseEvent(expectedInstanceId, expectedEventName, expectedEventPayload);
    verify(mockInnerClient, times(1)).raiseEvent(expectedInstanceId,
        expectedEventName, expectedEventPayload);
  }

  @Test
  public void suspendResumeInstance() {
    String expectedArgument = "TestWorkflowInstanceId";
    client.suspendWorkflow(expectedArgument, "suspending workflow instance");
    client.resumeWorkflow(expectedArgument, "resuming workflow instance");
    verify(mockInnerClient, times(1)).suspendInstance(expectedArgument,
            "suspending workflow instance");
    verify(mockInnerClient, times(1)).resumeInstance(expectedArgument,
            "resuming workflow instance");
  }

  @Test
  public void purgeInstance() {
    String expectedArgument = "TestWorkflowInstanceId";
    client.purgeWorkflow(expectedArgument);
    verify(mockInnerClient, times(1)).purgeInstance(expectedArgument);
  }

  @Test
  public void listInstanceIds() {
    ListInstanceIDsResponse response = ListInstanceIDsResponse.newBuilder()
        .addInstanceIds("id-1").addInstanceIds("id-2")
        .setContinuationToken("next-token")
        .build();
    when(mockInnerClient.listInstanceIds("tok", 50, null)).thenReturn(response);

    WorkflowInstancePage page = client.listInstanceIds("tok", 50);

    verify(mockInnerClient, times(1)).listInstanceIds("tok", 50, null);
    assertEquals(Arrays.asList("id-1", "id-2"), page.getInstanceIds());
    assertEquals("next-token", page.getContinuationToken());
  }

  @Test
  public void listInstanceIdsNoArgs() {
    ListInstanceIDsResponse response = ListInstanceIDsResponse.newBuilder().addInstanceIds("id-1").build();
    when(mockInnerClient.listInstanceIds(null, null, null)).thenReturn(response);

    WorkflowInstancePage page = client.listInstanceIds();

    verify(mockInnerClient, times(1)).listInstanceIds(null, null, null);
    assertEquals(Arrays.asList("id-1"), page.getInstanceIds());
    assertNull(page.getContinuationToken());
  }

  @Test
  public void listInstanceIdsRejectsNonPositivePageSize() {
    assertThrows(IllegalArgumentException.class, () -> client.listInstanceIds(null, 0));
    verify(mockInnerClient, never()).listInstanceIds(any(), any(), any());
  }

  @Test
  public void listInstanceIdsWithPrefix() {
    ListInstanceIDsResponse response = ListInstanceIDsResponse.newBuilder().addInstanceIds("nightly_1").build();
    when(mockInnerClient.listInstanceIds(null, 10, "nightly_")).thenReturn(response);

    WorkflowInstancePage page = client.listInstanceIds(null, 10, "nightly_");

    assertEquals(Arrays.asList("nightly_1"), page.getInstanceIds());
  }

  @Test
  public void createWorkflowSchedule() {
    Instant dueTime = Instant.ofEpochSecond(100);
    Instant expirationTime = Instant.ofEpochSecond(200);
    WorkflowScheduleOptions options = new WorkflowScheduleOptions()
        .setInput("payload")
        .setDueTime(dueTime)
        .setExpirationTime(expirationTime)
        .setRepeats(3)
        .setTargetAppId("app")
        .setTargetAppNamespace("ns")
        .setOverwrite(true)
        .setSkipMissed(true);

    client.createWorkflowSchedule("nightly", "wf", "@daily", options);

    ArgumentCaptor<WorkflowScheduleOuterClass.WorkflowSchedule> captor =
        ArgumentCaptor.forClass(WorkflowScheduleOuterClass.WorkflowSchedule.class);
    verify(mockInnerClient, times(1)).createWorkflowSchedule(captor.capture(), eq("payload"), eq(true));
    WorkflowScheduleOuterClass.WorkflowSchedule schedule = captor.getValue();
    assertEquals("nightly", schedule.getName());
    assertEquals("wf", schedule.getWorkflowName());
    assertEquals("@daily", schedule.getSchedule());
    assertEquals(100, schedule.getDueTime().getSeconds());
    assertEquals(200, schedule.getExpirationTime().getSeconds());
    assertEquals(3, schedule.getRepeats());
    assertEquals("app", schedule.getTargetAppID());
    assertEquals("ns", schedule.getTargetAppNamespace());
    assertTrue(schedule.getSkipMissed());
    assertFalse(schedule.hasInput());
  }

  @Test
  public void createWorkflowScheduleWithClassAndNoOptions() {
    client.createWorkflowSchedule("nightly", TestWorkflow.class, "@every 1h", null);

    ArgumentCaptor<WorkflowScheduleOuterClass.WorkflowSchedule> captor =
        ArgumentCaptor.forClass(WorkflowScheduleOuterClass.WorkflowSchedule.class);
    verify(mockInnerClient, times(1)).createWorkflowSchedule(captor.capture(), eq(null), eq(false));
    WorkflowScheduleOuterClass.WorkflowSchedule schedule = captor.getValue();
    assertEquals(TestWorkflow.class.getCanonicalName(), schedule.getWorkflowName());
    assertFalse(schedule.hasDueTime());
    assertFalse(schedule.hasExpirationTime());
    assertFalse(schedule.hasRepeats());
    assertFalse(schedule.hasTargetAppID());
    assertFalse(schedule.hasTargetAppNamespace());
    assertFalse(schedule.hasSkipMissed());
  }

  @Test
  public void createWorkflowScheduleRejectsEmptyName() {
    assertThrows(IllegalArgumentException.class, () -> client.createWorkflowSchedule("", "wf", "@daily", null));
    verify(mockInnerClient, never()).createWorkflowSchedule(any(), any(), anyBoolean());
  }

  @Test
  public void workflowScheduleOptionsRejectsZeroRepeats() {
    assertThrows(IllegalArgumentException.class, () -> new WorkflowScheduleOptions().setRepeats(0));
  }

  @Test
  public void getWorkflowSchedule() {
    WorkflowScheduleOuterClass.WorkflowSchedule proto = WorkflowScheduleOuterClass.WorkflowSchedule.newBuilder()
        .setName("nightly")
        .setWorkflowName("wf")
        .setSchedule("@daily")
        .setInput(StringValue.of("\"payload\""))
        .setRepeats(5)
        .setSkipMissed(true)
        .setStatus(WorkflowScheduleOuterClass.WorkflowScheduleStatus.newBuilder()
            .setState(WorkflowScheduleOuterClass.WorkflowScheduleState.WORKFLOW_SCHEDULE_STATE_ACTIVE)
            .setCreatedAt(Timestamp.newBuilder().setSeconds(10))
            .setNextRunTime(Timestamp.newBuilder().setSeconds(30))
            .setLastRunTime(Timestamp.newBuilder().setSeconds(20))
            .setRunCount(2)
            .setLastRun(WorkflowScheduleOuterClass.WorkflowScheduleRun.newBuilder()
                .setInstanceId("nightly_19700101T000020Z")
                .setRuntimeStatus(Orchestration.OrchestrationStatus.ORCHESTRATION_STATUS_FAILED)
                .setCreatedTimestamp(Timestamp.newBuilder().setSeconds(20))
                .setLastUpdatedTimestamp(Timestamp.newBuilder().setSeconds(21))
                .setFailureDetails(Orchestration.TaskFailureDetails.newBuilder()
                    .setErrorType("java.lang.IllegalStateException")
                    .setErrorMessage("boom"))))
        .build();
    when(mockInnerClient.getWorkflowSchedule("nightly")).thenReturn(proto);

    WorkflowSchedule schedule = client.getWorkflowSchedule("nightly");

    assertEquals("nightly", schedule.getName());
    assertEquals("wf", schedule.getWorkflowName());
    assertEquals("@daily", schedule.getSchedule());
    assertEquals("\"payload\"", schedule.getSerializedInput());
    assertEquals(5, schedule.getRepeats());
    assertTrue(schedule.isSkipMissed());
    assertNull(schedule.getDueTime());
    assertNull(schedule.getExpirationTime());
    assertNull(schedule.getTargetAppId());
    assertNull(schedule.getTargetAppNamespace());

    WorkflowScheduleStatus status = schedule.getStatus();
    assertEquals(WorkflowScheduleState.ACTIVE, status.getState());
    assertEquals(Instant.ofEpochSecond(10), status.getCreatedAt());
    assertEquals(Instant.ofEpochSecond(30), status.getNextRunTime());
    assertEquals(Instant.ofEpochSecond(20), status.getLastRunTime());
    assertEquals(2, status.getRunCount());
    assertNull(status.getFailureMessage());

    WorkflowScheduleRun lastRun = status.getLastRun();
    assertEquals("nightly_19700101T000020Z", lastRun.getInstanceId());
    assertEquals(WorkflowRuntimeStatus.FAILED, lastRun.getRuntimeStatus());
    assertEquals(Instant.ofEpochSecond(20), lastRun.getCreatedAt());
    assertEquals(Instant.ofEpochSecond(21), lastRun.getLastUpdatedAt());
    assertNull(lastRun.getSerializedOutput());
    assertEquals("boom", lastRun.getFailureDetails().getErrorMessage());
    assertTrue(lastRun.getFailureDetails().isCausedBy(IllegalStateException.class));
  }

  @Test
  public void getWorkflowScheduleWithPurgedLastRun() {
    when(mockInnerClient.getWorkflowSchedule("nightly")).thenReturn(
        WorkflowScheduleOuterClass.WorkflowSchedule.newBuilder()
            .setName("nightly")
            .setStatus(WorkflowScheduleOuterClass.WorkflowScheduleStatus.newBuilder()
                .setState(WorkflowScheduleOuterClass.WorkflowScheduleState.WORKFLOW_SCHEDULE_STATE_FAILED)
                .setFailureMessage(StringValue.of("broken"))
                .setLastRun(WorkflowScheduleOuterClass.WorkflowScheduleRun.newBuilder().setInstanceId("nightly_x")))
            .build());

    WorkflowScheduleStatus status = client.getWorkflowSchedule("nightly").getStatus();

    assertEquals(WorkflowScheduleState.FAILED, status.getState());
    assertEquals("broken", status.getFailureMessage());
    assertNull(status.getNextRunTime());
    WorkflowScheduleRun lastRun = status.getLastRun();
    assertEquals("nightly_x", lastRun.getInstanceId());
    assertNull(lastRun.getRuntimeStatus());
    assertNull(lastRun.getCreatedAt());
    assertNull(lastRun.getFailureDetails());
  }

  @Test
  public void getWorkflowSchedulePropagatesNotFound() {
    when(mockInnerClient.getWorkflowSchedule("missing")).thenThrow(new StatusRuntimeException(Status.NOT_FOUND));

    StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
        () -> client.getWorkflowSchedule("missing"));
    assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
  }

  @Test
  public void listWorkflowSchedules() {
    when(mockInnerClient.listWorkflowSchedules("tok", 2)).thenReturn(
        WorkflowScheduleOuterClass.ListWorkflowSchedulesResponse.newBuilder()
            .addSchedules(WorkflowScheduleOuterClass.WorkflowSchedule.newBuilder().setName("a"))
            .addSchedules(WorkflowScheduleOuterClass.WorkflowSchedule.newBuilder().setName("b"))
            .setContinuationToken("next")
            .build());

    WorkflowSchedulePage page = client.listWorkflowSchedules("tok", 2);

    assertEquals(2, page.getSchedules().size());
    assertEquals("a", page.getSchedules().get(0).getName());
    assertFalse(page.getSchedules().get(0).isSkipMissed());
    assertNull(page.getSchedules().get(0).getStatus());
    assertEquals("b", page.getSchedules().get(1).getName());
    assertEquals("next", page.getContinuationToken());
  }

  @Test
  public void listWorkflowSchedulesNoArgs() {
    when(mockInnerClient.listWorkflowSchedules(null, null)).thenReturn(
        WorkflowScheduleOuterClass.ListWorkflowSchedulesResponse.getDefaultInstance());

    WorkflowSchedulePage page = client.listWorkflowSchedules();

    assertTrue(page.getSchedules().isEmpty());
    assertNull(page.getContinuationToken());
  }

  @Test
  public void listWorkflowSchedulesRejectsNonPositivePageSize() {
    assertThrows(IllegalArgumentException.class, () -> client.listWorkflowSchedules(null, 0));
    verify(mockInnerClient, never()).listWorkflowSchedules(any(), any());
  }

  @Test
  public void deleteWorkflowSchedule() {
    client.deleteWorkflowSchedule("nightly");
    verify(mockInnerClient, times(1)).deleteWorkflowSchedule("nightly");
  }

  @Test
  public void triggerWorkflowSchedule() {
    when(mockInnerClient.triggerWorkflowSchedule("nightly")).thenReturn("nightly_20260101T000000Z_manual");

    assertEquals("nightly_20260101T000000Z_manual", client.triggerWorkflowSchedule("nightly"));
  }

  @Test
  public void triggerWorkflowScheduleRejectsNullName() {
    assertThrows(IllegalArgumentException.class, () -> client.triggerWorkflowSchedule(null));
    verify(mockInnerClient, never()).triggerWorkflowSchedule(any());
  }

  @Test
  public void getInstanceHistory() {
    HistoryEvent event = HistoryEvent.newBuilder()
        .setEventId(1)
        .setTimestamp(Timestamp.newBuilder().setSeconds(10).build())
        .setExecutionStarted(HistoryEvents.ExecutionStartedEvent.getDefaultInstance())
        .build();
    when(mockInnerClient.getInstanceHistory("wf-1")).thenReturn(Arrays.asList(event));

    List<WorkflowHistoryEvent> history = client.getInstanceHistory("wf-1");

    verify(mockInnerClient, times(1)).getInstanceHistory("wf-1");
    assertEquals(1, history.size());
    assertEquals(1, history.get(0).getEventId());
    assertEquals(WorkflowHistoryEventType.EXECUTION_STARTED, history.get(0).getEventType());
  }

  @Test
  public void getInstanceHistoryRejectsEmptyId() {
    assertThrows(IllegalArgumentException.class, () -> client.getInstanceHistory(""));
    verify(mockInnerClient, never()).getInstanceHistory(any());
  }

  @Test
  public void rerunWorkflowFromEvent() {
    when(mockInnerClient.rerunWorkflowFromEvent("src", 2, null, null, false)).thenReturn("new-id");

    String newId = client.rerunWorkflowFromEvent("src", 2);

    verify(mockInnerClient, times(1)).rerunWorkflowFromEvent("src", 2, null, null, false);
    assertEquals("new-id", newId);
  }

  @Test
  public void rerunWorkflowFromEventWithOptions() {
    RerunWorkflowFromEventOptions options = new RerunWorkflowFromEventOptions()
        .setNewInstanceId("target").setInput("payload").setOverwriteInput(true);
    when(mockInnerClient.rerunWorkflowFromEvent("src", 3, "target", "payload", true)).thenReturn("target");

    String newId = client.rerunWorkflowFromEvent("src", 3, options);

    verify(mockInnerClient, times(1)).rerunWorkflowFromEvent("src", 3, "target", "payload", true);
    assertEquals("target", newId);
  }

  @Test
  public void rerunWorkflowFromEventRejectsInputWithoutOverwrite() {
    RerunWorkflowFromEventOptions options = new RerunWorkflowFromEventOptions().setInput("payload");
    assertThrows(IllegalArgumentException.class, () -> client.rerunWorkflowFromEvent("src", 1, options));
    verify(mockInnerClient, never()).rerunWorkflowFromEvent(any(), anyInt(), any(), any(), anyBoolean());
  }

  @Test
  public void rerunWorkflowFromEventRejectsNegativeEventId() {
    assertThrows(IllegalArgumentException.class, () -> client.rerunWorkflowFromEvent("src", -1));
    verify(mockInnerClient, never()).rerunWorkflowFromEvent(any(), anyInt(), any(), any(), anyBoolean());
  }

  @Test
  public void rerunWorkflowFromEventWithOptionsRejectsNegativeEventId() {
    RerunWorkflowFromEventOptions options = new RerunWorkflowFromEventOptions().setNewInstanceId("target");
    assertThrows(IllegalArgumentException.class, () -> client.rerunWorkflowFromEvent("src", -1, options));
    verify(mockInnerClient, never()).rerunWorkflowFromEvent(any(), anyInt(), any(), any(), anyBoolean());
  }

  @Test
  public void scheduleNewWorkflowWithAppIdOption() {
    String expectedName = TestWorkflow.class.getCanonicalName();
    String expectedAppId = "targetApp";
    NewWorkflowOptions options = new NewWorkflowOptions().setAppId(expectedAppId);

    client.scheduleNewWorkflow(TestWorkflow.class, options);

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor = ArgumentCaptor.forClass(
        NewOrchestrationInstanceOptions.class
    );

    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(eq(expectedName), captor.capture());

    assertEquals(expectedAppId, captor.getValue().getAppID());
  }

  @Test
  public void scheduleNewWorkflowWithOrderingOption() {
    NewWorkflowOptions options = new NewWorkflowOptions()
        .setOrdering(new WorkflowOrdering("customer-orders", OrderingFailurePolicy.BLOCK));

    client.scheduleNewWorkflow(TestWorkflow.class, options);

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor = ArgumentCaptor.forClass(
        NewOrchestrationInstanceOptions.class
    );
    verify(mockInnerClient, times(1))
        .scheduleNewOrchestrationInstance(eq(TestWorkflow.class.getCanonicalName()), captor.capture());

    Orchestration.WorkflowOrdering ordering = captor.getValue().getOrdering();
    assertEquals("customer-orders", ordering.getKey());
    assertEquals(Orchestration.OrderingFailurePolicy.ORDERING_FAILURE_POLICY_BLOCK, ordering.getOnPredecessorFailure());
  }

  @Test
  public void scheduleNewWorkflowWithPriorityOption() {
    client.scheduleNewWorkflow(TestWorkflow.class, new NewWorkflowOptions().setPriority(PriorityLevel.HIGH));
    client.scheduleNewWorkflow(TestWorkflow.class, new NewWorkflowOptions());

    ArgumentCaptor<NewOrchestrationInstanceOptions> captor = ArgumentCaptor.forClass(
        NewOrchestrationInstanceOptions.class
    );
    verify(mockInnerClient, times(2))
        .scheduleNewOrchestrationInstance(eq(TestWorkflow.class.getCanonicalName()), captor.capture());

    assertEquals(Orchestration.PriorityLevel.PRIORITY_LEVEL_HIGH,
        captor.getAllValues().get(0).getPriority().getPriorityLevel());
    assertNull(captor.getAllValues().get(1).getPriority());
  }

  @Test
  public void terminateWorkflowWithAppId() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";

    client.terminateWorkflow(expectedInstanceId, null, expectedAppId);

    verify(mockInnerClient, times(1)).terminate(expectedInstanceId, null, expectedAppId);
  }

  @Test
  public void suspendResumeWorkflowWithAppId() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";

    client.suspendWorkflow(expectedInstanceId, "suspending workflow instance", expectedAppId);
    client.resumeWorkflow(expectedInstanceId, "resuming workflow instance", expectedAppId);

    verify(mockInnerClient, times(1)).suspendInstance(expectedInstanceId,
        "suspending workflow instance", expectedAppId);
    verify(mockInnerClient, times(1)).resumeInstance(expectedInstanceId,
        "resuming workflow instance", expectedAppId);
  }

  @Test
  public void getWorkflowStateWithAppId() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(expectedInstanceId);
    when(mockInnerClient.getInstanceMetadata(expectedInstanceId, true, expectedAppId))
        .thenReturn(expectedMetadata);

    WorkflowState state = client.getWorkflowState(expectedInstanceId, true, expectedAppId);

    verify(mockInnerClient, times(1)).getInstanceMetadata(expectedInstanceId, true, expectedAppId);
    assertNotEquals(state, null);
    assertEquals(state.getWorkflowId(), expectedMetadata.getInstanceId());
  }

  @Test
  public void waitForWorkflowStartWithAppId() throws TimeoutException {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";
    Duration timeout = Duration.ofSeconds(10);

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(expectedInstanceId);
    when(mockInnerClient.waitForInstanceStart(expectedInstanceId, timeout, true, expectedAppId))
        .thenReturn(expectedMetadata);

    WorkflowState result = client.waitForWorkflowStart(expectedInstanceId, timeout, true, expectedAppId);

    verify(mockInnerClient, times(1)).waitForInstanceStart(expectedInstanceId, timeout, true, expectedAppId);
    assertNotEquals(result, null);
    assertEquals(result.getWorkflowId(), expectedMetadata.getInstanceId());
  }

  @Test
  public void waitForWorkflowCompletionWithAppId() throws TimeoutException {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";
    Duration timeout = Duration.ofSeconds(10);

    OrchestrationMetadata expectedMetadata = mock(OrchestrationMetadata.class);
    when(expectedMetadata.getInstanceId()).thenReturn(expectedInstanceId);
    when(mockInnerClient.waitForInstanceCompletion(expectedInstanceId, timeout, true, expectedAppId))
        .thenReturn(expectedMetadata);

    WorkflowState result = client.waitForWorkflowCompletion(expectedInstanceId, timeout, true, expectedAppId);

    verify(mockInnerClient, times(1)).waitForInstanceCompletion(expectedInstanceId, timeout, true, expectedAppId);
    assertNotEquals(result, null);
    assertEquals(result.getWorkflowId(), expectedMetadata.getInstanceId());
  }

  @Test
  public void raiseEventWithAppId() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedEventName = "TestEventName";
    Object expectedEventPayload = new Object();
    String expectedAppId = "targetApp";

    client.raiseEvent(expectedInstanceId, expectedEventName, expectedEventPayload, expectedAppId);

    verify(mockInnerClient, times(1)).raiseEvent(expectedInstanceId,
        expectedEventName, expectedEventPayload, expectedAppId);
  }

  @Test
  public void purgeWorkflowWithAppId() {
    String expectedInstanceId = "TestWorkflowInstanceId";
    String expectedAppId = "targetApp";

    client.purgeWorkflow(expectedInstanceId, expectedAppId);

    verify(mockInnerClient, times(1)).purgeInstance(expectedInstanceId, expectedAppId);
  }

  @Test
  public void close() throws InterruptedException {
    client.close();
    verify(mockInnerClient, times(1)).close();
    verify(mockGrpcChannel, times(1)).shutdown();
  }
}
