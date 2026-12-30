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

package io.dapr.springboot;

import io.dapr.actors.internal.ActorReentrancyContext;
import io.dapr.actors.runtime.ActorRuntime;
import io.dapr.client.Headers;
import io.dapr.serializer.DefaultObjectSerializer;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.io.IOException;

/**
 * SpringBoot Controller to handle callback APIs for Dapr.
 */
@RestController
public class DaprController {

  /**
   * Dapr's default serializer/deserializer.
   */
  private static final DefaultObjectSerializer SERIALIZER = new DefaultObjectSerializer();

  /**
   * Callback API for health checks from Dapr's sidecar.
   */
  @GetMapping(path = "/healthz")
  public void healthz() {
  }

  /**
   * Returns Dapr's configuration for Actors.
   * @return Actor's configuration.
   * @throws IOException If cannot generate configuration.
   */
  @GetMapping(path = "/dapr/config", produces = MediaType.APPLICATION_JSON_VALUE)
  public byte[] daprConfig() throws IOException {
    return ActorRuntime.getInstance().serializeConfig();
  }

  /**
   * Returns the list of subscribed topics.
   * @return List of subscribed topics.
   * @throws IOException If cannot generate list of topics.
   */
  @GetMapping(path = "/dapr/subscribe", produces = MediaType.APPLICATION_JSON_VALUE)
  public byte[] daprSubscribe() throws IOException {
    return SERIALIZER.serialize(DaprRuntime.getInstance().listSubscribedTopics());
  }

  /**
   * Handles API to deactivate an actor.
   * @param type Actor type.
   * @param id Actor Id.
   * @return Void.
   */
  @DeleteMapping(path = "/actors/{type}/{id}")
  public Mono<Void> deactivateActor(@PathVariable("type") String type,
                                    @PathVariable("id") String id) {
    return ActorRuntime.getInstance().deactivate(type, id);
  }

  /**
   * Handles API to invoke an actor's method.
   * @param type Actor type.
   * @param id Actor Id.
   * @param method Actor method.
   * @param body Raw request body.
   * @param activationId Actor activation id sent by Dapr, or null if absent.
   * @param reentrancyId Dapr reentrancy id, if present.
   * @return Raw response body.
   */
  @PutMapping(path = "/actors/{type}/{id}/method/{method}")
  public Mono<byte[]> invokeActorMethod(@PathVariable("type") String type,
                                        @PathVariable("id") String id,
                                        @PathVariable("method") String method,
                                        @RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = Headers.DAPR_ACTOR_ACTIVATION_ID, required = false)
                                        String activationId,
                                        @RequestHeader(value = ActorReentrancyContext.REENTRANCY_ID_HEADER,
                                            required = false) String reentrancyId) {
    return ActorReentrancyContext.withReentrancyId(
        ActorRuntime.getInstance().invoke(type, id, method, body, activationId), reentrancyId);
  }

  /**
   * Invokes the actor method directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param method Name of the method.
   * @param body Serialized request body.
   * @param activationId Actor activation ID, if available.
   * @return Raw response body.
   */
  public Mono<byte[]> invokeActorMethod(String type, String id, String method, byte[] body, String activationId) {
    return invokeActorMethod(type, id, method, body, activationId, null);
  }

  /**
   * Invokes the actor method directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param method Name of the method.
   * @param body Serialized request body.
   * @return Raw response body.
   */
  public Mono<byte[]> invokeActorMethod(String type, String id, String method, byte[] body) {
    return invokeActorMethod(type, id, method, body, null, null);
  }

  /**
   * Handles API to trigger an actor's timer.
   * @param type Actor type.
   * @param id Actor Id.
   * @param timer Actor timer's name.
   * @param body Raw request's body.
   * @param activationId Actor activation id sent by Dapr, or null if absent.
   * @param reentrancyId Dapr reentrancy id, if present.
   * @return Void.
   */
  @PutMapping(path = "/actors/{type}/{id}/method/timer/{timer}")
  public Mono<Void> invokeActorTimer(@PathVariable("type") String type,
                                     @PathVariable("id") String id,
                                     @PathVariable("timer") String timer,
                                     @RequestBody byte[] body,
                                     @RequestHeader(value = Headers.DAPR_ACTOR_ACTIVATION_ID, required = false)
                                     String activationId,
                                     @RequestHeader(value = ActorReentrancyContext.REENTRANCY_ID_HEADER,
                                         required = false) String reentrancyId) {
    return ActorReentrancyContext.withReentrancyId(
        ActorRuntime.getInstance().invokeTimer(type, id, timer, body, activationId), reentrancyId);
  }

  /**
   * Invokes the actor timer directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param timer Name of the timer.
   * @param body Serialized request body.
   * @param activationId Actor activation ID, if available.
   * @return Completion of the callback.
   */
  public Mono<Void> invokeActorTimer(String type, String id, String timer, byte[] body, String activationId) {
    return invokeActorTimer(type, id, timer, body, activationId, null);
  }

  /**
   * Invokes the actor timer directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param timer Name of the timer.
   * @param body Serialized request body.
   * @return Completion of the callback.
   */
  public Mono<Void> invokeActorTimer(String type, String id, String timer, byte[] body) {
    return invokeActorTimer(type, id, timer, body, null, null);
  }

  /**
   * Handles API to trigger an actor's reminder.
   * @param type Actor type.
   * @param id Actor Id.
   * @param reminder Actor reminder's name.
   * @param body Raw request's body.
   * @param activationId Actor activation id sent by Dapr, or null if absent.
   * @param reentrancyId Dapr reentrancy id, if present.
   * @return Void.
   */
  @PutMapping(path = "/actors/{type}/{id}/method/remind/{reminder}")
  public Mono<Void> invokeActorReminder(@PathVariable("type") String type,
                                        @PathVariable("id") String id,
                                        @PathVariable("reminder") String reminder,
                                        @RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = Headers.DAPR_ACTOR_ACTIVATION_ID, required = false)
                                        String activationId,
                                        @RequestHeader(value = ActorReentrancyContext.REENTRANCY_ID_HEADER,
                                            required = false) String reentrancyId) {
    return ActorReentrancyContext.withReentrancyId(
        ActorRuntime.getInstance().invokeReminder(type, id, reminder, body, activationId), reentrancyId);
  }

  /**
   * Invokes the actor reminder directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param reminder Name of the reminder.
   * @param body Serialized request body.
   * @param activationId Actor activation ID, if available.
   * @return Completion of the callback.
   */
  public Mono<Void> invokeActorReminder(String type, String id, String reminder, byte[] body, String activationId) {
    return invokeActorReminder(type, id, reminder, body, activationId, null);
  }

  /**
   * Invokes the actor reminder directly without a reentrancy ID.
   * @param type Actor type.
   * @param id Actor ID.
   * @param reminder Name of the reminder.
   * @param body Serialized request body.
   * @return Completion of the callback.
   */
  public Mono<Void> invokeActorReminder(String type, String id, String reminder, byte[] body) {
    return invokeActorReminder(type, id, reminder, body, null, null);
  }
}
