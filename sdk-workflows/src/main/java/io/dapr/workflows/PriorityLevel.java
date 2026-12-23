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

package io.dapr.workflows;

import io.dapr.durabletask.implementation.protobuf.Orchestration;

/**
 * The priority level of a workflow, an activity call, a child workflow call or a detached workflow. When the
 * runtime has more work waiting than free slots, work at a higher level runs first.
 *
 * <p>The constants are declared from the lowest level to the highest, so {@link #compareTo} orders them by priority.
 * The names match the levels of the {@code priority} block of a Dapr Configuration, where an entry for a workflow or
 * activity name wins over a level set in code. The fairness weight comes only from that Configuration.
 *
 * <p>Priority needs Dapr 1.20 or later. An older runtime ignores it.
 */
public enum PriorityLevel {
  /**
   * The lowest level.
   */
  BACKGROUND,

  /**
   * Below {@link #NORMAL}.
   */
  LOW,

  /**
   * The middle level.
   */
  NORMAL,

  /**
   * Above {@link #NORMAL}.
   */
  HIGH,

  /**
   * The highest level.
   */
  CRITICAL;

  /**
   * Converts this level to its protobuf form.
   *
   * <p>Public so the workflow executor and client in sibling packages can reach it; not intended for application
   * code.
   *
   * @return the protobuf priority carrying this level.
   */
  public Orchestration.Priority toProto() {
    return Orchestration.Priority.newBuilder().setPriorityLevel(toProtoLevel()).build();
  }

  private Orchestration.PriorityLevel toProtoLevel() {
    switch (this) {
      case BACKGROUND:
        return Orchestration.PriorityLevel.PRIORITY_LEVEL_BACKGROUND;
      case LOW:
        return Orchestration.PriorityLevel.PRIORITY_LEVEL_LOW;
      case NORMAL:
        return Orchestration.PriorityLevel.PRIORITY_LEVEL_NORMAL;
      case HIGH:
        return Orchestration.PriorityLevel.PRIORITY_LEVEL_HIGH;
      case CRITICAL:
        return Orchestration.PriorityLevel.PRIORITY_LEVEL_CRITICAL;
      default:
        throw new IllegalStateException("Unknown priority level: " + this);
    }
  }
}
