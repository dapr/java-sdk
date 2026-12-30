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

package io.dapr.it.testcontainers.resiliency;

import com.github.tomakehurst.wiremock.client.WireMock;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import eu.rekawek.toxiproxy.model.toxic.Latency;
import eu.rekawek.toxiproxy.model.toxic.Timeout;
import io.dapr.client.DaprClient;
import io.dapr.client.DaprClientBuilder;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.exceptions.DaprException;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.it.testcontainers.support.Endpoints;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.shaded.org.awaitility.Awaitility;
import org.testcontainers.shaded.org.awaitility.core.ConditionTimeoutException;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.MountableFile;
import reactor.core.Disposable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.dapr.it.testcontainers.ContainerConstants.JDK_17_TEMURIN_JAMMY;
import static io.dapr.it.testcontainers.ContainerConstants.TOXI_PROXY_IMAGE_TAG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** SDK deadlines and retries against real daprd, with a separate retry-count fixture. */
@Tag("testcontainers")
@Tag("resiliency")
public class SdkResiliencyIT {
  private static final String STATE_STORE_NAME = "kvstore";
  private static final String SAVE_STATE_PATH = "/dapr.proto.runtime.v1.Dapr/SaveState";
  private static final int INFINITE_RETRY = -1;
  private static final int PROXY_PORT = 8666;
  private static final int FIXTURE_PORT = 8080;
  private static final Duration SDK_TIMEOUT = Duration.ofMillis(900);
  private static final Duration PROXY_LATENCY = Duration.ofMillis(950);
  private static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer(TOXI_PROXY_IMAGE_TAG);
  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment
      .withoutApplication("sdk-resiliency-it")
      .withPrerequisite(TOXIPROXY, "toxiproxy", List.of());
  private static GenericContainer<?> fixture;
  private static WireMock wireMock;
  private static Proxy proxy;

