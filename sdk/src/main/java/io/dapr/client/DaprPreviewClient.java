/*
 * Copyright 2022 The Dapr Authors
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

import io.dapr.client.domain.BatchQueryVectorsRequestAlpha1;
import io.dapr.client.domain.BatchQueryVectorsResultAlpha1;
import io.dapr.client.domain.BulkPublishEntry;
import io.dapr.client.domain.BulkPublishRequest;
import io.dapr.client.domain.BulkPublishResponse;
import io.dapr.client.domain.BulkPublishResponseFailedEntry;
import io.dapr.client.domain.ConversationRequest;
import io.dapr.client.domain.ConversationRequestAlpha2;
import io.dapr.client.domain.ConversationResponse;
import io.dapr.client.domain.ConversationResponseAlpha2;
import io.dapr.client.domain.CreateVectorCollectionRequestAlpha1;
import io.dapr.client.domain.DecryptRequestAlpha1;
import io.dapr.client.domain.DeleteSearchDocumentsRequestAlpha1;
import io.dapr.client.domain.DeleteVectorsRequestAlpha1;
import io.dapr.client.domain.EncryptRequestAlpha1;
import io.dapr.client.domain.GetSearchDocumentsRequestAlpha1;
import io.dapr.client.domain.GetSearchIndexResponseAlpha1;
import io.dapr.client.domain.GetVectorCollectionResponseAlpha1;
import io.dapr.client.domain.GetVectorsRequestAlpha1;
import io.dapr.client.domain.IndexAck;
import io.dapr.client.domain.IndexSearchDocumentsRequestAlpha1;
import io.dapr.client.domain.IndexSearchDocumentsResponseAlpha1;
import io.dapr.client.domain.LockRequest;
import io.dapr.client.domain.QueryStateRequest;
import io.dapr.client.domain.QueryStateResponse;
import io.dapr.client.domain.QueryVectorsRequestAlpha1;
import io.dapr.client.domain.QueryVectorsResponseAlpha1;
import io.dapr.client.domain.SearchDocument;
import io.dapr.client.domain.SearchRequestAlpha1;
import io.dapr.client.domain.SearchResponseAlpha1;
import io.dapr.client.domain.SetBinaryFileRequestAlpha1;
import io.dapr.client.domain.UnlockRequest;
import io.dapr.client.domain.UnlockResponseStatus;
import io.dapr.client.domain.UpsertVectorsRequestAlpha1;
import io.dapr.client.domain.UpsertVectorsResponseAlpha1;
import io.dapr.client.domain.VectorRecord;
import io.dapr.client.domain.query.Query;
import io.dapr.utils.TypeRef;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Generic client interface for preview or alpha APIs in Dapr, regardless of GRPC or HTTP.
 *
 * @see io.dapr.client.DaprClientBuilder for information on how to make instance for this interface.
 */
public interface DaprPreviewClient extends AutoCloseable {

