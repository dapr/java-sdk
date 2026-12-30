## Workflow Ordering Keys

Workflows of an app that are started with the same ordering key run one at a time, in the order they
were started. A queued workflow reports `PENDING` and runs no code until the ones before it under its
key have finished. Workflows with different keys, or no key, run in parallel as usual.

Each keyed workflow also sets what it does when the workflow before it under its key failed or was
terminated:
* `CONTINUE` (the default) runs anyway.
* `BLOCK` stays pending, holding up the key, until the failed workflow is started again under its
  instance ID and completes, or is purged.
* `CANCEL` completes as terminated without running.

This example processes the orders of one customer in sequence, then shows a `CANCEL` policy skipping an
order after the order before it failed.

### Using ordering keys

Set the ordering on `NewWorkflowOptions` when you schedule the workflow:

```java
client.scheduleNewWorkflow(DemoOrderingWorkflow.class, new NewWorkflowOptions()
    .setInstanceId("order-3")
    .setInput("order-3")
    .setOrdering(new WorkflowOrdering("customer-7", OrderingFailurePolicy.CANCEL)));
```

A key is 1 to 64 letters, digits, `-` or `_`.

## Pre-requisites

* Dapr 1.20 or later (dapr master until 1.20.0-rc.1 is released).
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

Then get into the examples directory:

```sh
cd examples
```

### Initialize Dapr

Run `dapr init` to initialize Dapr in Self-Hosted Mode if it's not already initialized.

### Running the example

<!-- STEP
name: Run Workflow Ordering Worker
match_order: none
output_match_mode: substring
expected_stdout_lines:
  - "Start workflow runtime"
background: true
sleep: 20
timeout_seconds: 45
-->

Run the worker:

```sh
dapr run --app-id orderingworker --resources-path ./components/workflows --dapr-grpc-port 50008 -- java -jar target/dapr-java-sdk-examples-exec.jar io.dapr.examples.workflows.ordering.DemoOrderingWorker 50008
```

<!-- END_STEP -->

<!-- STEP
name: Run Workflow Ordering Client
match_order: sequential
output_match_mode: substring
expected_stdout_lines:
  - "order-1 is RUNNING, order-2 is PENDING"
  - "order-1: COMPLETED"
  - "order-2: COMPLETED"
  - "bad-order: FAILED"
  - "order-3: TERMINATED"
  - "Purged the orders"
timeout_seconds: 90
-->

In a separate terminal, run the client. It connects to the worker's sidecar on
gRPC port 50008, so every order runs on the worker:

```sh
java -jar target/dapr-java-sdk-examples-exec.jar io.dapr.examples.workflows.ordering.DemoOrderingClient 50008
dapr stop --app-id orderingworker
```

<!-- END_STEP -->

The client starts `order-1` and `order-2` under the key `customer-42`. Each order waits for a `ship`
event, so `order-2` stays `PENDING` while `order-1` runs. Once the client ships `order-1` and it
completes, `order-2` starts, and the client ships it too.

It then starts `bad-order` and `order-3` under the key `customer-7`. `bad-order` fails, and `order-3`
has the `CANCEL` policy, so it ends `TERMINATED` without running. Finally the client purges the orders.
