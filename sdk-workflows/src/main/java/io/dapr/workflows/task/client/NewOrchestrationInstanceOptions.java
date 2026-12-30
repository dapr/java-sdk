/*
 * Copyright 2025 The Dapr Authors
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

package io.dapr.workflows.task.client;

import io.dapr.durabletask.implementation.protobuf.Orchestration;
import io.dapr.workflows.task.serialization.DataConverter;

import java.time.Instant;

/**
 * Options for starting a new instance of an orchestration.
 */
public final class NewOrchestrationInstanceOptions {
  private String version;
  private String instanceId;
  private Object input;
  private Instant startTime;
  private String appID; // Target app ID for cross-app workflow routing
  private Orchestration.WorkflowOrdering ordering;
  private Orchestration.Priority priority;
  private boolean enforceUniqueInstanceId;

  /**
   * Default constructor for the {@link NewOrchestrationInstanceOptions} class.
   */
  public NewOrchestrationInstanceOptions() {
  }

  /**
   * Sets the version of the orchestration to start.
   *
   * @param version the user-defined version of the orchestration
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setVersion(String version) {
    this.version = version;
    return this;
  }

  /**
   * Sets the instance ID of the orchestration to start.
   * If no instance ID is configured, the orchestration will be created with a randomly generated instance ID.
   *
   * @param instanceId the ID of the new orchestration instance
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setInstanceId(String instanceId) {
    this.instanceId = instanceId;
    return this;
  }

  /**
   * Sets the input of the orchestration to start.
   * There are no restrictions on the type of inputs that can be used except that they must be serializable using
   * the {@link DataConverter} that was configured for the {@link DurableTaskClient} at creation time.
   *
   * @param input the input of the new orchestration instance
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setInput(Object input) {
    this.input = input;
    return this;
  }

  /**
   * Sets the start time of the new orchestration instance.
   * By default, new orchestration instances start executing immediately. This method can be used
   * to start them at a specific time in the future.
   *
   * @param startTime the start time of the new orchestration instance
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setStartTime(Instant startTime) {
    this.startTime = startTime;
    return this;
  }

  /**
   * Sets the target app ID for cross-app workflow routing.
   *
   * @param appID the target app ID for cross-app routing
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setAppID(String appID) {
    this.appID = appID;
    return this;
  }

  /**
   * Sets the ordering of the new orchestration.
   *
   * @param ordering the ordering
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setOrdering(Orchestration.WorkflowOrdering ordering) {
    this.ordering = ordering;
    return this;
  }

  /**
   * Sets the priority of the new orchestration.
   *
   * @param priority the priority, or null to leave it unset
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setPriority(Orchestration.Priority priority) {
    this.priority = priority;
    return this;
  }

  /**
   * Sets whether the instance ID of the new orchestration must be unique.
   * When enabled, scheduling fails with an {@code ALREADY_EXISTS} gRPC status if an orchestration
   * instance with the same ID already exists, regardless of whether that instance is still running
   * or has already completed. By default, scheduling over a completed instance restarts it.
   *
   * @param enforceUniqueInstanceId whether to reject instance IDs that already exist
   * @return this {@link NewOrchestrationInstanceOptions} object
   */
  public NewOrchestrationInstanceOptions setEnforceUniqueInstanceId(boolean enforceUniqueInstanceId) {
    this.enforceUniqueInstanceId = enforceUniqueInstanceId;
    return this;
  }

  /**
   * Gets the user-specified version of the new orchestration.
   *
   * @return the user-specified version of the new orchestration.
   */
  public String getVersion() {
    return this.version;
  }

  /**
   * Gets the instance ID of the new orchestration.
   *
   * @return the instance ID of the new orchestration.
   */
  public String getInstanceId() {
    return this.instanceId;
  }

  /**
   * Gets the input of the new orchestration.
   *
   * @return the input of the new orchestration.
   */
  public Object getInput() {
    return this.input;
  }

  /**
   * Gets the configured start time of the new orchestration instance.
   *
   * @return the configured start time of the new orchestration instance.
   */
  public Instant getStartTime() {
    return this.startTime;
  }

  /**
   * Gets the configured target app ID for cross-app workflow routing.
   *
   * @return the configured target app ID
   */
  public String getAppID() {
    return this.appID;
  }

  /**
   * Gets the ordering of the new orchestration.
   *
   * @return the ordering, or null when the orchestration is unordered
   */
  public Orchestration.WorkflowOrdering getOrdering() {
    return this.ordering;
  }

  /**
   * Gets the priority of the new orchestration.
   *
   * @return the priority, or null when none was set
   */
  public Orchestration.Priority getPriority() {
    return this.priority;
  }

  /**
   * Gets whether the instance ID of the new orchestration must be unique.
   *
   * @return true if instance IDs that already exist are rejected, false otherwise
   */
  public boolean isEnforceUniqueInstanceId() {
    return this.enforceUniqueInstanceId;
  }

  /**
   * Checks if an app ID is configured for cross-app routing.
   *
   * @return true if an app ID is configured, false otherwise
   */
  public boolean hasAppID() {
    return this.appID != null && !this.appID.isEmpty();
  }
}
