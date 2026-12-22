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

package io.dapr.client;

import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.dapr.client.domain.GetStateRequest;
import io.dapr.client.domain.State;
import io.dapr.client.domain.StateOptions;
import io.dapr.client.domain.TransactionalStateOperation;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.exceptions.DaprException;
import io.dapr.serializer.DaprObjectSerializer;
import io.dapr.serializer.DefaultObjectSerializer;
import io.dapr.utils.TypeRef;
import io.dapr.v1.CommonProtos;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprSecretProtos;
import io.dapr.v1.DaprStateProtos;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DaprAsyncClientGrpcTest {

  private static final String STATE_STORE_NAME = "MyStateStore";

  private static final String SECRET_STORE_NAME = "MySecretStore";

  private GrpcChannelFacade channel;

  private DaprGrpc.DaprStub daprStub;

  private DaprAsyncClient client;

  @BeforeEach
  public void setup() throws Exception {
    channel = mock(GrpcChannelFacade.class);
    daprStub = mock(DaprGrpc.DaprStub.class);
    when(daprStub.withInterceptors(any())).thenReturn(daprStub);
    client = new DaprAsyncClientImpl(channel, daprStub, new DefaultObjectSerializer(), null, null);
    doNothing().when(channel).close();
  }

  @AfterEach
  public void tearDown() throws Exception {
    client.close();
    verify(channel).close();
  }

  @Test
  public void hasEveryStateAndSecretMethodOfDaprClient() {
    Set<String> names = Set.of(
        "getState", "getBulkState", "executeStateTransaction", "saveBulkState", "saveState", "deleteState",
        "getSecret", "getBulkSecret");

    Set<String> expected = Arrays.stream(DaprClient.class.getMethods())
        .filter(m -> names.contains(m.getName()))
        .map(DaprAsyncClientGrpcTest::signature)
        .collect(Collectors.toSet());
    Set<String> actual = Arrays.stream(DaprAsyncClient.class.getMethods())
        .filter(m -> !Modifier.isStatic(m.getModifiers()))
        .filter(m -> !m.getName().equals("close"))
        .map(DaprAsyncClientGrpcTest::signature)
        .collect(Collectors.toSet());

    assertEquals(expected, actual);
    for (Method method : DaprAsyncClient.class.getMethods()) {
      if (!method.getName().equals("close")) {
        assertEquals(CompletableFuture.class, method.getReturnType(), method.toString());
      }
    }
  }

  @Test
  public void getState() {
    doAnswer((Answer<Void>) invocation -> {
      DaprStateProtos.GetStateRequest req = invocation.getArgument(0);
      assertEquals(STATE_STORE_NAME, req.getStoreName());
      assertEquals("key", req.getKey());
      assertEquals(CommonProtos.StateOptions.StateConsistency.CONSISTENCY_STRONG, req.getConsistency());
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetStateResponse.newBuilder()
          .setData(ByteString.copyFromUtf8("\"value\""))
          .setEtag("1")
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    StateOptions options = new StateOptions(StateOptions.Consistency.STRONG, null);
    State<String> state = client.getState(STATE_STORE_NAME, "key", options, String.class).join();

    assertEquals("key", state.getKey());
    assertEquals("value", state.getValue());
    assertEquals("1", state.getEtag());
    assertEquals(options, state.getOptions());
  }

  @Test
  public void getStateSendsOptionsOfState() {
    doAnswer((Answer<Void>) invocation -> {
      DaprStateProtos.GetStateRequest req = invocation.getArgument(0);
      assertEquals(CommonProtos.StateOptions.StateConsistency.CONSISTENCY_STRONG, req.getConsistency());
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetStateResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    StateOptions options = new StateOptions(StateOptions.Consistency.STRONG, null);
    State<String> state = new State<>("key", null, null, options);

    assertEquals(options, client.getState(STATE_STORE_NAME, state, String.class).join().getOptions());
  }

  @Test
  public void getStateKeepsOptionsWhenRequestChangesAfterTheCall() {
    AtomicReference<StreamObserver<DaprStateProtos.GetStateResponse>> observer = new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      observer.set(invocation.getArgument(1));
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());
    StateOptions options = new StateOptions(StateOptions.Consistency.STRONG, null);
    GetStateRequest request = new GetStateRequest(STATE_STORE_NAME, "key").setStateOptions(options);

    CompletableFuture<State<String>> result = client.getState(request, TypeRef.STRING);
    request.setStateOptions(null);
    observer.get().onNext(DaprStateProtos.GetStateResponse.getDefaultInstance());
    observer.get().onCompleted();

    assertEquals(options, result.join().getOptions());
  }

  @Test
  public void saveStateContentTypeErrorFailsTheFuture() {
    DaprObjectSerializer serializer = mock(DaprObjectSerializer.class);
    when(serializer.getContentType()).thenThrow(new IllegalStateException("no content type"));
    DaprAsyncClient failingClient = new DaprAsyncClientImpl(channel, daprStub, serializer, null, null);

    for (CompletableFuture<Void> result : List.of(
        failingClient.saveState(STATE_STORE_NAME, "key", "value"),
        failingClient.saveState(STATE_STORE_NAME, "key", null, "value", Map.of(), null))) {
      CompletionException e = assertThrows(CompletionException.class, result::join);
      assertInstanceOf(DaprException.class, e.getCause());
    }
  }

  @Test
  public void callbacksReceiveDaprExceptionDirectly() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onError(new StatusRuntimeException(Status.ABORTED));
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    Throwable error = client.deleteState(STATE_STORE_NAME, "key").handle((value, e) -> e).join();

    assertEquals("ABORTED", assertInstanceOf(DaprException.class, error).getErrorCode());
  }

  @Test
  public void deserializerErrorsReachTheCallback() throws Exception {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetStateResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());
    DaprObjectSerializer serializer = mock(DaprObjectSerializer.class);
    IllegalStateException exception = new IllegalStateException("cannot read");
    LinkageError fatal = new LinkageError("missing class");
    when(serializer.deserialize(any(), any())).thenThrow(exception).thenThrow(fatal);
    DaprAsyncClient failingClient = new DaprAsyncClientImpl(channel, daprStub, serializer, null, null);

    Throwable error = failingClient.getState(STATE_STORE_NAME, "key", String.class)
        .handle((value, e) -> e).get(5, TimeUnit.SECONDS);
    assertEquals(exception, assertInstanceOf(DaprException.class, error).getCause());

    error = failingClient.getState(STATE_STORE_NAME, "key", String.class)
        .handle((value, e) -> e).get(5, TimeUnit.SECONDS);
    assertEquals(fatal, error);
  }

  @Test
  public void getStateEmptyEtag() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetStateResponse.newBuilder()
          .setData(ByteString.copyFromUtf8("\"value\""))
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    State<String> state = client.getState(STATE_STORE_NAME, new State<>("key"), String.class).join();

    assertEquals("value", state.getValue());
    assertNull(state.getEtag());
  }

  @Test
  public void getStateGrpcError() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onError(new StatusRuntimeException(Status.NOT_FOUND.withDescription("store missing")));
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    CompletableFuture<State<String>> result = client.getState(STATE_STORE_NAME, "key", String.class);

    CompletionException e = assertThrows(CompletionException.class, result::join);
    DaprException daprException = assertInstanceOf(DaprException.class, e.getCause());
    assertEquals("NOT_FOUND", daprException.getErrorCode());
    assertEquals("NOT_FOUND: store missing", daprException.getMessage());
  }

  @Test
  public void getStateDeserializationError() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetStateResponse.newBuilder()
          .setData(ByteString.copyFromUtf8("not json"))
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    CompletableFuture<State<Integer>> result = client.getState(STATE_STORE_NAME, "key", Integer.class);

    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertInstanceOf(DaprException.class, e.getCause());
  }

  @Test
  public void getStateIllegalArgument() {
    assertIllegalArgument(client.getState("", "key", String.class));
    assertIllegalArgument(client.getState(null, "key", String.class));
    assertIllegalArgument(client.getState(STATE_STORE_NAME, "", String.class));
    assertIllegalArgument(client.getState(STATE_STORE_NAME, (String) null, String.class));
    assertIllegalArgument(client.getState(STATE_STORE_NAME, (State<String>) null, String.class));
    assertIllegalArgument(client.getState(STATE_STORE_NAME, (State<String>) null, TypeRef.STRING));
  }

  @Test
  public void getBulkState() {
    doAnswer((Answer<Void>) invocation -> {
      DaprStateProtos.GetBulkStateRequest req = invocation.getArgument(0);
      assertEquals(List.of("a", "b"), req.getKeysList());
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprStateProtos.GetBulkStateResponse.newBuilder()
          .addItems(DaprStateProtos.BulkStateItem.newBuilder()
              .setKey("a")
              .setData(ByteString.copyFromUtf8("\"1\""))
              .setEtag("e1"))
          .addItems(DaprStateProtos.BulkStateItem.newBuilder()
              .setKey("b")
              .setError("not found"))
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<String>> states = client.getBulkState(STATE_STORE_NAME, List.of("a", "b"), String.class).join();

    assertEquals(2, states.size());
    assertEquals("1", states.get(0).getValue());
    assertEquals("e1", states.get(0).getEtag());
    assertEquals("not found", states.get(1).getError());
  }

  @Test
  public void getBulkStateIllegalArgument() {
    assertIllegalArgument(client.getBulkState("", List.of("a"), String.class));
    assertIllegalArgument(client.getBulkState(STATE_STORE_NAME, Collections.emptyList(), String.class));
  }

  @Test
  public void saveState() {
    AtomicReference<DaprStateProtos.SaveStateRequest> captured = new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      captured.set(invocation.getArgument(0));
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = new StateOptions(null, StateOptions.Concurrency.FIRST_WRITE);
    assertNull(client.saveState(STATE_STORE_NAME, "key", "etag", "value", options).join());

    DaprStateProtos.SaveStateRequest req = captured.get();
    assertEquals(STATE_STORE_NAME, req.getStoreName());
    CommonProtos.StateItem item = req.getStates(0);
    assertEquals("key", item.getKey());
    assertEquals("etag", item.getEtag().getValue());
    assertEquals("\"value\"", item.getValue().toStringUtf8());
    assertEquals("application/json", item.getMetadataMap().get("contentType"));
    assertEquals(CommonProtos.StateOptions.StateConcurrency.CONCURRENCY_FIRST_WRITE,
        item.getOptions().getConcurrency());
  }

  @Test
  public void saveStateKeepsCallerContentType() {
    AtomicReference<DaprStateProtos.SaveStateRequest> captured = new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      captured.set(invocation.getArgument(0));
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    client.saveState(STATE_STORE_NAME, "key", null, "value", Map.of("contentType", "text/plain"), null).join();

    assertEquals("text/plain", captured.get().getStates(0).getMetadataMap().get("contentType"));
  }

  @Test
  public void saveStateIllegalArgument() {
    assertIllegalArgument(client.saveState("", "key", "value"));
  }

  @Test
  public void executeStateTransaction() {
    AtomicReference<DaprStateProtos.ExecuteStateTransactionRequest> captured = new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      captured.set(invocation.getArgument(0));
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    List<TransactionalStateOperation<?>> operations = List.of(
        new TransactionalStateOperation<>(TransactionalStateOperation.OperationType.UPSERT, new State<>("k", "v", (String) null)),
        new TransactionalStateOperation<>(TransactionalStateOperation.OperationType.DELETE, new State<>("d")));
    assertNull(client.executeStateTransaction(STATE_STORE_NAME, operations).join());

    DaprStateProtos.ExecuteStateTransactionRequest req = captured.get();
    assertEquals(STATE_STORE_NAME, req.getStoreName());
    assertEquals("upsert", req.getOperations(0).getOperationType());
    assertEquals("delete", req.getOperations(1).getOperationType());
    assertEquals("d", req.getOperations(1).getRequest().getKey());
  }

  @Test
  public void executeStateTransactionIllegalArgument() {
    assertIllegalArgument(client.executeStateTransaction("", Collections.emptyList()));
  }

  @Test
  public void deleteState() {
    AtomicReference<DaprStateProtos.DeleteStateRequest> captured = new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      captured.set(invocation.getArgument(0));
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    StateOptions options = new StateOptions(StateOptions.Consistency.EVENTUAL, StateOptions.Concurrency.LAST_WRITE);
    assertNull(client.deleteState(STATE_STORE_NAME, "key", "etag", options).join());

    DaprStateProtos.DeleteStateRequest req = captured.get();
    assertEquals("key", req.getKey());
    assertEquals("etag", req.getEtag().getValue());
    assertEquals(CommonProtos.StateOptions.StateConsistency.CONSISTENCY_EVENTUAL, req.getOptions().getConsistency());
    assertEquals(CommonProtos.StateOptions.StateConcurrency.CONCURRENCY_LAST_WRITE,
        req.getOptions().getConcurrency());
  }

  @Test
  public void deleteStateGrpcError() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onError(new StatusRuntimeException(Status.ABORTED));
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    CompletionException e = assertThrows(CompletionException.class,
        () -> client.deleteState(STATE_STORE_NAME, "key").join());
    assertEquals("ABORTED", assertInstanceOf(DaprException.class, e.getCause()).getErrorCode());
  }

  @Test
  public void retriesUnavailableThenSucceeds() {
    DaprAsyncClient retryingClient = new DaprAsyncClientImpl(channel, daprStub, new DefaultObjectSerializer(),
        new ResiliencyOptions().setMaxRetries(1), null);
    AtomicInteger attempts = new AtomicInteger();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = invocation.getArgument(1);
      if (attempts.incrementAndGet() == 1) {
        observer.onError(new StatusRuntimeException(Status.UNAVAILABLE));
      } else {
        observer.onNext(Empty.getDefaultInstance());
        observer.onCompleted();
      }
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    retryingClient.deleteState(STATE_STORE_NAME, "key").join();

    assertEquals(2, attempts.get());
  }

  @Test
  public void cancellingTheFutureStopsRetries() throws Exception {
    DaprAsyncClient retryingClient = new DaprAsyncClientImpl(channel, daprStub, new DefaultObjectSerializer(),
        new ResiliencyOptions().setMaxRetries(-1), null);
    AtomicReference<StreamObserver<Empty>> firstAttempt = new AtomicReference<>();
    AtomicInteger attempts = new AtomicInteger();
    doAnswer((Answer<Void>) invocation -> {
      attempts.incrementAndGet();
      firstAttempt.compareAndSet(null, invocation.getArgument(1));
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    CompletableFuture<Void> result = retryingClient.deleteState(STATE_STORE_NAME, "key");
    assertTrue(result.cancel(false));
    firstAttempt.get().onError(new StatusRuntimeException(Status.UNAVAILABLE));
    Thread.sleep(200);

    assertEquals(1, attempts.get());
  }

  @Test
  public void getSecretInvalidMetadataFailsTheFuture() {
    Map<String, String> metadata = Collections.singletonMap("m", null);

    CompletableFuture<Map<String, String>> result = client.getSecret(SECRET_STORE_NAME, "key", metadata);

    assertTrue(result.isCompletedExceptionally());
    CompletionException e = assertThrows(CompletionException.class, result::join);
    assertInstanceOf(DaprException.class, e.getCause());
  }

  @Test
  public void getSecretWithoutResponseReturnsEmptyMap() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = invocation.getArgument(1);
      observer.onCompleted();
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    assertEquals(Map.of(), client.getSecret(SECRET_STORE_NAME, "key").join());
  }

  @Test
  public void getBulkSecretWithoutResponseReturnsEmptyMap() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprSecretProtos.GetBulkSecretResponse> observer = invocation.getArgument(1);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkSecret(any(DaprSecretProtos.GetBulkSecretRequest.class), any());

    assertEquals(Map.of(), client.getBulkSecret(SECRET_STORE_NAME).join());
  }

  @Test
  public void deleteStateIllegalArgument() {
    assertIllegalArgument(client.deleteState("", "key"));
    assertIllegalArgument(client.deleteState(STATE_STORE_NAME, ""));
  }

  @Test
  public void getSecret() {
    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetSecretRequest req = invocation.getArgument(0);
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals("key", req.getKey());
      assertEquals("v", req.getMetadataMap().get("m"));
      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprSecretProtos.GetSecretResponse.newBuilder().putData("user", "admin").build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    Map<String, String> secret = client.getSecret(SECRET_STORE_NAME, "key", Map.of("m", "v")).join();

    assertEquals(Map.of("user", "admin"), secret);
  }

  @Test
  public void getSecretGrpcError() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = invocation.getArgument(1);
      observer.onError(new StatusRuntimeException(Status.PERMISSION_DENIED));
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    CompletionException e = assertThrows(CompletionException.class,
        () -> client.getSecret(SECRET_STORE_NAME, "key").join());
    assertEquals("PERMISSION_DENIED", assertInstanceOf(DaprException.class, e.getCause()).getErrorCode());
  }

  @Test
  public void getSecretIllegalArgument() {
    assertIllegalArgument(client.getSecret("", "key"));
    assertIllegalArgument(client.getSecret(null, "key"));
    assertIllegalArgument(client.getSecret(SECRET_STORE_NAME, ""));
    assertIllegalArgument(client.getSecret(SECRET_STORE_NAME, null));
  }

  @Test
  public void getBulkSecret() {
    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetBulkSecretRequest req = invocation.getArgument(0);
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      StreamObserver<DaprSecretProtos.GetBulkSecretResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprSecretProtos.GetBulkSecretResponse.newBuilder()
          .putData("db", DaprSecretProtos.SecretResponse.newBuilder().putSecrets("user", "admin").build())
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkSecret(any(DaprSecretProtos.GetBulkSecretRequest.class), any());

    Map<String, Map<String, String>> secrets = client.getBulkSecret(SECRET_STORE_NAME).join();

    assertEquals(Map.of("db", Map.of("user", "admin")), secrets);
  }

  @Test
  public void getBulkSecretIllegalArgument() {
    assertIllegalArgument(client.getBulkSecret(""));
    assertIllegalArgument(client.getBulkSecret((String) null));
  }

  @Test
  public void stubThrowsSynchronously() {
    doAnswer((Answer<Void>) invocation -> {
      throw new IllegalStateException("channel shut down");
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    CompletionException e = assertThrows(CompletionException.class,
        () -> client.getSecret(SECRET_STORE_NAME, "key").join());
    assertTrue(e.getCause() instanceof DaprException, e.getCause().toString());
  }

  private static void assertIllegalArgument(CompletableFuture<?> future) {
    assertTrue(future.isCompletedExceptionally());
    CompletionException e = assertThrows(CompletionException.class, future::join);
    assertInstanceOf(IllegalArgumentException.class, e.getCause());
  }

  private static String signature(Method method) {
    return method.getName() + Arrays.toString(method.getGenericParameterTypes());
  }
}
