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

import io.dapr.workflows.Workflow;
import io.dapr.workflows.WorkflowStub;

import java.time.Duration;

public class DemoOrderingWorkflow implements Workflow {
  @Override
  public WorkflowStub create() {
    return ctx -> {
      String order = ctx.getInput(String.class);
      if (order.startsWith("bad")) {
        throw new IllegalArgumentException("Cannot process " + order);
      }
      ctx.createTimer(Duration.ofSeconds(2)).await();
      ctx.complete("Processed " + order);
    };
  }
}
