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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import io.dapr.actors.client.ActorClient;
import io.dapr.client.DaprClient;
import io.dapr.client.DaprClientBuilder;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.config.Properties;
import io.dapr.config.Property;
import io.dapr.testcontainers.Component;
import io.dapr.testcontainers.Configuration;
import io.dapr.testcontainers.DaprContainer;
import io.dapr.testcontainers.DaprContainerConstants;
import io.dapr.testcontainers.DaprPlacementContainer;
import io.dapr.testcontainers.DaprProtocol;
import io.dapr.testcontainers.DaprSchedulerContainer;
import org.awaitility.Awaitility;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startable;
import reactor.util.retry.Retry;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.dapr.it.testcontainers.ContainerConstants.JDK_17_TEMURIN_JAMMY;

/** Owns an optional application, its sidecar, control plane and private network. */
public final class DaprTestEnvironment implements Startable {
  private static final int APP_PORT = 8080;
  private static final String APP_RUNTIME = "/it-runtime";
  private static final String ACTOR_ACK = "ActorEventSubscription: Hosting actor types ";

  private enum HostingMode {
    CALLBACK, ACTOR_EVENTS
  }

  private record SidecarPorts(int http, int grpc) { }

  private volatile SidecarPorts sidecarPorts;

  private final HostingMode hostingMode;
  private final List<String> actorTypes;
  private final String identity;
  private final String mainClass;
  private final DaprProtocol protocol;
  private final Network network;
  private final OwnedResources resources;
  private final DaprPlacementContainer placement;
  private final DaprSchedulerContainer scheduler;
  private final GenericContainer<?> app;
  private final DaprContainer dapr;
  private final Map<String, GenericContainer<?>> prerequisites = new LinkedHashMap<>();
  private boolean started;
  private final StringBuffer appOutput = new StringBuffer();
  private final StringBuffer daprOutput = new StringBuffer();

  /** Defines an isolated topology; no container is started during construction. */
  public DaprTestEnvironment(String appId, Class<?> mainClass) {
    this(appId, mainClass, DaprProtocol.HTTP);
  }

  /**
   * Defines an isolated topology with the specified application callback protocol.
   * @param appId Dapr application ID.
   * @param mainClass Application entry point.
   * @param protocol Application callback protocol.
   */
  public DaprTestEnvironment(String appId, Class<?> mainClass, DaprProtocol protocol) {
    this(appId, mainClass.getName(), protocol, Duration.ofMinutes(2));
  }

  /**
   * Defines an isolated sidecar without an application or callback channel.
   * @param appId Dapr application ID.
   * @return Unstarted environment owning its control plane and private network.
   */
  public static DaprTestEnvironment withoutApplication(String appId) {
    return new DaprTestEnvironment(appId, (String) null, DaprProtocol.HTTP, Duration.ofMinutes(2));
  }

  /**
   * Defines an HTTP actor host using the SDK callback health endpoint and explicit actor registration readiness.
   * @param appId Dapr application ID.
   * @param mainClass Actor host entry point.
   * @param actorTypes Expected actor type names.
   * @return Unstarted environment.
   */
  public static DaprTestEnvironment forHttpActors(String appId, Class<?> mainClass, String... actorTypes) {
    return new DaprTestEnvironment(appId, mainClass.getName(), DaprProtocol.HTTP, Duration.ofMinutes(2),
        HostingMode.CALLBACK, "/healthz", List.of(actorTypes));
  }

  /**
   * Defines an outbound actor-event host with no callback port or server.
   * @param appId Dapr application ID.
   * @param mainClass Actor host entry point.
   * @param actorTypes Expected actor type names.
   * @return Unstarted environment.
   */
  public static DaprTestEnvironment forActorEvents(String appId, Class<?> mainClass, String... actorTypes) {
    return new DaprTestEnvironment(appId, mainClass.getName(), DaprProtocol.HTTP, Duration.ofMinutes(2),
        HostingMode.ACTOR_EVENTS, null, List.of(actorTypes));
  }

