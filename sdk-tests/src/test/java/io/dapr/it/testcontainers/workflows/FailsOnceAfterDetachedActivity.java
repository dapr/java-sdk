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

import io.dapr.workflows.WorkflowActivity;
import io.dapr.workflows.WorkflowActivityContext;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fails the first time it runs with the input "after", so the calling workflow can be rerun from it.
 */
public class FailsOnceAfterDetachedActivity implements WorkflowActivity {
  private static final AtomicInteger AFTER_ATTEMPTS = new AtomicInteger();

  @Override
  public Object run(WorkflowActivityContext ctx) {
    String input = ctx.getInput(String.class);
    if ("after".equals(input) && AFTER_ATTEMPTS.incrementAndGet() == 1) {
      throw new IllegalStateException("first attempt after the detached workflow fails");
    }
    return input;
  }
}
