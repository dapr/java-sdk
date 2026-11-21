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
import io.dapr.it.testcontainers.actors.app.ActorReminderDataParam;
import io.dapr.it.testcontainers.actors.app.MyActorService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.dapr.it.Retry.callWithRetry;
import static io.dapr.it.actors.MyActorTestUtils.countMethodCalls;
import static io.dapr.it.actors.MyActorTestUtils.fetchMethodCallLogs;
import static io.dapr.it.actors.MyActorTestUtils.validateMessageContent;
import static io.dapr.it.actors.MyActorTestUtils.validateMethodCalls;

@Tag("testcontainers")
public class ActorReminderRecoveryIT {

  private static final Logger logger = LoggerFactory.getLogger(ActorReminderRecoveryIT.class);

  private static final String METHOD_NAME = "receiveReminder";

  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.forHttpActors(
      "actor-reminder-recovery-it", MyActorService.class, "MyActorTest", "MyActorBinaryTest", "MyActorObjectTest")
      .withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
          new Component("statestore", "state.redis", "v1", Map.of(
              "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true"))));

  /**
   * Parameters for this test.
   * Actor type, reminder payload and expected callback text.
   *
   * @return Collection of parameter tuples.
   */
  public static Stream<Arguments> data() {
    return Stream.of(Arguments.of(
                    "MyActorTest",
                    new ActorReminderDataParam("36", "String"),
                    "36"
            ),
            Arguments.of(
                    "MyActorTest",
                    new ActorReminderDataParam("\"my_text\"", "String"),
                    "\"my_text\""
            ),
            Arguments.of(
                    "MyActorBinaryTest",
                    new ActorReminderDataParam(new byte[]{0, 1}, "Binary"),
                    "AAE="
            ),
            Arguments.of(
                    "MyActorObjectTest",
                    new ActorReminderDataParam("{\"name\":\"abc\",\"age\":30}", "Object"),
                    "abc,30"
            )
    );
  }

  public String reminderName = UUID.randomUUID().toString();

  private ActorProxy proxy;
  private ActorClient actorClient;
  private ActorId actorId;
  private String actorType;
  private boolean registrationAttempted;

  @BeforeAll
  public static void start() throws Exception {
    ENVIRONMENT.start();
  }

  @AfterAll
  public static void stop() {
    ENVIRONMENT.stop();
  }

  public void setup(String actorType) {
    this.actorType = actorType;
    actorId = new ActorId(UUID.randomUUID().toString());
    actorClient = ENVIRONMENT.actorClient();
    logger.debug("Creating proxy builder");

    ActorProxyBuilder<ActorProxy> proxyBuilder =
        new ActorProxyBuilder(actorType, ActorProxy.class, actorClient);
    logger.debug("Creating actorId");
    logger.debug("Building proxy");
    proxy = proxyBuilder.build(actorId);
  }

  @AfterEach
  public void tearDown() throws InterruptedException {
    try {
      if (registrationAttempted && actorId != null && actorType != null) {
        // Resolve the current sidecar mappings even if rebuilding the invocation client failed.
        try (ActorClient cleanupClient = ENVIRONMENT.actorClient()) {
          ActorProxy cleanupProxy = new ActorProxyBuilder<>(actorType, ActorProxy.class, cleanupClient).build(actorId);
          logger.debug("Calling actor method 'stopReminder' to unregister reminder");
          callWithRetry(() -> cleanupProxy.invokeMethod("stopReminder", reminderName).block(Duration.ofSeconds(5)),
              10000);
        }
      }
    } finally {
      if (actorClient != null) {
        actorClient.close();
        actorClient = null;
      }
    }
  }

  /**
   * Create an actor, register a reminder, validates its content, restarts the runtime and confirms reminder continues.
   * @throws Exception This test is not expected to throw.  Thrown exceptions are bugs.
   */
  @ParameterizedTest
  @MethodSource("data")
  public void reminderRecoveryTest(
          String actorType,
          ActorReminderDataParam reminderDataParam,
          String expectedReminderStateText
  ) throws Exception {
    setup(actorType);

    logger.debug("Invoking actor method 'startReminder' which will register a reminder");
    proxy.invokeMethod("setReminderData", reminderDataParam).block();

    registrationAttempted = true;
    proxy.invokeMethod("startReminder", reminderName).block();

    logger.debug("Waiting for reminder to fire at least 3 times");
    final List<MethodEntryTracker> logs = new ArrayList<>();
    callWithRetry(() -> {
      logs.clear();
      logs.addAll(fetchMethodCallLogs(proxy));
      validateMethodCalls(logs, METHOD_NAME, 3);
      validateMessageContent(logs, METHOD_NAME, expectedReminderStateText);
    }, 30000);

    logger.info("Restarting Dapr sidecar");
    if (ENVIRONMENT.restartSidecar()) {
      actorClient.close();
      actorClient = null;
      proxy = null;
      actorClient = ENVIRONMENT.actorClient();
      proxy = new ActorProxyBuilder<>(actorType, ActorProxy.class, actorClient).build(actorId);
    }
    logger.info("Dapr sidecar restarted");

    // This baseline is fetched through the ready, restarted sidecar, not taken from startup output.
    final List<MethodEntryTracker> postRestartLogs = new ArrayList<>();
    callWithRetry(() -> {
      postRestartLogs.clear();
      postRestartLogs.addAll(fetchMethodCallLogs(proxy));
      validateMethodCalls(postRestartLogs, METHOD_NAME, 1);
      validateMessageContent(postRestartLogs, METHOD_NAME, expectedReminderStateText);
    }, 30000);
    final int postRestartCalls = countMethodCalls(postRestartLogs, METHOD_NAME);
    callWithRetry(() -> {
      List<MethodEntryTracker> additionalLogs = fetchMethodCallLogs(proxy);
      validateMethodCalls(additionalLogs, METHOD_NAME, postRestartCalls + 3);
      validateMessageContent(additionalLogs, METHOD_NAME, expectedReminderStateText);
    }, 60000);
  }

}
