/*
 * Copyright 2024 The Dapr Authors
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

package io.dapr.it.testcontainers.resiliency;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import eu.rekawek.toxiproxy.model.toxic.Latency;
import io.dapr.client.DaprClient;
import io.dapr.client.DaprClientBuilder;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.it.testcontainers.support.Endpoints;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.dapr.it.testcontainers.ContainerConstants.TOXI_PROXY_IMAGE_TAG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Test SDK resiliency around {@code waitForSidecar} against an owned daprd. */
@Tag("testcontainers")
@Tag("resiliency")
public class WaitForSidecarIT {
  private static final Duration LATENCY = Duration.ofSeconds(5);
  private static final int PROXY_PORT = 8666;
  private static final int UNAVAILABLE_PORT = 8667;
  private static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer(TOXI_PROXY_IMAGE_TAG);
  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment
      .withoutApplication("wait-for-sidecar-it")
      .withPrerequisite(TOXIPROXY, "toxiproxy", List.of());
  private static Proxy proxy;
  private static Proxy unavailable;

  @BeforeAll
  static void init() throws IOException {
    try {
      ENVIRONMENT.start();
      ToxiproxyClient control = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort());
      proxy = control.createProxy("dapr", "0.0.0.0:" + PROXY_PORT, "dapr:3500");
      unavailable = control.createProxy("unavailable", "0.0.0.0:" + UNAVAILABLE_PORT, "dapr:3500");
      // Keep the container and mapped port reserved, but cut off this listener.
      unavailable.disable();
    } catch (IOException | RuntimeException | Error failure) {
      try {
        ENVIRONMENT.stop();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  @AfterAll
  static void stop() {
    ENVIRONMENT.stop();
  }

  @BeforeEach
  @AfterEach
  void resetProxy() throws IOException {
    try {
      for (Toxic toxic : proxy.toxics().getAll()) {
        toxic.remove();
      }
      proxy.enable();
    } finally {
      unavailable.disable();
    }
  }

  @Test
  public void waitSucceeds() throws Exception {
    try (DaprClient client = ENVIRONMENT.clientBuilder().build()) {
      client.waitForSidecar(5000).block();
    }
  }

  @Test
  public void waitTimeout() throws IOException {
    int timeoutInMillis = (int) LATENCY.minusMillis(100).toMillis();
    Latency latency = proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, LATENCY.toMillis());
    long started = System.nanoTime();
    try {
      assertThrows(RuntimeException.class, () -> {
        try (DaprClient client = viaProxyClientBuilder(PROXY_PORT).build()) {
          client.waitForSidecar(timeoutInMillis).block();
        }
      });
      assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(timeoutInMillis);
    } finally {
      latency.remove();
    }
  }

  @Test
  public void waitSlow() throws Exception {
    int timeoutInMillis = (int) LATENCY.plusMillis(100).toMillis();
    Latency latency = proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, LATENCY.toMillis());
    long started = System.nanoTime();
    try (DaprClient client = viaProxyClientBuilder(PROXY_PORT).build()) {
      client.waitForSidecar(timeoutInMillis).block();
      assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(LATENCY.toMillis());
    } finally {
      latency.remove();
    }
  }

  @Test
  public void waitNotRunningTimeout() {
    // Keep 5 seconds: the original wait regression did not reproduce at <= 2.5 seconds.
    int timeoutMilliseconds = 5000;
    long started = System.nanoTime();
    assertThrows(RuntimeException.class, () -> {
      try (DaprClient client = viaProxyClientBuilder(UNAVAILABLE_PORT).build()) {
        client.waitForSidecar(timeoutMilliseconds).block();
      }
    });
    assertThat(elapsedMillis(started)).isGreaterThanOrEqualTo(timeoutMilliseconds);
  }

  private static DaprClientBuilder viaProxyClientBuilder(int port) {
    int mapped = TOXIPROXY.getMappedPort(port);
    return Endpoints.client(TOXIPROXY.getHost(), mapped, mapped);
  }

  private static long elapsedMillis(long started) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
  }
}
