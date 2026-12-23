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

import io.dapr.client.domain.DeleteStateRequest;
import io.dapr.client.domain.ExecuteStateTransactionRequest;
import io.dapr.client.domain.GetBulkSecretRequest;
import io.dapr.client.domain.GetBulkStateRequest;
import io.dapr.client.domain.GetSecretRequest;
import io.dapr.client.domain.GetStateRequest;
import io.dapr.client.domain.SaveStateRequest;
import io.dapr.client.domain.State;
import io.dapr.client.domain.StateOptions;
import io.dapr.client.domain.TransactionalStateOperation;
import io.dapr.client.resiliency.ResiliencyOptions;
import io.dapr.exceptions.DaprException;
import io.dapr.internal.grpc.DaprClientGrpcInterceptors;
import io.dapr.internal.resiliency.RetryPolicy;
import io.dapr.internal.resiliency.TimeoutPolicy;
import io.dapr.serializer.DaprObjectSerializer;
import io.dapr.utils.TypeRef;
import io.dapr.v1.DaprGrpc;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Implementation of {@link DaprAsyncClient} over gRPC.
 *
 * @see io.dapr.client.DaprClientBuilder#buildAsyncClient()
 */
class DaprAsyncClientImpl implements DaprAsyncClient {

  private final GrpcChannelFacade channel;

  private final DaprGrpcCalls grpcCalls;

  private final DaprObjectSerializer stateSerializer;

  private final DaprStateClient stateClient;

  private final DaprSecretsClient secretsClient;

