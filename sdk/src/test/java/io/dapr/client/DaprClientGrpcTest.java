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

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import io.dapr.client.domain.AppConnectionPropertiesHealthMetadata;
import io.dapr.client.domain.AppConnectionPropertiesMetadata;
import io.dapr.client.domain.ComponentMetadata;
import io.dapr.client.domain.ConfigurationItem;
import io.dapr.client.domain.ConstantFailurePolicy;
import io.dapr.client.domain.DaprMetadata;
import io.dapr.client.domain.DeleteJobRequest;
import io.dapr.client.domain.DeleteStateRequest;
import io.dapr.client.domain.DropFailurePolicy;
import io.dapr.client.domain.ExecuteStateTransactionRequest;
import io.dapr.client.domain.GetBulkStateRequest;
import io.dapr.client.domain.GetJobRequest;
import io.dapr.client.domain.GetJobResponse;
import io.dapr.client.domain.GetStateRequest;
import io.dapr.client.domain.InvokeBindingRequest;
import io.dapr.client.domain.JobSchedule;
import io.dapr.client.domain.PublishEventRequest;
import io.dapr.client.domain.RuleMetadata;
import io.dapr.client.domain.ScheduleJobRequest;
import io.dapr.client.domain.State;
import io.dapr.client.domain.StateOptions;
import io.dapr.client.domain.SubscribeConfigurationResponse;
import io.dapr.client.domain.SubscriptionMetadata;
import io.dapr.client.domain.TransactionalStateOperation;
import io.dapr.client.domain.UnsubscribeConfigurationRequest;
import io.dapr.client.domain.UnsubscribeConfigurationResponse;
import io.dapr.exceptions.DaprErrorDetails;
import io.dapr.exceptions.DaprException;
import io.dapr.exceptions.StateEtagMismatchException;
import io.dapr.serializer.DaprObjectSerializer;
import io.dapr.serializer.DefaultObjectSerializer;
import io.dapr.utils.TypeRef;
import io.dapr.v1.CommonProtos;
import io.dapr.v1.DaprBindingsProtos;
import io.dapr.v1.DaprConfigurationProtos;
import io.dapr.v1.DaprGrpc;
import io.dapr.v1.DaprJobsProtos;
import io.dapr.v1.DaprMetadataProtos;
import io.dapr.v1.DaprProtos;
import io.dapr.v1.DaprPubsubProtos;
import io.dapr.v1.DaprSecretProtos;
import io.dapr.v1.DaprStateProtos;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static io.dapr.utils.TestUtils.assertThrowsDaprException;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DaprClientGrpcTest {

  private static final String STATE_STORE_NAME = "MyStateStore";

  private static final String CONFIG_STORE_NAME = "MyConfigStore";

  private static final String SECRET_STORE_NAME = "MySecretStore";

  private GrpcChannelFacade channel;
  private DaprGrpc.DaprStub daprStub;
  private DaprHttp daprHttp;
  private DaprClient client;
  private ObjectSerializer serializer;

  @BeforeEach
  public void setup() throws IOException {
    channel = mock(GrpcChannelFacade.class);
    daprStub = mock(DaprGrpc.DaprStub.class);
    daprHttp = mock(DaprHttp.class);
    when(daprStub.withInterceptors(any())).thenReturn(daprStub);
    client = new DaprClientImpl(
        channel, daprStub, daprHttp, new DefaultObjectSerializer(), new DefaultObjectSerializer());
    serializer = new ObjectSerializer();
    doNothing().when(channel).close();
  }

  @AfterEach
  public void tearDown() throws Exception {
    client.close();
    verify(channel).close();
  }

  public static StatusRuntimeException newStatusRuntimeException(String statusCode, String message) {
    return new StatusRuntimeException(Status.fromCode(Status.Code.valueOf(statusCode)).withDescription(message));
  }

  public static StatusRuntimeException newStatusRuntimeException(String statusCode, String message, com.google.rpc.Status statusDetails) {
    com.google.rpc.Status status = com.google.rpc.Status.newBuilder()
        .setCode(Status.Code.valueOf(statusCode).value())
        .setMessage(message)
        .addAllDetails(statusDetails.getDetailsList())
        .build();

    return StatusProto.toStatusRuntimeException(status);
  }

  @Test
  public void publishEventExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw newStatusRuntimeException("INVALID_ARGUMENT", "bad bad argument");
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());

    assertThrowsDaprException(
            StatusRuntimeException.class,
            "INVALID_ARGUMENT",
            "INVALID_ARGUMENT: bad bad argument",
            () -> client.publishEvent("pubsubname","topic", "object").block());
  }

  @Test
  public void publishEventCallbackExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onError(newStatusRuntimeException("INVALID_ARGUMENT", "bad bad argument"));
      return null;
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());

    Mono<Void> result = client.publishEvent("pubsubname","topic", "object");

    assertThrowsDaprException(
        ExecutionException.class,
        "INVALID_ARGUMENT",
        "INVALID_ARGUMENT: bad bad argument",
        () -> result.block());
  }

  @Test
  public void publishEventSerializeException() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    client = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, new DefaultObjectSerializer());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());

    when(mockSerializer.serialize(any())).thenThrow(IOException.class);
    Mono<Void> result = client.publishEvent("pubsubname","topic", "{invalid-json");

    assertThrowsDaprException(
        IOException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void publishEventObjectTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest -> {
      if (!"application/json".equals(publishEventRequest.getDataContentType())) {
        return false;
      }

      if (!"{\"id\":1,\"value\":\"Event\"}".equals(new String(publishEventRequest.getData().toByteArray())) &&
          !"{\"value\":\"Event\",\"id\":1}".equals(new String(publishEventRequest.getData().toByteArray()))) {
        return false;
      }
      return true;
    }), any());

    MyObject event = new MyObject(1, "Event");
    Mono<Void> result = client.publishEvent("pubsubname", "topic", event);
    result.block();
  }

  @Test
  public void publishEventContentTypeOverrideTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest -> {
      if (!"text/plain".equals(publishEventRequest.getDataContentType())) {
        return false;
      }

      if (!"hello".equals(new String(publishEventRequest.getData().toByteArray()))) {
        return false;
      }
      return true;
    }), any());


    Mono<Void> result = client.publishEvent(
        new PublishEventRequest("pubsubname", "topic", "hello")
            .setContentType("text/plain"));
    result.block();
  }

  @Test
  public void publishEventTextContentTypeWithNumberTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest ->
        "text/plain".equals(publishEventRequest.getDataContentType())
            && "42".equals(new String(publishEventRequest.getData().toByteArray()))), any());

    client.publishEvent(new PublishEventRequest("pubsubname", "topic", 42).setContentType("text/plain")).block();
  }

  @Test
  public void publishEventTextContentTypeWithObjectFallsBackToSerializerTest() {
    MyObject event = new MyObject(1, "Event");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest -> {
      String data = new String(publishEventRequest.getData().toByteArray());
      return "text/plain".equals(publishEventRequest.getDataContentType())
          && ("{\"id\":1,\"value\":\"Event\"}".equals(data) || "{\"value\":\"Event\",\"id\":1}".equals(data));
    }), any());

    client.publishEvent(new PublishEventRequest("pubsubname", "topic", event).setContentType("text/plain")).block();
  }

  @Test
  public void publishEventTextContentTypeWithBooleanTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest ->
        "text/plain".equals(publishEventRequest.getDataContentType())
            && "true".equals(new String(publishEventRequest.getData().toByteArray()))), any());

    client.publishEvent(new PublishEventRequest("pubsubname", "topic", true).setContentType("text/plain")).block();
  }

  @Test
  public void publishEventNonTextContentTypeWithStringTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest ->
        "application/json".equals(publishEventRequest.getDataContentType())
            && "\"hello\"".equals(new String(publishEventRequest.getData().toByteArray()))), any());

    client.publishEvent(
        new PublishEventRequest("pubsubname", "topic", "hello").setContentType("application/json")).block();
  }

  @Test
  public void publishEventTextContentTypeWithCustomSerializerTest() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    when(mockSerializer.serialize("hello")).thenReturn("custom".getBytes());
    client = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, new DefaultObjectSerializer());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest ->
        "text/plain".equals(publishEventRequest.getDataContentType())
            && "custom".equals(new String(publishEventRequest.getData().toByteArray()))), any());

    client.publishEvent(new PublishEventRequest("pubsubname", "topic", "hello").setContentType("text/plain")).block();
  }

  @Test
  public void publishEventStringWithoutContentTypeTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(ArgumentMatchers.argThat(publishEventRequest ->
        "application/json".equals(publishEventRequest.getDataContentType())
            && "\"hello\"".equals(new String(publishEventRequest.getData().toByteArray()))), any());

    client.publishEvent("pubsubname", "topic", "hello").block();
  }

  @Test
  public void invokeBindingIllegalArgumentExceptionTest() {
    assertThrows(IllegalArgumentException.class, () -> {
      // empty binding name
      client.invokeBinding("", "MyOperation", "request".getBytes(), Collections.EMPTY_MAP).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null binding name
      client.invokeBinding(null, "MyOperation", "request".getBytes(), Collections.EMPTY_MAP).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null binding operation
      client.invokeBinding("BindingName", null, "request".getBytes(), Collections.EMPTY_MAP).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // empty binding operation
      client.invokeBinding("BindingName", "", "request".getBytes(), Collections.EMPTY_MAP).block();
    });
  }

  @Test
  public void publishEventTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());

    Mono<Void> result = client.publishEvent("pubsubname", "topic", "object");
    result.block();
  }

  @Test
  public void publishEventNoHotMono() {
    AtomicBoolean called = new AtomicBoolean(false);
    doAnswer((Answer<Void>) invocation -> {
      called.set(true);
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).publishEvent(any(DaprPubsubProtos.PublishEventRequest.class), any());
    client.publishEvent("pubsubname", "topic", "object");
    // Do not call block() on the mono above, so nothing should happen.
    assertFalse(called.get());
  }

  @Test
  public void invokeBindingSerializeException() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    client = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, new DefaultObjectSerializer());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    when(mockSerializer.serialize(any())).thenThrow(IOException.class);
    Mono<Void> result = client.invokeBinding("BindingName", "MyOperation", "request".getBytes(), Collections.EMPTY_MAP);

    assertThrowsDaprException(
        IOException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void invokeBindingExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    Mono<Void> result = client.invokeBinding("BindingName", "MyOperation", "request");

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void invokeBindingCallbackExceptionThrownTest() {
    RuntimeException ex = new RuntimeException("An Exception");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onError(ex);
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    Mono<Void> result = client.invokeBinding("BindingName", "MyOperation", "request");

    assertThrowsDaprException(
        ExecutionException.class,
        "UNKNOWN",
        "UNKNOWN: java.lang.RuntimeException: An Exception",
        () -> result.block());
  }

  @Test
  public void invokeBindingTest() throws IOException {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    Mono<Void> result = client.invokeBinding("BindingName", "MyOperation", "request");
    result.block();
  }

  @Test
  public void invokeBindingVoidReturnTest() throws IOException {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    var request = new InvokeBindingRequest("BindingName", "MyOperation");
    request.setData("request");
    Mono<Void> result = client.invokeBinding(request, null);
    result.block();
  }

  @Test
  public void invokeBindingByteArrayTest() {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(ByteString.copyFrom("OK".getBytes()));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    Mono<byte[]> result = client.invokeBinding("BindingName", "MyOperation", "request".getBytes(), Collections.EMPTY_MAP);

    assertEquals("OK", new String(result.block(), StandardCharsets.UTF_8));
  }

  @Test
  public void invokeBindingObjectTest() throws IOException {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    MyObject event = new MyObject(1, "Event");
    Mono<Void> result = client.invokeBinding("BindingName", "MyOperation", event);

    result.block();
  }

  @Test
  public void invokeBindingResponseObjectTest() throws IOException {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    MyObject event = new MyObject(1, "Event");
    Mono<String> result = client.invokeBinding("BindingName", "MyOperation", event, String.class);

    assertEquals("OK", result.block());
  }

  @Test
  public void getStateIllegalArgumentExceptionTest() {
    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.getState("", key, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.getState(null, key, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null key
      client.getState(STATE_STORE_NAME, (String) null, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // empty key
      client.getState(STATE_STORE_NAME, "", String.class).block();
    });
  }

  @Test
  public void invokeBindingResponseObjectTypeRefTest() throws IOException {
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    MyObject event = new MyObject(1, "Event");
    Mono<String> result = client.invokeBinding("BindingName", "MyOperation", event, TypeRef.get(String.class));

    assertEquals("OK", result.block());
  }

  @Test
  public void invokeBindingObjectNoHotMono() throws IOException {
    AtomicBoolean called = new AtomicBoolean(false);
    DaprBindingsProtos.InvokeBindingResponse.Builder responseBuilder =
        DaprBindingsProtos.InvokeBindingResponse.newBuilder().setData(serialize("OK"));
    doAnswer((Answer<Void>) invocation -> {
      called.set(true);
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(responseBuilder.build());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());
    MyObject event = new MyObject(1, "Event");
    client.invokeBinding("BindingName", "MyOperation", event);
    // Do not call block() on mono above, so nothing should happen.
    assertFalse(called.get());
  }

  @Test
  public void invokeBindingNullDataTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(DaprBindingsProtos.InvokeBindingResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    client.invokeBinding(new InvokeBindingRequest("BindingName", "MyOperation"), null).block();

    ArgumentCaptor<DaprBindingsProtos.InvokeBindingRequest> captor =
        ArgumentCaptor.forClass(DaprBindingsProtos.InvokeBindingRequest.class);
    verify(daprStub).invokeBinding(captor.capture(), any());
    assertTrue(captor.getValue().getData().isEmpty());
  }

  @Test
  public void invokeBindingErrorStatusCodeTest() {
    DaprBindingsProtos.InvokeBindingResponse response = DaprBindingsProtos.InvokeBindingResponse.newBuilder()
        .setData(ByteString.copyFromUtf8("bad request"))
        .putMetadata("statusCode", "400")
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(response);
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());

    Mono<String> result = client.invokeBinding("BindingName", "MyOperation", "request", String.class);

    DaprException exception = assertThrows(DaprException.class, result::block);
    assertEquals(400, exception.getHttpStatusCode());
    assertArrayEquals("bad request".getBytes(StandardCharsets.UTF_8), exception.getPayload());
  }

  @Test
  public void invokeBindingDeserializeExceptionTest() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    client = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, new DefaultObjectSerializer());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprBindingsProtos.InvokeBindingResponse> observer = (StreamObserver<DaprBindingsProtos.InvokeBindingResponse>) invocation.getArguments()[1];
      observer.onNext(DaprBindingsProtos.InvokeBindingResponse.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).invokeBinding(any(DaprBindingsProtos.InvokeBindingRequest.class), any());
    when(mockSerializer.deserialize(any(), any(TypeRef.class))).thenThrow(IOException.class);

    Mono<String> result = client.invokeBinding("BindingName", "MyOperation", "request", String.class);

    assertThrowsDaprException(
        IOException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void getStateExceptionThrownTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    Mono<State<String>> result = client.getState(STATE_STORE_NAME, key, String.class);

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void getStateCallbackExceptionThrownTest() {
    RuntimeException ex = new RuntimeException("An Exception");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onError(ex);
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    Mono<State<String>> result = client.getState(STATE_STORE_NAME, key, String.class);

    assertThrowsDaprException(
        ExecutionException.class,
        "UNKNOWN",
        "UNKNOWN: java.lang.RuntimeException: An Exception",
        () -> result.block());
  }

  @Test
  public void getStateStringValueNoOptionsTest() throws IOException {
    String etag = "ETag1";
    String key = "key1";
    String expectedValue = "Expected state";
    State<String> expectedState = buildStateKey(expectedValue, key, etag, new HashMap<>(), null);
    DaprStateProtos.GetStateResponse responseEnvelope = buildGetStateResponse(expectedValue, etag);
    doAnswer(invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    State<String> keyRequest = buildStateKey(null, key, etag, null);
    Mono<State<String>> result = client.getState(STATE_STORE_NAME, keyRequest, String.class);
    State<String> res = result.block();

    assertNotNull(res);
    assertEquals(expectedState, res);
  }

  @Test
  public void getStateStringValueNoHotMono() throws IOException {
    AtomicBoolean called = new AtomicBoolean(false);
    String etag = "ETag1";
    String key = "key1";
    String expectedValue = "Expected state";
    DaprStateProtos.GetStateResponse responseEnvelope = buildGetStateResponse(expectedValue, etag);
    doAnswer((Answer<Void>) invocation -> {
      called.set(true);
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    State<String> keyRequest = buildStateKey(null, key, etag, null);
    client.getState(STATE_STORE_NAME, keyRequest, String.class);
    // block() on the mono above is not called, so nothing should happen.
    assertFalse(called.get());
  }

  @Test
  public void getStateObjectValueWithOptionsTest() throws IOException {
    String etag = "ETag1";
    String key = "key1";
    MyObject expectedValue = new MyObject(1, "The Value");
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    State<MyObject> expectedState = buildStateKey(expectedValue, key, etag, new HashMap<>(), options);
    DaprStateProtos.GetStateResponse responseEnvelope = DaprStateProtos.GetStateResponse.newBuilder()
        .setData(serialize(expectedValue))
        .setEtag(etag)
        .build();
    State<MyObject> keyRequest = buildStateKey(null, key, etag, new HashMap<>(), options);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    Mono<State<MyObject>> result = client.getState(STATE_STORE_NAME, keyRequest, MyObject.class);
    State<MyObject> res = result.block();

    assertNotNull(res);
    assertEquals(expectedState, res);
  }

  @Test
  public void getStatesIllegalArgumentExceptionTest() {
    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.getBulkState("", Collections.singletonList("100"), String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.getBulkState(null, Collections.singletonList("100"), String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null key
      // null pointer exception due to keys being converted to an unmodifiable list
      client.getBulkState(STATE_STORE_NAME, null, String.class).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // empty key list
      client.getBulkState(STATE_STORE_NAME, Collections.emptyList(), String.class).block();
    });
    // negative parallelism
    GetBulkStateRequest req = new GetBulkStateRequest(STATE_STORE_NAME, Collections.singletonList("100"))
        .setMetadata(new HashMap<>())
        .setParallelism(-1);
    assertThrows(IllegalArgumentException.class, () -> client.getBulkState(req, TypeRef.BOOLEAN).block());
  }

  @Test
  public void getStateObjectValueWithMetadataTest() throws IOException {
    String etag = "ETag1";
    String key = "key1";
    MyObject expectedValue = new MyObject(1, "The Value");
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Map<String, String> metadata = new HashMap<>();
    metadata.put("key_1", "val_1");
    State<MyObject> expectedState = buildStateKey(expectedValue, key, etag, new HashMap<>(), options);
    DaprStateProtos.GetStateResponse responseEnvelope = DaprStateProtos.GetStateResponse.newBuilder()
        .setData(serialize(expectedValue))
        .setEtag(etag)
        .build();
    GetStateRequest request = new GetStateRequest(STATE_STORE_NAME, key)
        .setMetadata(metadata)
        .setStateOptions(options);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    Mono<State<MyObject>> result = client.getState(request, TypeRef.get(MyObject.class));
    State<MyObject> res = result.block();
    assertNotNull(res);
    assertEquals(expectedState, res);
  }

  @Test
  public void getStateObjectValueWithOptionsNoConcurrencyTest() throws IOException {
    String etag = "ETag1";
    String key = "key1";
    MyObject expectedValue = new MyObject(1, "The Value");
    StateOptions options = new StateOptions(null, StateOptions.Concurrency.FIRST_WRITE);
    State<MyObject> expectedState = buildStateKey(expectedValue, key, etag, new HashMap<>(), options);
    DaprStateProtos.GetStateResponse responseEnvelope = DaprStateProtos.GetStateResponse.newBuilder()
        .setData(serialize(expectedValue))
        .setEtag(etag)
        .build();
    State<MyObject> keyRequest = buildStateKey(null, key, etag, new HashMap<>(), options);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(any(DaprStateProtos.GetStateRequest.class), any());

    Mono<State<MyObject>> result = client.getState(STATE_STORE_NAME, keyRequest, MyObject.class);

    assertEquals(expectedState, result.block());
  }

  @Test
  public void getStatesString() throws IOException {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    metadata.put("meta2", "value2");
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setData(serialize("hello world"))
            .setKey("100")
            .putAllMetadata(metadata)
            .setEtag("1")
            .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setKey("200")
            .setError("not found")
            .build())
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<String>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), String.class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertEquals("hello world", result.stream().findFirst().get().getValue());
    assertEquals(metadata, result.stream().findFirst().get().getMetadata());
    assertEquals("1", result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void getStatesInteger() throws IOException {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setData(serialize(1234))
            .setKey("100")
            .putAllMetadata(metadata)
            .setEtag("1")
            .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setKey("200")
            .setError("not found")
            .build())
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());
    List<State<Integer>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), int.class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertEquals(1234, (int)result.stream().findFirst().get().getValue());
    assertEquals(metadata, result.stream().findFirst().get().getMetadata());
    assertEquals("1", result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void getStatesBoolean() throws IOException {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setData(serialize(true))
            .setKey("100")
            .putAllMetadata(metadata)
            .setEtag("1")
            .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setKey("200")
            .setError("not found")
            .build())
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<Boolean>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), boolean.class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertEquals(true, result.stream().findFirst().get().getValue());
    assertEquals(metadata, result.stream().findFirst().get().getMetadata());
    assertEquals("1", result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void getStatesByteArray() throws IOException {
    Map<String, String> metadata = new HashMap<>();
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setData(serialize(new byte[]{1, 2, 3}))
            .setKey("100")
            .putAllMetadata(metadata)
            .setEtag("1")
            .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setKey("200")
            .setError("not found")
            .build())
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<byte[]>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), byte[].class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertArrayEquals(new byte[]{1, 2, 3}, result.stream().findFirst().get().getValue());
    assertEquals(0, result.stream().findFirst().get().getMetadata().size());
    assertEquals("1", result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void deleteStateIllegalArgumentExceptionTest() {
    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.deleteState("", key.getKey(), "etag", null).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.deleteState(null, key.getKey(), "etag", null).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.deleteState(STATE_STORE_NAME, null, "etag", null).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.deleteState(STATE_STORE_NAME, "", "etag", null).block();
    });
  }

  @Test
  public void getStatesObject() throws IOException {
    MyObject object = new MyObject(1, "Event");
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setData(serialize(object))
            .setKey("100")
            .setEtag("1")
            .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
            .setKey("200")
            .setError("not found")
            .build())
        .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<MyObject>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), MyObject.class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertEquals(object, result.stream().findFirst().get().getValue());
    assertEquals(0, result.stream().findFirst().get().getMetadata().size());
    assertEquals("1", result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void deleteStateExceptionThrowTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, key.getKey(), key.getEtag(), key.getOptions());

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void deleteStateCallbackExcpetionThrownTest() {
    RuntimeException ex = new RuntimeException("An Exception");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onError(ex);
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, key.getKey(), key.getEtag(), key.getOptions());

    assertThrowsDaprException(
        ExecutionException.class,
        "UNKNOWN",
        "UNKNOWN: java.lang.RuntimeException: An Exception",
        () -> result.block());
  }

  @Test
  public void deleteStateNoOptionsTest() {
    String etag = "ETag1";
    String key = "key1";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> stateKey = buildStateKey(null, key, etag, null);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, stateKey.getKey(), stateKey.getEtag(),
        stateKey.getOptions());
    result.block();
  }

  @Test
  public void deleteStateTest() {
    String etag = "ETag1";
    String key = "key1";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> stateKey = buildStateKey(null, key, etag, options);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, stateKey.getKey(), stateKey.getEtag(),
      stateKey.getOptions());
    result.block();
  }

  @Test
  public void deleteStateWithMetadata() {
    String etag = "ETag1";
    String key = "key1";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Map<String, String> metadata = new HashMap<>();
    metadata.put("key_1", "val_1");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    DeleteStateRequest request = new DeleteStateRequest(STATE_STORE_NAME, key);
    request.setEtag(etag)
        .setStateOptions(options)
        .setMetadata(metadata);
    Mono<Void> result = client.deleteState(request);
    result.block();
  }

  @Test
  public void deleteStateTestNoHotMono() {
    AtomicBoolean called = new AtomicBoolean(false);
    String etag = "ETag1";
    String key = "key1";
    StateOptions options = buildStateOptions(null, StateOptions.Concurrency.FIRST_WRITE);
    doAnswer((Answer<Void>) invocation -> {
      called.set(true);
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> stateKey = buildStateKey(null, key, etag, options);
    client.deleteState(STATE_STORE_NAME, stateKey.getKey(), stateKey.getEtag(),
            stateKey.getOptions());
    // Do not call result.block(), so nothing should happen.
    assertFalse(called.get());
  }

  @Test
  public void executeTransactionIllegalArgumentExceptionTest() {
    State<String> key = buildStateKey(null, "Key1", "ETag1", null);
    TransactionalStateOperation<String> upsertOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        key);
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.executeStateTransaction("", Collections.singletonList(upsertOperation)).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null state store name
      client.executeStateTransaction(null, Collections.singletonList(upsertOperation)).block();
    });
  }

  @Test
  public void deleteStateNoConsistencyTest() {
    String etag = "ETag1";
    String key = "key1";
    StateOptions options = buildStateOptions(null, StateOptions.Concurrency.FIRST_WRITE);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> stateKey = buildStateKey(null, key, etag, options);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, stateKey.getKey(), stateKey.getEtag(),
        stateKey.getOptions());
    result.block();
  }

  @Test
  public void deleteStateNoConcurrencyTest() {
    String etag = "ETag1";
    String key = "key1";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());

    State<String> stateKey = buildStateKey(null, key, etag, options);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, stateKey.getKey(), stateKey.getEtag(),
        stateKey.getOptions());
    result.block();
  }

  @Test
  public void executeTransactionSerializerExceptionTest() throws IOException {
    DaprObjectSerializer mockSerializer = mock(DaprObjectSerializer.class);
    client = new DaprClientImpl(channel, daprStub, daprHttp, mockSerializer, mockSerializer);
    String etag = "ETag1";
    String key = "key1";
    String data = "my data";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());


    when(mockSerializer.serialize(any())).thenThrow(IOException.class);
    State<String> stateKey = buildStateKey(data, key, etag, options);
    TransactionalStateOperation<String> upsertOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        stateKey);
    ExecuteStateTransactionRequest request = new ExecuteStateTransactionRequest(STATE_STORE_NAME)
        .setOperations(Collections.singletonList(upsertOperation));
    Mono<Void> result = client.executeStateTransaction(request);

    assertThrowsDaprException(
        IOException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void executeTransactionWithMetadataTest() {
    String etag = "ETag1";
    String key = "key1";
    String data = "my data";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    State<String> stateKey = buildStateKey(data, key, etag, options);
    TransactionalStateOperation<String> upsertOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        stateKey);
    TransactionalStateOperation<String> deleteOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.DELETE,
        new State<>("testKey"));
    Map<String, String> metadata = new HashMap<>();
    metadata.put("testKey", "testValue");
    ExecuteStateTransactionRequest request = new ExecuteStateTransactionRequest(STATE_STORE_NAME)
        .setOperations(Arrays.asList(upsertOperation, deleteOperation))
        .setMetadata(metadata);
    Mono<Void> result = client.executeStateTransaction(request);
    result.block();
  }

  @Test
  public void executeTransactionTest() {
    String etag = "ETag1";
    String key = "key1";
    String data = "my data";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    State<String> stateKey = buildStateKey(data, key, etag, options);
    TransactionalStateOperation<String> upsertOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        stateKey);
    TransactionalStateOperation<String> deleteOperation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.DELETE,
        new State<>("testKey")
    );
    Mono<Void> result = client.executeStateTransaction(STATE_STORE_NAME, Arrays.asList(upsertOperation, deleteOperation));
    result.block();
  }

  @Test
  public void saveStatesIllegalArgumentExceptionTest() {
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.saveBulkState("", Collections.emptyList()).block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // empty state store name
      client.saveBulkState(null, Collections.emptyList()).block();
    });
  }

  @Test
  public void executeTransactionExceptionThrownTest() {
    String etag = "ETag1";
    String key = "key1";
    String data = "my data";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    State<String> stateKey = buildStateKey(data, key, etag, options);
    TransactionalStateOperation<String> operation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        stateKey);
    Mono<Void> result = client.executeStateTransaction(STATE_STORE_NAME, Collections.singletonList(operation));

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void executeTransactionCallbackExceptionTest() {
    String etag = "ETag1";
    String key = "key1";
    String data = "my data";
    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    RuntimeException ex = new RuntimeException("ex");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onError(ex);
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    State<String> stateKey = buildStateKey(data, key, etag, options);
    TransactionalStateOperation<String> operation = new TransactionalStateOperation<>(
        TransactionalStateOperation.OperationType.UPSERT,
        stateKey);
    Mono<Void> result = client.executeStateTransaction(STATE_STORE_NAME, Collections.singletonList(operation));

    assertThrowsDaprException(
        ExecutionException.class,
        "UNKNOWN",
        "UNKNOWN: java.lang.RuntimeException: ex",
        () -> result.block());
  }

  @Test
  public void saveBulkStateTestNullEtag() {
    List<State<?>> states = new ArrayList<State<?>>();
    states.add(new State<String>("null_etag_key", "null_etag_value", null, (StateOptions)null));
    states.add(new State<String>("empty_etag_key", "empty_etag_value", "", (StateOptions)null));

    ArgumentCaptor<DaprStateProtos.SaveStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.SaveStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(argument.capture(), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.saveBulkState(STATE_STORE_NAME, states);

    result.block();
    assertFalse(argument.getValue().getStates(0).hasEtag());
    assertTrue(argument.getValue().getStates(1).hasEtag());
    assertEquals("", argument.getValue().getStates(1).getEtag().getValue());
  }

  @Test
  public void saveStateExceptionThrownTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, null);

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void saveStateCallbackExceptionThrownTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    RuntimeException ex = new RuntimeException("An Exception");
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onError(ex);
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, null);

    assertThrowsDaprException(
        ExecutionException.class,
        "UNKNOWN",
        "UNKNOWN: java.lang.RuntimeException: An Exception",
        () -> result.block());
  }

  @Test
  public void stateEtagMismatchTest() {
    StatusRuntimeException aborted = newStatusRuntimeException("ABORTED", "possible etag mismatch",
        com.google.rpc.Status.newBuilder()
            .addDetails(Any.pack(com.google.rpc.ErrorInfo.newBuilder().setReason("ERR_STATE_SAVE").build()))
            .build());
    failStateCalls(aborted);

    for (Mono<Void> call : stateCallsWithEtag()) {
      StateEtagMismatchException exception = assertThrows(StateEtagMismatchException.class, call::block);
      // The same values as in the DaprException that was thrown before.
      DaprException expected = (DaprException) DaprException.propagate(new ExecutionException(aborted));
      assertEquals("ABORTED", exception.getErrorCode());
      assertEquals("ABORTED: possible etag mismatch", exception.getMessage());
      assertEquals(expected.getMessage(), exception.getMessage());
      assertEquals("ERR_STATE_SAVE", exception.getErrorDetails().get(
          DaprErrorDetails.ErrorDetailType.ERROR_INFO, "reason", TypeRef.STRING));
      assertArrayEquals(expected.getPayload(), exception.getPayload());
      assertEquals(expected.getHttpStatusCode(), exception.getHttpStatusCode());
      assertEquals(ExecutionException.class, exception.getCause().getClass());
      assertSame(aborted, exception.getCause().getCause());
    }
  }

  @Test
  public void stateErrorOtherThanEtagMismatchTest() {
    failStateCalls(newStatusRuntimeException("INTERNAL", "failed saving state"));

    for (Mono<Void> call : stateCallsWithEtag()) {
      DaprException exception = assertThrows(DaprException.class, call::block);
      assertEquals(DaprException.class, exception.getClass());
      assertEquals("INTERNAL: failed saving state", exception.getMessage());
    }
  }

  @Test
  public void executeTransactionAbortedIsNoEtagMismatchTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onError(newStatusRuntimeException("ABORTED", "aborted"));
      return null;
    }).when(daprStub).executeStateTransaction(any(DaprStateProtos.ExecuteStateTransactionRequest.class), any());

    Mono<Void> call = client.executeStateTransaction(STATE_STORE_NAME, Collections.singletonList(
        new TransactionalStateOperation<>(TransactionalStateOperation.OperationType.UPSERT,
            new State<>("key1", "value", "etag"))));

    assertEquals(DaprException.class, assertThrows(DaprException.class, call::block).getClass());
  }

  private void failStateCalls(StatusRuntimeException error) {
    Answer<Void> answer = invocation -> {
      StreamObserver<Empty> observer = invocation.getArgument(1);
      observer.onError(error);
      return null;
    };
    doAnswer(answer).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());
    doAnswer(answer).when(daprStub).deleteState(any(DaprStateProtos.DeleteStateRequest.class), any());
  }

  private List<Mono<Void>> stateCallsWithEtag() {
    return Arrays.asList(
        client.saveState(STATE_STORE_NAME, "key1", "etag", "value", null),
        client.saveBulkState(STATE_STORE_NAME, Collections.singletonList(new State<>("key1", "value", "etag"))),
        client.deleteState(STATE_STORE_NAME, "key1", "etag", null));
  }

  @Test
  public void saveStateNoOptionsTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());


    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, null);
    result.block();
  }

  @Test
  public void saveStateWithMetaTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    Map<String, String> metadata = new HashMap<>();
    metadata.put("custom", "customValue");
    ArgumentCaptor<DaprStateProtos.SaveStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.SaveStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(argument.capture(), any());


    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, metadata,null);
    result.block();
    assertEquals("customValue", argument.getValue().getStates(0).getMetadata().get("custom"));
  }

  @Test
  public void saveStateWithMetaContentTypeTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    Map<String, String> metadata = new HashMap<>();
    ArgumentCaptor<DaprStateProtos.SaveStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.SaveStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(argument.capture(), any());


    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, metadata,null);
    result.block();
    assertEquals("application/json", argument.getValue().getStates(0).getMetadata().get("contentType"));
  }

  @Test
  public void saveStateWithMetaEmptyTest() {
    String key = "key1";
    String etag = "ETag1";
    ArgumentCaptor<DaprStateProtos.SaveStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.SaveStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(argument.capture(), any());

    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, null, null,null);
    result.block();
    assertTrue(argument.getValue().getStates(0).getMetadata().keySet().isEmpty());
  }

  @Test
  public void saveStateTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
    result.block();
  }

  @Test
  public void saveStateTestNullEtag() {
    String key = "key1";
    String etag = null;
    String value = "State value";
    ArgumentCaptor<DaprStateProtos.SaveStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.SaveStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(argument.capture(), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);

    result.block();
    assertFalse(argument.getValue().getStates(0).hasEtag());
  }

  @Test
  public void saveStateTestNoHotMono() {
    AtomicBoolean called = new AtomicBoolean(false);
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      called.set(true);
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    client.saveState(STATE_STORE_NAME, key, etag, value, options);
    // No call to result.block(), so nothing should happen.
    assertFalse(called.get());
  }

  @Test
  public void saveStateNoConsistencyTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = buildStateOptions(null, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
    result.block();
  }

  private <T> State<T> buildStateKey(T value, String key, String etag, StateOptions options) {
    return new State<>(key, value, etag, options);
  }

  private <T> State<T> buildStateKey(T value, String key, String etag, Map<String, String> metadata, StateOptions options) {
    return new State<>(key, value, etag, metadata, options);
  }

  @Test
  public void saveStateNoConcurrencyTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, null);
    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
    result.block();
  }

  @Test
  public void saveStateNoRetryPolicyTest() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
    result.block();
  }

  /**
   * The purpose of this test is to show that it doesn't matter when the client is called, the actual coll to DAPR
   * will be done when the output Mono response call the Mono.block method.
   * Like for instance if you call getState, without blocking for the response, and then call delete for the same
   * state you just retrieved but block for the delete response, when later you block for the response of the getState,
   * you will not find the state.
   * <p>This test will execute the following flow:</p>
   * <ol>
   *   <li>Execute client getState for Key=key1</li>
   *   <li>Block for result to the the state</li>
   *   <li>Assert the Returned State is the expected to key1</li>
   *   <li>Execute client getState for Key=key2</li>
   *   <li>Execute client deleteState for Key=key2</li>
   *   <li>Block for deleteState call.</li>
   *   <li>Block for getState for Key=key2 and Assert they 2 was not found.</li>
   * </ol>
   *
   * @throws Exception - Test will fail if any unexpected exception is being thrown.
   */

  @Test
  public void getStateThenDelete() throws Exception {
    String etag = "ETag1";
    String key1 = "key1";
    String expectedValue1 = "Expected state 1";
    String key2 = "key2";
    String expectedValue2 = "Expected state 2";
    State<String> expectedState1 = buildStateKey(expectedValue1, key1, etag, new HashMap<>(), null);
    State<String> expectedState2 = buildStateKey(expectedValue2, key2, etag, new HashMap<>(), null);
    Map<String, DaprStateProtos.GetStateResponse> futuresMap = new HashMap<>();
    futuresMap.put(key1, buildFutureGetStateEnvelop(expectedValue1, etag));
    futuresMap.put(key2, buildFutureGetStateEnvelop(expectedValue2, etag));

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(futuresMap.get(key1));
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(argThat(new GetStateRequestKeyMatcher(key1)), any());
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(futuresMap.get(key2));
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(argThat(new GetStateRequestKeyMatcher(key2)), any());

    State<String> keyRequest1 = buildStateKey(null, key1, etag, null);
    Mono<State<String>> resultGet1 = client.getState(STATE_STORE_NAME, keyRequest1, String.class);
    assertEquals(expectedState1, resultGet1.block());
    State<String> keyRequest2 = buildStateKey(null, key2, etag, null);
    Mono<State<String>> resultGet2 = client.getState(STATE_STORE_NAME, keyRequest2, String.class);
    assertEquals(expectedState2, resultGet2.block());

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(any(io.dapr.v1.DaprStateProtos.DeleteStateRequest.class), any());

    Mono<Void> resultDelete = client.deleteState(STATE_STORE_NAME, keyRequest2.getKey(), keyRequest2.getEtag(),
        keyRequest2.getOptions());
    resultDelete.block();
  }

  @Test
  public void deleteStateNullEtag() {
    String key = "key1";
    String etag = null;
    ArgumentCaptor<DaprStateProtos.DeleteStateRequest> argument = ArgumentCaptor.forClass(DaprStateProtos.DeleteStateRequest.class);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).deleteState(argument.capture(), any());

    StateOptions options = buildStateOptions(StateOptions.Consistency.STRONG, StateOptions.Concurrency.FIRST_WRITE);
    Mono<Void> result = client.deleteState(STATE_STORE_NAME, key, etag, options);

    result.block();
    assertFalse(argument.getValue().hasEtag());
  }

  @Test
  public void getStateNullEtag() throws Exception {
    String etag = null;
    String key1 = "key1";
    String expectedValue1 = "Expected state 1";
    State<String> expectedState1 = buildStateKey(expectedValue1, key1, etag, new HashMap<>(), null);
    Map<String, DaprStateProtos.GetStateResponse> futuresMap = new HashMap<>();
    DaprStateProtos.GetStateResponse envelope = DaprStateProtos.GetStateResponse.newBuilder()
            .setData(serialize(expectedValue1))
            .build();
    futuresMap.put(key1, envelope);
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetStateResponse> observer = (StreamObserver<DaprStateProtos.GetStateResponse>) invocation.getArguments()[1];
      observer.onNext(futuresMap.get(key1));
      observer.onCompleted();
      return null;
    }).when(daprStub).getState(argThat(new GetStateRequestKeyMatcher(key1)), any());

    State<String> keyRequest1 = buildStateKey(null, key1, null, null);
    Mono<State<String>> resultGet1 = client.getState(STATE_STORE_NAME, keyRequest1, String.class);
    assertEquals(expectedState1, resultGet1.block());
  }

  @Test
  public void getBulkStateNullEtag() throws Exception {
    DaprStateProtos.GetBulkStateResponse responseEnvelope = DaprStateProtos.GetBulkStateResponse.newBuilder()
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
                    .setData(serialize("hello world"))
                    .setKey("100")
                    .build())
        .addItems(DaprStateProtos.BulkStateItem.newBuilder()
                    .setKey("200")
                    .setEtag("")
                    .setError("not found")
                    .build())
            .build();
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprStateProtos.GetBulkStateResponse> observer = (StreamObserver<DaprStateProtos.GetBulkStateResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkState(any(DaprStateProtos.GetBulkStateRequest.class), any());

    List<State<String>> result = client.getBulkState(STATE_STORE_NAME, Arrays.asList("100", "200"), String.class).block();

    assertEquals(2, result.size());
    assertEquals("100", result.stream().findFirst().get().getKey());
    assertEquals("hello world", result.stream().findFirst().get().getValue());
    assertNull(result.stream().findFirst().get().getEtag());
    assertNull(result.stream().findFirst().get().getError());
    assertEquals("200", result.stream().skip(1).findFirst().get().getKey());
    assertNull(result.stream().skip(1).findFirst().get().getValue());
    assertNull(result.stream().skip(1).findFirst().get().getEtag());
    assertEquals("not found", result.stream().skip(1).findFirst().get().getError());
  }

  @Test
  public void getSecrets() {
    String expectedKey = "attributeKey";
    String expectedValue = "Expected secret value";
    DaprSecretProtos.GetSecretResponse responseEnvelope = buildGetSecretResponse(expectedKey, expectedValue);

    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetSecretRequest req = invocation.getArgument(0);
      assertEquals("key", req.getKey());
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals(0, req.getMetadataCount());

      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = (StreamObserver<DaprSecretProtos.GetSecretResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    Map<String, String> result = client.getSecret(SECRET_STORE_NAME, "key").block();

    assertEquals(1, result.size());
    assertEquals(expectedValue, result.get(expectedKey));
  }

  @Test
  public void getSecretsIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> {
      // empty secret store name
      client.getSecret("", "key").block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null secret store name
      client.getSecret(null, "key").block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // empty key
      client.getSecret(SECRET_STORE_NAME, "").block();
    });
    assertThrows(IllegalArgumentException.class, () -> {
      // null key
      client.getSecret(SECRET_STORE_NAME, null).block();
    });
  }

  @Test
  public void getSecretsEmptyResponse() {
    DaprSecretProtos.GetSecretResponse responseEnvelope = buildGetSecretResponse();

    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetSecretRequest req = invocation.getArgument(0);
      assertEquals("key", req.getKey());
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals(0, req.getMetadataCount());

      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = (StreamObserver<DaprSecretProtos.GetSecretResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    Map<String, String> result = client.getSecret(SECRET_STORE_NAME, "key").block();

    assertTrue(result.isEmpty());
  }

  @Test
  public void getSecretsException() {
    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetSecretRequest req = invocation.getArgument(0);
      assertEquals("key", req.getKey());
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals(0, req.getMetadataCount());

      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = (StreamObserver<DaprSecretProtos.GetSecretResponse>) invocation.getArguments()[1];
      observer.onError(new RuntimeException());
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    assertThrowsDaprException(ExecutionException.class, () -> client.getSecret(SECRET_STORE_NAME, "key").block());
  }

  @Test
  public void getSecretsWithMetadata() {
    String expectedKey = "attributeKey";
    String expectedValue = "Expected secret value";
    DaprSecretProtos.GetSecretResponse responseEnvelope = buildGetSecretResponse(expectedKey, expectedValue);
    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetSecretRequest req = invocation.getArgument(0);
      assertEquals("key", req.getKey());
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals("metavalue", req.getMetadataMap().get("metakey"));

      StreamObserver<DaprSecretProtos.GetSecretResponse> observer = (StreamObserver<DaprSecretProtos.GetSecretResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getSecret(any(DaprSecretProtos.GetSecretRequest.class), any());

    Map<String, String> result = client.getSecret(
      SECRET_STORE_NAME,
      "key",
      Collections.singletonMap("metakey", "metavalue")).block();

    assertEquals(1, result.size());
    assertEquals(expectedValue, result.get(expectedKey));
  }

  @Test
  public void getConfigurationTestErrorScenario() {
    assertThrows(IllegalArgumentException.class, () -> {
      client.getConfiguration("", "key").block();
    });
  }

  @Test
  public void getBulkSecrets() {
    DaprSecretProtos.GetBulkSecretResponse responseEnvelope = buildGetBulkSecretResponse(
        new HashMap<String, Map<String, String>>() {{
          put("one", Collections.singletonMap("mysecretkey", "mysecretvalue"));
          put("two", new HashMap<String, String>() {{
            put("a", "1");
            put("b", "2");
          }});
        }});

    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetBulkSecretRequest req = invocation.getArgument(0);
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals(0, req.getMetadataCount());

      StreamObserver<DaprSecretProtos.GetBulkSecretResponse> observer =
          (StreamObserver<DaprSecretProtos.GetBulkSecretResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkSecret(any(DaprSecretProtos.GetBulkSecretRequest.class), any());

    Map<String, Map<String, String>> secrets = client.getBulkSecret(SECRET_STORE_NAME).block();

    assertEquals(2, secrets.size());
    assertEquals(1, secrets.get("one").size());
    assertEquals("mysecretvalue", secrets.get("one").get("mysecretkey"));
    assertEquals(2, secrets.get("two").size());
    assertEquals("1", secrets.get("two").get("a"));
    assertEquals("2", secrets.get("two").get("b"));
  }

  @Test
  public void getBulkSecretsWithMetadata() {
    DaprSecretProtos.GetBulkSecretResponse responseEnvelope = buildGetBulkSecretResponse(
        new HashMap<String, Map<String, String>>() {{
          put("one", Collections.singletonMap("mysecretkey", "mysecretvalue"));
          put("two", new HashMap<String, String>() {{
            put("a", "1");
            put("b", "2");
          }});
        }});

    doAnswer((Answer<Void>) invocation -> {
      DaprSecretProtos.GetBulkSecretRequest req = invocation.getArgument(0);
      assertEquals(SECRET_STORE_NAME, req.getStoreName());
      assertEquals(1, req.getMetadataCount());
      assertEquals("metavalue", req.getMetadataOrThrow("metakey"));

      StreamObserver<DaprSecretProtos.GetBulkSecretResponse> observer =
          (StreamObserver<DaprSecretProtos.GetBulkSecretResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getBulkSecret(any(DaprSecretProtos.GetBulkSecretRequest.class), any());

    Map<String, Map<String, String>> secrets = client.getBulkSecret(
        SECRET_STORE_NAME, Collections.singletonMap("metakey", "metavalue")).block();

    assertEquals(2, secrets.size());
    assertEquals(1, secrets.get("one").size());
    assertEquals("mysecretvalue", secrets.get("one").get("mysecretkey"));
    assertEquals(2, secrets.get("two").size());
    assertEquals("1", secrets.get("two").get("a"));
    assertEquals("2", secrets.get("two").get("b"));
  }

  @Test
  public void getSingleConfigurationTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.GetConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.GetConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(getSingleMockResponse());
      observer.onCompleted();
      return null;
    }).when(daprStub).getConfiguration(any(DaprConfigurationProtos.GetConfigurationRequest.class), any());

    ConfigurationItem ci = client.getConfiguration(CONFIG_STORE_NAME, "configkey1").block();
    assertEquals("configvalue1", ci.getValue());
    assertEquals("1", ci.getVersion());
  }

  @Test
  public void getSingleConfigurationWithMetadataTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.GetConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.GetConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(getSingleMockResponse());
      observer.onCompleted();
      return null;
    }).when(daprStub).getConfiguration(any(DaprConfigurationProtos.GetConfigurationRequest.class), any());

    Map<String, String> reqMetadata = new HashMap<>();
    reqMetadata.put("meta1", "value1");
    ConfigurationItem ci = client.getConfiguration(CONFIG_STORE_NAME, "configkey1", reqMetadata).block();
    assertEquals("configvalue1", ci.getValue());
    assertEquals("1", ci.getVersion());
  }

  @Test
  public void getMultipleConfigurationTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.GetConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.GetConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(getMultipleMockResponse());
      observer.onCompleted();
      return null;
    }).when(daprStub).getConfiguration(any(DaprConfigurationProtos.GetConfigurationRequest.class), any());

    Map<String, ConfigurationItem> cis = client.getConfiguration(CONFIG_STORE_NAME, "configkey1","configkey2").block();
    assertEquals(2, cis.size());
    assertTrue(cis.containsKey("configkey1"), "configkey1");
    assertEquals("configvalue1", cis.get("configkey1").getValue());
    assertEquals("1", cis.get("configkey1").getVersion());
    assertTrue(cis.containsKey("configkey2"), "configkey2");
    assertEquals("configvalue2", cis.get("configkey2").getValue());
    assertEquals("1", cis.get("configkey2").getVersion());
  }

  @Test
  public void getMultipleConfigurationWithMetadataTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.GetConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.GetConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(getMultipleMockResponse());
      observer.onCompleted();
      return null;
    }).when(daprStub).getConfiguration(any(DaprConfigurationProtos.GetConfigurationRequest.class), any());

    Map<String, String> reqMetadata = new HashMap<>();
    reqMetadata.put("meta1", "value1");
    List<String> keys = Arrays.asList("configkey1","configkey2");
    Map<String, ConfigurationItem> cis = client.getConfiguration(CONFIG_STORE_NAME, keys, reqMetadata).block();
    assertEquals(2, cis.size());
    assertTrue(cis.containsKey("configkey1"), "configkey1");
    assertEquals("configvalue1", cis.get("configkey1").getValue());
  }

  @Test
  public void subscribeConfigurationTest() {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    Map<String, CommonProtos.ConfigurationItem> configs = new HashMap<>();
    configs.put("configkey1", CommonProtos.ConfigurationItem.newBuilder()
        .setValue("configvalue1")
        .setVersion("1")
        .putAllMetadata(metadata)
        .build());
    DaprConfigurationProtos.SubscribeConfigurationResponse responseEnvelope = DaprConfigurationProtos.SubscribeConfigurationResponse.newBuilder()
        .putAllItems(configs)
        .setId("subscription_id")
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).subscribeConfiguration(any(DaprConfigurationProtos.SubscribeConfigurationRequest.class), any());

    Iterator<SubscribeConfigurationResponse> itr = client.subscribeConfiguration(CONFIG_STORE_NAME, "configkey1").toIterable().iterator();
    assertTrue(itr.hasNext());
    SubscribeConfigurationResponse res = itr.next();
    assertTrue(res.getItems().containsKey("configkey1"));
    assertEquals("subscription_id", res.getSubscriptionId());
    assertFalse(itr.hasNext());
  }

  @Test
  public void subscribeConfigurationTestWithMetadata() {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    Map<String, CommonProtos.ConfigurationItem> configs = new HashMap<>();
    configs.put("configkey1", CommonProtos.ConfigurationItem.newBuilder()
        .setValue("configvalue1")
        .setVersion("1")
        .putAllMetadata(metadata)
        .build());
    DaprConfigurationProtos.SubscribeConfigurationResponse responseEnvelope = DaprConfigurationProtos.SubscribeConfigurationResponse.newBuilder()
        .putAllItems(configs)
        .setId("subscription_id")
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).subscribeConfiguration(any(DaprConfigurationProtos.SubscribeConfigurationRequest.class), any());

    Map<String, String> reqMetadata = new HashMap<>();
    List<String> keys = Arrays.asList("configkey1");

    Iterator<SubscribeConfigurationResponse> itr = client.subscribeConfiguration(CONFIG_STORE_NAME, keys, reqMetadata).toIterable().iterator();
    assertTrue(itr.hasNext());
    SubscribeConfigurationResponse res = itr.next();
    assertTrue(res.getItems().containsKey("configkey1"));
    assertEquals("subscription_id", res.getSubscriptionId());
    assertFalse(itr.hasNext());
  }

  @Test
  public void subscribeConfigurationWithErrorTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.SubscribeConfigurationResponse>) invocation.getArguments()[1];
      observer.onError(new RuntimeException());
      observer.onCompleted();
      return null;
    }).when(daprStub).subscribeConfiguration(any(DaprConfigurationProtos.SubscribeConfigurationRequest.class), any());

    assertThrowsDaprException(ExecutionException.class, () -> {
      client.subscribeConfiguration(CONFIG_STORE_NAME, "key").blockFirst();
    });

    assertThrows(IllegalArgumentException.class, () -> {
      client.subscribeConfiguration("", "key").blockFirst();
    });
  }

  @Test
  public void unsubscribeConfigurationTest() {
    DaprConfigurationProtos.UnsubscribeConfigurationResponse responseEnvelope = DaprConfigurationProtos.UnsubscribeConfigurationResponse.newBuilder()
        .setOk(true)
        .setMessage("unsubscribed_message")
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.UnsubscribeConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.UnsubscribeConfigurationResponse>) invocation.getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).unsubscribeConfiguration(any(DaprConfigurationProtos.UnsubscribeConfigurationRequest.class), any());

    UnsubscribeConfigurationResponse
        response = client.unsubscribeConfiguration("subscription_id", CONFIG_STORE_NAME).block();
    assertTrue(response.getIsUnsubscribed());
    assertEquals("unsubscribed_message", response.getMessage());
  }

  @Test
  public void unsubscribeConfigurationTestWithError() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprConfigurationProtos.UnsubscribeConfigurationResponse> observer =
          (StreamObserver<DaprConfigurationProtos.UnsubscribeConfigurationResponse>) invocation.getArguments()[1];
      observer.onError(new RuntimeException());
      observer.onCompleted();
      return null;
    }).when(daprStub).unsubscribeConfiguration(any(DaprConfigurationProtos.UnsubscribeConfigurationRequest.class), any());

    assertThrowsDaprException(ExecutionException.class, () -> {
      client.unsubscribeConfiguration("subscription_id", CONFIG_STORE_NAME).block();
    });

    assertThrows(IllegalArgumentException.class, () -> {
      client.unsubscribeConfiguration("", CONFIG_STORE_NAME).block();
    });

    UnsubscribeConfigurationRequest req = new UnsubscribeConfigurationRequest("subscription_id", "");
    assertThrows(IllegalArgumentException.class, () -> {
      client.unsubscribeConfiguration(req).block();
    });
  }

  private DaprConfigurationProtos.GetConfigurationResponse getSingleMockResponse() {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    Map<String, CommonProtos.ConfigurationItem> configs = new HashMap<>();
    configs.put("configkey1", CommonProtos.ConfigurationItem.newBuilder()
        .setValue("configvalue1")
        .setVersion("1")
        .putAllMetadata(metadata)
        .build());
    DaprConfigurationProtos.GetConfigurationResponse responseEnvelope = DaprConfigurationProtos.GetConfigurationResponse.newBuilder()
        .putAllItems(configs)
        .build();
    return responseEnvelope;
  }

  private DaprConfigurationProtos.GetConfigurationResponse getMultipleMockResponse() {
    Map<String, String> metadata = new HashMap<>();
    metadata.put("meta1", "value1");
    Map<String, CommonProtos.ConfigurationItem> configs = new HashMap<>();
    configs.put("configkey1", CommonProtos.ConfigurationItem.newBuilder()
        .setValue("configvalue1")
        .setVersion("1")
        .putAllMetadata(metadata)
        .build());
    configs.put("configkey2", CommonProtos.ConfigurationItem.newBuilder()
        .setValue("configvalue2")
        .setVersion("1")
        .putAllMetadata(metadata)
        .build());
    DaprConfigurationProtos.GetConfigurationResponse responseEnvelope = DaprConfigurationProtos.GetConfigurationResponse.newBuilder()
        .putAllItems(configs)
        .build();
    return responseEnvelope;
  }

  @Test
  public void shutdownTest() {
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprProtos.ShutdownRequest> observer = (StreamObserver<DaprProtos.ShutdownRequest>) invocation.getArguments()[1];
      observer.onNext(DaprProtos.ShutdownRequest.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).shutdown(any(DaprProtos.ShutdownRequest.class), any());

    Mono<Void> result = client.shutdown();
    result.block();
  }

  /* If this test is failing, it means that a new value was added to StateOptions.Consistency
   * enum, without creating a mapping to one of the proto defined gRPC enums
   */
  @Test
  public void stateOptionsConsistencyValuesHaveValidGrpcEnumMappings() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    for (StateOptions.Consistency consistency : StateOptions.Consistency.values()) {
      StateOptions options = buildStateOptions(consistency, StateOptions.Concurrency.FIRST_WRITE);
      Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
      result.block();
    }
  }

  /* If this test is failing, it means that a new value was added to StateOptions.Concurrency
   * enum, without creating a mapping to one of the proto defined gRPC enums
   */
  @Test
  public void stateOptionsConcurrencyValuesHaveValidGrpcEnumMappings() {
    String key = "key1";
    String etag = "ETag1";
    String value = "State value";
    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<Empty> observer = (StreamObserver<Empty>) invocation.getArguments()[1];
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
      return null;
    }).when(daprStub).saveState(any(DaprStateProtos.SaveStateRequest.class), any());

    for (StateOptions.Concurrency concurrency : StateOptions.Concurrency.values()) {
      StateOptions options = buildStateOptions(StateOptions.Consistency.EVENTUAL, concurrency);
      Mono<Void> result = client.saveState(STATE_STORE_NAME, key, etag, value, options);
      result.block();
    }
  }

  private <T> DaprStateProtos.GetStateResponse buildFutureGetStateEnvelop(T value, String etag) throws IOException {
    return buildGetStateResponse(value, etag);
  }

  private <T> DaprStateProtos.GetStateResponse buildGetStateResponse(T value, String etag) throws IOException {
    return DaprStateProtos.GetStateResponse.newBuilder()
        .setData(serialize(value))
        .setEtag(etag)
        .build();
  }

  private DaprSecretProtos.GetSecretResponse buildGetSecretResponse(String key, String value) {
    return DaprSecretProtos.GetSecretResponse.newBuilder()
        .putAllData(Collections.singletonMap(key, value))
        .build();
  }

  private StateOptions buildStateOptions(StateOptions.Consistency consistency, StateOptions.Concurrency concurrency) {
    StateOptions options = null;
    if (consistency != null || concurrency != null) {
      options = new StateOptions(consistency, concurrency);
    }
    return options;
  }

  private Any getAny(Object value) throws IOException {
    return Any.newBuilder().setValue(serialize(value)).build();
  }

  private ByteString serialize(Object value) throws IOException {
    byte[] byteValue = serializer.serialize(value);
    return ByteString.copyFrom(byteValue);
  }

  public static class MyObject {
    private Integer id;
    private String value;

    public MyObject() {
    }

    public MyObject(Integer id, String value) {
      this.id = id;
      this.value = value;
    }

    public Integer getId() {
      return id;
    }

    public void setId(Integer id) {
      this.id = id;
    }

    public String getValue() {
      return value;
    }

    public void setValue(String value) {
      this.value = value;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof MyObject)) return false;

      MyObject myObject = (MyObject) o;

      if (!getId().equals(myObject.getId())) return false;
      if (getValue() != null ? !getValue().equals(myObject.getValue()) : myObject.getValue() != null) return false;

      return true;
    }

    @Override
    public int hashCode() {
      int result = getId().hashCode();
      result = 31 * result + (getValue() != null ? getValue().hashCode() : 0);
      return result;
    }
  }

  private DaprSecretProtos.GetSecretResponse buildGetSecretResponse() {
    return DaprSecretProtos.GetSecretResponse.newBuilder().build();
  }

  private DaprSecretProtos.GetBulkSecretResponse buildGetBulkSecretResponse(Map<String, Map<String, String>> res) {
    Map<String, DaprSecretProtos.SecretResponse> map = res.entrySet().stream().collect(
        Collectors.toMap(
            e -> e.getKey(),
            e -> DaprSecretProtos.SecretResponse.newBuilder().putAllSecrets(e.getValue()).build()));
    return DaprSecretProtos.GetBulkSecretResponse.newBuilder()
        .putAllData(map)
        .build();
  }

  @Test
  public void getMetadataTest() {
    DaprMetadataProtos.ActiveActorsCount activeActorsCount = DaprMetadataProtos.ActiveActorsCount.newBuilder()
        .setType("actor")
        .setCount(1)
        .build();

    DaprMetadataProtos.ActorRuntime actorRuntime = DaprMetadataProtos.ActorRuntime.newBuilder()
        .addActiveActors(activeActorsCount)
        .build();

    DaprMetadataProtos.RegisteredComponents registeredComponents = DaprMetadataProtos.RegisteredComponents.newBuilder()
        .setName("statestore")
        .setType("state.redis")
        .setVersion("v1")
        .build();

    DaprMetadataProtos.MetadataHTTPEndpoint httpEndpoint = DaprMetadataProtos.MetadataHTTPEndpoint.newBuilder()
        .setName("httpEndpoint")
        .build();

    DaprMetadataProtos.PubsubSubscriptionRules pubsubSubscriptionRules = DaprMetadataProtos.PubsubSubscriptionRules.newBuilder()
        .addRules(DaprMetadataProtos.PubsubSubscriptionRule.newBuilder().setPath("/events").build())
        .build();

    DaprMetadataProtos.PubsubSubscription pubsubSubscription = DaprMetadataProtos.PubsubSubscription.newBuilder()
        .setDeadLetterTopic("")
        .setPubsubName("pubsub")
        .setTopic("topic")
        .setRules(pubsubSubscriptionRules)
        .build();

    DaprMetadataProtos.AppConnectionHealthProperties healthProperties = DaprMetadataProtos.AppConnectionHealthProperties.newBuilder()
        .setHealthCheckPath("/health")
        .setHealthProbeInterval("10s")
        .setHealthProbeTimeout("5s")
        .setHealthThreshold(1)
        .build();

    DaprMetadataProtos.AppConnectionProperties appConnectionProperties = DaprMetadataProtos.AppConnectionProperties.newBuilder()
        .setPort(8080)
        .setProtocol("http")
        .setChannelAddress("localhost")
        .setMaxConcurrency(1)
        .setHealth(healthProperties)
        .build();

    DaprMetadataProtos.GetMetadataResponse responseEnvelope = DaprMetadataProtos.GetMetadataResponse.newBuilder()
        .setId("app")
        .setRuntimeVersion("1.1x.x")
        .addAllEnabledFeatures(Collections.emptyList())
        .setActorRuntime(actorRuntime)
        .putAllExtendedMetadata(Collections.emptyMap())
        .addAllRegisteredComponents(Collections.singletonList(registeredComponents))
        .addAllHttpEndpoints(Collections.singletonList(httpEndpoint))
        .addAllSubscriptions(Collections.singletonList(pubsubSubscription))
        .setAppConnectionProperties(appConnectionProperties)
        .build();

    doAnswer((Answer<Void>) invocation -> {
      StreamObserver<DaprMetadataProtos.GetMetadataResponse> observer = (StreamObserver<DaprMetadataProtos.GetMetadataResponse>) invocation
          .getArguments()[1];
      observer.onNext(responseEnvelope);
      observer.onCompleted();
      return null;
    }).when(daprStub).getMetadata(any(DaprMetadataProtos.GetMetadataRequest.class), any());

    Mono<DaprMetadata> result = client.getMetadata();
    DaprMetadata metadata = result.block();

    assertNotNull(metadata);
    assertEquals("app", metadata.getId());
    assertEquals("1.1x.x", metadata.getRuntimeVersion());
    assertEquals(0, metadata.getEnabledFeatures().size());
    assertEquals(0, metadata.getAttributes().size());

    // Actors
    assertEquals(1, metadata.getActors().size());
    assertEquals(activeActorsCount.getType(), metadata.getActors().get(0).getType());
    assertEquals(activeActorsCount.getCount(), metadata.getActors().get(0).getCount());

    // Components
    assertEquals(1, metadata.getComponents().size());

    ComponentMetadata componentMetadata = metadata.getComponents().get(0);

    assertEquals(registeredComponents.getName(), componentMetadata.getName());
    assertEquals(registeredComponents.getVersion(), componentMetadata.getVersion());
    assertEquals(registeredComponents.getType(), componentMetadata.getType());
    assertEquals(registeredComponents.getCapabilitiesList(), componentMetadata.getCapabilities());

    // Subscriptions
    assertEquals(1, metadata.getSubscriptions().size());

    SubscriptionMetadata subscriptionMetadata = metadata.getSubscriptions().get(0);

    assertEquals(pubsubSubscription.getPubsubName(), subscriptionMetadata.getPubsubname());
    assertEquals(pubsubSubscription.getTopic(), subscriptionMetadata.getTopic());
    assertEquals(pubsubSubscription.getDeadLetterTopic(), subscriptionMetadata.getDeadLetterTopic());

    // Subscription Rules
    assertEquals(1, subscriptionMetadata.getRules().size());

    RuleMetadata ruleMetadata = subscriptionMetadata.getRules().get(0);

    assertEquals(pubsubSubscription.getRules().getRules(0).getMatch(), ruleMetadata.getMatch());
    assertEquals(pubsubSubscription.getRules().getRules(0).getPath(), ruleMetadata.getPath());

    // HTTP Endpoints
    assertEquals(1, metadata.getHttpEndpoints().size());
    assertEquals(httpEndpoint.getName(), metadata.getHttpEndpoints().get(0).getName());

    // App Connection Properties
    AppConnectionPropertiesMetadata appConnectionPropertiesMetadata = metadata.getAppConnectionProperties();

    assertEquals(appConnectionProperties.getPort(), appConnectionPropertiesMetadata.getPort());
    assertEquals(appConnectionProperties.getProtocol(), appConnectionPropertiesMetadata.getProtocol());
    assertEquals(appConnectionProperties.getChannelAddress(), appConnectionPropertiesMetadata.getChannelAddress());
    assertEquals(appConnectionProperties.getMaxConcurrency(), appConnectionPropertiesMetadata.getMaxConcurrency());

    // App Connection Health Properties
    AppConnectionPropertiesHealthMetadata healthMetadata = appConnectionPropertiesMetadata.getHealth();

    assertEquals(healthProperties.getHealthCheckPath(), healthMetadata.getHealthCheckPath());
    assertEquals(healthProperties.getHealthProbeInterval(), healthMetadata.getHealthProbeInterval());
    assertEquals(healthProperties.getHealthProbeTimeout(), healthMetadata.getHealthProbeTimeout());
    assertEquals(healthProperties.getHealthThreshold(), healthMetadata.getHealthThreshold());
  }

  @Test
  public void scheduleJobShouldSucceedWhenAllFieldsArePresentInRequest() {
    DateTimeFormatter iso8601Formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC);

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("*/5 * * * *"))
        .setData("testData".getBytes())
        .setTtl(Instant.now().plus(1, ChronoUnit.DAYS))
        .setRepeat(5)
        .setDueTime(Instant.now().plus(10, ChronoUnit.MINUTES));

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    assertDoesNotThrow(() -> client.scheduleJob(expectedScheduleJobRequest).block());

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobReq = captor.getValue();

    assertEquals("testJob", actualScheduleJobReq.getJob().getName());
    assertEquals("testData",
        new String(actualScheduleJobReq.getJob().getData().getValue().toByteArray(), StandardCharsets.UTF_8));
    assertEquals("*/5 * * * *", actualScheduleJobReq.getJob().getSchedule());
    assertEquals(iso8601Formatter.format(expectedScheduleJobRequest.getTtl()), actualScheduleJobReq.getJob().getTtl());
    assertEquals(expectedScheduleJobRequest.getRepeats(), actualScheduleJobReq.getJob().getRepeats());
    assertEquals(iso8601Formatter.format(expectedScheduleJobRequest.getDueTime()), actualScheduleJobReq.getJob().getDueTime());
  }

  @Test
  public void scheduleJobShouldFallBackToAlpha1WhenStableRpcIsUnimplemented() {
    ScheduleJobRequest scheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("*/5 * * * *"));

    // The stable ScheduleJob RPC is not implemented on the (older) sidecar...
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onError(newStatusRuntimeException("UNIMPLEMENTED", "stable ScheduleJob not implemented"));
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    // ...so the client falls back to the deprecated Alpha1 RPC.
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted();
      return null;
    }).when(daprStub).scheduleJobAlpha1(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    assertDoesNotThrow(() -> client.scheduleJob(scheduleJobRequest).block());

    verify(daprStub, times(1)).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), Mockito.any());
    verify(daprStub, times(1)).scheduleJobAlpha1(any(DaprJobsProtos.ScheduleJobRequest.class), Mockito.any());
  }

  @Test
  public void scheduleJobShouldSucceedWhenRequiredFieldsNameAndDueTimeArePresentInRequest() {
    DateTimeFormatter iso8601Formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC);

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest =
        new ScheduleJobRequest("testJob", Instant.now().plus(10, ChronoUnit.MINUTES));
    assertDoesNotThrow(() -> client.scheduleJob(expectedScheduleJobRequest).block());

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertFalse(job.hasSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
    assertEquals(iso8601Formatter.format(expectedScheduleJobRequest.getDueTime()),
        actualScheduleJobRequest.getJob().getDueTime());
  }

  @Test
  public void scheduleJobShouldSucceedWhenRequiredFieldsNameAndScheduleArePresentInRequest() {
    DateTimeFormatter iso8601Formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC);

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("* * * * * *"));
    assertDoesNotThrow(() -> client.scheduleJob(expectedScheduleJobRequest).block());

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals("* * * * * *", job.getSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
  }

  @Test
  public void scheduleJobShouldHavePolicyWhenPolicyIsSet() {
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("* * * * * *"))
        .setFailurePolicy(new DropFailurePolicy());

    client.scheduleJob(expectedScheduleJobRequest).block();

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals( "* * * * * *", job.getSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
    Assertions.assertTrue(job.hasFailurePolicy());
  }

  @Test
  public void scheduleJobShouldThrowWhenRequestIsNull() {
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.scheduleJob(null).block();
    });
    assertEquals("scheduleJobRequest cannot be null", exception.getMessage());
  }

  @Test
  public void scheduleJobShouldThrowWhenInvalidRequest() {
    ScheduleJobRequest scheduleJobRequest = new ScheduleJobRequest(null, Instant.now());
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.scheduleJob(scheduleJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  @Test
  public void scheduleJobShouldThrowWhenNameInRequestIsEmpty() {
    ScheduleJobRequest scheduleJobRequest = new ScheduleJobRequest("", Instant.now());

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.scheduleJob(scheduleJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  @Test
  public void scheduleJobShouldHaveConstantPolicyWithMaxRetriesWhenConstantPolicyIsSetWithMaxRetries() {
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("* * * * * *"))
        .setFailurePolicy(new ConstantFailurePolicy(2));

    client.scheduleJob(expectedScheduleJobRequest).block();

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals( "* * * * * *", job.getSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
    Assertions.assertTrue(job.hasFailurePolicy());
    assertEquals(2, job.getFailurePolicy().getConstant().getMaxRetries());
  }

  @Test
  public void scheduleJobShouldHaveConstantPolicyWithIntervalWhenConstantPolicyIsSetWithInterval() {
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("* * * * * *"))
        .setFailurePolicy(new ConstantFailurePolicy(Duration.of(2, ChronoUnit.SECONDS)));

    client.scheduleJob(expectedScheduleJobRequest).block();

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals( "* * * * * *", job.getSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
    Assertions.assertTrue(job.hasFailurePolicy());
    assertEquals(Duration.of(2, ChronoUnit.SECONDS).getNano(),
        job.getFailurePolicy().getConstant().getInterval().getNanos());
  }

  @Test
  public void scheduleJobShouldHaveBothRetiresAndIntervalWhenConstantPolicyIsSetWithRetriesAndInterval() {
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    ScheduleJobRequest expectedScheduleJobRequest = new ScheduleJobRequest("testJob",
        JobSchedule.fromString("* * * * * *"))
        .setFailurePolicy(new ConstantFailurePolicy(Duration.of(2, ChronoUnit.SECONDS))
            .setMaxRetries(10));

    client.scheduleJob(expectedScheduleJobRequest).block();

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals( "* * * * * *", job.getSchedule());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());
    Assertions.assertTrue(job.hasFailurePolicy());
    assertEquals(Duration.of(2, ChronoUnit.SECONDS).getNano(),
        job.getFailurePolicy().getConstant().getInterval().getNanos());
    assertEquals(10, job.getFailurePolicy().getConstant().getMaxRetries());
  }

  @Test
  public void scheduleJobShouldThrowWhenNameAlreadyExists() {
    AtomicInteger callCount = new AtomicInteger(0);

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      if (callCount.incrementAndGet() == 1) {
        // First call succeeds
        observer.onCompleted();
      } else {
        // Second call fails with ALREADY_EXISTS
        observer.onError(newStatusRuntimeException("ALREADY_EXISTS", "Job with name 'testJob' already exists"));
      }
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    // First call should succeed
    ScheduleJobRequest firstRequest = new ScheduleJobRequest("testJob", Instant.now());
    assertDoesNotThrow(() -> client.scheduleJob(firstRequest).block());

    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);

    verify(daprStub, times(1)).scheduleJob(captor.capture(), Mockito.any());
    DaprJobsProtos.ScheduleJobRequest actualScheduleJobRequest = captor.getValue();
    DaprJobsProtos.Job job = actualScheduleJobRequest.getJob();
    assertEquals("testJob", job.getName());
    assertFalse(job.hasData());
    assertEquals(0, job.getRepeats());
    assertFalse(job.hasTtl());

    // Second call with same name should fail
    ScheduleJobRequest secondRequest = new ScheduleJobRequest("testJob", Instant.now());

    assertThrowsDaprException(
        ExecutionException.class,
        "ALREADY_EXISTS",
        "ALREADY_EXISTS: Job with name 'testJob' already exists",
        () -> client.scheduleJob(secondRequest).block());
  }

  @Test
  public void scheduleJobShouldSucceedWhenNameAlreadyExistsWithOverwrite() {
    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.ScheduleJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response for both calls
      return null;
    }).when(daprStub).scheduleJob(any(DaprJobsProtos.ScheduleJobRequest.class), any());

    // First call should succeed
    ScheduleJobRequest firstRequest = new ScheduleJobRequest("testJob", Instant.now());
    assertDoesNotThrow(() -> client.scheduleJob(firstRequest).block());

    // Second call with same name but overwrite=true should also succeed
    ScheduleJobRequest secondRequest = new ScheduleJobRequest("testJob", Instant.now())
        .setOverwrite(true);
    assertDoesNotThrow(() -> client.scheduleJob(secondRequest).block());

    // Verify that both calls were made successfully
    ArgumentCaptor<DaprJobsProtos.ScheduleJobRequest> captor =
        ArgumentCaptor.forClass(DaprJobsProtos.ScheduleJobRequest.class);
    verify(daprStub, times(2)).scheduleJob(captor.capture(), any());

    // Verify the first call doesn't have overwrite set
    DaprJobsProtos.ScheduleJobRequest firstActualRequest = captor.getAllValues().get(0);
    assertFalse(firstActualRequest.getOverwrite());
    assertEquals("testJob", firstActualRequest.getJob().getName());

    // Verify the second call has overwrite set to true
    DaprJobsProtos.ScheduleJobRequest secondActualRequest = captor.getAllValues().get(1);
    Assertions.assertTrue(secondActualRequest.getOverwrite());
    assertEquals("testJob", secondActualRequest.getJob().getName());
  }

  @Test
  public void getJobShouldReturnResponseWhenAllFieldsArePresentInRequest() {
    DateTimeFormatter iso8601Formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC);

    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setTtl(OffsetDateTime.now().format(iso8601Formatter))
        .setData(Any.newBuilder().setValue(ByteString.copyFrom("testData".getBytes())).build())
        .setSchedule("*/5 * * * *")
        .setRepeats(5)
        .setDueTime(iso8601Formatter.format(Instant.now().plus(10, ChronoUnit.MINUTES)))
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertEquals("testData", new String(response.getData(), StandardCharsets.UTF_8));
    assertEquals("*/5 * * * *", response.getSchedule().getExpression());
    assertEquals(5, response.getRepeats());
    assertEquals(job.getTtl(), iso8601Formatter.format(response.getTtl()));
    assertEquals(job.getDueTime(), iso8601Formatter.format(response.getDueTime()));
  }

  @Test
  public void getJobShouldReturnResponseWithScheduleSetWhenResponseHasSchedule() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setSchedule("0 0 0 1 1 *")
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertEquals("0 0 0 1 1 *", response.getSchedule().getExpression());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertNull(response.getDueTime());
  }

  @Test
  public void getJobShouldReturnResponseWithDueTimeSetWhenResponseHasDueTime() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    String datetime = OffsetDateTime.now().toString();
    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setDueTime(datetime)
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertNull(response.getSchedule());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertEquals(job.getDueTime(), datetime);
  }

  @Test
  public void getJobShouldReturnResponseWithDropFailurePolicySet() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    String datetime = OffsetDateTime.now().toString();
    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setDueTime(datetime)
        .setFailurePolicy(CommonProtos.JobFailurePolicy.newBuilder()
            .setDrop(CommonProtos.JobFailurePolicyDrop.newBuilder().build()).build())
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertNull(response.getSchedule());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertEquals(job.getDueTime(), datetime);
    Assertions.assertTrue(job.hasFailurePolicy());
    Assertions.assertTrue(job.getFailurePolicy().hasDrop());
  }

  @Test
  public void getJobShouldReturnResponseWithConstantFailurePolicyAndMaxRetriesSet() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    String datetime = OffsetDateTime.now().toString();
    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setDueTime(datetime)
        .setFailurePolicy(CommonProtos.JobFailurePolicy.newBuilder()
            .setConstant(CommonProtos.JobFailurePolicyConstant.newBuilder().setMaxRetries(2).build()).build())
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertNull(response.getSchedule());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertEquals(job.getDueTime(), datetime);
    Assertions.assertTrue(job.hasFailurePolicy());
    Assertions.assertTrue(job.getFailurePolicy().hasConstant());
    assertEquals(2, job.getFailurePolicy().getConstant().getMaxRetries());
  }

  @Test
  public void getJobShouldReturnResponseWithConstantFailurePolicyAndIntervalSet() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    String datetime = OffsetDateTime.now().toString();
    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setDueTime(datetime)
        .setFailurePolicy(CommonProtos.JobFailurePolicy.newBuilder()
            .setConstant(CommonProtos.JobFailurePolicyConstant.newBuilder()
                .setInterval(com.google.protobuf.Duration.newBuilder().setNanos(5).build()).build()).build())
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertNull(response.getSchedule());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertEquals(job.getDueTime(), datetime);
    Assertions.assertTrue(job.hasFailurePolicy());
    Assertions.assertTrue(job.getFailurePolicy().hasConstant());
    assertEquals(5, job.getFailurePolicy().getConstant().getInterval().getNanos());
  }

  @Test
  public void getJobShouldReturnResponseWithConstantFailurePolicyIntervalAndMaxRetriesSet() {
    GetJobRequest getJobRequest = new GetJobRequest("testJob");

    String datetime = OffsetDateTime.now().toString();
    DaprJobsProtos.Job job = DaprJobsProtos.Job.newBuilder()
        .setName("testJob")
        .setDueTime(datetime)
        .setFailurePolicy(CommonProtos.JobFailurePolicy.newBuilder()
            .setConstant(CommonProtos.JobFailurePolicyConstant.newBuilder()
                .setMaxRetries(10)
                .setInterval(com.google.protobuf.Duration.newBuilder().setNanos(5).build()).build()).build())
        .build();

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.GetJobResponse> observer = invocation.getArgument(1);
      observer.onNext(DaprJobsProtos.GetJobResponse.newBuilder()
          .setJob(job)
          .build());
      observer.onCompleted();
      return null;
    }).when(daprStub).getJob(any(DaprJobsProtos.GetJobRequest.class), any());

    Mono<GetJobResponse> resultMono = client.getJob(getJobRequest);

    GetJobResponse response = resultMono.block();
    assertNotNull(response);
    assertEquals("testJob", response.getName());
    assertNull(response.getData());
    assertNull(response.getSchedule());
    assertNull(response.getRepeats());
    assertNull(response.getTtl());
    assertEquals(job.getDueTime(), datetime);
    Assertions.assertTrue(job.hasFailurePolicy());
    Assertions.assertTrue(job.getFailurePolicy().hasConstant());
    assertEquals(10, job.getFailurePolicy().getConstant().getMaxRetries());
    assertEquals(5, job.getFailurePolicy().getConstant().getInterval().getNanos());
  }

  @Test
  public void deleteJobShouldSucceedWhenValidRequest() {
    DeleteJobRequest deleteJobRequest = new DeleteJobRequest("testJob");

    doAnswer(invocation -> {
      StreamObserver<DaprJobsProtos.DeleteJobResponse> observer = invocation.getArgument(1);
      observer.onCompleted(); // Simulate successful response
      return null;
    }).when(daprStub).deleteJob(any(DaprJobsProtos.DeleteJobRequest.class), any());

    Mono<Void> resultMono = client.deleteJob(deleteJobRequest);

    assertDoesNotThrow(() -> resultMono.block());
  }


  @Test
  public void getJobShouldThrowWhenRequestIsNull() {
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.getJob(null).block();
    });
    assertEquals("getJobRequest cannot be null", exception.getMessage());
  }

  @Test
  public void getJobShouldThrowWhenNameIsNullRequest() {
    GetJobRequest getJobRequest = new GetJobRequest(null);

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.getJob(getJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  @Test
  public void getJobShouldThrowWhenNameIsEmptyRequest() {
    GetJobRequest getJobRequest =new GetJobRequest("");;

    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.getJob(getJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  @Test
  public void getMetadataExceptionTest() {
    doAnswer((Answer<Void>) invocation -> {
      throw new RuntimeException();
    }).when(daprStub).getMetadata(any(DaprMetadataProtos.GetMetadataRequest.class), any());

    Mono<DaprMetadata> result = client.getMetadata();

    assertThrowsDaprException(
        RuntimeException.class,
        "UNKNOWN",
        "UNKNOWN: ",
        () -> result.block());
  }

  @Test
  public void deleteJobShouldThrowRequestIsNull() {
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.deleteJob(null).block();
    });
    assertEquals("deleteJobRequest cannot be null", exception.getMessage());
  }

  @Test
  public void deleteJobShouldThrowWhenNameIsNullRequest() {
    DeleteJobRequest deleteJobRequest = new DeleteJobRequest(null);
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.deleteJob(deleteJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  @Test
  public void deleteJobShouldThrowWhenNameIsEmptyRequest() {
    DeleteJobRequest deleteJobRequest = new DeleteJobRequest("");
    IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, () -> {
      client.deleteJob(deleteJobRequest).block();
    });
    assertEquals("Name in the request cannot be null or empty", exception.getMessage());
  }

  private static class GetStateRequestKeyMatcher implements ArgumentMatcher<DaprStateProtos.GetStateRequest> {

    private final String propValue;

    GetStateRequestKeyMatcher(String propValue) {
      this.propValue = propValue;
    }

    @Override
    public boolean matches(DaprStateProtos.GetStateRequest argument) {
      if (argument == null) {
        return false;
      }
      if (propValue == null && argument.getKey() != null) {
        return false;
      }
      if (propValue == null && argument.getKey() == null) {
        return true;
      }
      return propValue.equals(argument.getKey());
    }

    @Override
    public String toString() {
      return "<Has property of certain value (propName: " + propValue + ") matcher>";
    }
  }
}
