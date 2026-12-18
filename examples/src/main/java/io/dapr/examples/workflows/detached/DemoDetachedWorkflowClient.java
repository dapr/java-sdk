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
package io.dapr.examples.workflows.detached;

import io.dapr.examples.workflows.utils.PropertyUtils;
import io.dapr.workflows.client.DaprWorkflowClient;
import io.dapr.workflows.client.WorkflowState;

import java.util.concurrent.TimeoutException;

public class DemoDetachedWorkflowClient {
  /**
   * The main method to start the client.
   *
   * @param args Input arguments (unused).
   */
  public static void main(String[] args) {
    try (DaprWorkflowClient client = new DaprWorkflowClient(PropertyUtils.getProperties(args))) {
      String instanceId = client.scheduleNewWorkflow(DemoParentWorkflow.class);
      System.out.printf("Started a new detached-workflow model workflow with instance ID: %s%n", instanceId);
      WorkflowState parentState = client.waitForWorkflowCompletion(instanceId, null, true);

      // The detached workflow is a top-level instance, so it is observed like any other.
      String detachedInstanceId = parentState.readOutputAs(String.class);
      WorkflowState detachedState = client.waitForWorkflowCompletion(detachedInstanceId, null, true);
      System.out.printf("detached workflow instance with ID: %s completed with result: %s%n",
          detachedInstanceId, detachedState.readOutputAs(String.class));
    } catch (TimeoutException | InterruptedException e) {
      throw new RuntimeException(e);
    }
  }
}
