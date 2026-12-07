/*
 * Copyright 2021 The Dapr Authors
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


import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import io.dapr.client.domain.AssistantMessage;
import io.dapr.client.domain.BulkPublishEntry;
import io.dapr.client.domain.BulkPublishRequest;
import io.dapr.client.domain.BulkPublishResponse;
import io.dapr.client.domain.CloudEvent;
import io.dapr.client.domain.ConversationInput;
import io.dapr.client.domain.ConversationInputAlpha2;
import io.dapr.client.domain.ConversationMessage;
import io.dapr.client.domain.ConversationMessageContent;
import io.dapr.client.domain.ConversationRequest;
import io.dapr.client.domain.ConversationRequestAlpha2;
import io.dapr.client.domain.ConversationResponse;
import io.dapr.client.domain.ConversationResponseAlpha2;
import io.dapr.client.domain.ConversationResultAlpha2;
import io.dapr.client.domain.ConversationResultChoices;
import io.dapr.client.domain.ConversationToolCalls;
import io.dapr.client.domain.ConversationToolCallsOfFunction;
import io.dapr.client.domain.ConversationTools;
import io.dapr.client.domain.ConversationToolsFunction;
import io.dapr.client.domain.DecryptRequestAlpha1;
import io.dapr.client.domain.DeveloperMessage;
import io.dapr.client.domain.EncryptRequestAlpha1;
import io.dapr.client.domain.QueryStateItem;
import io.dapr.client.domain.QueryStateRequest;
import io.dapr.client.domain.QueryStateResponse;
import io.dapr.client.domain.SetBinaryFileRequestAlpha1;
import io.dapr.client.domain.SystemMessage;
import io.dapr.client.domain.ToolMessage;
import io.dapr.client.domain.UnlockResponseStatus;
import io.dapr.client.domain.UserMessage;
import io.dapr.client.domain.query.Query;
import io.dapr.exceptions.DaprException;
import io.dapr.serializer.DaprObjectSerializer;
import io.dapr.serializer.DefaultObjectSerializer;
import io.dapr.utils.TypeRef;
import io.dapr.v1.CommonProtos;
import io.dapr.v1.DaprAiProtos;
import io.dapr.v1.DaprAppCallbackProtos;
import io.dapr.v1.DaprBinaryStoreProtos;
import io.dapr.v1.DaprCryptoProtos;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprLockProtos;
import io.dapr.v1.DaprPubsubProtos;
import io.dapr.v1.DaprStateProtos;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.dapr.utils.TestUtils.assertThrowsDaprException;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

public class DaprPreviewClientGrpcTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String QUERY_STORE_NAME = "testQueryStore";

  private static final String PUBSUB_NAME = "testPubsub";

  private static final String TOPIC_NAME = "testTopic";

  private static final String LOCK_STORE_NAME = "MyLockStore";

  private GrpcChannelFacade channel;
  private DaprGrpc.DaprStub daprStub;
  private DaprHttp daprHttp;
  private DaprPreviewClient previewClient;

  @BeforeEach
  public void setup() throws IOException {
    channel = mock(GrpcChannelFacade.class);
    daprStub = mock(DaprGrpc.DaprStub.class);
    daprHttp = mock(DaprHttp.class);
    when(daprStub.withInterceptors(any())).thenReturn(daprStub);
    previewClient = new DaprClientImpl(
            channel, daprStub, daprHttp, new DefaultObjectSerializer(), new DefaultObjectSerializer());
    doNothing().when(channel).close();
  }

  @AfterEach
  public void tearDown() throws Exception {
    previewClient.close();
    verify(channel).close();
    verifyNoMoreInteractions(channel);
  }

  @Test
  public void publishEventsExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw newStatusRuntimeException("INVALID_ARGUMENT", "bad bad argument");
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    assertThrowsDaprException(
            StatusRuntimeException.class,
            "INVALID_ARGUMENT",
            "INVALID_ARGUMENT: bad bad argument",
            () -> previewClient.publishEvents(new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
                    Collections.EMPTY_LIST)).block());
  }

  @Test
  public void publishEventsCallbackExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onError(newStatusRuntimeException("INVALID_ARGUMENT", "bad bad argument"));
      return null;
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    assertThrowsDaprException(
            ExecutionException.class,
            "INVALID_ARGUMENT",
            "INVALID_ARGUMENT: bad bad argument",
            () -> previewClient.publishEvents(new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
                    Collections.EMPTY_LIST)).block());
  }

  @Test
  public void publishEventsContentTypeMismatchException() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onNext(DaprPubsubProtos.BulkPublishResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());


    BulkPublishEntry<String> entry = new BulkPublishEntry<>("1", "testEntry"
            , "application/octet-stream", null);
    BulkPublishRequest<String> wrongReq = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));

    assertThrows(IllegalArgumentException.class, () -> previewClient.publishEvents(wrongReq).block());
  }

  @Test
  public void publishEventsSerializeException() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    previewClient = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, new DefaultObjectSerializer());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onNext(DaprPubsubProtos.BulkPublishResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());
    BulkPublishEntry<Map<String, String>> entry = new BulkPublishEntry<>("1", new HashMap<>(),
            "application/json", null);
    BulkPublishRequest<Map<String, String>> req = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));
    when(mockSerializer.serialize(any())).thenThrow(IOException.class);
    Mono<BulkPublishResponse<Map<String, String>>> result = previewClient.publishEvents(req);

    assertThrowsDaprException(
            IOException.class,
            "UNKNOWN",
            "UNKNOWN: ",
            () -> result.block());
  }

  @Test
  public void publishEventsTest() {
    doAnswer((Answer<BulkPublishResponse>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      DaprPubsubProtos.BulkPublishResponse.Builder builder = DaprPubsubProtos.BulkPublishResponse.newBuilder();
      observer.onNext(builder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    BulkPublishEntry<String> entry = new BulkPublishEntry<>("1", "test",
            "text/plain", null);
    BulkPublishRequest<String> req = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));
    Mono<BulkPublishResponse<String>> result = previewClient.publishEvents(req);
    BulkPublishResponse res = result.block();
    Assertions.assertNotNull(res);
    assertEquals( 0, res.getFailedEntries().size(), "expected no entry in failed entries list");
  }

  @Test
  public void publishEventsWithoutMetaTest() {
    doAnswer((Answer<BulkPublishResponse>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      DaprPubsubProtos.BulkPublishResponse.Builder builder = DaprPubsubProtos.BulkPublishResponse.newBuilder();
      observer.onNext(builder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    Mono<BulkPublishResponse<String>> result = previewClient.publishEvents(PUBSUB_NAME, TOPIC_NAME,
            "text/plain", Collections.singletonList("test"));
    BulkPublishResponse<String> res = result.block();
    Assertions.assertNotNull(res);
    assertEquals( 0, res.getFailedEntries().size(), "expected no entries in failed entries list");
  }

  @Test
  public void publishEventsWithRequestMetaTest() {
    doAnswer((Answer<BulkPublishResponse>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      DaprPubsubProtos.BulkPublishResponse.Builder builder = DaprPubsubProtos.BulkPublishResponse.newBuilder();
      observer.onNext(builder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    Mono<BulkPublishResponse<String>> result = previewClient.publishEvents(PUBSUB_NAME, TOPIC_NAME,
            "text/plain", new HashMap<String, String>(){{
              put("ttlInSeconds", "123");
            }}, Collections.singletonList("test"));
    BulkPublishResponse<String> res = result.block();
    Assertions.assertNotNull(res);
    assertEquals( 0, res.getFailedEntries().size(), "expected no entry in failed entries list");
  }

  @Test
  public void publishEventsObjectTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onNext(DaprPubsubProtos.BulkPublishResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(ArgumentMatchers.argThat(bulkPublishRequest -> {
      DaprPubsubProtos.BulkPublishRequestEntry entry = bulkPublishRequest.getEntries(0);
      if (!"application/json".equals(bulkPublishRequest.getEntries(0).getContentType())) {
        return false;
      }

      if (!"{\"id\":1,\"value\":\"Event\"}".equals(new String(entry.getEvent().toByteArray())) &&
              !"{\"value\":\"Event\",\"id\":1}".equals(new String(entry.getEvent().toByteArray()))) {
        return false;
      }
      return true;
    }), any());


    DaprClientGrpcTest.MyObject event = new DaprClientGrpcTest.MyObject(1, "Event");
    BulkPublishEntry<DaprClientGrpcTest.MyObject> entry = new BulkPublishEntry<>("1", event,
            "application/json", null);
    BulkPublishRequest<DaprClientGrpcTest.MyObject> req = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));
    BulkPublishResponse<DaprClientGrpcTest.MyObject> result = previewClient.publishEvents(req).block();
    Assertions.assertNotNull(result);
    Assertions.assertEquals(0, result.getFailedEntries().size(), "expected no entries to be failed");
  }

  @Test
  public void publishEventsContentTypeOverrideTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onNext(DaprPubsubProtos.BulkPublishResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEvent(ArgumentMatchers.argThat(bulkPublishRequest -> {
      DaprPubsubProtos.BulkPublishRequestEntry entry = bulkPublishRequest.getEntries(0);
      if (!"application/json".equals(entry.getContentType())) {
        return false;
      }

      if (!"\"hello\"".equals(new String(entry.getEvent().toByteArray()))) {
        return false;
      }
      return true;
    }), any());

    BulkPublishEntry<String> entry = new BulkPublishEntry<>("1", "hello",
            "", null);
    BulkPublishRequest<String> req = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));
    BulkPublishResponse<String> result = previewClient.publishEvents(req).block();
    Assertions.assertNotNull(result);
    Assertions.assertEquals( 0, result.getFailedEntries().size(), "expected no entries to be failed");
  }

  @Test
  public void publishEventsFallbackToAlphaOnUnimplemented() {
    doAnswer((Answer<Void>) invocation -> {
      throw newStatusRuntimeException("UNIMPLEMENTED", "bulkPublishEvent not supported");
    }).when(daprStub).bulkPublishEvent(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprPubsubProtos.BulkPublishResponse> observer =
          (StreamObserver<DaprPubsubProtos.BulkPublishResponse>) invocation.getArguments()[1];
      observer.onNext(DaprPubsubProtos.BulkPublishResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).bulkPublishEventAlpha1(any(DaprPubsubProtos.BulkPublishRequest.class), any());

    BulkPublishEntry<String> entry = new BulkPublishEntry<>("1", "test", "text/plain", null);
    BulkPublishRequest<String> req = new BulkPublishRequest<>(PUBSUB_NAME, TOPIC_NAME,
            Collections.singletonList(entry));
    BulkPublishResponse<String> result = previewClient.publishEvents(req).block();
    
    Assertions.assertNotNull(result);
    assertEquals(0, result.getFailedEntries().size(), "expected no entries to be failed");
  }

  @Test
  public void queryStateExceptionsTest() {
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState("", "query", String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState("storeName", "", String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState("storeName", (Query) null, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState("storeName", (String) null, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState(new QueryStateRequest("storeName"), String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.queryState(null, String.class).block();
    });
  }

  @Test
  public void queryState() throws JsonProcessingException {
    List<QueryStateItem<?>> resp = new ArrayList<>();
    resp.add(new QueryStateItem<Object>("1", (Object)"testData", "6f54ad94-dfb9-46f0-a371-e42d550adb7d"));
    DaprStateProtos.QueryStateResponse responseEnvelope = buildQueryStateResponse(resp, "");
    doAnswer(invocation -> {
      DaprStateProtos.QueryStateRequest req = (DaprStateProtos.QueryStateRequest) invocation.getArgument(0);
      assertEquals(QUERY_STORE_NAME, req.getStoreName());
      assertEquals("query", req.getQuery());
      assertEquals(0, req.getMetadataCount());

      StreamObserver<DaprStateProtos.QueryStateResponse> observer = (StreamObserver<DaprStateProtos.QueryStateResponse>)
              invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).queryStateAlpha1(any(DaprStateProtos.QueryStateRequest.class), any());

    QueryStateResponse<String> response = previewClient.queryState(QUERY_STORE_NAME, "query", String.class).block();
    assertNotNull(response);
    assertEquals(1, response.getResults().size(), "result size must be 1");
    assertEquals("1", response.getResults().get(0).getKey(), "result must be same");
    assertEquals("testData", response.getResults().get(0).getValue(), "result must be same");
    assertEquals("6f54ad94-dfb9-46f0-a371-e42d550adb7d", response.getResults().get(0).getEtag(), "result must be same");
  }

  @Test
  public void queryStateMetadataError() throws JsonProcessingException {
    List<QueryStateItem<?>> resp = new ArrayList<>();
    resp.add(new QueryStateItem<Object>("1", null, "error data"));
    DaprStateProtos.QueryStateResponse responseEnvelope = buildQueryStateResponse(resp, "");
    doAnswer(invocation -> {
      DaprStateProtos.QueryStateRequest req = (DaprStateProtos.QueryStateRequest) invocation.getArgument(0);
      assertEquals(QUERY_STORE_NAME, req.getStoreName());
      assertEquals("query", req.getQuery());
      assertEquals(1, req.getMetadataCount());
      assertEquals(1, req.getMetadataCount());

      StreamObserver<DaprStateProtos.QueryStateResponse> observer = (StreamObserver<DaprStateProtos.QueryStateResponse>)
              invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).queryStateAlpha1(any(DaprStateProtos.QueryStateRequest.class), any());

    QueryStateResponse<String> response = previewClient.queryState(QUERY_STORE_NAME, "query",
            new HashMap<String, String>(){{ put("key", "error"); }}, String.class).block();
    assertNotNull(response);
    assertEquals(1, response.getResults().size(), "result size must be 1");
    assertEquals( "1", response.getResults().get(0).getKey(), "result must be same");
    assertEquals( "error data", response.getResults().get(0).getError(), "result must be same");
  }

  @Test
  public void tryLock() {

    DaprLockProtos.TryLockResponse.Builder builder = DaprLockProtos.TryLockResponse.newBuilder()
            .setSuccess(true);

    DaprLockProtos.TryLockResponse response = builder.build();

    doAnswer((Answer<Void>) invocation -> {
      DaprLockProtos.TryLockRequest req = invocation.getArgument(0);
      assertEquals(LOCK_STORE_NAME, req.getStoreName());
      assertEquals("1", req.getResourceId());
      assertEquals("owner", req.getLockOwner());
      assertEquals(10, req.getExpiryInSeconds());

      StreamObserver<DaprLockProtos.TryLockResponse> observer =
          (StreamObserver<DaprLockProtos.TryLockResponse>) invocation.getArguments()[1];
      observer.onNext(response);
      observer.onCompleted();
      return null;
    }).when(daprStub).tryLockAlpha1(any(DaprLockProtos.TryLockRequest.class), any());

    Boolean result = previewClient.tryLock("MyLockStore", "1", "owner", 10).block();
    assertEquals(Boolean.TRUE, result);
  }

  @Test
  public void unLock() {

    DaprLockProtos.UnlockResponse.Builder builder = DaprLockProtos.UnlockResponse.newBuilder()
        .setStatus(DaprLockProtos.UnlockResponse.Status.SUCCESS);

    DaprLockProtos.UnlockResponse response = builder.build();

    doAnswer((Answer<Void>) invocation -> {
      DaprLockProtos.UnlockRequest req = invocation.getArgument(0);
      assertEquals(LOCK_STORE_NAME, req.getStoreName());
      assertEquals("1", req.getResourceId());
      assertEquals("owner", req.getLockOwner());

      StreamObserver<DaprLockProtos.UnlockResponse> observer =
          (StreamObserver<DaprLockProtos.UnlockResponse>) invocation.getArguments()[1];
      observer.onNext(response);
      observer.onCompleted();
      return null;
    }).when(daprStub).unlockAlpha1(any(DaprLockProtos.UnlockRequest.class), any());

    UnlockResponseStatus result = previewClient.unlock("MyLockStore", "1", "owner").block();
    assertEquals(UnlockResponseStatus.SUCCESS, result);
  }

  @Test
  public void subscribeEventTest() throws Exception {
    var numEvents = 100;
    var numErrors = 3;
    var numDrops = 2;

    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var data = "my message";

    var started = new Semaphore(0);

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];
      var emitterThread = new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());
        for (int i = 0; i < numEvents; i++) {
          observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                          .setId(Integer.toString(i))
                          .setPubsubName(pubsubName)
                          .setTopic(topicName)
                          .setData(ByteString.copyFromUtf8("\"" + data + "\""))
                          .setDataContentType("application/json")
                          .build())
                  .build());
        }

        for (int i = 0; i < numDrops; i++) {
          // Bad messages
          observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                          .setId(UUID.randomUUID().toString())
                          .setPubsubName("bad pubsub")
                          .setTopic("bad topic")
                          .setData(ByteString.copyFromUtf8("\"\""))
                          .setDataContentType("application/json")
                          .build())
                  .build());
        }
        observer.onCompleted();
      });
      emitterThread.start();
      return new StreamObserver<>() {

        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 subscribeTopicEventsRequestAlpha1) {
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onCompleted() {
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    final Set<String> success = Collections.synchronizedSet(new HashSet<>());
    final Set<String> errors = Collections.synchronizedSet(new HashSet<>());
    final AtomicInteger dropCounter = new AtomicInteger();
    final Semaphore gotAll = new Semaphore(0);

    final AtomicInteger errorsToBeEmitted = new AtomicInteger(numErrors);

    var subscription = previewClient.subscribeToEvents(
            "pubsubname",
            "topic",
            new SubscriptionListener<>() {
              @Override
              public Mono<Status> onEvent(CloudEvent<String> event) {
                if (event.getPubsubName().equals(pubsubName) &&
                        event.getTopic().equals(topicName) &&
                        event.getData().equals(data)) {

                  // Simulate an error
                  if ((success.size() == 4 /* some random entry */) && errorsToBeEmitted.decrementAndGet() >= 0) {
                    throw new RuntimeException("simulated exception on event " + event.getId());
                  }

                  success.add(event.getId());
                  if (success.size() >= numEvents) {
                    gotAll.release();
                  }
                  return Mono.just(Status.SUCCESS);
                }

                dropCounter.incrementAndGet();
                return Mono.just(Status.DROP);
              }

              @Override
              public void onError(RuntimeException exception) {
                errors.add(exception.getMessage());
              }

            },
            TypeRef.STRING);

    gotAll.acquire();
    subscription.close();

    assertEquals(numEvents, success.size());
    assertEquals(numDrops, dropCounter.get());
    assertEquals(numErrors, errors.size());
  }

  @Test
  public void subscribeEventFluxTest() throws Exception {
    var numEvents = 100;
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var data = "my message";
    var started = new Semaphore(0);

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      var emitterThread = new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }

        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());

        for (int i = 0; i < numEvents; i++) {
          DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1 reponse =
              DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                      .setId(Integer.toString(i))
                      .setPubsubName(pubsubName)
                      .setTopic(topicName)
                      .setData(ByteString.copyFromUtf8("\"" + data + "\""))
                      .setDataContentType("application/json")
                      .build())
                  .build();
          observer.onNext(reponse);
        }

        observer.onCompleted();
      });

      emitterThread.start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 subscribeTopicEventsRequestAlpha1) {
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
          // No-op
        }

        @Override
        public void onCompleted() {
          // No-op
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    final AtomicInteger eventCount = new AtomicInteger(0);
    final Semaphore gotAll = new Semaphore(0);

    // subscribeToTopic returns Flux<T> directly (raw data)
    var disposable = previewClient.subscribeToTopic(pubsubName, topicName, TypeRef.STRING)
            .doOnNext(rawData -> {
              // rawData is String directly, not CloudEvent
              assertEquals(data, rawData);
              assertTrue(rawData instanceof String);

              int count = eventCount.incrementAndGet();

              if (count >= numEvents) {
                gotAll.release();
              }
            })
            .subscribe();

    gotAll.acquire();
    disposable.dispose();

    assertEquals(numEvents, eventCount.get());
  }

  @Test
  public void subscribeEventsWithMetadataTest() throws Exception {
    var numEvents = 10;
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var data = "my message";
    var started = new Semaphore(0);
    var capturedMetadata = new AtomicReference<java.util.Map<String, String>>();

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      var emitterThread = new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }

        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());

        for (int i = 0; i < numEvents; i++) {
          DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1 response =
              DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                      .setId(Integer.toString(i))
                      .setPubsubName(pubsubName)
                      .setTopic(topicName)
                      .setData(ByteString.copyFromUtf8("\"" + data + "\""))
                      .setDataContentType("application/json")
                      .build())
                  .build();
          observer.onNext(response);
        }

        observer.onCompleted();
      });

      emitterThread.start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          // Capture metadata from initial request
          if (request.hasInitialRequest()) {
            capturedMetadata.set(request.getInitialRequest().getMetadataMap());
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
          // No-op
        }

        @Override
        public void onCompleted() {
          // No-op
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    final AtomicInteger eventCount = new AtomicInteger(0);
    final Semaphore gotAll = new Semaphore(0);
    Map<String, String> metadata = Map.of("rawPayload", "true");

    // Use subscribeToTopic with rawPayload metadata
    var disposable = previewClient.subscribeToTopic(pubsubName, topicName, TypeRef.STRING, metadata)
            .doOnNext(rawData -> {
              assertEquals(data, rawData);
              assertTrue(rawData instanceof String);

              int count = eventCount.incrementAndGet();

              if (count >= numEvents) {
                gotAll.release();
              }
            })
            .subscribe();

    gotAll.acquire();
    disposable.dispose();

    assertEquals(numEvents, eventCount.get());

    // Verify metadata was passed to gRPC request
    assertNotNull(capturedMetadata.get());
    assertEquals("true", capturedMetadata.get().get("rawPayload"));
  }

  @SuppressWarnings("deprecation")
  @Test
  public void deprecatedSubscribeToEventsFluxTest() throws Exception {
    var numEvents = 10;
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var data = "my message";
    var started = new Semaphore(0);

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      var emitterThread = new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }

        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());

        for (int i = 0; i < numEvents; i++) {
          DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1 response =
              DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                      .setId(Integer.toString(i))
                      .setPubsubName(pubsubName)
                      .setTopic(topicName)
                      .setData(ByteString.copyFromUtf8("\"" + data + "\""))
                      .setDataContentType("application/json")
                      .build())
                  .build();
          observer.onNext(response);
        }

        observer.onCompleted();
      });

      emitterThread.start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 subscribeTopicEventsRequestAlpha1) {
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
          // No-op
        }

        @Override
        public void onCompleted() {
          // No-op
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    final AtomicInteger eventCount = new AtomicInteger(0);
    final Semaphore gotAll = new Semaphore(0);

    // Test deprecated subscribeToEvents method (delegates to subscribeToTopic)
    var disposable = previewClient.subscribeToEvents(pubsubName, topicName, TypeRef.STRING)
            .doOnNext(rawData -> {
              assertEquals(data, rawData);
              assertTrue(rawData instanceof String);

              int count = eventCount.incrementAndGet();

              if (count >= numEvents) {
                gotAll.release();
              }
            })
            .subscribe();

    gotAll.acquire();
    disposable.dispose();

    assertEquals(numEvents, eventCount.get());
  }

  @SuppressWarnings("deprecation")
  @Test
  public void deprecatedSubscribeToEventsWithMetadataTest() throws Exception {
    var numEvents = 10;
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var data = "my message";
    var started = new Semaphore(0);
    var capturedMetadata = new AtomicReference<java.util.Map<String, String>>();

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      var emitterThread = new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }

        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());

        for (int i = 0; i < numEvents; i++) {
          DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1 response =
              DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.newBuilder()
                  .setEventMessage(DaprAppCallbackProtos.TopicEventRequest.newBuilder()
                      .setId(Integer.toString(i))
                      .setPubsubName(pubsubName)
                      .setTopic(topicName)
                      .setData(ByteString.copyFromUtf8("\"" + data + "\""))
                      .setDataContentType("application/json")
                      .build())
                  .build();
          observer.onNext(response);
        }

        observer.onCompleted();
      });

      emitterThread.start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          if (request.hasInitialRequest()) {
            capturedMetadata.set(request.getInitialRequest().getMetadataMap());
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
          // No-op
        }

        @Override
        public void onCompleted() {
          // No-op
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    final AtomicInteger eventCount = new AtomicInteger(0);
    final Semaphore gotAll = new Semaphore(0);
    Map<String, String> metadata = Map.of("rawPayload", "true");

    // Test deprecated subscribeToEvents method with metadata (delegates to subscribeToTopic)
    var disposable = previewClient.subscribeToEvents(pubsubName, topicName, TypeRef.STRING, metadata)
            .doOnNext(rawData -> {
              assertEquals(data, rawData);
              assertTrue(rawData instanceof String);

              int count = eventCount.incrementAndGet();

              if (count >= numEvents) {
                gotAll.release();
              }
            })
            .subscribe();

    gotAll.acquire();
    disposable.dispose();

    assertEquals(numEvents, eventCount.get());

    // Verify metadata was passed to gRPC request
    assertNotNull(capturedMetadata.get());
    assertEquals("true", capturedMetadata.get().get("rawPayload"));
  }

  @Test
  public void subscribeToEventsWithDeadLetterTopicTest() throws Exception {
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var deadLetterTopic = "topicName-DLQ";
    var started = new Semaphore(0);
    var capturedInitial = new AtomicReference<DaprPubsubProtos.SubscribeTopicEventsRequestInitialAlpha1>();
    var gotInitial = new Semaphore(0);

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());
        observer.onCompleted();
      }).start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          if (request.hasInitialRequest()) {
            capturedInitial.set(request.getInitialRequest());
            gotInitial.release();
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onCompleted() {
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    var subscription = previewClient.subscribeToEvents(
        pubsubName,
        topicName,
        deadLetterTopic,
        new SubscriptionListener<String>() {
          @Override
          public Mono<Status> onEvent(CloudEvent<String> event) {
            return Mono.just(Status.SUCCESS);
          }

          @Override
          public void onError(RuntimeException exception) {
          }
        },
        TypeRef.STRING);

    gotInitial.acquire();
    subscription.close();

    assertNotNull(capturedInitial.get());
    assertEquals(pubsubName, capturedInitial.get().getPubsubName());
    assertEquals(topicName, capturedInitial.get().getTopic());
    assertTrue(capturedInitial.get().hasDeadLetterTopic());
    assertEquals(deadLetterTopic, capturedInitial.get().getDeadLetterTopic());
  }

  @Test
  public void subscribeToEventsWithoutDeadLetterTopicDoesNotSetFieldTest() throws Exception {
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var started = new Semaphore(0);
    var capturedInitial = new AtomicReference<DaprPubsubProtos.SubscribeTopicEventsRequestInitialAlpha1>();
    var gotInitial = new Semaphore(0);

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());
        observer.onCompleted();
      }).start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          if (request.hasInitialRequest()) {
            capturedInitial.set(request.getInitialRequest());
            gotInitial.release();
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onCompleted() {
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    var subscription = previewClient.subscribeToEvents(
        pubsubName,
        topicName,
        new SubscriptionListener<String>() {
          @Override
          public Mono<Status> onEvent(CloudEvent<String> event) {
            return Mono.just(Status.SUCCESS);
          }

          @Override
          public void onError(RuntimeException exception) {
          }
        },
        TypeRef.STRING);

    gotInitial.acquire();
    subscription.close();

    assertNotNull(capturedInitial.get());
    assertFalse(capturedInitial.get().hasDeadLetterTopic());
  }

  @Test
  public void subscribeToTopicWithDeadLetterTopicTest() throws Exception {
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var deadLetterTopic = "topicName-DLQ";
    var started = new Semaphore(0);
    var capturedInitial = new AtomicReference<DaprPubsubProtos.SubscribeTopicEventsRequestInitialAlpha1>();

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());
        observer.onCompleted();
      }).start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          if (request.hasInitialRequest()) {
            capturedInitial.set(request.getInitialRequest());
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onCompleted() {
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    var disposable = previewClient.subscribeToTopic(pubsubName, topicName, deadLetterTopic, TypeRef.STRING)
        .subscribe();

    // Wait briefly for the initial request to be captured, then dispose.
    for (int i = 0; i < 50 && capturedInitial.get() == null; i++) {
      Thread.sleep(20);
    }
    disposable.dispose();

    assertNotNull(capturedInitial.get());
    assertEquals(pubsubName, capturedInitial.get().getPubsubName());
    assertEquals(topicName, capturedInitial.get().getTopic());
    assertTrue(capturedInitial.get().hasDeadLetterTopic());
    assertEquals(deadLetterTopic, capturedInitial.get().getDeadLetterTopic());
  }

  @Test
  public void subscribeToTopicWithDeadLetterTopicAndMetadataTest() throws Exception {
    var pubsubName = "pubsubName";
    var topicName = "topicName";
    var deadLetterTopic = "topicName-DLQ";
    var started = new Semaphore(0);
    var capturedInitial = new AtomicReference<DaprPubsubProtos.SubscribeTopicEventsRequestInitialAlpha1>();

    doAnswer((Answer<StreamObserver<DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1>>) invocation -> {
      StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1> observer =
          (StreamObserver<DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1>) invocation.getArguments()[0];

      new Thread(() -> {
        try {
          started.acquire();
        } catch (InterruptedException e) {
          throw new RuntimeException(e);
        }
        observer.onNext(DaprPubsubProtos.SubscribeTopicEventsResponseAlpha1.getDefaultInstance());
        observer.onCompleted();
      }).start();

      return new StreamObserver<>() {
        @Override
        public void onNext(DaprPubsubProtos.SubscribeTopicEventsRequestAlpha1 request) {
          if (request.hasInitialRequest()) {
            capturedInitial.set(request.getInitialRequest());
          }
          started.release();
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onCompleted() {
        }
      };
    }).when(daprStub).subscribeTopicEventsAlpha1(any(StreamObserver.class));

    Map<String, String> metadata = Map.of("rawPayload", "true");
    var disposable = previewClient
        .subscribeToTopic(pubsubName, topicName, deadLetterTopic, TypeRef.STRING, metadata)
        .subscribe();

    for (int i = 0; i < 50 && capturedInitial.get() == null; i++) {
      Thread.sleep(20);
    }
    disposable.dispose();

    assertNotNull(capturedInitial.get());
    assertTrue(capturedInitial.get().hasDeadLetterTopic());
    assertEquals(deadLetterTopic, capturedInitial.get().getDeadLetterTopic());
    assertEquals("true", capturedInitial.get().getMetadataMap().get("rawPayload"));
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenComponentNameIsNull() throws Exception {
    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(new ConversationInput("Hello there !"));

    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest(null, inputs)).block());
    assertEquals("LLM name cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenConversationComponentIsEmpty() throws Exception {
    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(new ConversationInput("Hello there !"));

    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest("", inputs)).block());
    assertEquals("LLM name cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenInputsIsEmpty() throws Exception {
    List<ConversationInput> inputs = new ArrayList<>();

    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest("openai", inputs)).block());
    assertEquals("Conversation inputs cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenInputsIsNull() throws Exception {
    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest("openai", null)).block());
    assertEquals("Conversation inputs cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenInputContentIsNull() throws Exception {
    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(new ConversationInput(null));

    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest("openai", inputs)).block());
    assertEquals("Conversation input content cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldThrowIllegalArgumentExceptionWhenInputContentIsEmpty() throws Exception {
    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(new ConversationInput(""));

    IllegalArgumentException exception =
            assertThrows(IllegalArgumentException.class, () ->
                    previewClient.converse(new ConversationRequest("openai", inputs)).block());
    assertEquals("Conversation input content cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseShouldReturnConversationResponseWhenRequiredInputsAreValid() throws Exception {
    DaprAiProtos.ConversationResponse conversationResponse = DaprAiProtos.ConversationResponse.newBuilder()
        .addOutputs(DaprAiProtos.ConversationResult.newBuilder().setResult("Hello How are you").build()).build();

    doAnswer(invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponse> observer = invocation.getArgument(1);
      observer.onNext(conversationResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha1(any(DaprAiProtos.ConversationRequest.class), any());

    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(new ConversationInput("Hello there"));
    ConversationResponse response =
            previewClient.converse(new ConversationRequest("openai", inputs)).block();

    ArgumentCaptor<DaprAiProtos.ConversationRequest> captor =
        ArgumentCaptor.forClass(DaprAiProtos.ConversationRequest.class);
    verify(daprStub, times(1)).converseAlpha1(captor.capture(), Mockito.any());

    DaprAiProtos.ConversationRequest conversationRequest = captor.getValue();

    assertEquals("openai", conversationRequest.getName());
    assertEquals("Hello there", conversationRequest.getInputs(0).getContent());
    assertEquals("Hello How are you",
            response.getConversationOutputs().get(0).getResult());
  }

  @Test
  public void converseShouldReturnConversationResponseWhenRequiredAndOptionalInputsAreValid() throws Exception {
    DaprAiProtos.ConversationResponse conversationResponse = DaprAiProtos.ConversationResponse.newBuilder()
            .setContextID("contextId")
        .addOutputs(DaprAiProtos.ConversationResult.newBuilder().setResult("Hello How are you").build()).build();

    doAnswer(invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponse> observer = invocation.getArgument(1);
      observer.onNext(conversationResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha1(any(DaprAiProtos.ConversationRequest.class), any());

    ConversationInput daprConversationInput = new ConversationInput("Hello there")
            .setRole("Assistant")
            .setScrubPii(true);

    List<ConversationInput> inputs = new ArrayList<>();
    inputs.add(daprConversationInput);

    ConversationResponse response =
            previewClient.converse(new ConversationRequest("openai", inputs)
                    .setContextId("contextId")
                    .setScrubPii(true)
                    .setTemperature(1.1d)).block();

    ArgumentCaptor<DaprAiProtos.ConversationRequest> captor =
        ArgumentCaptor.forClass(DaprAiProtos.ConversationRequest.class);
    verify(daprStub, times(1)).converseAlpha1(captor.capture(), Mockito.any());

    DaprAiProtos.ConversationRequest conversationRequest = captor.getValue();

    assertEquals("openai", conversationRequest.getName());
    assertEquals("contextId", conversationRequest.getContextID());
    assertTrue(conversationRequest.getScrubPII());
    assertEquals(1.1d, conversationRequest.getTemperature(), 0d);
    assertEquals("Hello there", conversationRequest.getInputs(0).getContent());
    assertTrue(conversationRequest.getInputs(0).getScrubPII());
    assertEquals("Assistant", conversationRequest.getInputs(0).getRole());
    assertEquals("contextId", response.getContextId());
    assertEquals("Hello How are you",
            response.getConversationOutputs().get(0).getResult());
  }

  @Test
  public void converseAlpha2ShouldThrowIllegalArgumentExceptionWhenNameIsNull() {
    List<ConversationMessage> messages = new ArrayList<>();
    SystemMessage systemMsg = new SystemMessage(List.of(new ConversationMessageContent("System info")));
    systemMsg.setName("system");
    messages.add(systemMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2(null, List.of(input));

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
        previewClient.converseAlpha2(request).block());
    assertEquals("LLM name cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseAlpha2ShouldThrowIllegalArgumentExceptionWhenNameIsEmpty() {
    List<ConversationMessage> messages = new ArrayList<>();
    SystemMessage systemMsg = new SystemMessage(List.of(new ConversationMessageContent("System info")));
    systemMsg.setName("system");
    messages.add(systemMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("", List.of(input));

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
        previewClient.converseAlpha2(request).block());
    assertEquals("LLM name cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseAlpha2ShouldThrowIllegalArgumentExceptionWhenNameIsWhitespace() {
    List<ConversationMessage> messages = new ArrayList<>();
    SystemMessage systemMsg = new SystemMessage(List.of(new ConversationMessageContent("System info")));
    systemMsg.setName("system");
    messages.add(systemMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("   ", null);

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
        previewClient.converseAlpha2(request).block());
    assertEquals("LLM name cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseAlpha2ShouldThrowIllegalArgumentExceptionWhenInputIsNull() {
    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("abc", null);

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
            previewClient.converseAlpha2(request).block());
    assertEquals("Conversation Inputs cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseAlpha2ShouldThrowIllegalArgumentExceptionWhenInputIsEmpty() {
    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("abc", new ArrayList<>());

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () ->
            previewClient.converseAlpha2(request).block());
    assertEquals("Conversation Inputs cannot be null or empty.", exception.getMessage());
  }

  @Test
  public void converseAlpha2ExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw newStatusRuntimeException("INVALID_ARGUMENT", "bad argument");
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", null);

    assertThrows(IllegalArgumentException.class, () -> previewClient.converseAlpha2(request).block());
  }

  @Test
  public void converseAlpha2CallbackExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onError(newStatusRuntimeException("INVALID_ARGUMENT", "bad argument"));
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    List<ConversationMessage> messages = new ArrayList<>();
    SystemMessage systemMsg = new SystemMessage(List.of(new ConversationMessageContent("System info")));
    systemMsg.setName("system");
    messages.add(systemMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));
    Mono<ConversationResponseAlpha2> result = previewClient.converseAlpha2(request);

    assertThrowsDaprException(
        ExecutionException.class,
        "INVALID_ARGUMENT",
        "INVALID_ARGUMENT: bad argument",
        () -> result.block());
  }

  @Test
  public void converseAlpha2MinimalRequestTest() {
    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .setContextId("test-context")
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("stop")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("Hello! How can I help you today?")
                    .build())
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    List<ConversationMessage> messages = new ArrayList<>();
    DeveloperMessage devMsg = new DeveloperMessage(List.of(new ConversationMessageContent("Debug info")));
    devMsg.setName("developer");
    messages.add(devMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));
    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    assertEquals("test-context", response.getContextId());
    assertEquals(1, response.getOutputs().size());

    ConversationResultAlpha2 result = response.getOutputs().get(0);
    assertEquals(1, result.getChoices().size());

    ConversationResultChoices choice = result.getChoices().get(0);
    assertEquals("stop", choice.getFinishReason());
    assertEquals(0, choice.getIndex());
    assertEquals("Hello! How can I help you today?", choice.getMessage().getContent());
  }

  @Test
  public void converseAlpha2ComplexRequestTest() {
    // Create messages
    List<ConversationMessage> messages = new ArrayList<>();
    UserMessage userMessage = new UserMessage(List.of(new ConversationMessageContent("Hello, how are you?")));
    userMessage.setName("John");
    messages.add(userMessage);

    // Create input
    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);
    input.setScrubPii(true);

    // Create tools
    Map<String, Object> functionParams = new HashMap<>();
    functionParams.put("location", "Required location parameter");
    List<ConversationTools> tools = new ArrayList<>();
    ConversationToolsFunction function = new ConversationToolsFunction("get_weather", functionParams);
    function.setDescription("Get current weather");

    ConversationTools tool = new ConversationTools(function);
    tools.add(tool);

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key1", "value1");

    Map<String, Object> parameters = new HashMap<>();
    parameters.put("max_tokens", "1000");

    Struct responseFormat = Struct.newBuilder().putFields("type",
        Value.newBuilder().setStringValue("text").build()).build();

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));
    request.setContextId("test-context");
    request.setTemperature(0.7);
    request.setScrubPii(true);
    request.setTools(tools);
    request.setToolChoice("auto");
    request.setMetadata(metadata);
    request.setParameters(parameters);
    request.setPromptCacheRetention(Duration.ofDays(1));
    request.setResponseFormat(responseFormat);

    // Mock response with tool calls
    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .setContextId("test-context")
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .setModel("gpt-3.5-turbo")
            .setUsage(DaprAiProtos.ConversationResultAlpha2CompletionUsage.newBuilder()
                .setPromptTokens(100)
                .setCompletionTokens(100)
                .setTotalTokens(200)
                .setCompletionTokensDetails(DaprAiProtos.ConversationResultAlpha2CompletionUsageCompletionTokensDetails
                    .newBuilder()
                    .setAudioTokens(10)
                    .setReasoningTokens(11)
                    .setAcceptedPredictionTokens(222)
                    .setRejectedPredictionTokens(321)
                    .build())
                .setPromptTokensDetails(DaprAiProtos.ConversationResultAlpha2CompletionUsagePromptTokensDetails
                    .newBuilder()
                    .setAudioTokens(654)
                    .setCachedTokens(1112)
                    .build())
                .build())
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("tool_calls")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("I'll help you get the weather information.")
                    .addToolCalls(DaprAiProtos.ConversationToolCalls.newBuilder()
                        .setId("call_123")
                        .setFunction(DaprAiProtos.ConversationToolCallsOfFunction.newBuilder()
                            .setName("get_weather")
                            .setArguments("{\"location\": \"New York\"}")
                            .build())
                        .build())
                    .build())
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    assertEquals("test-context", response.getContextId());

    ConversationResultChoices choice = response.getOutputs().get(0).getChoices().get(0);
    assertEquals("tool_calls", choice.getFinishReason());
    assertEquals("I'll help you get the weather information.", choice.getMessage().getContent());
    assertEquals(1, choice.getMessage().getToolCalls().size());
    assertEquals("gpt-3.5-turbo", response.getOutputs().get(0).getModel());
    assertEquals(100, response.getOutputs().get(0).getUsage().getCompletionTokens());
    assertEquals(100, response.getOutputs().get(0).getUsage().getPromptTokens());
    assertEquals(200, response.getOutputs().get(0).getUsage().getTotalTokens());
    assertEquals(10, response.getOutputs().get(0).getUsage().getCompletionTokenDetails().getAudioTokens());
    assertEquals(11, response.getOutputs().get(0).getUsage().getCompletionTokenDetails().getReasoningTokens());
    assertEquals(222, response.getOutputs().get(0).getUsage().getCompletionTokenDetails().getAcceptedPredictionTokens());
    assertEquals(321, response.getOutputs().get(0).getUsage().getCompletionTokenDetails().getRejectedPredictionTokens());
    assertEquals(654, response.getOutputs().get(0).getUsage().getPromptTokenDetails().getAudioTokens());
    assertEquals(1112, response.getOutputs().get(0).getUsage().getPromptTokenDetails().getCachedTokens());


    ConversationToolCalls toolCall = choice.getMessage().getToolCalls().get(0);
    assertEquals("call_123", toolCall.getId());
    assertEquals("get_weather", toolCall.getFunction().getName());
    assertEquals("{\"location\": \"New York\"}", toolCall.getFunction().getArguments());

    // Verify the request was built correctly
    ArgumentCaptor<DaprAiProtos.ConversationRequestAlpha2> captor =
        ArgumentCaptor.forClass(DaprAiProtos.ConversationRequestAlpha2.class);
    verify(daprStub).converseAlpha2(captor.capture(), any());

    DaprAiProtos.ConversationRequestAlpha2 capturedRequest = captor.getValue();
    assertEquals("openai", capturedRequest.getName());
    assertEquals("test-context", capturedRequest.getContextId());
    assertEquals(0.7, capturedRequest.getTemperature(), 0.001);
    assertTrue(capturedRequest.getScrubPii());
    assertEquals("auto", capturedRequest.getToolChoice());
    assertEquals("value1", capturedRequest.getMetadataMap().get("key1"));
    assertEquals(1, capturedRequest.getToolsCount());
    assertEquals("get_weather", capturedRequest.getTools(0).getFunction().getName());
    assertEquals(Struct.newBuilder().putFields("type",
            Value.newBuilder().setStringValue("text").build()).build(),
        capturedRequest.getResponseFormat());
    assertEquals(Duration.ofDays(1).getSeconds(), capturedRequest.getPromptCacheRetention().getSeconds());
    assertEquals(0, capturedRequest.getPromptCacheRetention().getNanos());
  }

  @Test
  public void converseAlpha2AllMessageTypesTest() {
    List<ConversationMessage> messages = new ArrayList<>();

    // System message
    SystemMessage systemMsg = new SystemMessage(List.of(new ConversationMessageContent("You are a helpful assistant.")));
    systemMsg.setName("system");
    messages.add(systemMsg);

    // User message
    UserMessage userMsg = new UserMessage(List.of(new ConversationMessageContent("Hello!")));
    userMsg.setName("user");
    messages.add(userMsg);

    // Assistant message
    AssistantMessage assistantMsg = new AssistantMessage(List.of(new ConversationMessageContent("Hi there!")),
        List.of(new ConversationToolCalls(new ConversationToolCallsOfFunction("abc", "parameters"))));
    assistantMsg.setName("assistant");
    messages.add(assistantMsg);

    // Tool message
    ToolMessage toolMsg = new ToolMessage(List.of(new ConversationMessageContent("Weather data: 72F")));
    toolMsg.setName("tool");
    messages.add(toolMsg);

    // Developer message
    DeveloperMessage devMsg = new DeveloperMessage(List.of(new ConversationMessageContent("Debug info")));
    devMsg.setName("developer");
    messages.add(devMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);
    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));

    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("stop")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("Processed all message types")
                    .build())
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    assertEquals("Processed all message types", response.getOutputs().get(0).getChoices().get(0).getMessage().getContent());

    // Verify all message types were processed
    ArgumentCaptor<DaprAiProtos.ConversationRequestAlpha2> captor =
        ArgumentCaptor.forClass(DaprAiProtos.ConversationRequestAlpha2.class);
    verify(daprStub).converseAlpha2(captor.capture(), any());

    DaprAiProtos.ConversationRequestAlpha2 capturedRequest = captor.getValue();
    assertEquals(1, capturedRequest.getInputsCount());
    assertEquals(5, capturedRequest.getInputs(0).getMessagesCount());

    // Verify each message type was converted correctly
    List<DaprAiProtos.ConversationMessage> capturedMessages = capturedRequest.getInputs(0).getMessagesList();
    assertTrue(capturedMessages.get(0).hasOfSystem());
    assertTrue(capturedMessages.get(1).hasOfUser());
    assertTrue(capturedMessages.get(2).hasOfAssistant());
    assertTrue(capturedMessages.get(3).hasOfTool());
    assertTrue(capturedMessages.get(4).hasOfDeveloper());
  }

  @Test
  public void converseAlpha2ResponseWithoutMessageTest() {
    List<ConversationMessage> messages = new ArrayList<>();
    DeveloperMessage devMsg = new DeveloperMessage(List.of(new ConversationMessageContent("Debug info")));
    devMsg.setName("developer");
    messages.add(devMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));

    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("stop")
                .setIndex(0)
                // No message set
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    ConversationResultChoices choice = response.getOutputs().get(0).getChoices().get(0);
    assertEquals("stop", choice.getFinishReason());
    assertEquals(0, choice.getIndex());
    assertNull(choice.getMessage());
  }

  @Test
  public void converseAlpha2MultipleResultsTest() {
    List<ConversationMessage> messages = new ArrayList<>();
    DeveloperMessage devMsg = new DeveloperMessage(List.of(new ConversationMessageContent("Debug info")));
    devMsg.setName("developer");
    messages.add(devMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));

    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("stop")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("First choice")
                    .build())
                .build())
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("stop")
                .setIndex(1)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("Second choice")
                    .build())
                .build())
            .build())
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("length")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("Third result")
                    .build())
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    assertEquals(2, response.getOutputs().size());

    // First result with 2 choices
    ConversationResultAlpha2 firstResult = response.getOutputs().get(0);
    assertEquals(2, firstResult.getChoices().size());
    assertEquals("First choice", firstResult.getChoices().get(0).getMessage().getContent());
    assertEquals("Second choice", firstResult.getChoices().get(1).getMessage().getContent());

    // Second result with 1 choice
    ConversationResultAlpha2 secondResult = response.getOutputs().get(1);
    assertEquals(1, secondResult.getChoices().size());
    assertEquals("Third result", secondResult.getChoices().get(0).getMessage().getContent());
  }

  @Test
  public void converseAlpha2ToolCallWithoutFunctionTest() {
    List<ConversationMessage> messages = new ArrayList<>();
    UserMessage userMsg = new UserMessage(List.of(new ConversationMessageContent("Debug info")));
    userMsg.setName("developer");
    messages.add(userMsg);

    ConversationInputAlpha2 input = new ConversationInputAlpha2(messages);

    ConversationRequestAlpha2 request = new ConversationRequestAlpha2("openai", List.of(input));
    DaprAiProtos.ConversationResponseAlpha2 grpcResponse = DaprAiProtos.ConversationResponseAlpha2.newBuilder()
        .addOutputs(DaprAiProtos.ConversationResultAlpha2.newBuilder()
            .addChoices(DaprAiProtos.ConversationResultChoices.newBuilder()
                .setFinishReason("tool_calls")
                .setIndex(0)
                .setMessage(DaprAiProtos.ConversationResultMessage.newBuilder()
                    .setContent("Test content")
                    .addToolCalls(DaprAiProtos.ConversationToolCalls.newBuilder()
                        .setId("call_123")
                        // No function set
                        .build())
                    .build())
                .build())
            .build())
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprAiProtos.ConversationResponseAlpha2> observer =
          (StreamObserver<DaprAiProtos.ConversationResponseAlpha2>) invocation.getArguments()[1];
      observer.onNext(grpcResponse);
      observer.onCompleted();
      return null;
    }).when(daprStub).converseAlpha2(any(DaprAiProtos.ConversationRequestAlpha2.class), any());

    ConversationResponseAlpha2 response = previewClient.converseAlpha2(request).block();

    assertNotNull(response);
    ConversationToolCalls toolCall = response.getOutputs().get(0).getChoices().get(0)
        .getMessage().getToolCalls().get(0);
    assertEquals("call_123", toolCall.getId());
    assertNull(toolCall.getFunction());
  }

  private DaprStateProtos.QueryStateResponse buildQueryStateResponse(List<QueryStateItem<?>> resp, String token)
          throws JsonProcessingException {
    List<DaprStateProtos.QueryStateItem> items = new ArrayList<>();
    for (QueryStateItem<?> item: resp) {
      items.add(buildQueryStateItem(item));
    }
    return DaprStateProtos.QueryStateResponse.newBuilder()
            .addAllResults(items)
            .setToken(token)
            .build();
  }

  private DaprStateProtos.QueryStateItem buildQueryStateItem(QueryStateItem<?> item) throws JsonProcessingException {
    DaprStateProtos.QueryStateItem.Builder it = DaprStateProtos.QueryStateItem.newBuilder().setKey(item.getKey());
    if (item.getValue() != null) {
      it.setData(ByteString.copyFrom(MAPPER.writeValueAsBytes(item.getValue())));
    }
    if (item.getEtag() != null) {
      it.setEtag(item.getEtag());
    }
    if (item.getError() != null) {
      it.setError(item.getError());
    }
    return it.build();
  }

  private static StatusRuntimeException newStatusRuntimeException(String status, String message) {
    return new StatusRuntimeException(Status.fromCode(Status.Code.valueOf(status)).withDescription(message));
  }

  // ==================== Encrypt Tests ====================

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when request is null")
  public void encryptNullRequestTest() {
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(null).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when component name is null")
  public void encryptNullComponentNameTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        null,
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when component name is empty")
  public void encryptEmptyComponentNameTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when component name is whitespace only")
  public void encryptWhitespaceComponentNameTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "   ",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when key name is null")
  public void encryptNullKeyNameTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        null,
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when key name is empty")
  public void encryptEmptyKeyNameTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "",
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when key wrap algorithm is null")
  public void encryptNullKeyWrapAlgorithmTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        null
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when key wrap algorithm is empty")
  public void encryptEmptyKeyWrapAlgorithmTest() {
    Flux<byte[]> plainTextStream = Flux.just("test data".getBytes(StandardCharsets.UTF_8));
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        ""
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should throw IllegalArgumentException when plaintext stream is null")
  public void encryptNullPlaintextStreamTest() {
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        null,
        "mykey",
        "RSA-OAEP-256"
    );

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.encrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("encrypt should successfully encrypt data with required fields")
  public void encryptSuccessTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] encryptedData = "encrypted-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      // Simulate returning encrypted data
      DaprCryptoProtos.EncryptResponse response = DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(encryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
    assertArrayEquals(encryptedData, results.get(0));
  }

  @Test
  @DisplayName("encrypt should handle multiple response chunks")
  public void encryptMultipleChunksResponseTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] chunk1 = "chunk1".getBytes(StandardCharsets.UTF_8);
    byte[] chunk2 = "chunk2".getBytes(StandardCharsets.UTF_8);
    byte[] chunk3 = "chunk3".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      // Simulate returning multiple chunks
      responseObserver.onNext(DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk1))
              .setSeq(0)
              .build())
          .build());
      responseObserver.onNext(DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk2))
              .setSeq(1)
              .build())
          .build());
      responseObserver.onNext(DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk3))
              .setSeq(2)
              .build())
          .build());
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(3, results.size());
    assertArrayEquals(chunk1, results.get(0));
    assertArrayEquals(chunk2, results.get(1));
    assertArrayEquals(chunk3, results.get(2));
  }

  @Test
  @DisplayName("encrypt should handle optional data encryption cipher")
  public void encryptWithDataEncryptionCipherTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] encryptedData = "encrypted-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.EncryptResponse response = DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(encryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    ).setDataEncryptionCipher("aes-gcm");

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
  }

  @Test
  @DisplayName("encrypt should handle omit decryption key name option")
  public void encryptWithOmitDecryptionKeyNameTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] encryptedData = "encrypted-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.EncryptResponse response = DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(encryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    ).setOmitDecryptionKeyName(true);

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
  }

  @Test
  @DisplayName("encrypt should handle decryption key name option")
  public void encryptWithDecryptionKeyNameTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] encryptedData = "encrypted-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.EncryptResponse response = DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(encryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    ).setDecryptionKeyName("different-key");

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
  }

  @Test
  @DisplayName("encrypt should handle all optional fields")
  public void encryptWithAllOptionalFieldsTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] encryptedData = "encrypted-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.EncryptResponse response = DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(encryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    )
    .setDataEncryptionCipher("chacha20-poly1305")
    .setOmitDecryptionKeyName(true)
    .setDecryptionKeyName("decrypt-key");

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
  }

  @Test
  @DisplayName("encrypt should filter empty data from response")
  public void encryptFilterEmptyDataTest() {
    byte[] plaintext = "Hello, World!".getBytes(StandardCharsets.UTF_8);
    byte[] validData = "valid-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.EncryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.EncryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.EncryptResponse>) invocation.getArguments()[0];

      // Send empty data - should be filtered
      responseObserver.onNext(DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.EMPTY)
              .setSeq(0)
              .build())
          .build());
      
      // Send valid data
      responseObserver.onNext(DaprCryptoProtos.EncryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(validData))
              .setSeq(1)
              .build())
          .build());
      
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).encryptAlpha1(any());

    Flux<byte[]> plainTextStream = Flux.just(plaintext);
    EncryptRequestAlpha1 request = new EncryptRequestAlpha1(
        "mycomponent",
        plainTextStream,
        "mykey",
        "RSA-OAEP-256"
    );

    List<byte[]> results = previewClient.encrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
    assertArrayEquals(validData, results.get(0));
  }

  // ==================== Decrypt Tests ====================

  @Test
  @DisplayName("decrypt should throw IllegalArgumentException when request is null")
  public void decryptNullRequestTest() {
    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.decrypt(null).blockFirst();
    });
  }

  @Test
  @DisplayName("decrypt should throw IllegalArgumentException when component name is null")
  public void decryptNullComponentNameTest() {
    Flux<byte[]> cipherTextStream = Flux.just("encrypted data".getBytes(StandardCharsets.UTF_8));
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1(null, cipherTextStream);

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.decrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("decrypt should throw IllegalArgumentException when component name is empty")
  public void decryptEmptyComponentNameTest() {
    Flux<byte[]> cipherTextStream = Flux.just("encrypted data".getBytes(StandardCharsets.UTF_8));
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("", cipherTextStream);

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.decrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("decrypt should throw IllegalArgumentException when component name is whitespace only")
  public void decryptWhitespaceComponentNameTest() {
    Flux<byte[]> cipherTextStream = Flux.just("encrypted data".getBytes(StandardCharsets.UTF_8));
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("   ", cipherTextStream);

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.decrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("decrypt should throw IllegalArgumentException when ciphertext stream is null")
  public void decryptNullCiphertextStreamTest() {
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", null);

    assertThrows(IllegalArgumentException.class, () -> {
      previewClient.decrypt(request).blockFirst();
    });
  }

  @Test
  @DisplayName("decrypt should successfully decrypt data with required fields")
  public void decryptSuccessTest() {
    byte[] ciphertext = "encrypted-data".getBytes(StandardCharsets.UTF_8);
    byte[] decryptedData = "Hello, World!".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.DecryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.DecryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.DecryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.DecryptResponse response = DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(decryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).decryptAlpha1(any());

    Flux<byte[]> cipherTextStream = Flux.just(ciphertext);
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", cipherTextStream);

    List<byte[]> results = previewClient.decrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
    assertArrayEquals(decryptedData, results.get(0));
  }

  @Test
  @DisplayName("decrypt should handle multiple response chunks")
  public void decryptMultipleChunksResponseTest() {
    byte[] ciphertext = "encrypted-data".getBytes(StandardCharsets.UTF_8);
    byte[] chunk1 = "chunk1".getBytes(StandardCharsets.UTF_8);
    byte[] chunk2 = "chunk2".getBytes(StandardCharsets.UTF_8);
    byte[] chunk3 = "chunk3".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.DecryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.DecryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.DecryptResponse>) invocation.getArguments()[0];

      responseObserver.onNext(DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk1))
              .setSeq(0)
              .build())
          .build());
      responseObserver.onNext(DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk2))
              .setSeq(1)
              .build())
          .build());
      responseObserver.onNext(DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(chunk3))
              .setSeq(2)
              .build())
          .build());
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).decryptAlpha1(any());

    Flux<byte[]> cipherTextStream = Flux.just(ciphertext);
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", cipherTextStream);

    List<byte[]> results = previewClient.decrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(3, results.size());
    assertArrayEquals(chunk1, results.get(0));
    assertArrayEquals(chunk2, results.get(1));
    assertArrayEquals(chunk3, results.get(2));
  }

  @Test
  @DisplayName("decrypt should handle optional key name")
  public void decryptWithKeyNameTest() {
    byte[] ciphertext = "encrypted-data".getBytes(StandardCharsets.UTF_8);
    byte[] decryptedData = "Hello, World!".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.DecryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.DecryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.DecryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.DecryptResponse response = DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(decryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).decryptAlpha1(any());

    Flux<byte[]> cipherTextStream = Flux.just(ciphertext);
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", cipherTextStream)
        .setKeyName("mykey");

    List<byte[]> results = previewClient.decrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
    assertArrayEquals(decryptedData, results.get(0));
  }

  @Test
  @DisplayName("decrypt should filter empty data from response")
  public void decryptFilterEmptyDataTest() {
    byte[] ciphertext = "encrypted-data".getBytes(StandardCharsets.UTF_8);
    byte[] validData = "valid-data".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.DecryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.DecryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.DecryptResponse>) invocation.getArguments()[0];

      // Send empty data - should be filtered
      responseObserver.onNext(DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.EMPTY)
              .setSeq(0)
              .build())
          .build());
      
      // Send valid data
      responseObserver.onNext(DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(validData))
              .setSeq(1)
              .build())
          .build());
      
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).decryptAlpha1(any());

    Flux<byte[]> cipherTextStream = Flux.just(ciphertext);
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", cipherTextStream);

    List<byte[]> results = previewClient.decrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
    assertArrayEquals(validData, results.get(0));
  }

  @Test
  @DisplayName("decrypt should handle key name with version")
  public void decryptWithKeyNameVersionTest() {
    byte[] ciphertext = "encrypted-data".getBytes(StandardCharsets.UTF_8);
    byte[] decryptedData = "Hello, World!".getBytes(StandardCharsets.UTF_8);

    doAnswer((Answer<StreamObserver<DaprCryptoProtos.DecryptRequest>>) invocation -> {
      StreamObserver<DaprCryptoProtos.DecryptResponse> responseObserver =
          (StreamObserver<DaprCryptoProtos.DecryptResponse>) invocation.getArguments()[0];

      DaprCryptoProtos.DecryptResponse response = DaprCryptoProtos.DecryptResponse.newBuilder()
          .setPayload(CommonProtos.StreamPayload.newBuilder()
              .setData(ByteString.copyFrom(decryptedData))
              .setSeq(0)
              .build())
          .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();

      return mock(StreamObserver.class);
    }).when(daprStub).decryptAlpha1(any());

    Flux<byte[]> cipherTextStream = Flux.just(ciphertext);
    DecryptRequestAlpha1 request = new DecryptRequestAlpha1("mycomponent", cipherTextStream)
        .setKeyName("mykey/v2");

    List<byte[]> results = previewClient.decrypt(request).collectList().block();

    assertNotNull(results);
    assertEquals(1, results.size());
  }

  // ==================== Binary Store Tests ====================

  @Test
  @DisplayName("deleteBinaryFile should send the store name and file name")
  public void deleteBinaryFileTest() {
    ArgumentCaptor<DaprBinaryStoreProtos.DeleteBinaryFileRequestAlpha1> captor =
        ArgumentCaptor.forClass(DaprBinaryStoreProtos.DeleteBinaryFileRequestAlpha1.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.DeleteBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.DeleteBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onNext(DaprBinaryStoreProtos.DeleteBinaryFileResponseAlpha1.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteBinaryFileAlpha1(captor.capture(), any());

    previewClient.deleteBinaryFile("mystore", "file.txt").block();

    assertEquals("mystore", captor.getValue().getComponentName());
    assertEquals("file.txt", captor.getValue().getFileName());
  }

  @Test
  @DisplayName("deleteBinaryFile should reject a null or blank store name or file name")
  public void deleteBinaryFileInvalidArgumentsTest() {
    assertThrows(IllegalArgumentException.class, () -> previewClient.deleteBinaryFile(null, "file.txt").block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.deleteBinaryFile(" ", "file.txt").block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.deleteBinaryFile("mystore", null).block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.deleteBinaryFile("mystore", "").block());
  }

  @Test
  @DisplayName("deleteBinaryFile should keep the gRPC error code")
  public void deleteBinaryFileNotFoundTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.DeleteBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.DeleteBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onError(newStatusRuntimeException("NOT_FOUND", "binary file not found"));
      return null;
    }).when(daprStub).deleteBinaryFileAlpha1(
        any(DaprBinaryStoreProtos.DeleteBinaryFileRequestAlpha1.class), any());

    assertThrowsDaprException(
        ExecutionException.class,
        "NOT_FOUND",
        "NOT_FOUND: binary file not found",
        () -> previewClient.deleteBinaryFile("mystore", "missing.txt").block());
  }

  @Test
  @DisplayName("getBinaryFile should emit non-empty chunks in order")
  public void getBinaryFileChunksTest() {
    ArgumentCaptor<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1> captor =
        ArgumentCaptor.forClass(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onNext(binaryFileResponse("first", 0));
      observer.onNext(binaryFileResponse("", 1));
      observer.onNext(binaryFileResponse("second", 2));
      observer.onCompleted();
      return null;
    }).when(daprStub).getBinaryFileAlpha1(captor.capture(), any());

    List<byte[]> chunks = previewClient.getBinaryFile("mystore", "file.txt").collectList().block();

    assertNotNull(chunks);
    assertEquals(2, chunks.size());
    assertArrayEquals("first".getBytes(StandardCharsets.UTF_8), chunks.get(0));
    assertArrayEquals("second".getBytes(StandardCharsets.UTF_8), chunks.get(1));
    assertEquals("mystore", captor.getValue().getComponentName());
    assertEquals("file.txt", captor.getValue().getFileName());
  }

  @Test
  @DisplayName("getBinaryFileBytes should join all chunks")
  public void getBinaryFileBytesTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onNext(binaryFileResponse("hello ", 0));
      observer.onNext(binaryFileResponse("world", 1));
      observer.onCompleted();
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    byte[] content = previewClient.getBinaryFileBytes("mystore", "file.txt").block();

    assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), content);
  }

  @Test
  @DisplayName("getBinaryFileBytes should return an empty array for an empty file")
  public void getBinaryFileBytesEmptyFileTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onCompleted();
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    byte[] content = previewClient.getBinaryFileBytes("mystore", "empty.txt").block();

    assertNotNull(content);
    assertEquals(0, content.length);
  }

  @Test
  @DisplayName("getBinaryFile should keep the gRPC error code")
  public void getBinaryFileNotFoundTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.onError(newStatusRuntimeException("NOT_FOUND", "binary file not found"));
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    assertThrowsDaprException(
        StatusRuntimeException.class,
        "NOT_FOUND",
        "NOT_FOUND: binary file not found",
        () -> previewClient.getBinaryFileBytes("mystore", "missing.txt").block());
  }

  @Test
  @DisplayName("getBinaryFile should reject a null or blank store name or file name")
  public void getBinaryFileInvalidArgumentsTest() {
    assertThrows(IllegalArgumentException.class, () -> previewClient.getBinaryFile(null, "file.txt").blockLast());
    assertThrows(IllegalArgumentException.class, () -> previewClient.getBinaryFile("mystore", " ").blockLast());
    assertThrows(IllegalArgumentException.class, () -> previewClient.getBinaryFileBytes("", "file.txt").block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.getBinaryFileBytes("mystore", null).block());
  }

  @Test
  @DisplayName("getBinaryFile should cancel the gRPC call when the subscriber cancels")
  public void getBinaryFileCancelTest() {
    ClientCallStreamObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1> callStream =
        mock(ClientCallStreamObserver.class);
    doAnswer((Answer<Void>) invocation -> {
      ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
          DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
              DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.beforeStart(callStream);
      observer.onNext(binaryFileResponse("first", 0));
      observer.onNext(binaryFileResponse("second", 1));
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    byte[] first = previewClient.getBinaryFile("mystore", "file.txt").take(1).blockLast();

    assertArrayEquals("first".getBytes(StandardCharsets.UTF_8), first);
    verify(callStream).cancel(any(), any());
  }

  @Test
  @DisplayName("getBinaryFile should ask gRPC for messages only when the subscriber has demand")
  public void getBinaryFileBackpressureTest() {
    ClientCallStreamObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1> callStream =
        mock(ClientCallStreamObserver.class);
    AtomicReference<StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>> observerRef =
        new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
          DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
              DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.beforeStart(callStream);
      observerRef.set(observer);
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    List<byte[]> received = new ArrayList<>();
    BaseSubscriber<byte[]> subscriber = new BaseSubscriber<byte[]>() {
      @Override
      protected void hookOnSubscribe(Subscription subscription) {
        request(2);
      }

      @Override
      protected void hookOnNext(byte[] value) {
        received.add(value);
      }
    };
    previewClient.getBinaryFile("mystore", "file.txt").subscribe(subscriber);

    verify(callStream).disableAutoRequestWithInitial(0);
    verify(callStream).request(2);

    // An empty chunk uses no demand, so the client asks gRPC for one more message.
    observerRef.get().onNext(binaryFileResponse("", 0));
    verify(callStream).request(1);

    observerRef.get().onNext(binaryFileResponse("first", 1));
    assertEquals(1, received.size());
    assertArrayEquals("first".getBytes(StandardCharsets.UTF_8), received.get(0));

    subscriber.dispose();
    verify(callStream).cancel(any(), any());
  }

  private static DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1 binaryFileResponse(String data, long seq) {
    return DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1.newBuilder()
        .setPayload(CommonProtos.StreamPayload.newBuilder()
            .setData(ByteString.copyFromUtf8(data))
            .setSeq(seq)
            .build())
        .build();
  }

  @Test
  @DisplayName("setBinaryFile should send the initial request first, then payloads with seq from 0")
  public void setBinaryFileMessageOrderTest() {
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = mockSetBinaryFileStream();

    Flux<byte[]> content = Flux.just(
        "ab".getBytes(StandardCharsets.UTF_8),
        new byte[0],
        "cd".getBytes(StandardCharsets.UTF_8));
    previewClient.setBinaryFile(new SetBinaryFileRequestAlpha1("mystore", "file.txt", content)).block();

    assertEquals(3, sent.size());
    assertTrue(sent.get(0).hasInitialRequest());
    assertEquals("mystore", sent.get(0).getInitialRequest().getComponentName());
    assertEquals("file.txt", sent.get(0).getInitialRequest().getFileName());
    assertTrue(sent.get(0).getInitialRequest().hasOverwrite());
    assertFalse(sent.get(0).getInitialRequest().getOverwrite());
    assertEquals(0, sent.get(1).getPayload().getSeq());
    assertEquals("ab", sent.get(1).getPayload().getData().toStringUtf8());
    assertEquals(1, sent.get(2).getPayload().getSeq());
    assertEquals("cd", sent.get(2).getPayload().getData().toStringUtf8());
  }

  @Test
  @DisplayName("setBinaryFile should split a large byte array into 32 KiB chunks")
  public void setBinaryFileSplitsLargeContentTest() {
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = mockSetBinaryFileStream();
    byte[] content = new byte[100 * 1024];
    for (int i = 0; i < content.length; i++) {
      content[i] = (byte) i;
    }

    previewClient.setBinaryFile("mystore", "large.bin", content, true).block();

    // 1 initial request + 4 payloads: 32 KiB, 32 KiB, 32 KiB, 4 KiB.
    assertEquals(5, sent.size());
    assertTrue(sent.get(0).getInitialRequest().getOverwrite());
    ByteString joined = ByteString.EMPTY;
    for (int i = 1; i < sent.size(); i++) {
      CommonProtos.StreamPayload payload = sent.get(i).getPayload();
      assertEquals(i - 1, payload.getSeq());
      assertTrue(payload.getData().size() <= 32 * 1024);
      joined = joined.concat(payload.getData());
    }
    assertEquals(32 * 1024, sent.get(1).getPayload().getData().size());
    assertEquals(4 * 1024, sent.get(4).getPayload().getData().size());
    assertArrayEquals(content, joined.toByteArray());
  }

  @Test
  @DisplayName("setBinaryFile should keep the gRPC error code")
  public void setBinaryFileAlreadyExistsTest() {
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver =
          (StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) invocation.getArguments()[0];
      responseObserver.onError(newStatusRuntimeException("ALREADY_EXISTS", "binary file already exists"));
      return prepareBinaryFileUpload(responseObserver, mock(StreamObserver.class));
    }).when(daprStub).setBinaryFileAlpha1(any());

    assertThrowsDaprException(
        StatusRuntimeException.class,
        "ALREADY_EXISTS",
        "ALREADY_EXISTS: binary file already exists",
        () -> previewClient.setBinaryFile("mystore", "file.txt",
            "data".getBytes(StandardCharsets.UTF_8), false).block());
  }

  @Test
  @DisplayName("setBinaryFile should cancel the gRPC call when the content stream fails")
  public void setBinaryFileContentErrorTest() {
    StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> requestObserver = mock(StreamObserver.class);
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation ->
        prepareBinaryFileUpload(invocation.getArgument(0), requestObserver))
        .when(daprStub).setBinaryFileAlpha1(any());

    Flux<byte[]> content = Flux.concat(
        Flux.just("ab".getBytes(StandardCharsets.UTF_8)),
        Flux.error(new IllegalStateException("disk read failed")));

    // DaprException.propagate wraps a non-gRPC error in a DaprException whose cause is the original error.
    assertThrowsDaprException(IllegalStateException.class, () -> previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.txt", content)).block());
    verify(requestObserver).onError(any(IllegalStateException.class));
    verify(requestObserver, times(0)).onCompleted();
  }

  @Test
  @DisplayName("setBinaryFile should cancel the gRPC call when the subscriber cancels")
  public void setBinaryFileCancelTest() {
    StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> requestObserver = mock(StreamObserver.class);
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation ->
        prepareBinaryFileUpload(invocation.getArgument(0), requestObserver))
        .when(daprStub).setBinaryFileAlpha1(any());

    reactor.core.Disposable upload = previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.txt", Flux.never())).subscribe();
    upload.dispose();

    verify(requestObserver).onError(any(StatusRuntimeException.class));
    verify(requestObserver, times(0)).onCompleted();
  }

  @Test
  @DisplayName("setBinaryFile should report only the content error when the content stream fails")
  public void setBinaryFileContentErrorSignalsOnceTest() {
    List<Throwable> dropped = new ArrayList<>();
    Hooks.onErrorDropped(dropped::add);
    try {
      doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation -> {
        StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver =
            (StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) invocation.getArguments()[0];
        return prepareBinaryFileUpload(responseObserver,
            new StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>() {
              @Override
              public void onNext(DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1 value) {
              }

              @Override
              public void onError(Throwable t) {
                // Like real gRPC: cancelling the call reports CANCELLED to the response observer.
                responseObserver.onError(Status.CANCELLED.withCause(t).asRuntimeException());
              }

              @Override
              public void onCompleted() {
                responseObserver.onNext(DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1.getDefaultInstance());
                responseObserver.onCompleted();
              }
            });
      }).when(daprStub).setBinaryFileAlpha1(any());

      Flux<byte[]> content = Flux.concat(
          Flux.just("ab".getBytes(StandardCharsets.UTF_8)),
          Flux.error(new IllegalStateException("disk read failed")));

      assertThrowsDaprException(IllegalStateException.class, () -> previewClient.setBinaryFile(
          new SetBinaryFileRequestAlpha1("mystore", "file.txt", content)).block());
      assertTrue(dropped.isEmpty());
    } finally {
      Hooks.resetOnErrorDropped();
    }
  }

  @Test
  @DisplayName("setBinaryFile should reject invalid requests")
  public void setBinaryFileInvalidArgumentsTest() {
    Flux<byte[]> content = Flux.just("data".getBytes(StandardCharsets.UTF_8));
    assertThrows(IllegalArgumentException.class, () -> previewClient.setBinaryFile(null).block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1(null, "file.txt", content)).block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", " ", content)).block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.txt", null)).block());
    assertThrows(IllegalArgumentException.class, () -> previewClient.setBinaryFile(
        "mystore", "file.txt", null, false).block());
  }

  @Test
  public void setBinaryFileBackpressureTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    AtomicInteger produced = new AtomicInteger();
    Flux<byte[]> content = Flux.range(0, 100)
        .map(value -> {
          produced.incrementAndGet();
          return new byte[]{value.byteValue()};
        });
    CompletableFuture<Void> result = previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).toFuture();

    assertEquals(1, upload.sent.size());
    assertTrue(upload.sent.get(0).hasInitialRequest());
    assertTrue(produced.get() <= 1);
    upload.onReady.get().run();
    assertEquals(1, upload.sent.size());

    for (int index = 0; index < 100; index++) {
      upload.resume();
      assertEquals(index + 2, upload.sent.size());
      assertEquals(index, upload.sent.get(index + 1).getPayload().getSeq());
      assertEquals(index, upload.sent.get(index + 1).getPayload().getData().byteAt(0));
      assertTrue(produced.get() <= index + 2);
    }
    assertTrue(result.isDone());
    assertFalse(result.isCompletedExceptionally());
    verify(upload.callStream).onCompleted();
  }

  @Test
  public void setBinaryFileSplitChunkBackpressureTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    byte[] content = new byte[100 * 1024];
    CompletableFuture<Void> result = previewClient.setBinaryFile(
        "mystore", "large.bin", content, false).toFuture();

    assertEquals(1, upload.sent.size());
    for (int index = 0; index < 4; index++) {
      assertFalse(result.isDone());
      upload.resume();
      assertEquals(index + 2, upload.sent.size());
      assertEquals(index, upload.sent.get(index + 1).getPayload().getSeq());
    }
    assertEquals(4 * 1024, upload.sent.get(4).getPayload().getData().size());
    assertTrue(result.isDone());
    assertFalse(result.isCompletedExceptionally());
  }

  @Test
  public void setBinaryFileRepeatedReadyDoesNotAccumulateDemandTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    List<Long> requests = new ArrayList<>();
    AtomicReference<reactor.core.publisher.FluxSink<byte[]>> source = new AtomicReference<>();
    Flux<byte[]> content = Flux.<byte[]>create(source::set).doOnRequest(requests::add);
    reactor.core.Disposable result = previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).subscribe();

    for (int index = 0; index < 10; index++) {
      upload.resume();
    }
    assertEquals(List.of(1L), requests);
    source.get().next(new byte[]{1});
    assertEquals(2, upload.sent.size());
    source.get().next(new byte[]{2});
    assertEquals(2, upload.sent.size());
    upload.resume();
    assertEquals(3, upload.sent.size());
    result.dispose();
  }

  @Test
  public void setBinaryFileCancelWhileNotReadyTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    AtomicBoolean cancelled = new AtomicBoolean();
    Flux<byte[]> content = Flux.range(0, 100).map(value -> new byte[]{value.byteValue()})
        .doOnCancel(() -> cancelled.set(true));
    reactor.core.Disposable result = previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).subscribe();

    result.dispose();
    upload.resume();

    assertTrue(cancelled.get());
    assertEquals(1, upload.sent.size());
    verify(upload.callStream).onError(any(StatusRuntimeException.class));
    verify(upload.callStream, times(0)).onCompleted();
  }

  @Test
  public void setBinaryFileEmptyContentWhileNotReadyTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    previewClient.setBinaryFile(new SetBinaryFileRequestAlpha1(
        "mystore", "empty.bin", Flux.empty())).block(Duration.ofSeconds(5));

    assertEquals(1, upload.sent.size());
    verify(upload.callStream).onCompleted();
  }

  @Test
  public void setBinaryFileContentErrorWhileNotReadyTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    Flux<byte[]> content = Flux.error(new IllegalStateException("disk read failed"));

    assertThrowsDaprException(IllegalStateException.class, () -> previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).block(Duration.ofSeconds(5)));
    upload.resume();

    assertEquals(1, upload.sent.size());
    verify(upload.callStream).onError(any(IllegalStateException.class));
    verify(upload.callStream, times(0)).onCompleted();
  }

  @Test
  public void setBinaryFileServerErrorWhileNotReadyTest() {
    BinaryFileUpload upload = new BinaryFileUpload();
    AtomicBoolean cancelled = new AtomicBoolean();
    Flux<byte[]> content = Flux.<byte[]>never().doOnCancel(() -> cancelled.set(true));
    CompletableFuture<Void> result = previewClient.setBinaryFile(
        new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).toFuture();

    upload.response.get().onError(newStatusRuntimeException("ALREADY_EXISTS", "binary file already exists"));
    upload.resume();

    assertTrue(cancelled.get());
    assertEquals(1, upload.sent.size());
    ExecutionException error = assertThrows(ExecutionException.class, result::get);
    assertEquals("ALREADY_EXISTS", ((DaprException) error.getCause()).getErrorCode());
    verify(upload.callStream, times(0)).onCompleted();
  }

  @Test
  public void setBinaryFileReadyBeforeSubscriptionTest() {
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = mockSetBinaryFileStream();
    Flux<byte[]> content = Flux.range(0, 20000).map(value -> new byte[]{value.byteValue()});
    previewClient.setBinaryFile(new SetBinaryFileRequestAlpha1(
        "mystore", "file.bin", content)).block(Duration.ofSeconds(10));

    assertEquals(20001, sent.size());
    assertEquals(19999, sent.get(20000).getPayload().getSeq());
  }

  @Test
  public void setBinaryFileInProcessBackpressureTest() throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    AtomicReference<ServerCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>> serverCall =
        new AtomicReference<>();
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> received = new ArrayList<>();
    Server server = InProcessServerBuilder.forName(serverName).directExecutor()
        .addService(new DaprGrpc.DaprImplBase() {
          @Override
          public StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> setBinaryFileAlpha1(
              StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver) {
            ServerCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> call =
                (ServerCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) responseObserver;
            call.disableAutoRequest();
            call.request(1);
            serverCall.set(call);
            return new StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>() {
              @Override
              public void onNext(DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1 value) {
                received.add(value);
              }

              @Override
              public void onError(Throwable error) {
              }

              @Override
              public void onCompleted() {
                responseObserver.onNext(DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1.getDefaultInstance());
                responseObserver.onCompleted();
              }
            };
          }
        }).build().start();
    ManagedChannel grpcChannel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    try {
      DaprPreviewClient client = new DaprClientImpl(channel, DaprGrpc.newStub(grpcChannel), daprHttp,
          new DefaultObjectSerializer(), new DefaultObjectSerializer());
      AtomicInteger produced = new AtomicInteger();
      Flux<byte[]> content = Flux.range(0, 100).map(value -> {
        produced.incrementAndGet();
        return new byte[]{value.byteValue()};
      });
      CompletableFuture<Void> result = client.setBinaryFile(
          new SetBinaryFileRequestAlpha1("mystore", "file.bin", content)).toFuture();

      assertEquals(1, received.size());
      assertTrue(received.get(0).hasInitialRequest());
      assertTrue(produced.get() <= 2);
      for (int index = 0; index < 100; index++) {
        serverCall.get().request(1);
        assertEquals(index + 2, received.size());
        assertEquals(index, received.get(index + 1).getPayload().getSeq());
        assertTrue(produced.get() <= index + 3);
      }
      result.get(5, TimeUnit.SECONDS);
    } finally {
      grpcChannel.shutdownNow();
      server.shutdownNow();
      grpcChannel.awaitTermination(5, TimeUnit.SECONDS);
      server.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private class BinaryFileUpload {
    private final ClientCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> callStream =
        mock(ClientCallStreamObserver.class);
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicReference<Runnable> onReady = new AtomicReference<>();
    private final AtomicReference<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>> response =
        new AtomicReference<>();
    private final List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = new ArrayList<>();

    private BinaryFileUpload() {
      when(callStream.isReady()).thenAnswer(invocation -> ready.get());
      doAnswer(invocation -> {
        onReady.set(invocation.getArgument(0));
        onReady.get().run();
        return null;
      }).when(callStream).setOnReadyHandler(any());
      doAnswer(invocation -> {
        DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1 value = invocation.getArgument(0);
        if (value.hasPayload()) {
          ready.set(false);
        }
        sent.add(value);
        return null;
      }).when(callStream).onNext(any());
      doAnswer(invocation -> {
        StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> observer = invocation.getArgument(0);
        response.set(observer);
        if (observer instanceof ClientResponseObserver) {
          ((ClientResponseObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1,
              DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) observer).beforeStart(callStream);
        }
        doAnswer(completion -> {
          observer.onCompleted();
          return null;
        }).when(callStream).onCompleted();
        return callStream;
      }).when(daprStub).setBinaryFileAlpha1(any());
    }

    private void resume() {
      ready.set(true);
      onReady.get().run();
    }
  }

  /**
   * Makes {@code setBinaryFileAlpha1} return a fake request stream. The fake records every message.
   * When the client completes the request stream, the fake completes the response.
   */
  private List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> mockSetBinaryFileStream() {
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = new ArrayList<>();
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver =
          (StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) invocation.getArguments()[0];
      return prepareBinaryFileUpload(responseObserver,
          new StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>() {
            @Override
            public void onNext(DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1 value) {
              sent.add(value);
            }

            @Override
            public void onError(Throwable t) {
              responseObserver.onError(t);
            }

            @Override
            public void onCompleted() {
              responseObserver.onNext(DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1.getDefaultInstance());
              responseObserver.onCompleted();
            }
          });
    }).when(daprStub).setBinaryFileAlpha1(any());
    return sent;
  }

  private ClientCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> prepareBinaryFileUpload(
      StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver,
      StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> requestObserver) {
    ClientCallStreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> callStream =
        mock(ClientCallStreamObserver.class);
    when(callStream.isReady()).thenReturn(true);
    doAnswer(invocation -> {
      requestObserver.onNext(invocation.getArgument(0));
      return null;
    }).when(callStream).onNext(any());
    doAnswer(invocation -> {
      requestObserver.onError(invocation.getArgument(0));
      return null;
    }).when(callStream).onError(any());
    doAnswer(invocation -> {
      requestObserver.onCompleted();
      return null;
    }).when(callStream).onCompleted();
    if (responseObserver instanceof ClientResponseObserver) {
      ((ClientResponseObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1,
          DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) responseObserver).beforeStart(callStream);
    }
    return callStream;
  }

  @Test
  @DisplayName("getBinaryFile should not start the call when the subscriber cancels first")
  public void getBinaryFileEarlyCancelTest() {
    previewClient.getBinaryFile("mystore", "file.txt").subscribe(new BaseSubscriber<byte[]>() {
      @Override
      protected void hookOnSubscribe(Subscription subscription) {
        cancel();
      }
    });

    verify(daprStub, times(0)).getBinaryFileAlpha1(
        any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());
  }

  @Test
  @DisplayName("getBinaryFile should not report the CANCELLED error that follows a subscriber cancel")
  public void getBinaryFileCancelledErrorIsNotDroppedTest() {
    List<Throwable> dropped = new ArrayList<>();
    Hooks.onErrorDropped(dropped::add);
    try {
      ClientCallStreamObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1> callStream =
          mock(ClientCallStreamObserver.class);
      AtomicReference<StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>> observerRef =
          new AtomicReference<>();
      doAnswer((Answer<Void>) invocation -> {
        ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
            DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
            (ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
                DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
        observer.beforeStart(callStream);
        observerRef.set(observer);
        return null;
      }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

      reactor.core.Disposable download = previewClient.getBinaryFile("mystore", "file.txt").subscribe();
      download.dispose();
      // Like real gRPC: the cancelled call reports CANCELLED.
      observerRef.get().onError(Status.CANCELLED.asRuntimeException());

      verify(callStream).cancel(any(), any());
      assertTrue(dropped.isEmpty());
    } finally {
      Hooks.resetOnErrorDropped();
    }
  }

  @Test
  @DisplayName("getBinaryFile should not ask for more messages after empty chunks when demand is unbounded")
  public void getBinaryFileUnboundedDemandTest() throws Exception {
    ClientCallStreamObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1> callStream =
        mock(ClientCallStreamObserver.class);
    AtomicReference<StreamObserver<DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>> observerRef =
        new AtomicReference<>();
    doAnswer((Answer<Void>) invocation -> {
      ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
          DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1> observer =
          (ClientResponseObserver<DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1,
              DaprBinaryStoreProtos.GetBinaryFileResponseAlpha1>) invocation.getArguments()[1];
      observer.beforeStart(callStream);
      observerRef.set(observer);
      return null;
    }).when(daprStub).getBinaryFileAlpha1(any(DaprBinaryStoreProtos.GetBinaryFileRequestAlpha1.class), any());

    CompletableFuture<List<byte[]>> result =
        previewClient.getBinaryFile("mystore", "file.txt").collectList().toFuture();

    verify(callStream).request(Integer.MAX_VALUE);
    observerRef.get().onNext(binaryFileResponse("", 0));
    observerRef.get().onNext(binaryFileResponse("data", 1));
    observerRef.get().onCompleted();

    verify(callStream, times(0)).request(1);
    List<byte[]> chunks = result.get();
    assertEquals(1, chunks.size());
    assertArrayEquals("data".getBytes(StandardCharsets.UTF_8), chunks.get(0));
  }

  @Test
  @DisplayName("setBinaryFile should stop reading content when the server fails")
  public void setBinaryFileServerErrorDisposesContentTest() {
    AtomicReference<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>> responseRef =
        new AtomicReference<>();
    StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> requestObserver = mock(StreamObserver.class);
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation -> {
      responseRef.set(
          (StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) invocation.getArguments()[0]);
      return prepareBinaryFileUpload(responseRef.get(), requestObserver);
    }).when(daprStub).setBinaryFileAlpha1(any());

    AtomicBoolean contentCancelled = new AtomicBoolean();
    Flux<byte[]> content = Flux.<byte[]>never().doOnCancel(() -> contentCancelled.set(true));
    CompletableFuture<Void> result =
        previewClient.setBinaryFile(new SetBinaryFileRequestAlpha1("mystore", "file.txt", content)).toFuture();

    responseRef.get().onError(newStatusRuntimeException("ALREADY_EXISTS", "binary file already exists"));

    assertTrue(contentCancelled.get());
    ExecutionException error = assertThrows(ExecutionException.class, result::get);
    assertEquals("ALREADY_EXISTS", ((DaprException) error.getCause()).getErrorCode());
  }

  @Test
  @DisplayName("setBinaryFile should stop sending synchronous content when the server fails mid-upload")
  public void setBinaryFileSynchronousContentStopsOnServerErrorTest() {
    List<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1> sent = new ArrayList<>();
    doAnswer((Answer<StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>>) invocation -> {
      StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1> responseObserver =
          (StreamObserver<DaprBinaryStoreProtos.SetBinaryFileResponseAlpha1>) invocation.getArguments()[0];
      return prepareBinaryFileUpload(responseObserver,
          new StreamObserver<DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1>() {
            @Override
            public void onNext(DaprBinaryStoreProtos.SetBinaryFileRequestAlpha1 value) {
              sent.add(value);
              // The server rejects the file while the second payload is being sent.
              if (value.hasPayload() && value.getPayload().getSeq() == 1) {
                responseObserver.onError(newStatusRuntimeException("ALREADY_EXISTS", "binary file already exists"));
              }
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
          });
    }).when(daprStub).setBinaryFileAlpha1(any());

    // 100 KiB in one synchronous chunk: the SDK would send 4 payloads.
    byte[] content = new byte[100 * 1024];

    assertThrowsDaprException(
        StatusRuntimeException.class,
        "ALREADY_EXISTS",
        "ALREADY_EXISTS: binary file already exists",
        () -> previewClient.setBinaryFile("mystore", "large.bin", content, false).block());
    // The initial request and the first two payloads only.
    assertEquals(3, sent.size());
  }
}
