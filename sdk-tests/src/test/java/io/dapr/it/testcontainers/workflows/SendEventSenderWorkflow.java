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

package io.dapr.it.testcontainers.workflows;

import io.dapr.workflows.Workflow;
import io.dapr.workflows.WorkflowStub;

import java.time.Duration;

/**
 * Sends an event to the workflow instance given as input, then waits on a timer so that it is replayed
 * with the sent event already in its history.
 */
public class SendEventSenderWorkflow implements Workflow {

  @Override
  public WorkflowStub create() {
    return ctx -> {
      String receiverInstanceId = ctx.getInput(String.class);
      ctx.sendEvent(receiverInstanceId, SendEventReceiverWorkflow.EVENT_NAME, "hello from " + ctx.getInstanceId());
      ctx.createTimer(Duration.ofSeconds(1)).await();
      ctx.complete("sent");
    };
  }
}
