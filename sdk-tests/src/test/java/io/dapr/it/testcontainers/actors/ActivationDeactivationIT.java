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
 * limitations under the License.
 */

package io.dapr.it.testcontainers.actors;

import io.dapr.actors.ActorId;
import io.dapr.actors.client.ActorClient;
import io.dapr.actors.client.ActorProxyBuilder;
import io.dapr.it.testcontainers.actors.services.springboot.DemoActor;
import io.dapr.it.testcontainers.actors.services.springboot.DemoActorService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.dapr.it.Retry.callWithRetry;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("testcontainers")
public class ActivationDeactivationIT {

  private static Logger logger = LoggerFactory.getLogger(ActivationDeactivationIT.class);

  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.forHttpActors(
      "activation-deactivation-it", DemoActorService.class, "DemoActorTest")
      .withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
          new Component("statestore", "state.redis", "v1", Map.of(
              "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true"))));
  private static ActorClient actorClient;

  @BeforeAll
  public static void start() throws Exception {
    ENVIRONMENT.start();
    actorClient = ENVIRONMENT.actorClient();
  }

  @AfterAll
  public static void stop() {
    try {
      if (actorClient != null) {
        actorClient.close();
      }
    } finally {
      ENVIRONMENT.stop();
    }
  }

  @Test
  public void activateInvokeDeactivate() throws Exception {
    final AtomicInteger atomicInteger = new AtomicInteger(1);
    logger.debug("Creating proxy builder");
    ActorProxyBuilder<DemoActor> proxyBuilder = new ActorProxyBuilder(DemoActor.class, actorClient);
    logger.debug("Creating actorId");
    ActorId actorId1 = new ActorId(Integer.toString(atomicInteger.getAndIncrement()));
    logger.debug("Building proxy");
    DemoActor proxy = proxyBuilder.build(actorId1);

    callWithRetry(() -> {
      logger.debug("Invoking Say from Proxy");
      String sayResponse = proxy.say("message");
      logger.debug("asserting not null response: [" + sayResponse + "]");
      assertNotNull(sayResponse);
    }, 60000);

    logger.debug("Retrieving active Actors");
    List<String> activeActors = proxy.retrieveActiveActors();
    logger.debug("Active actors: [" + activeActors.toString() + "]");
    assertTrue(activeActors.contains(actorId1.toString()), "Expecting actorId:[" + actorId1.toString() + "]");

    ActorId actorId2 = new ActorId(Integer.toString(atomicInteger.getAndIncrement()));
    DemoActor proxy2 = proxyBuilder.build(actorId2);
    callWithRetry(() -> {
      List<String> activeActorsSecondTry = proxy2.retrieveActiveActors();
      logger.debug("Active actors: [" + activeActorsSecondTry.toString() + "]");
      assertFalse(activeActorsSecondTry.contains(actorId1.toString()),
          "NOT Expecting actorId:[" + actorId1.toString() + "]");
    }, 15000);
  }
}