  /**
   * Query for states using a query string.
   *
   * @param storeName Name of the state store to query.
   * @param query String value of the query.
   * @param metadata Optional metadata passed to the state store.
   * @param clazz The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, String query,
                                             Map<String, String> metadata, Class<T> clazz);

  /**
   * Query for states using a query string.
   *
   * @param storeName Name of the state store to query.
   * @param query String value of the query.
   * @param metadata Optional metadata passed to the state store.
   * @param type The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, String query,
                                             Map<String, String> metadata, TypeRef<T> type);

  /**
   * Query for states using a query string.
   *
   * @param storeName Name of the state store to query.
   * @param query String value of the query.
   * @param clazz The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, String query, Class<T> clazz);

  /**
   * Query for states using a query string.
   *
   * @param storeName Name of the state store to query.
   * @param query String value of the query.
   * @param type The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, String query, TypeRef<T> type);

  /**
   * Query for states using a query domain object.
   *
   * @param storeName Name of the state store to query.
   * @param query Query value domain object.
   * @param metadata Optional metadata passed to the state store.
   * @param clazz The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, Query query,
                                             Map<String, String> metadata, Class<T> clazz);

  /**
   * Query for states using a query domain object.
   *
   * @param storeName Name of the state store to query.
   * @param query Query value domain object.
   * @param metadata Optional metadata passed to the state store.
   * @param type The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, Query query,
                                             Map<String, String> metadata, TypeRef<T> type);

  /**
   * Query for states using a query domain object.
   *
   * @param storeName Name of the state store to query.
   * @param query Query value domain object.
   * @param clazz The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, Query query, Class<T> clazz);

  /**
   * Query for states using a query domain object.
   *
   * @param storeName Name of the state store to query.
   * @param query Query value domain object.
   * @param type The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(String storeName, Query query, TypeRef<T> type);

  /**
   * Query for states using a query request.
   *
   * @param request Query request object.
   * @param clazz The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(QueryStateRequest request, Class<T> clazz);

  /**
   * Query for states using a query request.
   *
   * @param request Query request object.
   * @param type The type needed as return for the call.
   * @param <T> The Type of the return, use byte[] to skip serialization.
   * @return A Mono of QueryStateResponse of type T.
   */
  <T> Mono<QueryStateResponse<T>> queryState(QueryStateRequest request, TypeRef<T> type);

  /**
   * Publish multiple events to Dapr in a single request.
   *
   * @param request {@link BulkPublishRequest} object.
   * @param <T> The type of events to publish in the call.
   * @return A Mono of {@link BulkPublishResponse} object.
   * @deprecated This method is now stable. Use {@link DaprClient#publishEvents(BulkPublishRequest)} instead.
   */
  @Deprecated
  <T> Mono<BulkPublishResponse<T>> publishEvents(BulkPublishRequest<T> request);

  /**
   * Publish multiple events to Dapr in a single request.
   *
   * @param pubsubName the pubsub name we will publish the event to.
   * @param topicName the topicName where the event will be published.
   * @param events the {@link List} of events to be published.
   * @param contentType the content type of the event. Use Mime based types.
   * @param <T> The type of the events to publish in the call.
   * @return the {@link BulkPublishResponse} containing publish status of each event.
   *     The "entryID" field in {@link BulkPublishEntry} in {@link BulkPublishResponseFailedEntry} will be
   *     generated based on the order of events in the {@link List}.
   * @deprecated This method is now stable.
   *     Use {@link DaprClient#publishEvents(String, String, String, List)} instead.
   */
  @Deprecated
  <T> Mono<BulkPublishResponse<T>> publishEvents(String pubsubName, String topicName, String contentType,
                                                 List<T> events);

  /**
   * Publish multiple events to Dapr in a single request.
   *
   * @param pubsubName the pubsub name we will publish the event to.
   * @param topicName the topicName where the event will be published.
   * @param events the varargs of events to be published.
   * @param contentType the content type of the event. Use Mime based types.
   * @param <T> The type of the events to publish in the call.
   * @return the {@link BulkPublishResponse} containing publish status of each event.
   *     The "entryID" field in {@link BulkPublishEntry} in {@link BulkPublishResponseFailedEntry} will be
   *     generated based on the order of events in the {@link List}.
   * @deprecated This method is now stable.
   *     Use {@link DaprClient#publishEvents(String, String, String, Object[])} instead.
   */
  @Deprecated
  <T> Mono<BulkPublishResponse<T>> publishEvents(String pubsubName, String topicName, String contentType,
                                                 T... events);

  /**
   * Publish multiple events to Dapr in a single request.
   *
   * @param pubsubName the pubsub name we will publish the event to.
   * @param topicName the topicName where the event will be published.
   * @param events the {@link List} of events to be published.
   * @param contentType the content type of the event. Use Mime based types.
   * @param requestMetadata the metadata to be set at the request level for the {@link BulkPublishRequest}.
   * @param <T> The type of the events to publish in the call.
   * @return the {@link BulkPublishResponse} containing publish status of each event.
   *     The "entryID" field in {@link BulkPublishEntry} in {@link BulkPublishResponseFailedEntry} will be
   *     generated based on the order of events in the {@link List}.
   * @deprecated This method is now stable.
   *     Use {@link DaprClient#publishEvents(String, String, String, Map, List)} instead.
   */
  @Deprecated
  <T> Mono<BulkPublishResponse<T>> publishEvents(String pubsubName, String topicName, String contentType,
                                                 Map<String,String> requestMetadata, List<T> events);