  /**
   * Adds explicit sidecar components before startup, without requiring a backing service.
   * @param components Components using container-local or private network addresses.
   * @return this environment.
   */
  public DaprTestEnvironment withComponents(List<Component> components) {
    if (started) {
      throw new IllegalStateException("Environment already started");
    }
    components.forEach(dapr::withComponent);
    return this;
  }

  /**
   * Copies a resource into the sidecar before startup using Testcontainers transfer APIs.
   * @param resource Resource content to transfer.
   * @param containerPath Absolute destination path inside daprd.
   * @return this environment.
   */
  public DaprTestEnvironment withResource(Transferable resource, String containerPath) {
    if (started) {
      throw new IllegalStateException("Environment already started");
    }
    if (containerPath == null || !containerPath.startsWith("/")) {
      throw new IllegalArgumentException("Resource destination must be an absolute container path");
    }
    dapr.withCopyToContainer(resource, containerPath);
    return this;
  }

  /**
   * Adds an unstarted backing service and explicit sidecar components before startup.
   * @param container Backing service owned by this environment.
   * @param alias Stable private network alias.
   * @param components Components using private network addresses.
   * @return this environment.
   */
  public DaprTestEnvironment withPrerequisite(GenericContainer<?> container, String alias, List<Component> components) {
    if (started) {
      throw new IllegalStateException("Environment already started");
    }
    if (container == null || container.getContainerId() != null || alias == null
        || !alias.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
      throw new IllegalArgumentException("Prerequisite must be unstarted and have a network alias");
    }
    if (List.of("app", "dapr", "placement", "scheduler").contains(alias)
        || prerequisites.containsKey(alias)
        || prerequisites.values().stream().anyMatch(owned -> owned == container)) {
      throw new IllegalArgumentException("Prerequisite container and network alias must be unique");
    }
    container.withNetwork(network).withNetworkAliases(alias)
        .withLabels(Map.of("io.dapr.it.environment", identity));
    prerequisites.put(alias, container);
    attachLogs(container, alias);
    withComponents(components);
    return this;
  }

  /**
   * Configures the sidecar before startup.
   * @param configuration Dapr sidecar configuration.
   * @return this environment.
   */
  public DaprTestEnvironment withConfiguration(Configuration configuration) {
    if (started) {
      throw new IllegalStateException("Environment already started");
    }
    dapr.withConfiguration(configuration);
    return this;
  }

  DaprTestEnvironment(String appId, String mainClass, Duration appReadinessTimeout) {
    this(appId, mainClass, DaprProtocol.HTTP, appReadinessTimeout);
  }

  DaprTestEnvironment(String appId, String mainClass, DaprProtocol protocol, Duration appReadinessTimeout) {
    this(appId, mainClass, protocol, appReadinessTimeout, HostingMode.CALLBACK, "/health", List.of());
  }

