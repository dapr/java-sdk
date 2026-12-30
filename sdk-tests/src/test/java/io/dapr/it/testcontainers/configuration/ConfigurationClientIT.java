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

package io.dapr.it.testcontainers.configuration;

import io.dapr.client.DaprClient;
import io.dapr.client.domain.ConfigurationItem;
import io.dapr.client.domain.SubscribeConfigurationResponse;
import io.dapr.client.domain.UnsubscribeConfigurationResponse;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import redis.clients.jedis.Jedis;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Tests Redis configuration reads and subscriptions without a callback application. */
@Tag("testcontainers")
public class ConfigurationClientIT {

  private static final String CONFIG_STORE_NAME = "redisconfigstore";
  private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration UNSUBSCRIBED_INTERVAL = Duration.ofSeconds(2);
  private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.withoutApplication("config-it");
  private String key1;
  private String key2;
  private String key3;
  private Map<String, String> initialValues;
  private Map<String, String> updatedValues;

  private DaprClient daprClient;
  private Jedis jedis;

  @BeforeAll
  public static void init() {
    ENVIRONMENT.withPrerequisite(REDIS, "redis", List.of(
        new Component(CONFIG_STORE_NAME, "configuration.redis", "v1", Map.of(
            "redisHost", "redis:6379",
            "redisPassword", ""
        ))));
    ENVIRONMENT.start();
  }

  @AfterAll
  public static void stopEnvironment() {
    ENVIRONMENT.stop();
  }

  @BeforeEach
  public void setupConfigStore() {
    String keyPrefix = UUID.randomUUID().toString();
    key1 = keyPrefix + "-myconfigkey1";
    key2 = keyPrefix + "-myconfigkey2";
    key3 = keyPrefix + "-myconfigkey3";
    initialValues = Map.of(
        key1, "myconfigvalue1||1",
        key2, "myconfigvalue2||1",
        key3, "myconfigvalue3||1"
    );
    updatedValues = Map.of(
        key1, "update_myconfigvalue1||2",
        key2, "update_myconfigvalue2||2",
        key3, "update_myconfigvalue3||2"
    );
    daprClient = ENVIRONMENT.clientBuilder().build();
    jedis = new Jedis(REDIS.getHost(), REDIS.getMappedPort(6379));
    seedRedis(initialValues);
  }

  @AfterEach
  public void tearDown() throws Exception {
    try {
      if (jedis != null) {
        jedis.close();
      }
    } finally {
      if (daprClient != null) {
        daprClient.close();
      }
    }
  }

  @Test
  public void getConfiguration() {
    ConfigurationItem item = daprClient.getConfiguration(CONFIG_STORE_NAME, key1).block(RESPONSE_TIMEOUT);
    assertNotNull(item);
    assertEquals("myconfigvalue1", item.getValue());
    assertEquals("1", item.getVersion());
  }

  @Test
  public void getConfigurations() {
    Map<String, ConfigurationItem> items = daprClient
        .getConfiguration(CONFIG_STORE_NAME, key1, key2).block(RESPONSE_TIMEOUT);
    assertNotNull(items);
    assertEquals(Set.of(key1, key2), items.keySet());
    assertEquals("myconfigvalue1", items.get(key1).getValue());
    assertEquals("myconfigvalue2", items.get(key2).getValue());
    assertEquals("1", items.get(key1).getVersion());
    assertEquals("1", items.get(key2).getVersion());
  }

  @Test
  public void subscribeConfiguration() throws InterruptedException {
    BlockingQueue<SubscribeConfigurationResponse> observations = new ArrayBlockingQueue<>(16);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<String> subscriptionId = new AtomicReference<>();
    Disposable subscription = subscribe(observations, failure, subscriptionId, key1, key2);
    try {
      awaitAcknowledgement(observations, failure, subscriptionId, key1, key2);
      seedRedis(updatedValues);
      Set<String> remaining = new HashSet<>(Set.of(key1, key2));
      long deadline = System.nanoTime() + RESPONSE_TIMEOUT.toNanos();
      while (!remaining.isEmpty()) {
        SubscribeConfigurationResponse update = awaitResponse(observations, failure, deadline);
        assertEquals(1, update.getItems().size());
        String key = update.getItems().keySet().iterator().next();
        assertTrue(Set.of(key1, key2).contains(key), "Unexpected configuration key: " + key);
        assertUpdate(update, key, updatedValues.get(key).split("\\|\\|", 2)[0], "2");
        remaining.remove(key);
      }
      assertNoAsyncFailure(failure);
    } finally {
      try {
        if (subscriptionId.get() != null) {
          unsubscribe(subscriptionId.get());
        }
        assertNoAsyncFailure(failure);
      } finally {
        subscription.dispose();
      }
    }
  }

