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

package io.dapr.workflows.task;

import io.dapr.workflows.task.client.DurableTaskClient;
import io.dapr.workflows.task.client.DurableTaskGrpcClientBuilder;
import io.dapr.workflows.task.orchestration.TaskOrchestrationFactory;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorker;
import io.dapr.workflows.task.worker.DurableTaskGrpcWorkerBuilder;
import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class IntegrationTestBase {
  protected static final Duration defaultTimeout = Duration.ofSeconds(10);

  private final DurableTaskBackend backend = new DurableTaskBackend();
  private final List<AutoCloseable> resources = new ArrayList<>();

  @BeforeAll
  void startBackend() {
    this.backend.start(getClass().getSimpleName());
  }

  @AfterAll
  void stopBackend() {
    try {
      shutdown();
    } catch (RuntimeException | Error failure) {
      try {
        this.backend.close();
      } catch (RuntimeException | Error cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
    this.backend.close();
  }

  @AfterEach
  public void shutdown() {
    RuntimeException failure = null;
    for (int i = this.resources.size() - 1; i >= 0; i--) {
      try {
        this.resources.get(i).close();
      } catch (Exception resourceFailure) {
        if (failure == null) {
          failure = new IllegalStateException("Could not close workflow test resource", resourceFailure);
        } else {
          failure.addSuppressed(resourceFailure);
        }
      }
    }
    this.resources.clear();
    try {
      this.backend.closeChannels();
    } catch (RuntimeException channelFailure) {
      if (failure == null) {
        failure = channelFailure;
      } else {
        failure.addSuppressed(channelFailure);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  protected DurableTaskClient createClient() {
    DurableTaskClient client = new DurableTaskGrpcClientBuilder()
        .grpcChannel(trackChannel(createChannelBuilder().build()))
        .build();
    this.resources.add(client);
    return client;
  }

  protected ManagedChannelBuilder<?> createChannelBuilder() {
    return this.backend.channelBuilder();
  }

  protected ManagedChannel trackChannel(ManagedChannel channel) {
    return this.backend.trackChannel(channel);
  }

  protected TestDurableTaskWorkerBuilder createWorkerBuilder() {
    return new TestDurableTaskWorkerBuilder();
  }

  public class TestDurableTaskWorkerBuilder {
    final DurableTaskGrpcWorkerBuilder innerBuilder;
    private Channel channel;

    private TestDurableTaskWorkerBuilder() {
      this.innerBuilder = new DurableTaskGrpcWorkerBuilder();
    }

    public DurableTaskGrpcWorker buildAndStart() {
      if (this.channel == null) {
        this.innerBuilder.grpcChannel(trackChannel(createChannelBuilder().build()));
      }
      DurableTaskGrpcWorker server = this.innerBuilder.build();
      IntegrationTestBase.this.resources.add(server);
      server.start();
      return server;
    }

    public TestDurableTaskWorkerBuilder setMaximumTimerInterval(Duration maximumTimerInterval) {
      this.innerBuilder.maximumTimerInterval(maximumTimerInterval);
      return this;
    }

    /**
     * Routes the worker over a caller-supplied channel, so a test can attach a
     * {@link io.grpc.ClientInterceptor} and observe what the sidecar actually puts on the wire.
     */
    public TestDurableTaskWorkerBuilder grpcChannel(Channel channel) {
      this.channel = channel;
      this.innerBuilder.grpcChannel(channel);
      return this;
    }

    public TestDurableTaskWorkerBuilder disableStatefulHistory(boolean disableStatefulHistory) {
      this.innerBuilder.disableStatefulHistory(disableStatefulHistory);
      return this;
    }

    public TestDurableTaskWorkerBuilder addOrchestrator(
        String name,
        TaskOrchestration implementation) {
      this.innerBuilder.addOrchestration(new TaskOrchestrationFactory() {
        @Override
        public String getName() {
          return name;
        }

        @Override
        public TaskOrchestration create() {
          return implementation;
        }

        @Override
        public String getVersionName() {
          return "";
        }

        @Override
        public Boolean isLatestVersion() {
          return false;
        }
      });
      return this;
    }

    public <R> TestDurableTaskWorkerBuilder addActivity(
        String name,
        TaskActivity implementation) {
      this.innerBuilder.addActivity(new TaskActivityFactory() {
        @Override
        public String getName() {
          return name;
        }

        @Override
        public TaskActivity create() {
          return implementation;
        }
      });
      return this;
    }
  }
}