  DaprAsyncClientImpl(
      GrpcChannelFacade channel,
      DaprGrpc.DaprStub asyncStub,
      DaprObjectSerializer stateSerializer,
      ResiliencyOptions resiliencyOptions,
      String daprApiToken) {
    this.channel = channel;
    this.stateSerializer = stateSerializer;
    this.grpcCalls = new DaprGrpcCalls(
        asyncStub,
        new DaprClientGrpcInterceptors(
            daprApiToken,
            new TimeoutPolicy(resiliencyOptions == null ? null : resiliencyOptions.getTimeout())),
        new RetryPolicy(resiliencyOptions == null ? null : resiliencyOptions.getMaxRetries()));
    this.stateClient = new DaprStateClient(grpcCalls, stateSerializer);
    this.secretsClient = new DaprSecretsClient(grpcCalls);
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(String storeName, State<T> state, TypeRef<T> type) {
    if (state == null) {
      return CompletableFuture.failedFuture(
          DaprException.propagate(new IllegalArgumentException("State cannot be null.")));
    }
    return this.getState(storeName, state.getKey(), state.getOptions(), type);
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(String storeName, State<T> state, Class<T> clazz) {
    return this.getState(storeName, state, TypeRef.get(clazz));
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(String storeName, String key, TypeRef<T> type) {
    return this.getState(storeName, key, null, type);
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(String storeName, String key, Class<T> clazz) {
    return this.getState(storeName, key, null, TypeRef.get(clazz));
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(
      String storeName, String key, StateOptions options, TypeRef<T> type) {
    GetStateRequest request = new GetStateRequest(storeName, key)
        .setStateOptions(options);
    return this.getState(request, type);
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(
      String storeName, String key, StateOptions options, Class<T> clazz) {
    return this.getState(storeName, key, options, TypeRef.get(clazz));
  }

  @Override
  public <T> CompletableFuture<State<T>> getState(GetStateRequest request, TypeRef<T> type) {
    return stateClient.getStateAsync(request, type);
  }

  @Override
  public <T> CompletableFuture<List<State<T>>> getBulkState(String storeName, List<String> keys, TypeRef<T> type) {
    return this.getBulkState(new GetBulkStateRequest(storeName, keys), type);
  }

  @Override
  public <T> CompletableFuture<List<State<T>>> getBulkState(String storeName, List<String> keys, Class<T> clazz) {
    return this.getBulkState(storeName, keys, TypeRef.get(clazz));
  }

  @Override
  public <T> CompletableFuture<List<State<T>>> getBulkState(GetBulkStateRequest request, TypeRef<T> type) {
    return stateClient.getBulkStateAsync(request, type);
  }

  @Override
  public CompletableFuture<Void> executeStateTransaction(
      String storeName, List<TransactionalStateOperation<?>> operations) {
    ExecuteStateTransactionRequest request = new ExecuteStateTransactionRequest(storeName)
        .setOperations(operations);
    return this.executeStateTransaction(request);
  }

  @Override
  public CompletableFuture<Void> executeStateTransaction(ExecuteStateTransactionRequest request) {
    return stateClient.executeStateTransactionAsync(request);
  }

  @Override
  public CompletableFuture<Void> saveBulkState(String storeName, List<State<?>> states) {
    SaveStateRequest request = new SaveStateRequest(storeName)
        .setStates(states);
    return this.saveBulkState(request);
  }

  @Override
  public CompletableFuture<Void> saveBulkState(SaveStateRequest request) {
    return stateClient.saveBulkStateAsync(request);
  }

  @Override
  public CompletableFuture<Void> saveState(String storeName, String key, Object value) {
    return this.saveState(storeName, key, null, value, null);
  }

  @Override
  public CompletableFuture<Void> saveState(
      String storeName, String key, String etag, Object value, StateOptions options) {
    try {
      Map<String, String> meta = null;
      if (value != null) {
        meta = Collections.singletonMap("contentType", stateSerializer.getContentType());
      }
      State<?> state = new State<>(key, value, etag, meta, options);
      return this.saveBulkState(storeName, Collections.singletonList(state));
    } catch (Exception e) {
      return CompletableFuture.failedFuture(DaprException.propagate(e));
    }
  }

  @Override
  public CompletableFuture<Void> saveState(
      String storeName, String key, String etag, Object value, Map<String, String> meta, StateOptions options) {
    try {
      Map<String, String> metaCopy = meta == null ? new HashMap<>() : new HashMap<>(meta);
      if (value != null) {
        metaCopy.putIfAbsent("contentType", stateSerializer.getContentType());
      }

      State<?> state = new State<>(key, value, etag, metaCopy, options);
      return this.saveBulkState(storeName, Collections.singletonList(state));
    } catch (Exception e) {
      return CompletableFuture.failedFuture(DaprException.propagate(e));
    }
  }

  @Override
  public CompletableFuture<Void> deleteState(String storeName, String key) {
    return this.deleteState(storeName, key, null, null);
  }

  @Override
  public CompletableFuture<Void> deleteState(String storeName, String key, String etag, StateOptions options) {
    DeleteStateRequest request = new DeleteStateRequest(storeName, key)
        .setEtag(etag)
        .setStateOptions(options);
    return this.deleteState(request);
  }

  @Override
  public CompletableFuture<Void> deleteState(DeleteStateRequest request) {
    return stateClient.deleteStateAsync(request);
  }

  @Override
  public CompletableFuture<Map<String, String>> getSecret(
      String storeName, String secretName, Map<String, String> metadata) {
    GetSecretRequest request = new GetSecretRequest(storeName, secretName)
        .setMetadata(metadata);
    return this.getSecret(request);
  }

  @Override
  public CompletableFuture<Map<String, String>> getSecret(String storeName, String secretName) {
    return this.getSecret(storeName, secretName, null);
  }

  @Override
  public CompletableFuture<Map<String, String>> getSecret(GetSecretRequest request) {
    return secretsClient.getSecretAsync(request);
  }

  @Override
  public CompletableFuture<Map<String, Map<String, String>>> getBulkSecret(String storeName) {
    return this.getBulkSecret(storeName, null);
  }

  @Override
  public CompletableFuture<Map<String, Map<String, String>>> getBulkSecret(
      String storeName, Map<String, String> metadata) {
    GetBulkSecretRequest request = new GetBulkSecretRequest(storeName)
        .setMetadata(metadata);
    return this.getBulkSecret(request);
  }

  @Override
  public CompletableFuture<Map<String, Map<String, String>>> getBulkSecret(GetBulkSecretRequest request) {
    return secretsClient.getBulkSecretAsync(request);
  }

  @Override
  public void close() throws Exception {
    // Before the channel, so that calls stop retrying when it shuts down.
    grpcCalls.close();
    DaprException.wrap(() -> {
      if (channel != null) {
        channel.close();
      }
      return true;
    }).call();
  }
}
