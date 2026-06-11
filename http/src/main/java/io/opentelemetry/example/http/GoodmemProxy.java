/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.incubator.propagation.ExtendedContextPropagators;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Thin HTTP client for the GoodMem REST API.
 *
 * <p>Every outbound call:
 * <ol>
 *   <li>Opens a {@link SpanKind#CLIENT} span so GoodMem's Phase-1 interceptors see a parent.
 *   <li>Injects the active W3C {@code traceparent} / {@code tracestate} headers, ensuring all
 *       GoodMem server spans share the same trace ID as the originating client request.
 * </ol>
 *
 * <p>Configure via environment variables:
 * <ul>
 *   <li>{@code GOODMEM_URL} – base URL of the GoodMem server (default {@code http://localhost:8080})
 *   <li>{@code GOODMEM_API_KEY} – {@code x-api-key} value sent with every request
 *   <li>{@code OPENAI_API_KEY} – forwarded to GoodMem when registering embedders / LLMs
 * </ul>
 */
class GoodmemProxy {

  static final String DEFAULT_GOODMEM_URL = "http://localhost:8080";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final OpenTelemetry openTelemetry;
  private final Tracer tracer;
  private final String baseUrl;
  private final String apiKey;

  GoodmemProxy(OpenTelemetry openTelemetry, String baseUrl, String apiKey) {
    this.openTelemetry = openTelemetry;
    this.tracer = openTelemetry.getTracer("io.opentelemetry.example.http.GoodmemProxy");
    this.baseUrl = baseUrl;
    this.apiKey = apiKey;
  }

  /**
   * Registers an Voyage {@code voyage-4-lite} embedder in GoodMem.
   *
   * @param apiKey Voyage API key forwarded to GoodMem as a stored credential
   * @return UUID string of the created embedder
   */
  String createEmbedder(String apiKey) throws IOException {
    String body =
        """
        {
          "displayName": "Smoke Test Embedder",
          "providerType": "VOYAGE",
	      "endpointUrl": "https://api.voyageai.com/v1/",
          "modelIdentifier": "voyage-4-lite",
          "dimensionality": 512,
          "distributionType": "DENSE",
          "credentials": {
            "kind": "CREDENTIAL_KIND_API_KEY",
            "apiKey": { "inlineSecret": "%s" }
          }
        }"""
            .formatted(escapeJson(apiKey));
    return extractId(post("/v1/embedders", body), List.of("embedderId"));
  }

  /**
   * Creates a space linked to the given embedder.
   *
   * @param embedderId UUID of the embedder to attach
   * @return UUID string of the created space
   */
  String createSpace(String embedderId) throws IOException {
    String body =
        """
        {
          "name": "Smoke Test Space",
          "spaceEmbedders": [
            { "embedderId": "%s" }
          ],
          "defaultChunkingConfig": {
            "recursive": {
                "chunkSize": 1000,
                "chunkOverlap": 200,
                "separators": [
                    "\\n\\n",
                    "\\n",
                    ".",
                    " "
                ],
                "separatorIsRegex": false,
                "keepStrategy": "KEEP_END",
                "lengthMeasurement": "CHARACTER_COUNT"
            }
          } 
        }"""
            .formatted(embedderId);
    return extractId(post("/v1/spaces", body), List.of("spaceId"));
  }

  /**
   * Registers an Anthropic Claude Haiku 4.5 LLM in GoodMem.
   * 
   * Targets model ID {@code claude-haiku-4-5-20251001}
   *
   * @param apiKey API key forwarded to GoodMem as a stored credential
   * @return UUID string of the created LLM
   */
  String createLLM(String apiKey) throws IOException {
    String body =
        """
        {
          "displayName": "Smoke Test LLM",
          "providerType": "OPENAI",
          "endpointUrl": "https://api.anthropic.com/v1",
          "modelIdentifier": "claude-haiku-4-5-20251001",
          "credentials": {
            "kind": "CREDENTIAL_KIND_API_KEY",
            "apiKey": { "inlineSecret": "%s" }
          }
        }"""
            .formatted(escapeJson(apiKey));
    return extractId(post("/v1/llms", body), List.of("llm", "llmId"));
  }

  /**
   * Ingests plain-text content as a memory in the given space.
   *
   * @param spaceId UUID of the destination space
   * @param text plain-text content to store
   * @return UUID string of the created memory
   */
  String createMemory(String spaceId, String text) throws IOException {
    String body =
        """
        {
          "spaceId": "%s",
          "originalContent": "%s",
          "contentType": "text/plain"
        }"""
            .formatted(spaceId, escapeJson(text));
    return extractId(post("/v1/memories", body), List.of("memoryId"));
  }

  /**
   * Ingests binary content (e.g., a PDF) as a memory in the given space.
   *
   * @param spaceId UUID of the destination space
   * @param content raw bytes of the file
   * @param contentType MIME type (e.g., "application/pdf")
   * @return UUID string of the created memory
   */
  String createMemoryBinary(String spaceId, byte[] content, String contentType) throws IOException {
    String b64 = Base64.getEncoder().encodeToString(content);
    String body =
        """
        {
          "spaceId": "%s",
          "originalContentB64": "%s",
          "contentType": "%s"
        }"""
            .formatted(spaceId, b64, contentType);
    return extractId(post("/v1/memories", body), List.of("memoryId"));
  }

  /** Deletes the embedder with the given UUID. */
  void deleteEmbedder(String embedderId) throws IOException {
    delete("/v1/embedders/" + embedderId);
  }

  /** Deletes the space with the given UUID. */
  void deleteSpace(String spaceId) throws IOException {
    delete("/v1/spaces/" + spaceId);
  }

  /** Deletes the LLM with the given UUID. */
  void deleteLLM(String llmId) throws IOException {
    delete("/v1/llms/" + llmId);
  }

  /**
   * Runs a semantic search against the given space.
   *
   * <p>The response is NDJSON: one JSON object per line, each representing a
   * {@code RetrieveMemoryEvent}.
   *
   * @param spaceId UUID of the space to search
   * @param query natural-language query string
   * @return raw NDJSON response body
   */
  String search(String spaceId, String query) throws IOException {
    String path =
        "/v1/memories:retrieve?message=%s&spaceIds=%s"
            .formatted(URLEncoder.encode(query, StandardCharsets.UTF_8), spaceId);
    return get(path);
  }

  // ---------------------------------------------------------------------------
  //  Private helpers
  // ---------------------------------------------------------------------------

  private String post(String path, String body) throws IOException {
    Span span = tracer.spanBuilder("POST " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      HttpURLConnection conn = openConnection("POST", baseUrl + path);
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      injectTraceContext(conn);
      try (OutputStream os = conn.getOutputStream()) {
        os.write(body.getBytes(StandardCharsets.UTF_8));
      }
      return readChecked(conn, span);
    } finally {
      span.end();
    }
  }

  private String get(String path) throws IOException {
    Span span = tracer.spanBuilder("GET " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      HttpURLConnection conn = openConnection("GET", baseUrl + path);
      injectTraceContext(conn);
      return readChecked(conn, span);
    } finally {
      span.end();
    }
  }

  private void delete(String path) throws IOException {
    Span span = tracer.spanBuilder("DELETE " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      HttpURLConnection conn = openConnection("DELETE", baseUrl + path);
      injectTraceContext(conn);
      readChecked(conn, span);
    } finally {
      span.end();
    }
  }

  private HttpURLConnection openConnection(String method, String urlStr) throws IOException {
    HttpURLConnection conn = (HttpURLConnection) URI.create(urlStr).toURL().openConnection();
    conn.setRequestMethod(method);
    conn.setRequestProperty("x-api-key", apiKey);
    conn.setRequestProperty("Accept", "application/x-ndjson");
    return conn;
  }

  /**
   * Injects the current active span's W3C trace context into the given connection's request
   * headers. This is what makes GoodMem create child spans under the caller's span.
   */
  private void injectTraceContext(HttpURLConnection conn) {
    ExtendedContextPropagators.getTextMapPropagationContext(openTelemetry.getPropagators())
        .forEach(conn::setRequestProperty);
  }

  private String readChecked(HttpURLConnection conn, Span span) throws IOException {
    int status = conn.getResponseCode();
    span.setAttribute("http.status_code", status);
    String body = readBody(conn);
    if (status >= 400) {
      span.setStatus(StatusCode.ERROR, "HTTP " + status);
      throw new IOException("GoodMem responded HTTP " + status + ": " + body);
    }
    return body;
  }

  private static String readBody(HttpURLConnection conn) throws IOException {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
      return reader.lines().collect(Collectors.joining("\n"));
    } catch (IOException e) {
      if (conn.getErrorStream() != null) {
        try (BufferedReader reader =
            new BufferedReader(
                new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8))) {
          return reader.lines().collect(Collectors.joining("\n"));
        }
      }
      throw e;
    }
  }

  private static String extractId(String json, List<String> fieldPath) throws IOException {
    JsonNode node = MAPPER.readTree(json);
    for (String field : fieldPath) {
      node = node.get(field);
      if (node == null || node.isNull()) {
        throw new IOException("Missing field '" + field + "' in GoodMem response: " + json);
      }
    }
    return node.asText();
  }

  /** Escapes a string for safe embedding inside a JSON string literal. */
  private static String escapeJson(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
  }
}