  /**
   * Publish multiple events to Dapr in a single request.
   *
   * @param pubsubName the pubsub name we will publish the event to.
   * @param topicName the topicName where the event will be published.
   * @param events the varargs of events to be published.
   * @param contentType the content type of the event. Use Mime based types.
   * @param requestMetadata the metadata to be set at the request level for the {@link BulkPublishRequest}.
   * @param <T> The type of the events to publish in the call.
   * @return the {@link BulkPublishResponse} containing publish status of each event.
   *     The "entryID" field in {@link BulkPublishEntry} in {@link BulkPublishResponseFailedEntry} will be
   *     generated based on the order of events in the {@link List}.
   * @deprecated This method is now stable.
   *     Use {@link DaprClient#publishEvents(String, String, String, Map, Object[])} instead.
   */
  @Deprecated
  <T> Mono<BulkPublishResponse<T>> publishEvents(String pubsubName, String topicName, String contentType,
                                                 Map<String,String> requestMetadata, T... events);


  /**
   * Tries to get a lock with an expiry.
   * @param storeName Name of the store
   * @param resourceId Lock key
   * @param lockOwner The identifier of lock owner
   * @param expiryInSeconds The time before expiry
   * @return Whether the lock is successful
   */
  Mono<Boolean> tryLock(String storeName, String resourceId, String lockOwner, Integer expiryInSeconds);

  /**
   * Tries to get a lock with an expiry.
   * @param request The request to lock
   * @return Whether the lock is successful
   */
  Mono<Boolean> tryLock(LockRequest request);

  /**
   * Unlocks a lock.
   * @param storeName Name of the store
   * @param resourceId Lock key
   * @param lockOwner The identifier of lock owner
   * @return Unlock result
   */
  Mono<UnlockResponseStatus> unlock(String storeName, String resourceId, String lockOwner);

  /**
   * Unlocks a lock.
   * @param request The request to unlock
   * @return Unlock result
   */
  Mono<UnlockResponseStatus> unlock(UnlockRequest request);

  /**
   * Subscribe to pubsub via streaming.
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param listener Callback methods to process events.
   * @param type Type for object deserialization.
   * @param <T> Type of object deserialization.
   * @return An active subscription.
   * @deprecated Use {@link #subscribeToTopic(String, String, TypeRef)} instead for a more reactive approach.
   */
  @Deprecated
  <T> Subscription subscribeToEvents(
      String pubsubName, String topic, SubscriptionListener<T> listener, TypeRef<T> type);

