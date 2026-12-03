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

package io.dapr.workflows.client;

import io.dapr.durabletask.implementation.protobuf.Orchestration;

/**
 * What a workflow does when the workflow before it under its ordering key ran and did not complete successfully.
 *
 * <p>A workflow that never ran, such as one this policy cancelled, is skipped: the workflow after it applies its own
 * policy to the same failure.
 */
public enum OrderingFailurePolicy {
  /**
   * Run anyway.
   */
  CONTINUE,
  /**
   * Stay pending, holding up the key, until the failed workflow is started again under its instance ID and
   * completes, or is purged.
   */
  BLOCK,
  /**
   * Complete as terminated without running.
   */
  CANCEL;

  Orchestration.OrderingFailurePolicy toProto() {
    switch (this) {
      case BLOCK:
        return Orchestration.OrderingFailurePolicy.ORDERING_FAILURE_POLICY_BLOCK;
      case CANCEL:
        return Orchestration.OrderingFailurePolicy.ORDERING_FAILURE_POLICY_CANCEL;
      default:
        return Orchestration.OrderingFailurePolicy.ORDERING_FAILURE_POLICY_CONTINUE;
    }
  }
}
