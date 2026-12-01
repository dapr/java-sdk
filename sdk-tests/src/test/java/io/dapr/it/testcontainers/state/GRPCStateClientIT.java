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

package io.dapr.it.testcontainers.state;

import com.google.protobuf.ByteString;
import io.dapr.client.DaprClient;
import io.dapr.client.domain.State;
import io.dapr.it.testcontainers.support.DaprTestEnvironment;
import io.dapr.testcontainers.Component;
import io.dapr.v1.CommonProtos;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprStateProtos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.dapr.it.TestUtils.assertThrowsDaprException;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests state APIs against private Redis and Mongo stores without a callback application.
 */
@Tag("testcontainers")
public class GRPCStateClientIT extends AbstractStateClientIT {

  private static final DaprTestEnvironment ENVIRONMENT = DaprTestEnvironment.withoutApplication("grpc-state-it");
  private DaprClient daprClient;

  @BeforeAll
  public static void init() {
    ENVIRONMENT.withPrerequisite(new GenericContainer<>("redis:7-alpine").withExposedPorts(6379), "redis", List.of(
        new Component(STATE_STORE_NAME, "state.redis", "v1", Map.of(
            "redisHost", "redis:6379",
            "redisPassword", "",
            "actorStateStore", "true"
        ))))
        .withPrerequisite(new GenericContainer<>("mongo:7").withExposedPorts(27017), "mongo", List.of(
            new Component(QUERY_STATE_STORE, "state.mongodb", "v1", Map.of(
                "host", "mongo:27017",
                "databaseName", "local",
                "collectionName", "testCollection_" + UUID.randomUUID().toString().replace("-", "")
            ))));
    ENVIRONMENT.start();
  }

  @AfterAll
  public static void stopEnvironment() {
    ENVIRONMENT.stop();
  }

  @BeforeEach
  public void setup() {
    daprClient = ENVIRONMENT.clientBuilder().build();
  }

  @AfterEach
  public void tearDown() throws Exception {
    if (daprClient != null) {
      daprClient.close();
    }
  }

  @Override
  protected DaprClient buildDaprClient() {
    return daprClient;
  }

  /** Tests where HTTP and GRPC behavior differ in Dapr runtime. **/

  @Test
  public void getStateStoreNotFound() {
    final String stateKey = "key";

    DaprClient daprClient = buildDaprClient();

    // DaprException is guaranteed in the Dapr SDK but getCause() is null in HTTP while present in GRPC implementation.
    assertThrowsDaprException(
        "INVALID_ARGUMENT",
        "INVALID_ARGUMENT: state store unknown state store is not found",
        () -> daprClient.getState("unknown state store", new State(stateKey), byte[].class).block());
  }

  @Test
  public void getStatesStoreNotFound() {
    final String stateKey = "key";

    DaprClient daprClient = buildDaprClient();

    // DaprException is guaranteed in the Dapr SDK but getCause() is null in HTTP while present in GRPC implementation.
    assertThrowsDaprException(
        "INVALID_ARGUMENT",
        "INVALID_ARGUMENT: state store unknown state store is not found",
        () -> daprClient.getBulkState(
            "unknown state store",
            Collections.singletonList(stateKey),
            byte[].class).block());
  }

  /**
   * Exercises {@link DaprClient#newGrpcStub(String, java.util.function.Function)} —
   * the public API for obtaining a raw {@code DaprGrpc.DaprBlockingStub} routed
   * through the SDK's managed channel. Ports the only test from the legacy
   * {@code HelloWorldClientIT}, which previously exercised this API end-to-end
   * via {@code dapr run}. Uses the raw stub for save/get/delete to avoid the
   * SDK's default JSON serialization wrapping the value in quotes.
   */
  @Test
  public void rawGrpcStubGetAndDeleteState() {
    final String key = "newGrpcStubKey";
    final String value = "Hello World";

    DaprGrpc.DaprBlockingStub stub = buildDaprClient().newGrpcStub("n/a", DaprGrpc::newBlockingStub);

    stub.saveState(DaprStateProtos.SaveStateRequest.newBuilder()
        .setStoreName(STATE_STORE_NAME)
        .addStates(CommonProtos.StateItem.newBuilder()
            .setKey(key)
            .setValue(ByteString.copyFromUtf8(value))
            .build())
        .build());

    DaprStateProtos.GetStateResponse before = stub.getState(DaprStateProtos.GetStateRequest.newBuilder()
        .setStoreName(STATE_STORE_NAME)
        .setKey(key)
        .build());
    assertEquals(value, before.getData().toStringUtf8());

    stub.deleteState(DaprStateProtos.DeleteStateRequest.newBuilder()
        .setStoreName(STATE_STORE_NAME)
        .setKey(key)
        .build());

    DaprStateProtos.GetStateResponse after = stub.getState(DaprStateProtos.GetStateRequest.newBuilder()
        .setStoreName(STATE_STORE_NAME)
        .setKey(key)
        .build());
    assertEquals("", after.getData().toStringUtf8());
  }

}
