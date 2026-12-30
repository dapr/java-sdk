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

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.dapr.actors.client.ActorClient;
import io.dapr.client.DaprClient;
import io.dapr.testcontainers.Component;
import io.dapr.testcontainers.DaprContainer;
import io.dapr.testcontainers.DaprContainerConstants;
import io.dapr.testcontainers.DaprPlacementContainer;
import io.dapr.testcontainers.DaprProtocol;
import io.dapr.testcontainers.DaprSchedulerContainer;
import org.awaitility.Awaitility;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startable;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Two HTTP actor hosts and a client sidecar sharing one privately owned state/control plane. */
public final class ActorFailoverTopology implements Startable {
  private static final int APP_PORT = 8080;
  private static final String HOST_ID_ENV = "DAPR_IT_ACTOR_HOST_ID";

  private record Host(String appId, GenericContainer<?> app, DaprContainer dapr) { }

  private record Incarnation(String id, String startedAt, Map<String, List<String>> bindings) { }

  private final String identity = "actor-reminder-failover-" + UUID.randomUUID();
  private final Map<String, String> labels = Map.of("io.dapr.it.environment", identity);
  private final Network network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withLabels(labels)).build();
  private final OwnedResources resources = new OwnedResources(network);
  private final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
      .withNetwork(network).withNetworkAliases("redis").withLabels(labels).withExposedPorts(6379);
  private final DaprPlacementContainer placement = new DaprPlacementContainer(
      DaprContainerConstants.DAPR_PLACEMENT_IMAGE_TAG)
      .withNetwork(network).withNetworkAliases("placement").withLabels(labels)
      .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
  private final DaprSchedulerContainer scheduler = new DaprSchedulerContainer(
      DaprContainerConstants.DAPR_SCHEDULER_IMAGE_TAG)
      .withNetwork(network).withNetworkAliases("scheduler").withLabels(labels)
      .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
  private final Map<String, Host> hosts = new LinkedHashMap<>();
  // Inventory and diagnostics only; OwnedResources is the sole cleanup implementation.
  private final Map<String, GenericContainer<?>> children = new LinkedHashMap<>();
  private final Map<String, StringBuffer> output = new LinkedHashMap<>();
  private final Map<String, Incarnation> initial = new LinkedHashMap<>();
  private final DaprContainer clientSidecar;
  private final String mainClass;
  private final String actorType;
  private String networkId;
  private Host stoppedHost;
  private String stoppedHostId;
  private boolean started;

  /**
   * Defines the eight children without starting containers or staging another Java runtime.
   * @param firstAppId Original first host's Dapr app ID.
   * @param secondAppId Original second host's Dapr app ID.
   * @param clientAppId Original client-only sidecar's Dapr app ID.
   * @param mainClass Shared HTTP actor fixture entry point.
   * @param actorType Actor type required on both hosts before reminder creation.
   */
  public ActorFailoverTopology(String firstAppId, String secondAppId, String clientAppId,
      Class<?> mainClass, String actorType) {
    this.mainClass = mainClass.getName();
    this.actorType = actorType;
    register("redis", redis);
    register("placement", placement);
    register("scheduler", scheduler);
    addHost(firstAppId, "one");
    addHost(secondAppId, "two");
    clientSidecar = sidecar(clientAppId, "dapr-client", null);
    register("dapr-client", clientSidecar);
  }

  private DaprContainer sidecar(String appId, String daprAlias, String appAlias) {
    return ApplicationContainers.sidecar(network, labels, appId, daprAlias, placement, scheduler,
        appAlias, appAlias == null ? null : APP_PORT, appAlias == null ? null : DaprProtocol.HTTP)
        .withComponent(new Component("statestore", "state.redis", "v1", Map.of(
            "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true")));
  }

  private void addHost(String appId, String suffix) {
    String hostId = identity + "-" + suffix;
    String appAlias = "app-" + suffix;
    String daprAlias = "dapr-" + suffix;
    GenericContainer<?> app = ApplicationContainers.application(network, labels, appAlias, daprAlias,
        Wait.forHttp("/healthz").forPort(APP_PORT).forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)))
        .withExposedPorts(APP_PORT).withEnv(HOST_ID_ENV, hostId);
    DaprContainer dapr = sidecar(appId, daprAlias, appAlias);
    if (hosts.putIfAbsent(hostId, new Host(appId, app, dapr)) != null) {
      throw new IllegalArgumentException("Duplicate actor host ID: " + hostId);
    }
    register(appAlias, app);
    register(daprAlias, dapr);
  }

  private void register(String alias, GenericContainer<?> container) {
    children.put(alias, container);
    StringBuffer logs = new StringBuffer();
    output.put(alias, logs);
    container.withLogConsumer(frame -> {
      String text = frame.getUtf8String();
      logs.append(text);
      if (!text.isEmpty()) {
        System.out.print("[" + identity + " " + alias + "] " + text);
      }
    });
  }

  @Override
  public void start() {
    if (started) {
      throw new IllegalStateException("Topology already started");
    }
    started = true;
    try {
      resources.start(redis);
      networkId = network.getId();
      resources.start(placement);
      resources.start(scheduler);
      for (Host host : hosts.values()) {
        ApplicationContainers.prepare(host.app(), mainClass, Integer.toString(APP_PORT));
        resources.start(host.app());
        resources.start(host.dapr());
      }
      resources.start(clientSidecar);
      for (Host host : hosts.values()) {
        waitForSidecar(host.dapr(), true);
      }
      waitForSidecar(clientSidecar, false);
      var docker = DockerClientFactory.instance().client();
      children.forEach((alias, container) -> {
        var inspected = docker.inspectContainerCmd(container.getContainerId()).exec();
        initial.put(alias, new Incarnation(inspected.getId(), inspected.getState().getStartedAt(), bindings(inspected)));
        System.out.printf("[%s] started %s appId=%s id=%s startedAt=%s network=%s bindings=%s%n", identity, alias,
            container instanceof DaprContainer dapr ? dapr.getAppName() : "none", inspected.getId(),
            inspected.getState().getStartedAt(), networkId, bindings(inspected));
      });
      System.out.printf("[%s] hostIDs=%s%n", identity, hostAppIds());
    } catch (RuntimeException | Error failure) {
      diagnostics();
      try {
        resources.stop();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private void waitForSidecar(DaprContainer dapr, boolean actorHost) {
    try (DaprClient client = Endpoints.client(dapr.getHost(), dapr.getHttpPort(), dapr.getGrpcPort()).build()) {
      client.waitForSidecar(30_000).block(Duration.ofSeconds(35));
      Awaitility.await().atMost(Duration.ofMinutes(2)).ignoreExceptions().until(() -> {
        var metadata = client.getMetadata().block(Duration.ofSeconds(5));
        return metadata != null && (!actorHost || metadata.getActors().stream()
            .anyMatch(actor -> actorType.equals(actor.getType())));
      });
    } catch (Exception e) {
      throw new IllegalStateException("Sidecar readiness failed for " + dapr.getAppName(), e);
    }
  }

  /** Returns the unique fixture host IDs mapped to the original Dapr application IDs. */
  public Map<String, String> hostAppIds() {
    Map<String, String> ids = new LinkedHashMap<>();
    hosts.forEach((id, host) -> ids.put(id, host.appId()));
    return Map.copyOf(ids);
  }

  /** Creates a client for the surviving client-only sidecar; the caller must close it. */
  public ActorClient actorClient() {
    return Endpoints.actorClient(clientSidecar.getHost(), clientSidecar.getHttpPort(), clientSidecar.getGrpcPort(),
        null, null);
  }

  /** Stops only the identified host's application AND sidecar, never their provided controls. */
  public void stopHost(String hostId) {
    Host host = hosts.get(hostId);
    if (!started || initial.size() != 8 || host == null || stoppedHost != null) {
      throw new IllegalStateException("Failover requires exactly one known, running host: " + hostId);
    }
    stoppedHost = host;
    stoppedHostId = hostId;
    System.out.printf("[%s] stopping selected host=%s appId=%s app=%s dapr=%s%n", identity, hostId, host.appId(),
        host.app().getContainerId(), host.dapr().getContainerId());
    try {
      host.app().stop();
    } finally {
      host.dapr().stop();
    }
    verifySurvivors();
  }

  /** Verifies whole-host death and unchanged running incarnations, bindings and network for all six survivors. */
  public void verifySurvivors() {
    if (stoppedHost == null) {
      throw new IllegalStateException("No host selected for failover");
    }
    var docker = DockerClientFactory.instance().client();
    String inspectedNetworkId = docker.inspectNetworkCmd().withNetworkId(networkId).exec().getId();
    if (!networkId.equals(network.getId()) || !networkId.equals(inspectedNetworkId)) {
      throw new IllegalStateException("Failover changed the private network");
    }
    children.forEach((alias, container) -> {
      Incarnation before = initial.get(alias);
      if (container == stoppedHost.app() || container == stoppedHost.dapr()) {
        if (container.getContainerId() != null) {
          throw new IllegalStateException("Selected host child was not removed: " + alias);
        }
        try {
          docker.inspectContainerCmd(before.id()).exec();
          throw new IllegalStateException("Selected host child still exists: " + before.id());
        } catch (NotFoundException expected) {
          System.out.printf("[%s] removed %s id=%s%n", identity, alias, before.id());
        }
      } else {
        var inspected = docker.inspectContainerCmd(before.id()).exec();
        var state = inspected.getState();
        if (!before.id().equals(container.getContainerId()) || !before.id().equals(inspected.getId())
            || !Boolean.TRUE.equals(state.getRunning()) || !Objects.equals(before.startedAt(), state.getStartedAt())
            || !before.bindings().equals(bindings(inspected))
            || inspected.getNetworkSettings().getNetworks().values().stream()
                .noneMatch(attached -> networkId.equals(attached.getNetworkID()))) {
          throw new IllegalStateException("Failover replaced, restarted or disconnected survivor: " + alias);
        }
        System.out.printf("[%s] survivor %s id=%s startedAt=%s network=%s bindings=%s%n", identity, alias,
            before.id(), state.getStartedAt(), networkId, bindings(inspected));
      }
    });
  }

  private static Map<String, List<String>> bindings(InspectContainerResponse inspected) {
    Map<String, List<String>> bindings = new LinkedHashMap<>();
    inspected.getNetworkSettings().getPorts().getBindings().forEach((port, mapped) -> bindings.put(port.toString(),
        mapped == null ? List.of() : Arrays.stream(mapped).filter(Objects::nonNull)
            .map(binding -> binding.getHostIp() + ":" + binding.getHostPortSpec()).sorted().toList()));
    return bindings;
  }

  /** Prints IDs and captured/live logs, including the deliberately removed host's output. */
  public void diagnostics() {
    System.err.printf("[%s] network=%s hosts=%s selected=%s%n", identity, networkId, hostAppIds(), stoppedHostId);
    children.forEach((alias, container) -> {
      System.err.printf("[%s] %s initial=%s currentID=%s captured logs:%n%s%n", identity, alias,
          initial.get(alias), container.getContainerId(), output.get(alias));
      try {
        System.err.printf("[%s] %s image=%s%n", identity, alias, container.getDockerImageName());
        if (container.getContainerId() != null) {
          System.err.println(container.getLogs());
        }
      } catch (RuntimeException | Error e) {
        System.err.printf("[%s] %s live image/logs unavailable: %s%n", identity, alias, e);
      }
    });
  }

  @Override
  public void stop() {
    System.out.printf("[%s] cleaning owned topology network=%s initial=%s%n", identity, networkId, initial);
    resources.stop();
  }
}
