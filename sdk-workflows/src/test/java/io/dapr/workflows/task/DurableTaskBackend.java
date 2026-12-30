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

package io.dapr.workflows.task;

import com.google.protobuf.Empty;
import io.dapr.durabletask.implementation.protobuf.TaskHubSidecarServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.AbstractWaitStrategy;
import org.testcontainers.images.RemoteDockerImage;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Owns one integration suite's backend and caller-supplied gRPC channels. */
final class DurableTaskBackend implements AutoCloseable {
  private static final int GRPC_PORT = 4001;
  private static final String OWNER_LABEL = "io.dapr.java-sdk.workflow-backend.owner";
  private final List<ManagedChannel> channels = new ArrayList<>();
  private final StringBuffer logs = new StringBuffer();
  private GenericContainer<?> container;
  private Path logFile;

  void start(String suite) {
    this.logFile = Path.of("target", "durabletask-backend", suite + ".log");
    String owner = suite + "-" + UUID.randomUUID();
    String image = System.getProperty("durabletask.backend.image", "").trim();
    diagnostic("suite=" + suite + " label=" + OWNER_LABEL + "=" + owner);
    diagnostic("source=" + System.getProperty("durabletask.backend.source", "not supplied") + " image=" + image);

    try {
      if (!image.matches("sha256:[0-9a-f]{64}")) {
        throw new IllegalStateException("Set -Ddurabletask.backend.image to the local image ID returned by "
            + "docker build -q ./durabletask-sidecar. No external backend or backend image pull is used.");
      }
      String actualImage = DockerClientFactory.instance().client().inspectImageCmd(image).exec().getId();

      if (!image.equals(actualImage)) {
        throw new IllegalStateException("Backend image identity mismatch: " + actualImage);
      }
      RemoteDockerImage localImage = new RemoteDockerImage(DockerImageName.parse(image))
          .withImagePullPolicy(ignored -> false)
          .withImageNameSubstitutor(new ImageNameSubstitutor() {
            @Override
            public DockerImageName apply(DockerImageName original) {
              return original;
            }

            @Override
            protected String getDescription() {
              return "explicit local Durable Task backend image ID";
            }
          });
      this.container = new GenericContainer<>(localImage)
          .withLabel(OWNER_LABEL, owner)
          .withExposedPorts(GRPC_PORT)
          .withStartupAttempts(1)
          .waitingFor(new HelloWaitStrategy().withStartupTimeout(Duration.ofSeconds(30)))
          .withLogConsumer(frame -> {
            String text = frame.getUtf8String();
            this.logs.append(text);
            System.out.print("[durabletask-backend] " + text);
          });
      this.container.start();
      diagnostic("suite=" + suite + " label=" + OWNER_LABEL + "=" + owner
          + " container=" + this.container.getContainerId() + " image="
          + this.container.getContainerInfo().getImageId() + " endpoint="
          + this.container.getHost() + ":" + this.container.getMappedPort(GRPC_PORT));
    } catch (RuntimeException | Error failure) {
      diagnostic("startup failed: " + failure);

      try {
        close();
      } catch (RuntimeException | Error cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  ManagedChannelBuilder<?> channelBuilder() {
    if (this.container == null || !this.container.isRunning()) {
      throw new IllegalStateException("The test-owned Durable Task backend is not running");
    }
    return ManagedChannelBuilder.forAddress(this.container.getHost(), this.container.getMappedPort(GRPC_PORT))
        .usePlaintext();
  }

  ManagedChannel trackChannel(ManagedChannel channel) {
    this.channels.add(channel);
    return channel;
  }

  void closeChannels() {
    // Shut every channel down even if waiting for one of them fails.
    this.channels.forEach(ManagedChannel::shutdownNow);
    RuntimeException failure = null;

    for (ManagedChannel channel : this.channels) {
      try {
        closeChannel(channel);
      } catch (RuntimeException channelFailure) {
        if (failure == null) {
          failure = channelFailure;
        } else {
          failure.addSuppressed(channelFailure);
        }
      }
    }
    this.channels.clear();

    if (failure != null) {
      throw failure;
    }
  }

  private void diagnostic(String message) {
    String text = "[durabletask-backend] " + message + System.lineSeparator();
    this.logs.append(text);
    System.out.print(text);
  }

  @Override
  public void close() {
    try {
      if (this.container != null) {
        String containerId = this.container.getContainerId();
        diagnostic("stopping container=" + containerId);
        this.container.stop();
        diagnostic("stopped container=" + containerId);
      }
    } catch (RuntimeException | Error failure) {
      try {
        diagnostic("teardown failed: " + failure);
        saveLogs();
      } catch (RuntimeException | Error logFailure) {
        failure.addSuppressed(logFailure);
      }
      throw failure;
    }
    saveLogs();
  }

  private void saveLogs() {
    try {
      if (this.logFile != null) {
        Files.createDirectories(this.logFile.getParent());
        Files.writeString(this.logFile, this.logs.toString());
      }
    } catch (IOException failure) {
      throw new UncheckedIOException("Could not save Durable Task backend logs", failure);
    }
  }

  private static void closeChannel(ManagedChannel channel) {
    channel.shutdownNow();

    try {
      if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Durable Task backend channel did not terminate");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while closing Durable Task backend channel", failure);
    }
  }

  private static final class HelloWaitStrategy extends AbstractWaitStrategy {
    @Override
    protected void waitUntilReady() {
      ManagedChannel channel = ManagedChannelBuilder
          .forAddress(this.waitStrategyTarget.getHost(), this.waitStrategyTarget.getMappedPort(GRPC_PORT))
          .usePlaintext()
          .build();

      try {
        TaskHubSidecarServiceGrpc.newBlockingStub(channel)
            .withWaitForReady()
            .withDeadlineAfter(this.startupTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .hello(Empty.getDefaultInstance());
      } finally {
        closeChannel(channel);
      }
    }
  }
}