  @Test
  public void unsubscribeConfigurationItems() throws InterruptedException {
    BlockingQueue<SubscribeConfigurationResponse> observations = new ArrayBlockingQueue<>(16);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<String> subscriptionId = new AtomicReference<>();
    Disposable subscription = subscribe(observations, failure, subscriptionId, key1);
    boolean unsubscribed = false;
    try {
      awaitAcknowledgement(observations, failure, subscriptionId, key1);
      assertEquals("OK", jedis.set(key1, "update_myconfigvalue1||2"));
      SubscribeConfigurationResponse delivered = awaitResponse(
          observations, failure, System.nanoTime() + RESPONSE_TIMEOUT.toNanos());
      assertUpdate(delivered, key1, "update_myconfigvalue1", "2");

      unsubscribe(subscriptionId.get());
      unsubscribed = true;
      // Keep the same consumer attached: disposal here would manufacture a successful negative assertion.
      for (int version = 3; version <= 7; version++) {
        assertEquals("OK", jedis.set(key1, "after_unsubscribe_myconfigvalue1_" + version + "||" + version));
      }
      long deadline = System.nanoTime() + UNSUBSCRIBED_INTERVAL.toNanos();
      while (System.nanoTime() < deadline) {
        assertNoAsyncFailure(failure);
        SubscribeConfigurationResponse update = observations.poll(
            Math.min(TimeUnit.MILLISECONDS.toNanos(100), Math.max(1, deadline - System.nanoTime())),
            TimeUnit.NANOSECONDS);
        if (update != null) {
          assertTrue(update.getItems().isEmpty(), "Configuration update delivered after unsubscribe");
        }
      }
      assertNoAsyncFailure(failure);
    } finally {
      try {
        if (!unsubscribed && subscriptionId.get() != null) {
          unsubscribe(subscriptionId.get());
        }
        assertNoAsyncFailure(failure);
      } finally {
        subscription.dispose();
      }
    }
  }

  private Disposable subscribe(BlockingQueue<SubscribeConfigurationResponse> observations,
      AtomicReference<Throwable> failure, AtomicReference<String> subscriptionId, String... keys) {
    Flux<SubscribeConfigurationResponse> responses = daprClient.subscribeConfiguration(CONFIG_STORE_NAME, keys);
    return responses.subscribe(response -> {
      String id = response.getSubscriptionId();
      if (id != null && !id.isBlank()) {
        subscriptionId.compareAndSet(null, id);
      }
      if (!observations.offer(response)) {
        failure.compareAndSet(null, new IllegalStateException("Configuration observation queue overflow"));
      }
    }, error -> failure.compareAndSet(null, error));
  }

  private void awaitAcknowledgement(BlockingQueue<SubscribeConfigurationResponse> observations,
      AtomicReference<Throwable> failure, AtomicReference<String> subscriptionId, String... keys)
      throws InterruptedException {
    SubscribeConfigurationResponse acknowledgement = awaitResponse(
        observations, failure, System.nanoTime() + RESPONSE_TIMEOUT.toNanos());
    assertTrue(acknowledgement.getItems().isEmpty(), "Expected subscription acknowledgement before updates");
    assertNotNull(acknowledgement.getSubscriptionId());
    assertTrue(!acknowledgement.getSubscriptionId().isBlank());
    assertEquals(acknowledgement.getSubscriptionId(), subscriptionId.get());

    // The runtime's ID does not await Redis SUBSCRIBE registration in the component's asynchronous workers.
    // Unique per-test keys prevent an older subscription from satisfying this registration check.
    // redisDB is unset in the component (default 0), matching this Jedis connection's selected DB.
    int database = jedis.getDB();
    String[] channels = Arrays.stream(keys)
        .map(key -> "__keyspace@" + database + "__:" + key).toArray(String[]::new);
    long deadline = System.nanoTime() + RESPONSE_TIMEOUT.toNanos();
    Map<String, Long> lastCounts = Map.of();
    while (System.nanoTime() < deadline) {
      assertNoAsyncFailure(failure);
      Map<String, Long> counts = jedis.pubsubNumSub(channels);
      lastCounts = counts;
      assertNoAsyncFailure(failure);
      if (Arrays.stream(channels).allMatch(channel -> counts.getOrDefault(channel, 0L) > 0)) {
        return;
      }
      long remaining = deadline - System.nanoTime();
      if (remaining > 0) {
        TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(25), remaining));
      }
    }
    assertNoAsyncFailure(failure);
    fail("Timed out waiting for Redis subscription registration: keys=" + Arrays.toString(keys)
        + ", channels=" + Arrays.toString(channels) + ", subscriberCounts=" + lastCounts);
  }

  private SubscribeConfigurationResponse awaitResponse(BlockingQueue<SubscribeConfigurationResponse> observations,
      AtomicReference<Throwable> failure, long deadline) throws InterruptedException {
    while (System.nanoTime() < deadline) {
      assertNoAsyncFailure(failure);
      SubscribeConfigurationResponse response = observations.poll(
          Math.min(TimeUnit.MILLISECONDS.toNanos(100), Math.max(1, deadline - System.nanoTime())),
          TimeUnit.NANOSECONDS);
      assertNoAsyncFailure(failure);
      if (response != null) {
        return response;
      }
    }
    assertNoAsyncFailure(failure);
    return fail("Timed out waiting for configuration subscription response");
  }

  private void assertUpdate(SubscribeConfigurationResponse response, String key, String value, String version) {
    assertEquals(Set.of(key), response.getItems().keySet());
    ConfigurationItem item = response.getItems().get(key);
    assertEquals(key, item.getKey());
    assertEquals(value, item.getValue());
    assertEquals(version, item.getVersion());
  }

  private void assertNoAsyncFailure(AtomicReference<Throwable> failure) {
    if (failure.get() != null) {
      throw new AssertionError("Configuration subscription failed", failure.get());
    }
  }

  private void unsubscribe(String subscriptionId) {
    UnsubscribeConfigurationResponse response = daprClient
        .unsubscribeConfiguration(subscriptionId, CONFIG_STORE_NAME).block(RESPONSE_TIMEOUT);
    assertNotNull(response);
    assertTrue(response.getIsUnsubscribed(), response.getMessage());
  }

  private void seedRedis(Map<String, String> values) {
    String[] flat = new String[values.size() * 2];
    int i = 0;
    for (Map.Entry<String, String> entry : values.entrySet()) {
      flat[i++] = entry.getKey();
      flat[i++] = entry.getValue();
    }
    jedis.mset(flat);
  }
}
