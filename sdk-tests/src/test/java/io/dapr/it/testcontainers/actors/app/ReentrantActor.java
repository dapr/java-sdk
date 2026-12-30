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
 * limitations under the License.
*/

package io.dapr.it.testcontainers.actors.app;

import io.dapr.actors.ActorMethod;
import reactor.core.publisher.Mono;

/** Actor API used by the actor reentrancy integration test. */
public interface ReentrantActor {

  @ActorMethod(returns = String.class)
  Mono<String> call(String targetActorId);

  @ActorMethod(returns = String.class)
  Mono<String> returnTo(String actorId);

  @ActorMethod(returns = String.class)
  Mono<String> finish();

  @ActorMethod(returns = String.class)
  Mono<String> callThenFail(String targetActorId);

  @ActorMethod(returns = String.class)
  Mono<String> callAndCatchNestedFailure(String targetActorId);

  @ActorMethod(returns = String.class)
  Mono<String> returnToAndCatchNestedFailure(String actorId);

  @ActorMethod(returns = String.class)
  Mono<String> nestedStateFailure();

  @ActorMethod(returns = Boolean.class)
  Mono<Boolean> hasState(String stateName);

  String callBlocking(String targetActorId);

  String returnToBlocking(String actorId);

  String finishBlocking();
}
