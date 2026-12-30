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

package io.dapr.internal.opentelemetry;

import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

import java.util.HashMap;
import java.util.Map;

/**
 * Reads the W3C trace context and baggage of the current OpenTelemetry context, when
 * {@code opentelemetry-api} is on the classpath.
 *
 * <p>The result uses the keys that the gRPC tracing and baggage interceptors read
 * ({@code traceparent}, {@code tracestate} and {@code baggage}).
 */
public final class OpenTelemetryContext {

  private static final String[] REQUIRED_CLASSES = {
      "io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator",
      "io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator",
      "io.opentelemetry.context.Context"
  };

  private static final boolean AVAILABLE = isOnClasspath();

  private OpenTelemetryContext() {
  }

  /**
   * Returns the trace context and baggage of the current OpenTelemetry context.
   *
   * @return Context with the W3C headers, or an empty context if OpenTelemetry is not on the classpath.
   */
  public static ContextView current() {
    if (!AVAILABLE) {
      return Context.empty();
    }
    return W3cHeaders.fromCurrentContext();
  }

  private static boolean isOnClasspath() {
    try {
      for (String name : REQUIRED_CLASSES) {
        Class.forName(name, false, OpenTelemetryContext.class.getClassLoader());
      }
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /**
   * Holds every reference to OpenTelemetry types, so the JVM loads them only when they are on the classpath.
   */
  private static final class W3cHeaders {

    static ContextView fromCurrentContext() {
      io.opentelemetry.context.Context current = io.opentelemetry.context.Context.current();
      Map<String, String> headers = new HashMap<>();
      W3CTraceContextPropagator.getInstance().inject(current, headers, Map::put);
      W3CBaggagePropagator.getInstance().inject(current, headers, Map::put);
      return Context.of(headers);
    }
  }
}