  /**
   * Subscribe to pubsub via streaming with a dead-letter topic.
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param deadLetterTopic Name of the dead-letter topic to forward failed messages to (null or empty to disable).
   * @param listener Callback methods to process events.
   * @param type Type for object deserialization.
   * @param <T> Type of object deserialization.
   * @return An active subscription.
   * @deprecated Use {@link #subscribeToTopic(String, String, String, TypeRef)} instead for a more reactive approach.
   */
  @Deprecated
  <T> Subscription subscribeToEvents(
      String pubsubName,
      String topic,
      String deadLetterTopic,
      SubscriptionListener<T> listener,
      TypeRef<T> type);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux.
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param type Type for object deserialization.
   * @param <T> Type of the event payload.
   * @return A Flux of deserialized event payloads.
   * @deprecated Use {@link #subscribeToTopic(String, String, TypeRef)} instead.
   */
  @Deprecated
  <T> Flux<T> subscribeToEvents(String pubsubName, String topic, TypeRef<T> type);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux with metadata support.
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param type Type for object deserialization.
   * @param metadata Subscription metadata (e.g., {"rawPayload": "true"}).
   * @param <T> Type of the event payload.
   * @return A Flux of deserialized event payloads.
   * @deprecated Use {@link #subscribeToTopic(String, String, TypeRef, Map)} instead.
   */
  @Deprecated
  <T> Flux<T> subscribeToEvents(String pubsubName, String topic, TypeRef<T> type, Map<String, String> metadata);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux.
   *
   * <p>The type parameter determines what is deserialized from the event data:
   * <ul>
   *   <li>Use {@code TypeRef.STRING} or similar for raw payload data</li>
   *   <li>Use {@code new TypeRef<CloudEvent<String>>(){}} to receive CloudEvent with metadata</li>
   * </ul>
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param type Type for object deserialization.
   * @return A Flux of deserialized event payloads.
   * @param <T> Type of the event payload.
   */
  <T> Flux<T> subscribeToTopic(String pubsubName, String topic, TypeRef<T> type);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux with metadata support.
   *
   * <p>If metadata is null or empty, this method delegates to {@link #subscribeToTopic(String, String, TypeRef)}.
   * Use metadata {@code {"rawPayload": "true"}} for raw payload subscriptions where Dapr
   * delivers messages without CloudEvent wrapping.
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param type Type for object deserialization.
   * @param metadata Subscription metadata (e.g., {"rawPayload": "true"}).
   * @return A Flux of deserialized event payloads.
   * @param <T> Type of the event payload.
   */
  <T> Flux<T> subscribeToTopic(String pubsubName, String topic, TypeRef<T> type, Map<String, String> metadata);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux with a dead-letter topic.
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param deadLetterTopic Name of the dead-letter topic to forward failed messages to (null or empty to disable).
   * @param type Type for object deserialization.
   * @return A Flux of deserialized event payloads.
   * @param <T> Type of the event payload.
   */
  <T> Flux<T> subscribeToTopic(String pubsubName, String topic, String deadLetterTopic, TypeRef<T> type);

  /**
   * Subscribe to pubsub events via streaming using Project Reactor Flux with metadata and dead-letter topic.
   *
   * @param pubsubName Name of the pubsub component.
   * @param topic Name of the topic to subscribe to.
   * @param deadLetterTopic Name of the dead-letter topic to forward failed messages to (null or empty to disable).
   * @param type Type for object deserialization.
   * @param metadata Subscription metadata (e.g., {"rawPayload": "true"}).
   * @return A Flux of deserialized event payloads.
   * @param <T> Type of the event payload.
   */
  <T> Flux<T> subscribeToTopic(
      String pubsubName,
      String topic,
      String deadLetterTopic,
      TypeRef<T> type,
      Map<String, String> metadata);

  /*
   * Converse with an LLM.
   *
   * @param conversationRequest request to be passed to the LLM.
   * @return {@link ConversationResponse}.
   */
  @Deprecated
  public Mono<ConversationResponse> converse(ConversationRequest conversationRequest);

  /*
   * Converse with an LLM using Alpha2 API.
   *
   * @param conversationRequestAlpha2 request to be passed to the LLM with Alpha2 features.
   * @return {@link ConversationResponseAlpha2}.
   */
  public Mono<ConversationResponseAlpha2> converseAlpha2(ConversationRequestAlpha2 conversationRequestAlpha2);

  /**
   * Encrypt data using the Dapr cryptography building block.
   * This method uses streaming to handle large payloads efficiently.
   *
   * @param request The encryption request containing component name, key information, and plaintext stream.
   * @return A Flux of encrypted byte arrays (ciphertext chunks).
   * @throws IllegalArgumentException if required parameters are missing.
   */
  Flux<byte[]> encrypt(EncryptRequestAlpha1 request);

  /**
   * Decrypt data using the Dapr cryptography building block.
   * This method uses streaming to handle large payloads efficiently.
   *
   * @param request The decryption request containing component name, optional key name, and ciphertext stream.
   * @return A Flux of decrypted byte arrays (plaintext chunks).
   * @throws IllegalArgumentException if required parameters are missing.
   */
  Flux<byte[]> decrypt(DecryptRequestAlpha1 request);

  /**
   * Deletes a file from a binary store component.
   *
   * <p>If the file does not exist, the Mono fails with the NOT_FOUND error code.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the binary store component.
   * @param fileName  Name of the file to delete.
   * @return An empty Mono that completes when the sidecar deletes the file.
   * @throws IllegalArgumentException if storeName or fileName is null or blank.
   */
  Mono<Void> deleteBinaryFile(String storeName, String fileName);

  /**
   * Reads a file from a binary store component as a stream of chunks.
   *
   * <p>The chunks arrive in file order. Cancel the subscription to stop the download.
   * If the file does not exist, the Flux fails with the NOT_FOUND error code.
   * A timeout set with dapr.api.timeoutMilliseconds applies to the whole download.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the binary store component.
   * @param fileName  Name of the file to read.
   * @return A Flux of file chunks.
   * @throws IllegalArgumentException if storeName or fileName is null or blank.
   */
  Flux<byte[]> getBinaryFile(String storeName, String fileName);

  /**
   * Reads a whole file from a binary store component into memory.
   *
   * <p>This method holds the whole file in memory. Use {@link #getBinaryFile(String, String)} for large files.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the binary store component.
   * @param fileName  Name of the file to read.
   * @return A Mono with the file content. An empty file gives an empty array.
   * @throws IllegalArgumentException if storeName or fileName is null or blank.
   */
  Mono<byte[]> getBinaryFileBytes(String storeName, String fileName);

  /**
   * Stores a file in a binary store component.
   *
   * <p>The SDK sends the content in chunks of at most 32 KiB. If overwrite is false and the file
   * exists, the call fails with the ALREADY_EXISTS error code. The SDK applies gRPC flow control,
   * requesting one payload at a time while the network is ready. The content Flux should honor
   * backpressure to avoid buffering data in the producer.
   * Each subscription to the returned Mono subscribes to the content Flux again. To retry, use a
   * content Flux that supports more than one subscription.
   * A timeout set with dapr.api.timeoutMilliseconds applies to the whole upload.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, file name, content, and overwrite flag.
   * @return An empty Mono that completes when the sidecar stores the file.
   * @throws IllegalArgumentException if the request, store name, file name, or content is missing.
   */
  Mono<Void> setBinaryFile(SetBinaryFileRequestAlpha1 request);

  /**
   * Stores a file in a binary store component from a byte array.
   *
   * <p>The SDK sends the content in chunks of at most 32 KiB.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the binary store component.
   * @param fileName  Name of the file to store.
   * @param content   File content.
   * @param overwrite true to replace an existing file, false to fail when the file exists.
   * @return An empty Mono that completes when the sidecar stores the file.
   * @throws IllegalArgumentException if storeName, fileName, or content is missing.
   */
  Mono<Void> setBinaryFile(String storeName, String fileName, byte[] content, boolean overwrite);

  /**
   * Creates a collection in a vector store component.
   *
   * <p>If the collection exists, the Mono fails with an error from the component.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, dimensions, metric and metadata.
   * @return An empty Mono that completes when the sidecar creates the collection.
   * @throws IllegalArgumentException if the request, store name or collection name is missing, or the
   *     dimensions are not positive.
   */
  Mono<Void> createVectorCollection(CreateVectorCollectionRequestAlpha1 request);

  /**
   * Gets a collection of a vector store component.
   *
   * <p>If the collection does not exist, the Mono fails with the NOT_FOUND error code.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName  Name of the vector store component.
   * @param collection Name of the collection.
   * @return A Mono with the collection's dimensions, metric, approximate record count and properties.
   * @throws IllegalArgumentException if storeName or collection is null or blank.
   */
  Mono<GetVectorCollectionResponseAlpha1> getVectorCollection(String storeName, String collection);

  /**
   * Gets a collection of a vector store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName  Name of the vector store component.
   * @param collection Name of the collection.
   * @param metadata   Metadata passed to the component. Can be null.
   * @return A Mono with the collection's dimensions, metric, approximate record count and properties.
   * @throws IllegalArgumentException if storeName or collection is null or blank.
   */
  Mono<GetVectorCollectionResponseAlpha1> getVectorCollection(
      String storeName, String collection, Map<String, String> metadata);

  /**
   * Lists the collections of a vector store component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the vector store component.
   * @return A Mono with the collection names.
   * @throws IllegalArgumentException if storeName is null or blank.
   */
  Mono<List<String>> listVectorCollections(String storeName);

  /**
   * Lists the collections of a vector store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the vector store component.
   * @param metadata  Metadata passed to the component. Can be null.
   * @return A Mono with the collection names.
   * @throws IllegalArgumentException if storeName is null or blank.
   */
  Mono<List<String>> listVectorCollections(String storeName, Map<String, String> metadata);

  /**
   * Deletes a collection and all its records from a vector store component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName  Name of the vector store component.
   * @param collection Name of the collection.
   * @return An empty Mono that completes when the sidecar deletes the collection.
   * @throws IllegalArgumentException if storeName or collection is null or blank.
   */
  Mono<Void> deleteVectorCollection(String storeName, String collection);

  /**
   * Deletes a collection and all its records from a vector store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName  Name of the vector store component.
   * @param collection Name of the collection.
   * @param metadata   Metadata passed to the component. Can be null.
   * @return An empty Mono that completes when the sidecar deletes the collection.
   * @throws IllegalArgumentException if storeName or collection is null or blank.
   */
  Mono<Void> deleteVectorCollection(String storeName, String collection, Map<String, String> metadata);

  /**
   * Inserts or replaces records in a vector collection, by record ID.
   *
   * <p>Without indexing options, the call returns once the store accepts the write, and the records may not be
   * searchable yet. Records the store rejects are listed in the response; the call itself still succeeds.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, records, metadata and indexing options.
   * @return A Mono with the acknowledgement and the records that failed.
   * @throws IllegalArgumentException if the request, store name, collection name or records are missing, a record
   *     has no ID or vector or has metadata of an unsupported type, or the indexing options are not valid.
   */
  Mono<UpsertVectorsResponseAlpha1> upsertVectors(UpsertVectorsRequestAlpha1 request);

  /**
   * Reads records from a vector collection by ID.
   *
   * <p>The records come back in request order. IDs that do not exist are left out.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, IDs, include-values flag and metadata.
   * @return A Mono with the records that exist.
   * @throws IllegalArgumentException if the request, store name, collection name or IDs are missing, or an ID is
   *     blank.
   */
  Mono<List<VectorRecord>> getVectors(GetVectorsRequestAlpha1 request);

  /**
   * Deletes records from a vector collection by ID.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, IDs, metadata and indexing options.
   * @return A Mono with the acknowledgement.
   * @throws IllegalArgumentException if the request, store name, collection name or IDs are missing, an ID is
   *     blank, or the indexing options are not valid.
   */
  Mono<IndexAck> deleteVectors(DeleteVectorsRequestAlpha1 request);

  /**
   * Finds the records in a vector collection that are closest to a vector or to a stored record.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, query and metadata.
   * @return A Mono with the matches, in the order the store returned them, and the metric that scored them.
   * @throws IllegalArgumentException if the request, store name, collection name or query is missing, or the query
   *     is not valid.
   */
  Mono<QueryVectorsResponseAlpha1> queryVectors(QueryVectorsRequestAlpha1 request);

  /**
   * Runs several queries against one vector collection in one call.
   *
   * <p>Each query succeeds or fails on its own: the results come back in query order, each with its matches or
   * its error. The Mono fails only if the whole call fails.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, collection name, queries and metadata.
   * @return A Mono with one result per query, in query order.
   * @throws IllegalArgumentException if the request, store name, collection name or queries are missing, or a
   *     query is not valid.
   */
  Mono<List<BatchQueryVectorsResultAlpha1>> batchQueryVectors(BatchQueryVectorsRequestAlpha1 request);

  /**
   * Creates an index in a search store component.
   *
   * <p>If the index exists, the Mono fails with the ALREADY_EXISTS error code.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @return An empty Mono that completes when the sidecar creates the index.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<Void> createSearchIndex(String storeName, String index);

  /**
   * Creates an index in a search store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @param metadata  Metadata passed to the component, such as index settings. Can be null.
   * @return An empty Mono that completes when the sidecar creates the index.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<Void> createSearchIndex(String storeName, String index, Map<String, String> metadata);

  /**
   * Gets an index of a search store component.
   *
   * <p>If the index does not exist, the Mono fails with the NOT_FOUND error code.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @return A Mono with the index's approximate document count and properties.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<GetSearchIndexResponseAlpha1> getSearchIndex(String storeName, String index);

  /**
   * Gets an index of a search store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @param metadata  Metadata passed to the component. Can be null.
   * @return A Mono with the index's approximate document count and properties.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<GetSearchIndexResponseAlpha1> getSearchIndex(String storeName, String index, Map<String, String> metadata);

  /**
   * Lists the indexes of a search store component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @return A Mono with the index names.
   * @throws IllegalArgumentException if storeName is null or blank.
   */
  Mono<List<String>> listSearchIndexes(String storeName);

  /**
   * Lists the indexes of a search store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param metadata  Metadata passed to the component. Can be null.
   * @return A Mono with the index names.
   * @throws IllegalArgumentException if storeName is null or blank.
   */
  Mono<List<String>> listSearchIndexes(String storeName, Map<String, String> metadata);

  /**
   * Deletes an index and all its documents from a search store component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @return An empty Mono that completes when the sidecar deletes the index.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<Void> deleteSearchIndex(String storeName, String index);

  /**
   * Deletes an index and all its documents from a search store component, passing metadata to the component.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param storeName Name of the search store component.
   * @param index     Name of the index.
   * @param metadata  Metadata passed to the component. Can be null.
   * @return An empty Mono that completes when the sidecar deletes the index.
   * @throws IllegalArgumentException if storeName or index is null or blank.
   */
  Mono<Void> deleteSearchIndex(String storeName, String index, Map<String, String> metadata);

  /**
   * Inserts or replaces documents in a search index, by document ID.
   *
   * <p>Without indexing options, the call returns once the store accepts the write, and the documents may not be
   * searchable yet. Documents the store rejects, including content that is not a JSON object, are listed in the
   * response; the call itself still succeeds.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, index name, documents, metadata and indexing options.
   * @return A Mono with the acknowledgement and the documents that failed.
   * @throws IllegalArgumentException if the request, store name, index name or documents are missing, a document
   *     has no ID or content, or the indexing options are not valid.
   */
  Mono<IndexSearchDocumentsResponseAlpha1> indexSearchDocuments(IndexSearchDocumentsRequestAlpha1 request);

  /**
   * Reads documents from a search index by ID.
   *
   * <p>The documents come back in request order. IDs that do not exist are left out.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, index name, IDs, include-content flag and metadata.
   * @return A Mono with the documents that exist.
   * @throws IllegalArgumentException if the request, store name, index name or IDs are missing, or an ID is blank.
   */
  Mono<List<SearchDocument>> getSearchDocuments(GetSearchDocumentsRequestAlpha1 request);

  /**
   * Deletes documents from a search index by ID. IDs that do not exist are not an error.
   *
   * <p>This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, index name, IDs, metadata and indexing options.
   * @return A Mono with the acknowledgement.
   * @throws IllegalArgumentException if the request, store name, index name or IDs are missing, an ID is blank, or
   *     the indexing options are not valid.
   */
  Mono<IndexAck> deleteSearchDocuments(DeleteSearchDocumentsRequestAlpha1 request);

  /**
   * Searches an index.
   *
   * <p>To read the next page, send the same query with the continuation token from the response.
   * This is an alpha API. Its name and behavior can change in a later release.
   *
   * @param request The request with the store name, index name, query and metadata.
   * @return A Mono with one page of hits, the total if the store reports one, and the token of the next page.
   * @throws IllegalArgumentException if the request, store name or index name is missing, or the query is not valid.
   */
  Mono<SearchResponseAlpha1> search(SearchRequestAlpha1 request);
}
