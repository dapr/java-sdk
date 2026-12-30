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

package io.dapr.it.testcontainers.actors;

import io.dapr.actors.ActorId;
import io.dapr.actors.client.ActorClient;
import io.dapr.actors.client.ActorProxyBuilder;
import io.dapr.it.testcontainers.actors.app.MyActor;
import io.dapr.it.testcontainers.actors.app.MyActorService;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;

import java.util.List;
import java.util.Map;

import static io.dapr.it.Retry.callWithRetry;
import static io.dapr.it.TestUtils.assertThrowsDaprExceptionSubstring;

@Tag("testcontainers")
public class ActorExceptionIT {

  private static Logger logger = LoggerFactory.getLogger(ActorExceptionIT.class);

  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.forHttpActors(
      "actor-exception-it", MyActorService.class, "MyActorTest", "MyActorBinaryTest", "MyActorObjectTest")
      .withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
          new Component("statestore", "state.redis", "v1", Map.of(
              "redisHost", "redis:6379", "redisPassword", "", "actorStateStore", "true"))));
  private static ActorClient actorClient;

  @BeforeAll
  public static void start() throws Exception {
    ENVIRONMENT.start();
    actorClient = ENVIRONMENT.actorClient();
  }

  @AfterAll
  public static void stop() {
    try {
      if (actorClient != null) {
        actorClient.close();
      }
    } finally {
      ENVIRONMENT.stop();
    }
  }

  @Test
  public void exceptionTest() throws Exception {
    ActorProxyBuilder<MyActor> proxyBuilder =
        new ActorProxyBuilder("MyActorTest", MyActor.class, actorClient);
    MyActor proxy = proxyBuilder.build(new ActorId("1"));

    callWithRetry(() -> {
      assertThrowsDaprExceptionSubstring(
          "INTERNAL",
          "INTERNAL: error invoke actor method: error from actor service",
          () -> proxy.throwException());
    }, 10000);
  }

  @Test
  public void exceptionDueToMetadataTest() throws Exception {
    // Setting this HTTP header via actor metadata will cause the Actor HTTP server to error.
    Map<String, String> metadata = Map.of("Content-Length", "9999");
    try (ActorClient metadataClient = ENVIRONMENT.actorClient(metadata, null)) {
      ActorProxyBuilder<MyActor> proxyBuilderMetadataOverride =
          new ActorProxyBuilder("MyActorTest", MyActor.class, metadataClient);

      MyActor proxyWithMetadata = proxyBuilderMetadataOverride.build(new ActorId("2"));
      callWithRetry(() -> {
        assertThrowsDaprExceptionSubstring(
            "INTERNAL",
            "ContentLength=9999 with Body length 13",
            () -> proxyWithMetadata.say("hello world"));
      }, 10000);
    }
  }
}
