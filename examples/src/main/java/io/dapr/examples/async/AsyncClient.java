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
limitations under the License.
*/

package io.dapr.examples.async;

import io.dapr.client.DaprAsyncClient;
import io.dapr.client.DaprClientBuilder;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 1. Build and install jars:
 * mvn clean install
 * 2. cd [repo root]/examples
 * 3. create ./components/secrets/secret.json as described in the README
 * 4. run the example:
 * dapr run --resources-path ./components/workflows --resources-path ./components/secrets \
 *   --app-id async-example -- \
 *   java -jar target/dapr-java-sdk-examples-exec.jar io.dapr.examples.async.AsyncClient
 */
public class AsyncClient {

  private static final String STATE_STORE_NAME = "statestore";

  private static final String SECRET_STORE_NAME = "localSecretStore";

  private static final String KEY = "asyncKey";

  /**
   * Uses state and secrets with futures.
   *
   * @param args Unused arguments.
   */
  public static void main(String[] args) throws Exception {
    try (DaprAsyncClient client = new DaprClientBuilder().buildAsyncClient()) {
      // Each step starts when the previous one finishes.
      CompletableFuture<String> state = client.saveState(STATE_STORE_NAME, KEY, "my message")
          .thenCompose(ignored -> client.getState(STATE_STORE_NAME, KEY, String.class))
          .thenApply(saved -> saved.getValue());

      // Runs at the same time as the calls above.
      CompletableFuture<Map<String, String>> secret = client.getSecret(SECRET_STORE_NAME, "randomKey");

      state.thenCombine(secret, (message, values) ->
              "Message: " + message + ", secret: " + values.get("randomKey"))
          .thenAccept(System.out::println)
          .join();

      // Errors arrive through the future.
      client.getState("missing-store", KEY, String.class)
          .handle((value, error) -> error == null ? "Unexpected success" : "Expected failure: " + error.getMessage())
          .thenAccept(System.out::println)
          .join();

      client.deleteState(STATE_STORE_NAME, KEY)
          .thenCompose(ignored -> client.getState(STATE_STORE_NAME, KEY, String.class))
          .thenAccept(deleted -> System.out.println("Value after delete: " + deleted.getValue()))
          .join();

      System.out.println("Done");
    }
  }
}
