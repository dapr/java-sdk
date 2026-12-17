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
 * Waits for the event that {@link SendEventSenderWorkflow} sends and completes with its payload.
 */
public class SendEventReceiverWorkflow implements Workflow {

  public static final String EVENT_NAME = "Greeting";

  @Override
  public WorkflowStub create() {
    return ctx -> {
      String greeting = ctx.waitForExternalEvent(EVENT_NAME, Duration.ofSeconds(30), String.class).await();
      ctx.complete(greeting);
    };
  }
}
