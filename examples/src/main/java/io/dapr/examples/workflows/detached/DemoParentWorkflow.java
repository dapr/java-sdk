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

import io.dapr.workflows.Workflow;
import io.dapr.workflows.WorkflowStub;

public class DemoParentWorkflow implements Workflow {
  @Override
  public WorkflowStub create() {
    return ctx -> {
      ctx.getLogger().info("Starting Workflow: " + ctx.getName());

      // Returns the new instance ID right away. There is no task to await: the detached
      // workflow runs on its own and its result does not flow back here.
      String detachedInstanceId =
          ctx.scheduleNewDetachedWorkflow(DemoDetachedWorkflow.class.getName(), "order-1234");

      ctx.getLogger().info("Scheduled detached workflow with instance ID: " + detachedInstanceId);
      ctx.complete(detachedInstanceId);
    };
  }
}
