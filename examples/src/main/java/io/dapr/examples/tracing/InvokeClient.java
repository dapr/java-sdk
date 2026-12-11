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

package io.dapr.examples.tracing;

import io.dapr.config.Properties;
import io.dapr.examples.OpenTelemetryConfig;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * 1. Build and install jars:
 * mvn clean install
 * 2. cd [repo root]/examples
 * 3. Send messages to the server:
 * dapr run -- java -jar target/dapr-java-sdk-examples-exec.jar \
 *   io.dapr.examples.tracing.InvokeClient 'message one' 'message two'
 */
public class InvokeClient {

  /**
   * Identifier in Dapr for the service this client will invoke.
   */
  private static final String SERVICE_APP_ID = "tracingdemoproxy";

  /**
   * Starts the invoke client.
   *
   * @param args Messages to be sent as request for the invoke API.
   */
  public static void main(String[] args) throws Exception {
    OpenTelemetrySdk openTelemetrySdk = OpenTelemetryConfig.createOpenTelemetry();
    Tracer tracer = openTelemetrySdk.getTracer(InvokeClient.class.getCanonicalName());

    int port = Properties.HTTP_PORT.get();
    String baseUrl = "http://localhost:" + port + "/v1.0/invoke/" + SERVICE_APP_ID + "/method/";

    HttpClient httpClient = HttpClient.newHttpClient();

    // Mono.using() starts the parent span when the pipeline is subscribed to and ends it when
    // the pipeline completes or fails, so the calls below run without blocking.
    Mono.using(
        () -> tracer.spanBuilder("Example's Main").setSpanKind(SpanKind.CLIENT).startSpan(),
        span -> invokeServices(httpClient, baseUrl, Context.current().with(span), args),
        Span::end)
        // Only the entry point waits, so the program does not exit before the calls finish.
        .block();

    openTelemetrySdk.getSdkTracerProvider().shutdown();
    Validation.validate();
    System.out.println("Done");
    System.exit(0);
  }

  /**
   * Calls proxy_echo and then proxy_sleep for each message, one message after another.
   *
   * @param httpClient HTTP client used to call Dapr.
   * @param baseUrl Dapr service invocation URL of the proxy service.
   * @param tracingContext OpenTelemetry context holding the parent span. Reactor pipelines can
   *                       switch threads, so it is passed explicitly instead of using
   *                       Span.makeCurrent().
   * @param messages Messages to send.
   * @return A Mono that completes after the last call.
   */
  private static Mono<Void> invokeServices(
      HttpClient httpClient, String baseUrl, Context tracingContext, String[] messages) {
    return Flux.fromArray(messages)
        .concatMap(message -> {
          HttpRequest.Builder echoBuilder = HttpRequest.newBuilder()
              .uri(URI.create(baseUrl + "proxy_echo"))
              .POST(HttpRequest.BodyPublishers.ofString(message));
          injectTraceContext(echoBuilder, tracingContext);
          addDaprApiToken(echoBuilder);

          HttpRequest.Builder sleepBuilder = HttpRequest.newBuilder()
              .uri(URI.create(baseUrl + "proxy_sleep"))
              .POST(HttpRequest.BodyPublishers.noBody());
          injectTraceContext(sleepBuilder, tracingContext);
          addDaprApiToken(sleepBuilder);

          return Mono.fromFuture(() -> httpClient.sendAsync(
                  echoBuilder.build(), HttpResponse.BodyHandlers.ofByteArray()))
              .doOnNext(response -> System.out.println(new String(response.body())))
              .then(Mono.fromFuture(() -> httpClient.sendAsync(
                  sleepBuilder.build(), HttpResponse.BodyHandlers.discarding())))
              .then();
        })
        .then();
  }

  private static void injectTraceContext(HttpRequest.Builder builder, Context context) {
    TextMapSetter<HttpRequest.Builder> setter = HttpRequest.Builder::header;
    GlobalOpenTelemetry.getPropagators().getTextMapPropagator()
        .inject(context, builder, setter);
  }

  private static void addDaprApiToken(HttpRequest.Builder builder) {
    String token = Properties.API_TOKEN.get();
    if (token != null) {
      builder.header("dapr-api-token", token);
    }
  }
}
