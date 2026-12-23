## Async client sample

This sample uses `DaprAsyncClient`, whose methods return `CompletableFuture`, to save, read and delete a state and to read a secret. It covers the same [state management](https://docs.dapr.io/developing-applications/building-blocks/state-management/state-management-overview/) and [secrets](https://docs.dapr.io/developing-applications/building-blocks/secrets/secrets-overview/) APIs as `DaprClient`, without Reactor types.

## Pre-requisites

* [Dapr CLI](https://docs.dapr.io/getting-started/install-dapr-cli/).
* Java JDK 17 (or greater):
    * [Microsoft JDK 17](https://docs.microsoft.com/en-us/java/openjdk/download#openjdk-17)
    * [Oracle JDK 17](https://www.oracle.com/technetwork/java/javase/downloads/index.html#JDK17)
    * [OpenJDK 17](https://jdk.java.net/17/)
* [Apache Maven](https://maven.apache.org/install.html) version 3.x.

### Checking out the code

Clone this repository:

```sh
git clone https://github.com/dapr/java-sdk.git
cd java-sdk
```

Then build the Maven project:

```sh
# make sure you are in the `java-sdk` directory.
mvn install
```

Then change into the `examples` directory:
```sh
cd examples
```

### Initialize Dapr

Run `dapr init` to initialize Dapr in Self-Hosted Mode if it's not already initialized.

### Create a secret file

<!-- STEP
name: Create local secret file
-->

```bash
echo '{"randomKey":"value"}' > ./components/secrets/secret.json
```

<!-- END_STEP -->

### The code

`AsyncClient.java` builds the client with `buildAsyncClient()`:

```java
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
```

* `thenCompose` runs calls one after the other, and `thenCombine` joins two calls that run at the same time.
* A failed call completes its future with a `DaprException`. It does not throw when the method is called.
* The client has its own gRPC channel. The try-with-resources block closes it.

### Running the example

<!-- STEP
name: Run async client example
output_match_mode: substring
expected_stdout_lines:
  - "Message: my message, secret: value"
  - "Expected failure: INVALID_ARGUMENT"
  - "Value after delete: null"
  - "Done"
background: true
sleep: 5
-->

```bash
dapr run --resources-path ./components/workflows --resources-path ./components/secrets --app-id async-example -- java -jar target/dapr-java-sdk-examples-exec.jar io.dapr.examples.async.AsyncClient
```

<!-- END_STEP -->

The program prints:

```txt
Message: my message, secret: value
Expected failure: INVALID_ARGUMENT: state store missing-store is not found
Value after delete: null
Done
```

### Cleanup

To close the app either press `CTRL+C` or run

<!-- STEP
name: Cleanup
-->

```bash
dapr stop --app-id async-example
```

<!-- END_STEP -->

Then delete the secret file.

<!-- STEP
name: Cleanup local secret file
-->

```bash
rm -f ./components/secrets/secret.json
```

<!-- END_STEP -->
