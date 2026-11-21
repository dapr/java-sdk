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

package io.dapr.it.testcontainers.actors;

import io.dapr.it.testcontainers.actors.app.MyActorGrpcService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.testcontainers.containers.GenericContainer;

import java.util.List;
import java.util.Map;

/**
 * Cancelled actor calls on an app that hosts actors over the Dapr actor event stream.
 */
@Tag("testcontainers")
public class ActorCancelledCallGrpcHostIT extends AbstractActorCancelledCallIT {

  private static final String APP_NAME = "actor-cancelled-call-grpc-host-it";
  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.forActorEvents(
      APP_NAME, MyActorGrpcService.class, "MyActorTest", "MyActorBinaryTest", "MyActorObjectTest")
      .withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
          new Component("statestore", "state.redis", "v1", Map.of(
              "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true"))));

  @BeforeAll
  public static void start() throws Exception {
    ENVIRONMENT.start();
  }

  @AfterAll
  public static void stop() {
    ENVIRONMENT.stop();
  }

  @Override
  protected DaprTestEnvironment environment() {
    return ENVIRONMENT;
  }
}
