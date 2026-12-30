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

import io.dapr.actors.ActorId;
import io.dapr.actors.client.ActorClient;
import io.dapr.actors.client.ActorProxy;
import io.dapr.actors.client.ActorProxyBuilder;
import io.dapr.it.testcontainers.actors.app.MyActorService;
import io.dapr.it.testcontainers.support.ActorFailoverTopology;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies continued reminders after the selected actor host's application AND sidecar die. */
@Tag("testcontainers")
public class ActorReminderFailoverIT {
  private static final String ACTOR_TYPE = "MyActorTest";
  private static final String METHOD_NAME = "receiveReminder";
  private static final String REMINDER_NAME = "myReminder";
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration FAILOVER_TIMEOUT = Duration.ofMinutes(2);

  private ActorFailoverTopology topology;
  private ActorClient actorClient;
  private ActorProxy proxy;
  private boolean reminderRegistered;
  private String survivorId;

  /** Starts both registered HTTP actor hosts and the client on the same private network. */
  @BeforeEach
  public void init() {
    topology = new ActorFailoverTopology("actor-reminder-failover-it-one", "actor-reminder-failover-it-two",
        "actor-reminder-failover-it-client", MyActorService.class, ACTOR_TYPE);
    topology.start();
    actorClient = topology.actorClient();
    proxy = new ActorProxyBuilder<>(ACTOR_TYPE, ActorProxy.class, actorClient)
        .build(new ActorId(UUID.randomUUID().toString()));
    try {
      Awaitility.await().atMost(FAILOVER_TIMEOUT).ignoreExceptions().untilAsserted(() ->
          assertTrue(topology.hostAppIds().containsKey(identifier()), "Actor route must resolve before registration"));
    } catch (RuntimeException | Error failure) {
      topology.diagnostics();
      throw failure;
    }
  }

  /** Unregisters through the surviving actor, then closes the client before its owned topology. */
  @AfterEach
  public void tearDown() {
    try {
      if (reminderRegistered && proxy != null) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).ignoreExceptions().untilAsserted(() -> {
          String hostId = identifier();
          assertTrue(topology.hostAppIds().containsKey(hostId), "Cleanup returned an unknown actor host: " + hostId);
          if (survivorId != null) {
            assertEquals(survivorId, hostId);
          }
          proxy.invokeMethod("stopReminder", REMINDER_NAME).block(CALL_TIMEOUT);
        });
      }
    } catch (RuntimeException | Error failure) {
      topology.diagnostics();
      throw failure;
    } finally {
      try {
        if (actorClient != null) {
          actorClient.close();
        }
      } finally {
        if (topology != null) {
          topology.stop();
        }
      }
    }
  }

  /** Registers one reminder and requires fresh callback progression on the surviving known host. */
  @Test
  public void reminderRecoveryTest() {
    try {
      // Set the cleanup guard before invoking: a timed-out response may still have registered the reminder.
      reminderRegistered = true;
      proxy.invokeMethod("startReminder", REMINDER_NAME).block(CALL_TIMEOUT);
      Awaitility.await().atMost(Duration.ofSeconds(45)).ignoreExceptions().untilAsserted(() ->
          assertTrue(countCalls(reminderCalls()) >= 3, "Expected at least three initial callbacks"));

      Map<String, String> hosts = topology.hostAppIds();
      assertEquals(2, hosts.size(), "Failover requires exactly two unique fixture host IDs");
      String originalId = identifier();
      assertTrue(hosts.containsKey(originalId), "Unknown actor host: " + originalId);
      survivorId = hosts.keySet().stream().filter(id -> !id.equals(originalId)).findFirst().orElseThrow();
      System.out.printf("ActorReminderFailoverIT: selected=%s appID=%s survivor=%s actor=%s%n", originalId,
          hosts.get(originalId), survivorId, proxy.getActorId());
      topology.stopHost(originalId);

      Awaitility.await().atMost(FAILOVER_TIMEOUT).ignoreExceptions().untilAsserted(() -> {
        String relocatedId = identifier();
        assertNotEquals(originalId, relocatedId);
        assertEquals(survivorId, relocatedId, "Actor must relocate to the other registered host");
      });
      topology.verifySurvivors();

      // Freeze one fresh post-relocation API snapshot; never use the pre-failure or captured container logs.
      AtomicReference<List<String>> postRelocation = new AtomicReference<>();
      Awaitility.await().atMost(FAILOVER_TIMEOUT).ignoreExceptions().untilAsserted(() -> {
        assertEquals(survivorId, identifier());
        postRelocation.set(reminderCalls());
      });
      int baselineCalls = countCalls(postRelocation.get());
      System.out.printf("ActorReminderFailoverIT: relocated=%s freshBaselineCallbacks=%d%n", survivorId, baselineCalls);
      Awaitility.await().atMost(FAILOVER_TIMEOUT).ignoreExceptions().untilAsserted(() -> {
        assertEquals(survivorId, identifier());
        List<String> calls = reminderCalls();
        assertTrue(countCalls(calls) >= baselineCalls + 4, "Expected four additional post-relocation callbacks");
      });
      assertNotEquals(originalId, identifier());
      assertEquals(survivorId, identifier());
      topology.verifySurvivors();
    } catch (RuntimeException | Error failure) {
      topology.diagnostics();
      throw failure;
    }
  }

  private String identifier() {
    String id = proxy.invokeMethod("getIdentifier", String.class).block(CALL_TIMEOUT);
    assertNotNull(id, "Actor returned no fixture host ID");
    return id;
  }

  private List<String> reminderCalls() {
    ArrayList<String> logs = proxy.invokeMethod("getCallLog", ArrayList.class).block(CALL_TIMEOUT);
    assertNotNull(logs, "Actor returned no callback log");
    List<String> calls = new ArrayList<>();
    for (String entry : logs) {
      String[] parts = entry.split("\\|", 4);
      assertTrue(parts.length == 3 || parts.length == 4, "Invalid actor log entry: " + entry);
      if (METHOD_NAME.equals(parts[1])) {
        assertEquals(4, parts.length, "Reminder entry must retain its state");
        assertTrue("Enter".equals(parts[0]) || "Exit".equals(parts[0]), "Invalid reminder entry: " + entry);
        assertEquals("36", parts[2], "Reminder must retain its original String payload");
        calls.add(entry);
      }
    }
    return List.copyOf(calls);
  }

  private int countCalls(List<String> calls) {
    // Preserve the original baseline's paired entry/exit counting, not raw log-entry counts.
    return calls.size() / 2;
  }
}