  private DaprTestEnvironment(String appId, String mainClass, DaprProtocol protocol, Duration appReadinessTimeout,
      HostingMode hostingMode, String healthPath, List<String> actorTypes) {
    if (protocol != DaprProtocol.HTTP && protocol != DaprProtocol.GRPC) {
      throw new IllegalArgumentException("Unsupported application protocol: " + protocol);
    }

    identity = appId + "-" + UUID.randomUUID();
    this.mainClass = mainClass;
    this.protocol = hostingMode == HostingMode.ACTOR_EVENTS ? null : protocol;
    this.hostingMode = hostingMode;
    this.actorTypes = List.copyOf(actorTypes);
    Map<String, String> labels = Map.of("io.dapr.it.environment", identity);
    network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withLabels(labels)).build();
    resources = new OwnedResources(network);
    placement = new DaprPlacementContainer(DaprContainerConstants.DAPR_PLACEMENT_IMAGE_TAG)
        .withNetwork(network).withNetworkAliases("placement").withLabels(labels)
        .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
    scheduler = new DaprSchedulerContainer(DaprContainerConstants.DAPR_SCHEDULER_IMAGE_TAG)
        .withNetwork(network).withNetworkAliases("scheduler").withLabels(labels)
        .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
    WaitStrategy appWait = mainClass == null ? null : hostingMode == HostingMode.ACTOR_EVENTS
        ? Wait.forLogMessage("(?s).*" + ACTOR_ACK + ".* over gRPC.*\\n", 1)
            .withStartupTimeout(appReadinessTimeout)
        : protocol == DaprProtocol.GRPC
        ? new GrpcCallbackWaitStrategy(APP_PORT).withStartupTimeout(appReadinessTimeout)
        : Wait.forHttp(healthPath).forPort(APP_PORT).forStatusCode(200).withStartupTimeout(appReadinessTimeout);
    app = mainClass == null ? null : new GenericContainer<>(JDK_17_TEMURIN_JAMMY)
        .withNetwork(network).withNetworkAliases("app").withLabels(labels)
        .waitingFor(appWait)
        .withEnv("DAPR_HTTP_ENDPOINT", Endpoints.http("dapr", 3500).toString())
        .withEnv("DAPR_GRPC_ENDPOINT", "dapr:50001")
        .withEnv("DAPR_SIDECAR_IP", "dapr")
        .withEnv("DAPR_HTTP_PORT", "3500")
        .withEnv("DAPR_GRPC_PORT", "50001");
    dapr = new DaprContainer(DaprContainerConstants.DAPR_RUNTIME_IMAGE_TAG)
        .withNetwork(network).withNetworkAliases("dapr").withLabels(labels)
        .withAccessToHost(false)
        .withAppName(appId)
        .withPlacementContainer(placement).withSchedulerContainer(scheduler)
        .waitingFor(Wait.forHttp("/v1.0/healthz/outbound").forPort(3500)
            .forStatusCodeMatching(status -> status >= 200 && status <= 399)
            .withStartupTimeout(Duration.ofMinutes(2)));
    if (app == null || hostingMode == HostingMode.ACTOR_EVENTS) {
      dapr.withAppChannelAddress(null).withAppProtocol(null);
    } else {
      app.withExposedPorts(APP_PORT);
      dapr.withAppPort(APP_PORT).withAppChannelAddress("app").withAppProtocol(protocol);
    }
    if (app != null) {
      attachLogs(app, "app");
    }
    attachLogs(placement, "placement");
    attachLogs(scheduler, "scheduler");
    attachLogs(dapr, "dapr");
  }

  private void attachLogs(GenericContainer<?> container, String alias) {
    container.withLogConsumer(frame -> {
      String text = frame.getUtf8String();

      if ("app".equals(alias)) {
        appOutput.append(text);
      } else if ("dapr".equals(alias)) {
        daprOutput.append(text);
      }

      if (!text.isEmpty()) {
        System.out.print("[" + identity + " " + alias + "] " + text);
      }
    });
  }

  private void configureApplication() {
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
    if (hostingMode == HostingMode.ACTOR_EVENTS) {
      app.withCommand("java", "-cp", String.join(":", classpath), mainClass);
    } else {
      app.withCommand("java", "-cp", String.join(":", classpath), mainClass, Integer.toString(APP_PORT));
    }
  }

  @Override
  public void start() {
    if (started) {
      throw new IllegalStateException("Environment already started");
    }
    started = true;
    try {
      for (Map.Entry<String, GenericContainer<?>> entry : prerequisites.entrySet()) {
        GenericContainer<?> prerequisite = entry.getValue();
        resources.start(prerequisite);
        System.out.printf("[%s] %s id=%s image=%s%n", identity, entry.getKey(),
            prerequisite.getContainerId(), prerequisite.getDockerImageName());
      }
      resources.start(placement);
      System.out.printf("[%s] placement id=%s%n", identity, placement.getContainerId());
      resources.start(scheduler);
      System.out.printf("[%s] scheduler id=%s%n", identity, scheduler.getContainerId());
      if (hostingMode == HostingMode.ACTOR_EVENTS) {
        resources.start(dapr);
      }
      if (app != null) {
        configureApplication();
        resources.start(app);
        System.out.printf("[%s] app id=%s image=%s protocol=%s address=%s%n", identity, app.getContainerId(),
            JDK_17_TEMURIN_JAMMY, protocol, applicationDescription());
      }
      if (hostingMode != HostingMode.ACTOR_EVENTS) {
        resources.start(dapr);
      }
      sidecarPorts = new SidecarPorts(dapr.getHttpPort(), dapr.getGrpcPort());
      System.out.printf("[%s] dapr id=%s endpoint=%s grpc=%s:%d%n", identity, dapr.getContainerId(),
          Endpoints.http(dapr.getHost(), dapr.getHttpPort()), dapr.getHost(), dapr.getGrpcPort());

      waitForSidecar();
      waitForActorHosting(0);

      System.out.printf("[%s] app=%s (%s, %s), dapr=%s (%s), placement=%s, scheduler=%s%n", identity,
          applicationDescription(), protocol, appContainerId(),
          Endpoints.http(dapr.getHost(), dapr.getHttpPort()),
          dapr.getContainerId(), placement.getContainerId(), scheduler.getContainerId());
    } catch (RuntimeException | Error failure) {
      prerequisites.forEach((alias, container) -> diagnosticLogs(container, alias));
      diagnosticLogs(app, "app");
      diagnosticLogs(dapr, "dapr");
      diagnosticLogs(placement, "placement");
      diagnosticLogs(scheduler, "scheduler");
      try {
        resources.stop();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }

      throw failure;
    }
  }

  private String applicationDescription() {
    return app == null ? "none" : hostingMode == HostingMode.ACTOR_EVENTS ? "portless actor events" : appAddress();
  }

  private void waitForSidecar() {
    try (DaprClient client = clientBuilder().build()) {
      client.waitForSidecar(30_000).block(Duration.ofSeconds(35));
      client.getMetadata().retryWhen(Retry.fixedDelay(30, Duration.ofSeconds(1))).block(Duration.ofSeconds(35));
    } catch (Exception e) {
      throw new IllegalStateException("Sidecar client readiness failed", e);
    }
  }

  private void waitForActorHosting(int acknowledgementCursor) {
    if (hostingMode == HostingMode.ACTOR_EVENTS) {
      Awaitility.await().atMost(Duration.ofMinutes(2)).until(() ->
          app.isRunning() && appOutput.substring(acknowledgementCursor).contains(ACTOR_ACK));
    }
    if (!actorTypes.isEmpty()) {
      try (DaprClient client = clientBuilder().build()) {
        Awaitility.await().atMost(Duration.ofMinutes(2)).ignoreExceptions().until(() -> {
          var metadata = client.getMetadata().block(Duration.ofSeconds(5));
          return metadata != null && actorTypes.stream().allMatch(type -> metadata.getActors().stream()
              .anyMatch(actor -> type.equals(actor.getType())));
        });
      } catch (Exception e) {
        throw new IllegalStateException("Actor registration readiness failed for " + actorTypes, e);
      }
    }
  }

  /**
   * Restarts only the existing daprd container for a running HTTP or actor-event host.
   * The application, backing services, control plane and network remain alive. Fresh Docker inspection resolves ports.
   * Both modes require fresh sidecar health and actor metadata; actor-event hosts also require a new stream ACK.
   * @return True when host mappings changed and callers must close and rebuild their existing clients.
   */
  public boolean restartSidecar() {
    if (app == null || actorTypes.isEmpty() || !started || !app.isRunning() || !dapr.isRunning()
        || (hostingMode != HostingMode.ACTOR_EVENTS && protocol != DaprProtocol.HTTP)) {
      throw new IllegalStateException("Restart requires a running HTTP or actor-event actor environment");
    }
    var docker = DockerClientFactory.instance().client();
    Map<GenericContainer<?>, String> containers = new LinkedHashMap<>();
    prerequisites.values().forEach(container -> containers.put(container, container.getContainerId()));
    containers.put(placement, placement.getContainerId());
    containers.put(scheduler, scheduler.getContainerId());
    containers.put(app, app.getContainerId());
    containers.put(dapr, dapr.getContainerId());
    Map<String, String> retainedStartedAt = new LinkedHashMap<>();
    containers.forEach((container, id) -> {
      if (container != dapr) {
        retainedStartedAt.put(id, docker.inspectContainerCmd(id).exec().getState().getStartedAt());
      }
    });
    String networkId = network.getId();
    String daprId = dapr.getContainerId();
    String startedAt = docker.inspectContainerCmd(daprId).exec().getState().getStartedAt();
    String host = dapr.getHost();
    SidecarPorts oldPorts = resolvedSidecarPorts();
    int acknowledgementCursor = hostingMode == HostingMode.ACTOR_EVENTS ? appOutput.length() : 0;
    System.out.printf("[%s] daprd restart id=%s oldStartedAt=%s oldPorts=%s host=%s ackCursor=%d "
        + "retainedStartedAt=%s network=%s%n", identity, daprId, startedAt, oldPorts, host,
        acknowledgementCursor, retainedStartedAt, networkId);

    // Do not call GenericContainer.stop()/start(): that removes and recreates the container.
    docker.restartContainerCmd(daprId).exec();
    AtomicReference<InspectContainerResponse> lastInspection = new AtomicReference<>();
    InspectContainerResponse restarted;
    try {
      restarted = Awaitility.await().atMost(Duration.ofMinutes(1)).until(() -> {
        var inspected = docker.inspectContainerCmd(daprId).exec();
        lastInspection.set(inspected);
        return inspected;
      }, inspected -> inspected.getState() != null && Boolean.TRUE.equals(inspected.getState().getRunning())
          && inspected.getState().getStartedAt() != null
          && !Objects.equals(startedAt, inspected.getState().getStartedAt())
          && inspectedPort(inspected, 3500) > 0 && inspectedPort(inspected, 50001) > 0);
    } catch (RuntimeException e) {
      var last = lastInspection.get();
      System.err.printf("[%s] daprd restart polling failed id=%s lastStartedAt=%s lastRunning=%s "
          + "lastHttp=%d lastGrpc=%d%n", identity, daprId,
          last == null || last.getState() == null ? null : last.getState().getStartedAt(),
          last == null || last.getState() == null ? null : last.getState().getRunning(),
          last == null ? 0 : inspectedPort(last, 3500), last == null ? 0 : inspectedPort(last, 50001));
      throw e;
    }
    if (!Objects.equals(networkId, network.getId()) || !host.equals(dapr.getHost())) {
      throw new IllegalStateException("Sidecar restart changed network or host");
    }
    for (var entry : containers.entrySet()) {
      var inspected = docker.inspectContainerCmd(entry.getValue()).exec();
      var state = inspected.getState();
      if (!entry.getValue().equals(entry.getKey().getContainerId())
          || !entry.getValue().equals(inspected.getId())
          || !Boolean.TRUE.equals(state.getRunning())
          || (entry.getKey() == dapr && !Objects.equals(restarted.getState().getStartedAt(), state.getStartedAt()))
          || (entry.getKey() != dapr
              && !Objects.equals(retainedStartedAt.get(entry.getValue()), state.getStartedAt()))
          || inspected.getNetworkSettings().getNetworks().values().stream()
              .noneMatch(containerNetwork -> networkId.equals(containerNetwork.getNetworkID()))) {
        throw new IllegalStateException("Sidecar restart replaced, stopped or disconnected an owned container");
      }
      System.out.printf("[%s] retained id=%s startedAt=%s running=%s network=%s%n", identity,
          entry.getValue(), state.getStartedAt(), state.getRunning(), networkId);
    }
    SidecarPorts newPorts = new SidecarPorts(inspectedPort(restarted, 3500), inspectedPort(restarted, 50001));
    boolean mappingsChanged = !oldPorts.equals(newPorts);
    sidecarPorts = newPorts;
    System.out.printf("[%s] daprd restarted id=%s oldStartedAt=%s newStartedAt=%s oldPorts=%s newPorts=%s "
        + "mappingsChanged=%s bindings=%s%n", identity, daprId, startedAt, restarted.getState().getStartedAt(),
        oldPorts, newPorts, mappingsChanged, restarted.getNetworkSettings().getPorts().getBindings());
    waitForSidecar();
    waitForActorHosting(acknowledgementCursor);
    System.out.printf("[%s] fresh actor hosting ready id=%s actorTypes=%s ackCursor=%d mode=%s%n",
        identity, daprId, actorTypes, acknowledgementCursor, hostingMode);
    return mappingsChanged;
  }

  /**
   * Restarts only the existing HTTP actor application container and its Java process.
   * The sidecar, backing services and control plane retain their incarnations and actual host bindings.
   * Application host mappings may change; application endpoints are resolved from fresh Docker inspection.
   * No downtime is inserted and daprd app-health-check configuration is not changed.
   */
  public void restartApp() {
    if (app == null || actorTypes.isEmpty() || !started || hostingMode != HostingMode.CALLBACK
        || protocol != DaprProtocol.HTTP || !app.isRunning() || !dapr.isRunning()) {
      throw new IllegalStateException("App restart requires a running HTTP actor environment");
    }
    var docker = DockerClientFactory.instance().client();
    Map<GenericContainer<?>, String> containers = new LinkedHashMap<>();
    prerequisites.values().forEach(container -> containers.put(container, container.getContainerId()));
    containers.put(placement, placement.getContainerId());
    containers.put(scheduler, scheduler.getContainerId());
    containers.put(dapr, dapr.getContainerId());
    containers.put(app, app.getContainerId());
    Map<String, String> startedAt = new LinkedHashMap<>();
    Map<String, Map<ExposedPort, List<String>>> bindings = new LinkedHashMap<>();
    containers.forEach((container, id) -> {
      var inspected = docker.inspectContainerCmd(id).exec();
      startedAt.put(id, inspected.getState().getStartedAt());
      bindings.put(id, inspectedBindings(inspected));
    });
    String networkId = network.getId();
    String appId = app.getContainerId();
    URI oldEndpoint = appEndpoint();
    System.out.printf("[%s] app restart id=%s oldStartedAt=%s oldEndpoint=%s retainedStartedAt=%s "
        + "network=%s bindings=%s%n", identity, appId, startedAt.get(appId), oldEndpoint, startedAt,
        networkId, bindings);

    long restartStart = System.nanoTime();
    try {
      // GenericContainer.stop()/start() replaces the container; Docker restart preserves it.
      docker.restartContainerCmd(appId).exec();
      long dockerRestartMillis = Duration.ofNanos(System.nanoTime() - restartStart).toMillis();
      var restarted = Awaitility.await().atMost(Duration.ofMinutes(1)).until(
          () -> docker.inspectContainerCmd(appId).exec(), inspected -> inspected.getState() != null
              && Boolean.TRUE.equals(inspected.getState().getRunning())
              && inspected.getState().getStartedAt() != null
              && !Objects.equals(startedAt.get(appId), inspected.getState().getStartedAt())
              && inspectedPort(inspected, APP_PORT) > 0);
      if (!networkId.equals(network.getId())
          || !networkId.equals(docker.inspectNetworkCmd().withNetworkId(networkId).exec().getId())) {
        throw new IllegalStateException("App restart changed the owned network");
      }
      for (var entry : containers.entrySet()) {
        var inspected = docker.inspectContainerCmd(entry.getValue()).exec();
        var state = inspected.getState();
        if (!entry.getValue().equals(entry.getKey().getContainerId()) || !entry.getValue().equals(inspected.getId())
            || !Boolean.TRUE.equals(state.getRunning())
            || (entry.getKey() == app && !Objects.equals(restarted.getState().getStartedAt(), state.getStartedAt()))
            || (entry.getKey() != app && (!Objects.equals(startedAt.get(entry.getValue()), state.getStartedAt())
                || !bindings.get(entry.getValue()).equals(inspectedBindings(inspected))))
            || inspected.getNetworkSettings().getNetworks().values().stream()
                .noneMatch(containerNetwork -> networkId.equals(containerNetwork.getNetworkID()))) {
          throw new IllegalStateException("App restart replaced, restarted or disconnected another owned resource");
        }
        System.out.printf("[%s] app restart retained id=%s startedAt=%s running=%s bindings=%s%n", identity,
            entry.getValue(), state.getStartedAt(), state.getRunning(), inspectedBindings(inspected));
      }
      if (restarted.getNetworkSettings().getNetworks().values().stream()
          .noneMatch(containerNetwork -> networkId.equals(containerNetwork.getNetworkID())
              && containerNetwork.getAliases() != null && containerNetwork.getAliases().contains("app"))) {
        throw new IllegalStateException("App restart lost the internal app alias");
      }
      waitForHttpActorApplication();
      long restartToReadyMillis = Duration.ofNanos(System.nanoTime() - restartStart).toMillis();
      waitForActorHosting(0);
      System.out.printf("[%s] app restarted id=%s oldStartedAt=%s newStartedAt=%s oldEndpoint=%s newEndpoint=%s "
          + "dockerRestartMillis=%d restartToReadyMillis=%d actorTypes=%s%n", identity, appId,
          startedAt.get(appId), restarted.getState().getStartedAt(), oldEndpoint, appEndpoint(),
          dockerRestartMillis, restartToReadyMillis, actorTypes);
    } finally {
      System.out.printf("[%s] app restart elapsedMillis=%d%n", identity,
          Duration.ofNanos(System.nanoTime() - restartStart).toMillis());
    }
  }

  private void waitForHttpActorApplication() {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    ObjectMapper mapper = new ObjectMapper();
    Awaitility.await().atMost(Duration.ofMinutes(2)).ignoreExceptions().until(() -> {
      URI endpoint = appEndpoint();
      var health = client.send(HttpRequest.newBuilder(endpoint.resolve("/healthz"))
          .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.discarding());
      if (health.statusCode() != 200) {
        return false;
      }
      var config = client.send(HttpRequest.newBuilder(endpoint.resolve("/dapr/config"))
          .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
      if (config.statusCode() != 200) {
        return false;
      }
      List<String> registeredTypes = new ArrayList<>();
      mapper.readTree(config.body()).path("entities").forEach(entity -> registeredTypes.add(entity.asText()));
      return registeredTypes.containsAll(actorTypes);
    });
  }

  private static Map<ExposedPort, List<String>> inspectedBindings(InspectContainerResponse inspected) {
    Map<ExposedPort, List<String>> bindings = new LinkedHashMap<>();
    if (inspected.getNetworkSettings() == null || inspected.getNetworkSettings().getPorts() == null
        || inspected.getNetworkSettings().getPorts().getBindings() == null) {
      return bindings;
    }
    inspected.getNetworkSettings().getPorts().getBindings().forEach((port, mapped) -> bindings.put(port,
        mapped == null ? List.of() : Arrays.stream(mapped).filter(Objects::nonNull)
            .map(binding -> binding.getHostIp() + ":" + binding.getHostPortSpec()).sorted().toList()));
    return bindings;
  }

  private static int inspectedPort(InspectContainerResponse inspected, int internalPort) {
    if (inspected.getNetworkSettings() == null || inspected.getNetworkSettings().getPorts() == null) {
      return 0;
    }
    var allBindings = inspected.getNetworkSettings().getPorts().getBindings();
    if (allBindings == null) {
      return 0;
    }
    var bindings = allBindings.get(ExposedPort.tcp(internalPort));
    if (bindings == null) {
      return 0;
    }
    return Arrays.stream(bindings).filter(Objects::nonNull).map(binding -> binding.getHostPortSpec())
        .filter(Objects::nonNull).filter(port -> port.matches("[0-9]{1,5}"))
        .mapToInt(Integer::parseInt).filter(port -> port > 0 && port <= 65535).findFirst().orElse(0);
  }

  private SidecarPorts resolvedSidecarPorts() {
    SidecarPorts resolved = sidecarPorts;
    return resolved == null ? new SidecarPorts(dapr.getHttpPort(), dapr.getGrpcPort()) : resolved;
  }

  private void diagnosticLogs(GenericContainer<?> container, String alias) {
    if (container == null || container.getContainerId() == null) {
      return;
    }
    try {
      System.err.printf("[%s] %s id=%s image=%s logs:%n%s%n", identity, alias,
          container.getContainerId(), container.getDockerImageName(), container.getLogs());
    } catch (RuntimeException | Error e) {
      System.err.printf("[%s] could not collect %s logs: %s%n", identity, alias, e);
    }
  }

  @Override
  public void stop() {
    resources.stop();
  }

  /** Returns the HTTP application endpoint reachable by the test JVM. */
  public URI appEndpoint() {
    requireApplication();
    if (protocol != DaprProtocol.HTTP) {
      throw new IllegalStateException("Application is not HTTP: " + protocol);
    }

    return Endpoints.http(app.getHost(), actualMappedAppPort());
  }

  private int actualMappedAppPort() {
    int port = inspectedPort(DockerClientFactory.instance().client()
        .inspectContainerCmd(app.getContainerId()).exec(), APP_PORT);
    if (port == 0) {
      throw new IllegalStateException("Application has no mapped callback port");
    }
    return port;
  }

  /**
   * Returns the mapped host and port as an IPv6-safe authority.
   * @return Application authority reachable by the test JVM.
   */
  public String appAddress() {
    requireApplication();
    return Endpoints.http(app.getHost(), actualMappedAppPort()).getRawAuthority();
  }

  private void requireApplication() {
    if (app == null) {
      throw new IllegalStateException("Environment has no application");
    }
    if (hostingMode == HostingMode.ACTOR_EVENTS) {
      throw new IllegalStateException("Actor-event application has no callback port");
    }
  }

  /** Returns whether the owned daprd process is still running, including after SDK shutdown. */
  public boolean isSidecarRunning() {
    return dapr.isRunning();
  }

  /** Returns a client builder configured for the mapped sidecar ports. */
  public DaprClientBuilder clientBuilder() {
    SidecarPorts ports = resolvedSidecarPorts();
    return Endpoints.client(dapr.getHost(), ports.http(), ports.grpc());
  }

  /** Returns a mapped actor client; the caller must close it. */
  public ActorClient actorClient() {
    return actorClient(null, null);
  }

  /**
   * Returns a mapped actor client with invocation metadata and resiliency options; the caller must close it.
   * @param metadata Invocation metadata or callback HTTP headers.
   * @param resiliencyOptions Client resiliency options, including gRPC deadlines.
   * @return Actor client using this sidecar's mapped endpoints.
   */
  public ActorClient actorClient(Map<String, String> metadata, ResiliencyOptions resiliencyOptions) {
    SidecarPorts ports = resolvedSidecarPorts();
    Map<Property<?>, String> overrides = new LinkedHashMap<>();
    overrides.put(Properties.HTTP_ENDPOINT, Endpoints.http(dapr.getHost(), ports.http()).toString());
    overrides.put(Properties.GRPC_ENDPOINT, Endpoints.http(dapr.getHost(), ports.grpc()).getRawAuthority());
    overrides.put(Properties.SIDECAR_IP, dapr.getHost());
    overrides.put(Properties.HTTP_PORT, Integer.toString(ports.http()));
    overrides.put(Properties.GRPC_PORT, Integer.toString(ports.grpc()));
    return new ActorClient(new Properties(overrides), metadata, resiliencyOptions);
  }

  /** Label value identifying just this environment's Docker resources. */
  public String identity() {
    return identity;
  }

  String appOutput() {
    return appOutput.toString();
  }

  String daprOutput() {
    return daprOutput.toString();
  }

  DaprProtocol appProtocol() {
    return dapr.getAppProtocol();
  }

  String appContainerId() {
    return app == null ? null : app.getContainerId();
  }
}
