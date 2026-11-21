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
package io.dapr.it.testcontainers.support;

import io.dapr.testcontainers.DaprContainer;
import io.dapr.testcontainers.DaprContainerConstants;
import io.dapr.testcontainers.DaprPlacementContainer;
import io.dapr.testcontainers.DaprProtocol;
import io.dapr.testcontainers.DaprSchedulerContainer;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitStrategy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.dapr.it.testcontainers.ContainerConstants.JDK_17_TEMURIN_JAMMY;

/** The existing direct-Java application recipe, independent of topology ownership. */
final class ApplicationContainers {
  private static final String APP_RUNTIME = "/it-runtime";

  private ApplicationContainers() { }

  static GenericContainer<?> application(Network network, Map<String, String> labels,
      String appAlias, String daprAlias, WaitStrategy wait) {
    return new GenericContainer<>(JDK_17_TEMURIN_JAMMY)
        .withNetwork(network).withNetworkAliases(appAlias).withLabels(labels)
        .waitingFor(wait)
        .withEnv("DAPR_HTTP_ENDPOINT", Endpoints.http(daprAlias, 3500).toString())
        .withEnv("DAPR_GRPC_ENDPOINT", daprAlias + ":50001")
        .withEnv("DAPR_SIDECAR_IP", daprAlias)
        .withEnv("DAPR_HTTP_PORT", "3500")
        .withEnv("DAPR_GRPC_PORT", "50001");
  }

  static DaprContainer sidecar(Network network, Map<String, String> labels, String appId, String daprAlias,
      DaprPlacementContainer placement, DaprSchedulerContainer scheduler, String appAlias,
      Integer appPort, DaprProtocol protocol) {
    DaprContainer dapr = new DaprContainer(DaprContainerConstants.DAPR_RUNTIME_IMAGE_TAG)
        .withNetwork(network).withNetworkAliases(daprAlias).withLabels(labels)
        .withAccessToHost(false)
        .withAppName(appId)
        .withPlacementContainer(placement).withSchedulerContainer(scheduler)
        .waitingFor(Wait.forHttp("/v1.0/healthz/outbound").forPort(3500)
            .forStatusCodeMatching(status -> status >= 200 && status <= 399)
            .withStartupTimeout(Duration.ofMinutes(2)));
    dapr.withAppChannelAddress(appAlias).withAppProtocol(protocol);
    if (appPort != null) {
      dapr.withAppPort(appPort);
    }
    return dapr;
  }

  static void prepare(GenericContainer<?> app, String mainClass, String... arguments) {
    Path runtime = Path.of("target", "it-runtime").toAbsolutePath().normalize();
    Path lib = runtime.resolve("lib");
    List<String> classpath = new ArrayList<>();
    classpath.add(APP_RUNTIME + "/test-classes");
    classpath.add(APP_RUNTIME + "/classes");

    try (var files = Files.walk(lib)) {
      classpath.addAll(files.filter(path -> path.toString().endsWith(".jar"))
          .sorted().map(path -> APP_RUNTIME + "/lib/" + lib.relativize(path).toString().replace('\\', '/'))
          .toList());
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read staged IT dependencies", e);
    }

    app.withFileSystemBind(runtime.toString(), APP_RUNTIME, BindMode.READ_ONLY);
    List<String> command = new ArrayList<>(List.of("java", "-cp", String.join(":", classpath), mainClass));
    command.addAll(Arrays.asList(arguments));
    app.withCommand(command.toArray(new String[0]));
  }
}
