/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

import static io.opentelemetry.semconv.ServiceAttributes.SERVICE_NAME;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.concurrent.TimeUnit;

/**
 * All SDK management takes place here, away from the instrumentation code, which should only access
 * the OpenTelemetry APIs.
 */
class ExampleConfiguration {

  /**
   * Initializes the OpenTelemetry SDK with span export. Span export destination is determined by
   * environment variables:
   *
   * <ul>
   *   <li>If {@code OTEL_EXPORTER_OTLP_ENDPOINT} is set, spans are exported to that OTLP endpoint
   *       (e.g., a Jaeger collector) using {@link BatchSpanProcessor}.
   *   <li>Otherwise, spans are logged to stdout via {@link LabeledLoggingSpanExporter} using {@link
   *       SimpleSpanProcessor}.
   * </ul>
   *
   * <p>The W3C Trace Context propagator is configured for both cases.
   *
   * @return A ready-to-use {@link OpenTelemetry} instance.
   */
  static OpenTelemetry initOpenTelemetry() {
    String otlpEndpoint = System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT");
    String serviceName =
        System.getenv("OTEL_SERVICE_NAME") != null
            ? System.getenv("OTEL_SERVICE_NAME")
            : "otel-http-example";

    SdkTracerProvider sdkTracerProvider;

    if (otlpEndpoint != null && !otlpEndpoint.isEmpty()) {
      // Export to OTLP endpoint (e.g., Jaeger) with batch processing
      OtlpGrpcSpanExporter otlpExporter =
          OtlpGrpcSpanExporter.builder()
              .setEndpoint(otlpEndpoint)
              .setTimeout(30, TimeUnit.SECONDS)
              .build();

      Resource serviceNameResource =
          Resource.create(Attributes.of(SERVICE_NAME, serviceName));

      sdkTracerProvider =
          SdkTracerProvider.builder()
              .addSpanProcessor(BatchSpanProcessor.builder(otlpExporter).build())
              .setResource(Resource.getDefault().merge(serviceNameResource))
              .build();
    } else {
      // Default: log spans to stdout with simple processing
      sdkTracerProvider =
          SdkTracerProvider.builder()
              .addSpanProcessor(SimpleSpanProcessor.create(LabeledLoggingSpanExporter.create()))
              .build();
    }

    OpenTelemetrySdk sdk =
        OpenTelemetrySdk.builder()
            .setTracerProvider(sdkTracerProvider)
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build();

    Runtime.getRuntime().addShutdownHook(new Thread(sdkTracerProvider::close));
    return sdk;
  }
}
