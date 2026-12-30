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

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records the instance ID of every detached workflow that runs.
 */
public class DetachedTargetWorkflow implements Workflow {
  public static final Set<String> STARTED_INSTANCE_IDS = ConcurrentHashMap.newKeySet();

  @Override
  public WorkflowStub create() {
    return ctx -> {
      STARTED_INSTANCE_IDS.add(ctx.getInstanceId());
      ctx.complete("detached-completed");
    };
  }
}
