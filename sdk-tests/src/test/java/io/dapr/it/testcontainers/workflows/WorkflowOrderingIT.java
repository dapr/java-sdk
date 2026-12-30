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

package io.dapr.it.testcontainers.workflows;

import io.dapr.config.Properties;
import io.dapr.testcontainers.Component;
import io.dapr.testcontainers.DaprContainer;
import io.dapr.testcontainers.DaprLogLevel;
import io.dapr.workflows.client.DaprWorkflowClient;
import io.dapr.workflows.client.NewWorkflowOptions;
import io.dapr.workflows.client.OrderingFailurePolicy;
import io.dapr.workflows.client.WorkflowOrdering;
import io.dapr.workflows.client.WorkflowRuntimeStatus;
import io.dapr.workflows.runtime.WorkflowRuntime;
import io.dapr.workflows.runtime.WorkflowRuntimeBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.dapr.it.testcontainers.ContainerConstants.DAPR_PLACEMENT_EDGE_IMAGE_TAG;
import static io.dapr.it.testcontainers.ContainerConstants.DAPR_PLACEMENT_IMAGE_TAG;
import static io.dapr.it.testcontainers.ContainerConstants.DAPR_RUNTIME_EDGE_IMAGE_TAG;
import static io.dapr.it.testcontainers.ContainerConstants.DAPR_RUNTIME_IMAGE_TAG;
import static io.dapr.it.testcontainers.ContainerConstants.DAPR_SCHEDULER_EDGE_IMAGE_TAG;
import static io.dapr.it.testcontainers.ContainerConstants.DAPR_SCHEDULER_IMAGE_TAG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ordering keys are not in a dapr release yet, so this runs against the edge images.
 */
@Testcontainers
@Tag("testcontainers")
@Tag("dapr-head")
public class WorkflowOrderingIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  // How long a queued workflow is watched to show that it stays queued.
  private static final Duration QUEUED = Duration.ofSeconds(3);

  private static final DockerImageName EDGE_DAPRD_IMAGE = DockerImageName.parse(DAPR_RUNTIME_EDGE_IMAGE_TAG)
      .asCompatibleSubstituteFor(DAPR_RUNTIME_IMAGE_TAG);
  private static final DockerImageName EDGE_PLACEMENT_IMAGE = DockerImageName.parse(DAPR_PLACEMENT_EDGE_IMAGE_TAG)
      .asCompatibleSubstituteFor(DAPR_PLACEMENT_IMAGE_TAG);
  private static final DockerImageName EDGE_SCHEDULER_IMAGE = DockerImageName.parse(DAPR_SCHEDULER_EDGE_IMAGE_TAG)
      .asCompatibleSubstituteFor(DAPR_SCHEDULER_IMAGE_TAG);

  @Container
  private static final DaprContainer DAPR_CONTAINER = new DaprContainer(EDGE_DAPRD_IMAGE)
      .withAppName("workflow-ordering-app")
      .withPlacementImage(EDGE_PLACEMENT_IMAGE)
      .withSchedulerImage(EDGE_SCHEDULER_IMAGE)
      .withComponent(new Component("kvstore", "state.in-memory", "v1", Map.of("actorStateStore", "true")))
      .withDaprLogLevel(DaprLogLevel.DEBUG)
      .withLogConsumer(outputFrame -> System.out.println(outputFrame.getUtf8String()))
      .withAppChannelAddress("host.testcontainers.internal");

  private static DaprWorkflowClient client;
  private static WorkflowRuntime runtime;

  /**
   * Starts the client and the worker, then runs one instance so the worker is known to be connected.
   */
  @BeforeAll
  static void start() throws Exception {
    Properties properties = new Properties(Map.of(
        "dapr.grpc.endpoint", DAPR_CONTAINER.getGrpcEndpoint(),
        "dapr.http.endpoint", DAPR_CONTAINER.getHttpEndpoint()));
    client = new DaprWorkflowClient(properties);
    runtime = new WorkflowRuntimeBuilder(properties).registerWorkflow(OrderingTestWorkflow.class).build();
    runtime.start(false);

    String instanceId = client.scheduleNewWorkflow(OrderingTestWorkflow.class, "warm-up");
    client.waitForWorkflowCompletion(instanceId, TIMEOUT, false);
    client.purgeWorkflow(instanceId);
  }

  @AfterAll
  static void stop() throws Exception {
    client.close();
    runtime.close();
  }

  @Test
  void sameKeyRunsOneAtATime() throws Exception {
    String key = key();
    String first = start(key, "hold", OrderingFailurePolicy.CONTINUE);
    String second = start(key, "second", OrderingFailurePolicy.CONTINUE);

    client.waitForWorkflowStart(first, TIMEOUT, false);
    assertStaysPending(second);

    client.raiseEvent(first, "release", null);
    assertEquals(WorkflowRuntimeStatus.COMPLETED, finish(first));
    assertEquals(WorkflowRuntimeStatus.COMPLETED, finish(second));
    purge(first, second);
  }

  @Test
  void continueRunsAfterAFailure() throws Exception {
    String key = key();
    String failed = start(key, "fail", OrderingFailurePolicy.CONTINUE);
    String next = start(key, "next", OrderingFailurePolicy.CONTINUE);

    assertEquals(WorkflowRuntimeStatus.FAILED, finish(failed));
    assertEquals(WorkflowRuntimeStatus.COMPLETED, finish(next));
    purge(failed, next);
  }

  @Test
  void cancelTerminatesWithoutRunning() throws Exception {
    String key = key();
    String failed = start(key, "fail", OrderingFailurePolicy.CONTINUE);
    String next = start(key, "next", OrderingFailurePolicy.CANCEL);

    assertEquals(WorkflowRuntimeStatus.FAILED, finish(failed));
    assertEquals(WorkflowRuntimeStatus.TERMINATED, finish(next));
    purge(failed, next);
  }

  @Test
  void blockWaitsUntilTheFailureIsPurged() throws Exception {
    String key = key();
    String failed = start(key, "fail", OrderingFailurePolicy.CONTINUE);
    String next = start(key, "next", OrderingFailurePolicy.BLOCK);

    assertEquals(WorkflowRuntimeStatus.FAILED, finish(failed));
    assertStaysPending(next);

    assertTrue(client.purgeWorkflow(failed));
    assertEquals(WorkflowRuntimeStatus.COMPLETED, finish(next));
    purge(next);
  }

  private static String key() {
    return "it-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private static String start(String key, String input, OrderingFailurePolicy policy) {
    return client.scheduleNewWorkflow(OrderingTestWorkflow.class,
        new NewWorkflowOptions().setInput(input).setOrdering(new WorkflowOrdering(key, policy)));
  }

  private static WorkflowRuntimeStatus finish(String instanceId) throws Exception {
    return client.waitForWorkflowCompletion(instanceId, TIMEOUT, false).getRuntimeStatus();
  }

  private static void assertStaysPending(String instanceId) throws InterruptedException {
    Instant until = Instant.now().plus(QUEUED);
    while (Instant.now().isBefore(until)) {
      assertEquals(WorkflowRuntimeStatus.PENDING, client.getWorkflowState(instanceId, false).getRuntimeStatus());
      Thread.sleep(500);
    }
  }

  private static void purge(String... instanceIds) {
    List.of(instanceIds).forEach(client::purgeWorkflow);
  }
}
