/*
 * Copyright 2023 The Dapr Authors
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

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import io.dapr.actors.ActorId;
import io.dapr.actors.client.ActorClient;
import io.dapr.actors.client.ActorProxyBuilder;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.config.Properties;
import io.dapr.config.Property;
import io.dapr.it.testcontainers.ContainerConstants;
import io.dapr.it.testcontainers.actors.services.springboot.DemoActor;
import io.dapr.it.testcontainers.actors.services.springboot.DemoActorService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.it.testcontainers.support.Endpoints;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test SDK resiliency.
 */
@Tag("testcontainers")
@Disabled("Flaky when running on GitHub actions")
public class ActorSdkResiliencyIT {

  private static final ActorId ACTOR_ID = new ActorId(UUID.randomUUID().toString());

  private static final int NUM_ITERATIONS = 20;

  private static final Duration TIMEOUT = Duration.ofMillis(1000);

  private static final Duration LATENCY = TIMEOUT.dividedBy(2);

  private static final Duration JITTER = TIMEOUT.multipliedBy(2);

  private static final int MAX_RETRIES = -1;  // Infinity

  private static final int PROXY_PORT = 8666;

  private static final int HTTP_PROXY_PORT = 8667;

  private static final Duration INFINITE_WRITE_BOUND = Duration.ofSeconds(30);

  private static DaprTestEnvironment environment;

  private static ToxiproxyContainer toxiproxy;

  private static Proxy grpcProxy;

  @BeforeAll
  public static void init() throws Exception {
    toxiproxy = new ToxiproxyContainer(ContainerConstants.TOXI_PROXY_IMAGE_TAG);
    environment = DaprTestEnvironment.forHttpActors(
        "actor-sdk-resiliency-it", DemoActorService.class, "DemoActorTest")
        .withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
            new Component("statestore", "state.redis", "v1", Map.of(
                "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true"))))
        .withPrerequisite(toxiproxy, "toxiproxy", List.of());
    environment.start();
    ToxiproxyClient toxiproxyClient = new ToxiproxyClient(toxiproxy.getHost(), toxiproxy.getControlPort());
    grpcProxy = toxiproxyClient.createProxy("dapr_grpc", "0.0.0.0:" + PROXY_PORT, "dapr:50001");
    toxiproxyClient.createProxy("dapr_http", "0.0.0.0:" + HTTP_PROXY_PORT, "dapr:3500");
  }

  @AfterAll
  public static void stop() {
    if (environment != null) {
      environment.stop();
    }
  }

  private static ActorClient newActorClientViaProxy(ResiliencyOptions resiliencyOptions) {
    int mappedPort = toxiproxy.getMappedPort(PROXY_PORT);
    int mappedHttpPort = toxiproxy.getMappedPort(HTTP_PROXY_PORT);
    Map<Property<?>, String> overrides = Map.of(
        Properties.HTTP_ENDPOINT, Endpoints.http(toxiproxy.getHost(), mappedHttpPort).toString(),
        Properties.HTTP_PORT, Integer.toString(mappedHttpPort),
        Properties.GRPC_ENDPOINT, Endpoints.http(toxiproxy.getHost(), mappedPort).getRawAuthority(),
        Properties.SIDECAR_IP, toxiproxy.getHost(),
        Properties.GRPC_PORT, Integer.toString(mappedPort));
    return new ActorClient(new Properties(overrides), resiliencyOptions);
  }

  private static DemoActor buildDemoActorProxy(ActorClient actorClient) {
    ActorProxyBuilder<DemoActor> builder = new ActorProxyBuilder<>(DemoActor.class, actorClient);
    return builder.build(ACTOR_ID);
  }

  @Test
  @Disabled("Flaky when running on GitHub actions")
  public void retryAndTimeout() throws Exception {
    ExecutorService writes = Executors.newSingleThreadExecutor(task -> {
      Thread thread = new Thread(task, "actor-sdk-resiliency-infinite-write");
      thread.setDaemon(true);
      return thread;
    });
    try (ActorClient directClient = environment.actorClient();
         ActorClient toxiClient = newActorClientViaProxy(new ResiliencyOptions().setTimeout(TIMEOUT));
         ActorClient oneRetryClient = newActorClientViaProxy(
             new ResiliencyOptions().setTimeout(TIMEOUT).setMaxRetries(1));
         ActorClient resilientClient = newActorClientViaProxy(
             new ResiliencyOptions().setTimeout(TIMEOUT).setMaxRetries(MAX_RETRIES))) {
      DemoActor demoActor = buildDemoActorProxy(directClient);
      DemoActor toxiDemoActor = buildDemoActorProxy(toxiClient);
      DemoActor oneRetryDemoActor = buildDemoActorProxy(oneRetryClient);
      DemoActor resilientDemoActor = buildDemoActorProxy(resilientClient);
      var latency = grpcProxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, LATENCY.toMillis());
      try {
        latency.setJitter(JITTER.toMillis());
        exercisePolicies(writes, demoActor, toxiDemoActor, oneRetryDemoActor, resilientDemoActor);
      } finally {
        latency.remove();
      }
    } finally {
      writes.shutdownNow();
      assertTrue(writes.awaitTermination(5, TimeUnit.SECONDS), "Infinite actor write did not stop after cancellation");
    }
  }

  private static void exercisePolicies(ExecutorService writes, DemoActor demoActor, DemoActor toxiDemoActor,
      DemoActor oneRetryDemoActor, DemoActor resilientDemoActor) throws Exception {
    AtomicInteger toxiClientErrorCount = new AtomicInteger();
    AtomicInteger retryOneClientErrorCount = new AtomicInteger();
    String message = "hello world";
    for (int i = 0; i < NUM_ITERATIONS; i++) {
      try {
        toxiDemoActor.writeMessage(message);
      } catch (Exception e) {
        // This call should fail sometimes. So, we count.
        toxiClientErrorCount.incrementAndGet();
      }
      try {
        oneRetryDemoActor.writeMessage(message);
      } catch (Exception e) {
        // This call should fail sometimes. So, we count.
        retryOneClientErrorCount.incrementAndGet();
      }

      // The SDK policy remains infinite; bound and cancel the work only for diagnosis.
      var write = writes.submit(() -> resilientDemoActor.writeMessage(message));
      try {
        write.get(INFINITE_WRITE_BOUND.toMillis(), TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        throw new AssertionError("Infinite actor retry exceeded " + INFINITE_WRITE_BOUND + " at iteration " + i
            + "; no-retry errors=" + toxiClientErrorCount.get()
            + ", one-retry errors=" + retryOneClientErrorCount.get(), e);
      } finally {
        write.cancel(true);
      }
      // Makes sure the value was actually saved.
      String savedValue = demoActor.readMessage();
      assertEquals(message, savedValue);
    }

    // This assertion makes sure that toxicity is on
    assertTrue(toxiClientErrorCount.get() > 0);
    assertTrue(retryOneClientErrorCount.get() > 0);
    // A client without retries should have more errors than a client with one retry.
    assertTrue(toxiClientErrorCount.get() > retryOneClientErrorCount.get());
  }
}
