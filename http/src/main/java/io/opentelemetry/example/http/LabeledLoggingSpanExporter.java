/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A span exporter that logs each span at INFO level with explicit field labels, making it easy to
 * read traceId, spanId, parentSpanId, and kind at a glance.
 *
 * <p>Example output:
 *
 * <pre>
 * INFO: spanName='POST /v1/embedders' traceId=65240b5e... spanId=245f8fd9... parentSpanId=f6831a27... kind=CLIENT tracer=io.opentelemetry.example.http.HttpClient attrs={...}
 * </pre>
 */
final class LabeledLoggingSpanExporter implements SpanExporter {

  private static final Logger logger =
      Logger.getLogger(LabeledLoggingSpanExporter.class.getName());

  private final AtomicBoolean isShutdown = new AtomicBoolean();

  static LabeledLoggingSpanExporter create() {
    return new LabeledLoggingSpanExporter();
  }

  @Override
  public CompletableResultCode export(Collection<SpanData> spans) {
    if (isShutdown.get()) {
      return CompletableResultCode.ofFailure();
    }
    StringBuilder sb = new StringBuilder(120);
    for (SpanData span : spans) {
      sb.setLength(0);
      InstrumentationScopeInfo scope = span.getInstrumentationScopeInfo();
      String parentSpanId =
          span.getParentSpanContext().isValid()
              ? span.getParentSpanContext().getSpanId()
              : "0000000000000000";
      sb.append("spanName='").append(span.getName()).append("'")
          .append(" traceId=").append(formatUuid(span.getTraceId()))
          .append(" spanId=").append(span.getSpanId())
          .append(" parentSpanId=").append(parentSpanId)
          .append(" kind=").append(span.getKind())
          .append(" tracer=").append(scope.getName())
          .append(" attrs=").append(span.getAttributes());
      logger.log(Level.INFO, '\n' + sb.toString() + '\n');
    }
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public CompletableResultCode flush() {
    return CompletableResultCode.ofSuccess();
  }

  @Override
  public CompletableResultCode shutdown() {
    if (!isShutdown.compareAndSet(false, true)) {
      logger.log(Level.WARNING, "Calling shutdown() multiple times.");
    }
    return CompletableResultCode.ofSuccess();
  }

  /** Formats a flat UUID (pure hexadecimal) with hyphens (i.e. like 8-4-4-4-12). */
  private String formatUuid(String uuid) {
    StringBuilder sb = new StringBuilder(36);
    return sb.append(uuid.substring(0, 8)).append('-')
        .append(uuid.substring(8, 12)).append('-')
        .append(uuid.substring(12, 16)).append('-')
        .append(uuid.substring(16, 20)).append('-')
        .append(uuid.substring(20, 32))
        .toString();
  }
}
