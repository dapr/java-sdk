/*
 * Copyright 2021 The Dapr Authors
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
import io.dapr.actors.client.ActorProxy;
import io.dapr.actors.client.ActorProxyBuilder;
import io.dapr.it.actors.MethodEntryTracker;
import io.dapr.it.testcontainers.actors.app.MyActorService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.dapr.it.Retry.callWithRetry;
import static io.dapr.it.actors.MyActorTestUtils.fetchMethodCallLogs;
import static io.dapr.it.actors.MyActorTestUtils.validateMessageContent;
import static io.dapr.it.actors.MyActorTestUtils.validateMethodCalls;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@Tag("testcontainers")
public class ActorTimerRecoveryIT {

  private static final Logger logger = LoggerFactory.getLogger(ActorTimerRecoveryIT.class);

  private static final String METHOD_NAME = "clock";

  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.forHttpActors(
      "actor-timer-recovery-it", MyActorService.class, "MyActorTest", "MyActorBinaryTest", "MyActorObjectTest")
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

  /**
   * Create an actor, register a timer, validates its content, restarts the Actor and confirms timer continues.
   * @throws Exception This test is not expected to throw.  Thrown exceptions are bugs.
   */
  @Test
  public void timerRecoveryTest() throws Exception {
    String actorType = "MyActorTest";
    logger.debug("Creating proxy builder");

    ActorProxyBuilder<ActorProxy> proxyBuilder =
        new ActorProxyBuilder(actorType, ActorProxy.class, actorClient);
    logger.debug("Creating actorId");
    ActorId actorId = new ActorId(UUID.randomUUID().toString());
    logger.debug("Building proxy");
    ActorProxy proxy = proxyBuilder.build(actorId);

    Throwable failure = null;
    try {
      logger.debug("Invoking actor method 'startTimer' which will register a timer");
      proxy.invokeMethod("startTimer", "myTimer").block();

      logger.debug("Waiting for timer to fire at least 3 times");
      final List<MethodEntryTracker> logs = new ArrayList<>();
      callWithRetry(() -> {
        logs.clear();
        logs.addAll(fetchMethodCallLogs(proxy));
        validateMethodCalls(logs, METHOD_NAME, 3);
        validateMessageContent(logs, METHOD_NAME, "ping!");
      }, 30000);

      // Restart only the app, with no inserted downtime or daprd health-policy changes.
      // Timers survive only when the restart is quick enough to avoid actor-health eviction.
      ENVIRONMENT.restartApp();

      final List<MethodEntryTracker> newLogs = new ArrayList<>();
      callWithRetry(() -> {
        newLogs.clear();
        newLogs.addAll(fetchMethodCallLogs(proxy));
        validateMethodCalls(newLogs, METHOD_NAME, 3);
        validateMessageContent(newLogs, METHOD_NAME, "ping!");
      }, 30000);

      // The new app JVM must produce new callbacks, not return the previous actor's logs.
      for (MethodEntryTracker oldLog : logs) {
        for (MethodEntryTracker newLog : newLogs) {
          assertNotEquals(oldLog.toString(), newLog.toString());
        }
      }
    } catch (Exception | AssertionError e) {
      failure = e;
      throw e;
    } finally {
      logger.debug("Calling actor method 'stopTimer' to unregister timer");
      try {
        callWithRetry(() -> proxy.invokeMethod("stopTimer", "myTimer").block(Duration.ofSeconds(5)), 10000);
      } catch (Exception | AssertionError cleanup) {
        if (failure == null) {
          throw cleanup;
        }
        failure.addSuppressed(cleanup);
      }
    }
  }

}
