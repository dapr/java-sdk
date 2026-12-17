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

import io.dapr.client.domain.GetBulkSecretRequest;
import io.dapr.client.domain.GetSecretRequest;
import io.dapr.exceptions.DaprException;
import io.dapr.v1.DaprSecretProtos;
import reactor.core.publisher.Mono;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Secrets API calls of {@link DaprClientImpl} and {@link DaprAsyncClientImpl}: get one secret and get bulk secrets.
 */
final class DaprSecretsClient {

  private final DaprGrpcCalls grpcCalls;

  DaprSecretsClient(DaprGrpcCalls grpcCalls) {
    this.grpcCalls = grpcCalls;
  }

  Mono<Map<String, String>> getSecret(GetSecretRequest request) {
    String secretStoreName = request.getStoreName();
    String key = request.getKey();
    try {
      validate(secretStoreName, key);
    } catch (Exception e) {
      return DaprException.wrapMono(e);
    }

    DaprSecretProtos.GetSecretRequest req = toProto(request);

    return Mono.deferContextual(
        context -> grpcCalls.<DaprSecretProtos.GetSecretResponse>createMono(
            it -> grpcCalls.intercept(context).getSecret(req, it))
    ).map(DaprSecretProtos.GetSecretResponse::getDataMap);
  }

  CompletableFuture<Map<String, String>> getSecretAsync(GetSecretRequest request) {
    try {
      validate(request.getStoreName(), request.getKey());
      DaprSecretProtos.GetSecretRequest req = toProto(request);

      return grpcCalls.<DaprSecretProtos.GetSecretResponse, Map<String, String>>createFuture(
          (stub, it) -> stub.getSecret(req, it),
          it -> it == null ? Collections.emptyMap() : it.getDataMap());
    } catch (Exception e) {
      return CompletableFuture.failedFuture(DaprException.propagate(e));
    }
  }

  Mono<Map<String, Map<String, String>>> getBulkSecret(GetBulkSecretRequest request) {
    try {
      DaprSecretProtos.GetBulkSecretRequest envelope = toProto(request);

      return Mono.deferContextual(
          context ->
              grpcCalls.<DaprSecretProtos.GetBulkSecretResponse>createMono(
                  it -> grpcCalls.intercept(context).getBulkSecret(envelope, it)
              )
      ).map(DaprSecretsClient::toBulkSecrets);
    } catch (Exception ex) {
      return DaprException.wrapMono(ex);
    }
  }

  CompletableFuture<Map<String, Map<String, String>>> getBulkSecretAsync(GetBulkSecretRequest request) {
    try {
      DaprSecretProtos.GetBulkSecretRequest envelope = toProto(request);

      return grpcCalls.<DaprSecretProtos.GetBulkSecretResponse, Map<String, Map<String, String>>>createFuture(
          (stub, it) -> stub.getBulkSecret(envelope, it),
          it -> it == null ? Collections.emptyMap() : toBulkSecrets(it));
    } catch (Exception ex) {
      return CompletableFuture.failedFuture(DaprException.propagate(ex));
    }
  }

  private static void validate(String secretStoreName, String key) {
    if ((secretStoreName == null) || (secretStoreName.trim().isEmpty())) {
      throw new IllegalArgumentException("Secret store name cannot be null or empty.");
    }
    if ((key == null) || (key.trim().isEmpty())) {
      throw new IllegalArgumentException("Secret key cannot be null or empty.");
    }
  }

  private static DaprSecretProtos.GetSecretRequest toProto(GetSecretRequest request) {
    Map<String, String> metadata = request.getMetadata();
    DaprSecretProtos.GetSecretRequest.Builder requestBuilder = DaprSecretProtos.GetSecretRequest.newBuilder()
        .setStoreName(request.getStoreName())
        .setKey(request.getKey());

    if (metadata != null) {
      requestBuilder.putAllMetadata(metadata);
    }
    return requestBuilder.build();
  }

  private static DaprSecretProtos.GetBulkSecretRequest toProto(GetBulkSecretRequest request) {
    final String storeName = request.getStoreName();
    final Map<String, String> metadata = request.getMetadata();
    if ((storeName == null) || (storeName.trim().isEmpty())) {
      throw new IllegalArgumentException("Secret store name cannot be null or empty.");
    }

    DaprSecretProtos.GetBulkSecretRequest.Builder builder = DaprSecretProtos.GetBulkSecretRequest.newBuilder()
        .setStoreName(storeName);
    if (metadata != null) {
      builder.putAllMetadata(metadata);
    }

    return builder.build();
  }

  private static Map<String, Map<String, String>> toBulkSecrets(DaprSecretProtos.GetBulkSecretResponse response) {
    Map<String, DaprSecretProtos.SecretResponse> secretsMap = response.getDataMap();
    if (secretsMap == null) {
      return Collections.emptyMap();
    }
    return secretsMap
        .entrySet()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, s -> s.getValue().getSecretsMap()));
  }
}
