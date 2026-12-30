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

package io.dapr.internal.opencensus;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TracestateTest {

  static Stream<String> validKeys() {
    return Stream.of(
        "a",
        "a1_-*/",
        "a".repeat(256),
        "tenant@vendor",
        "1tenant@vendor",
        "1".repeat(241) + "@" + "v".repeat(14));
  }

  static Stream<String> invalidKeys() {
    return Stream.of(
        "",
        "1tenant",
        "Tenant",
        "ten ant",
        "a".repeat(257),
        "@vendor",
        "tenant@",
        "tenant@@vendor",
        "tenant@vendor@other",
        "tenant@1vendor",
        "t".repeat(242) + "@vendor",
        "tenant@" + "v".repeat(15));
  }

  @ParameterizedTest
  @MethodSource("validKeys")
  public void acceptsValidKey(String key) {
    assertTrue(Tracestate.validateKey(key));
  }

  @ParameterizedTest
  @MethodSource("invalidKeys")
  public void rejectsInvalidKey(String key) {
    assertFalse(Tracestate.validateKey(key));
  }
}