  @BeforeAll
  static void configure() throws IOException {
    try {
      fixture = newFixture();
      ENVIRONMENT.withPrerequisite(fixture, "wiremock", List.of());
      ENVIRONMENT.start();
      wireMock = new WireMock(fixture.getHost(), fixture.getMappedPort(FIXTURE_PORT));
      ToxiproxyClient control = new ToxiproxyClient(TOXIPROXY.getHost(), TOXIPROXY.getControlPort());
      proxy = control.createProxy("dapr", "0.0.0.0:" + PROXY_PORT, "dapr:3500");
    } catch (IOException | RuntimeException | Error failure) {
      try {
        ENVIRONMENT.stop();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static GenericContainer<?> newFixture() {
    // Consume the existing pre-integration-test repository-layout staging, not the host Maven cache.
    Path jar = Path.of("target", "it-runtime", "lib", "org", "wiremock", "wiremock-standalone", "3.9.1",
        "wiremock-standalone-3.9.1.jar").toAbsolutePath().normalize();
    if (!Files.isRegularFile(jar)) {
      throw new IllegalStateException("Missing staged WireMock standalone dependency: " + jar);
    }
    // The standalone entrypoint enables plaintext HTTP/2 by default. Do not disable it:
    // the SDK sends gRPC HTTP/2 POSTs to this HTTP fixture, not REST state requests.
    return new GenericContainer<>(JDK_17_TEMURIN_JAMMY)
        .withExposedPorts(FIXTURE_PORT)
        .withCopyFileToContainer(MountableFile.forHostPath(jar), "/wiremock/wiremock.jar")
        .withCommand("java", "-jar", "/wiremock/wiremock.jar", "--port", Integer.toString(FIXTURE_PORT),
            "--bind-address", "0.0.0.0", "--root-dir", "/wiremock")
        .waitingFor(Wait.forHttp("/__admin/mappings").forPort(FIXTURE_PORT).forStatusCode(200));
  }

  @AfterAll
  static void afterAll() {
    ENVIRONMENT.stop();
  }

  @BeforeEach
  void beforeEach() throws IOException {
    resetExternalState();
    wireMock.resetMappings();
    wireMock.register(post(urlEqualTo(SAVE_STATE_PATH))
        .willReturn(aResponse().withStatus(204).withFixedDelay(1000)));
    wireMock.resetRequests();
  }

  @AfterEach
  void resetExternalState() throws IOException {
    try {
      for (Toxic toxic : proxy.toxics().getAll()) {
        toxic.remove();
      }
      proxy.enable();
    } finally {
      wireMock.resetRequests();
    }
  }

  @Test
  @DisplayName("should throw exception when the configured timeout exceeding waitForSidecar's timeout")
  public void testSidecarWithoutTimeout() throws IOException {
    Timeout timeout = proxy.toxics().timeout("timeout", ToxicDirection.DOWNSTREAM, 3000);
    try {
      assertThrows(RuntimeException.class, () -> {
        try (DaprClient client = createDaprClientBuilder().build()) {
          client.waitForSidecar(2000).block();
        }
      });
    } finally {
      timeout.remove();
    }
  }

  @Test
  @DisplayName("should fail when resiliency options has 900ms and the latency is 950ms")
  public void shouldFailDueToLatencyExceedingConfiguration() throws Exception {
    Latency latency = proxy.toxics().latency("latency", ToxicDirection.DOWNSTREAM, PROXY_LATENCY.toMillis());
    try (DaprClient client = createDaprClientBuilder()
        .withResiliencyOptions(new ResiliencyOptions().setTimeout(SDK_TIMEOUT)).build()) {
      DaprException failure = assertThrows(DaprException.class,
          () -> client.saveState(STATE_STORE_NAME, "users", "[]").block());
      assertThat(failure.getMessage()).contains("DEADLINE_EXCEEDED");
    } finally {
      latency.remove();
    }
  }

  @Test
  @DisplayName("should fail when resiliency's options has infinite retry with time 900ms and the latency is 950ms")
  public void shouldFailDueToLatencyExceedingConfigurationWithInfiniteRetry() throws Exception {
    Latency latency = proxy.toxics().latency("latency-infinite-retry", ToxicDirection.DOWNSTREAM,
        PROXY_LATENCY.toMillis());
    try (DaprClient client = createDaprClientBuilder().withResiliencyOptions(
        new ResiliencyOptions().setTimeout(SDK_TIMEOUT).setMaxRetries(INFINITE_RETRY)).build()) {
      AtomicBoolean completed = new AtomicBoolean();
      AtomicReference<Throwable> error = new AtomicReference<>();
      // Subscribe once: the SDK policy, not the observation loop, performs the retries.
      Disposable subscription = client.saveState(STATE_STORE_NAME, "users", "[]")
          .subscribe(ignored -> { }, error::set, () -> completed.set(true));
      long started = System.nanoTime();
      try {
        assertThrows(ConditionTimeoutException.class, () -> Awaitility.await("SDK retry remains infinite")
            .atMost(Duration.ofSeconds(10))
            .until(() -> completed.get() || error.get() != null));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isGreaterThanOrEqualTo(10_000);
        assertThat(error.get()).isNull();
        assertThat(completed.get()).isFalse();
      } finally {
        // Cancel reactive resubscription, then close the client channel via try-with-resources.
        // The SDK observer bridge does not provide a cancellation hook for the current gRPC call.
        subscription.dispose();
      }
    } finally {
      latency.remove();
    }
  }

  @Test
  @DisplayName("should fail due to latency exceeding configuration with once retry")
  public void shouldFailDueToLatencyExceedingConfigurationWithOnceRetry() throws Exception {
    wireMock.resetRequests();
    int mapped = fixture.getMappedPort(FIXTURE_PORT);
    // Intentionally bypass daprd: this delayed HTTP 204 fixture counts gRPC SaveState attempts.
    try (DaprClient client = Endpoints.client(fixture.getHost(), mapped, mapped)
        .withResiliencyOptions(new ResiliencyOptions().setTimeout(SDK_TIMEOUT).setMaxRetries(1)).build()) {
      DaprException failure = assertThrows(DaprException.class,
          () -> client.saveState(STATE_STORE_NAME, "users", "[]").block());
      assertThat(failure.getMessage()).contains("DEADLINE_EXCEEDED");
      wireMock.verifyThat(2, postRequestedFor(urlEqualTo(SAVE_STATE_PATH)));
    } finally {
      wireMock.resetRequests();
    }
  }

  private static DaprClientBuilder createDaprClientBuilder() {
    int mapped = TOXIPROXY.getMappedPort(PROXY_PORT);
    return Endpoints.client(TOXIPROXY.getHost(), mapped, mapped);
  }
}
