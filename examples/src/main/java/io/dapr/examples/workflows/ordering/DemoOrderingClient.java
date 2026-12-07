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

package io.dapr.examples.workflows.ordering;

import io.dapr.examples.workflows.utils.PropertyUtils;
import io.dapr.workflows.client.DaprWorkflowClient;
import io.dapr.workflows.client.NewWorkflowOptions;
import io.dapr.workflows.client.OrderingFailurePolicy;
import io.dapr.workflows.client.WorkflowOrdering;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

public class DemoOrderingClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(60);

  /**
   * The main method to start the client.
   *
   * @param args Input arguments (unused).
   * @throws Exception if a workflow does not finish in time.
   */
  public static void main(String[] args) throws Exception {
    try (DaprWorkflowClient client = new DaprWorkflowClient(PropertyUtils.getProperties(args))) {
      // Workflows that share a key run one at a time, in the order they were started.
      start(client, "order-1", new WorkflowOrdering("customer-42"));
      start(client, "order-2", new WorkflowOrdering("customer-42"));
      client.waitForWorkflowStart("order-1", TIMEOUT, false);
      System.out.printf("order-1 is %s, order-2 is %s%n", status(client, "order-1"), status(client, "order-2"));
      ship(client, "order-1");
      print(client, "order-1");
      ship(client, "order-2");
      print(client, "order-2");

      // order-3 cancels itself, without running, when the order before it under its key failed.
      start(client, "bad-order", new WorkflowOrdering("customer-7"));
      start(client, "order-3", new WorkflowOrdering("customer-7", OrderingFailurePolicy.CANCEL));
      print(client, "bad-order");
      print(client, "order-3");

      List.of("order-1", "order-2", "bad-order", "order-3").forEach(client::purgeWorkflow);
      System.out.println("Purged the orders");
    }
  }

  private static void start(DaprWorkflowClient client, String order, WorkflowOrdering ordering) {
    client.scheduleNewWorkflow(DemoOrderingWorkflow.class,
        new NewWorkflowOptions().setInstanceId(order).setInput(order).setOrdering(ordering));
  }

  // Each order waits for a "ship" event, so it holds its key until the client sends one.
  private static void ship(DaprWorkflowClient client, String order) throws TimeoutException {
    client.waitForWorkflowStart(order, TIMEOUT, false);
    client.raiseEvent(order, "ship", null);
  }

  private static String status(DaprWorkflowClient client, String order) {
    return client.getWorkflowState(order, false).getRuntimeStatus().name();
  }

  private static void print(DaprWorkflowClient client, String order) throws TimeoutException {
    System.out.printf("%s: %s%n", order,
        client.waitForWorkflowCompletion(order, TIMEOUT, false).getRuntimeStatus());
  }
}
