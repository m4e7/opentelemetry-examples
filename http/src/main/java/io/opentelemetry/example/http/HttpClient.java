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
import io.opentelemetry.semconv.HttpAttributes;
import io.opentelemetry.semconv.UrlAttributes;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Example HTTP client that drives the GoodMem getting-started workflow through the example server.
 *
 * <p>Each step calls a distinct example-server endpoint that maps 1-to-1 to a GoodMem REST
 * endpoint:
 * <ol>
 *   <li>{@code POST /goodmem/embedders} → GoodMem {@code POST /v1/embedders}
 *   <li>{@code POST /goodmem/spaces} → GoodMem {@code POST /v1/spaces}
 *   <li>{@code POST /goodmem/llms} → GoodMem {@code POST /v1/llms}
 *   <li>{@code POST /goodmem/memories?spaceId=UUID} → GoodMem {@code POST /v1/memories}
 *   <li>{@code GET /goodmem/memories/retrieve?spaceId=UUID&q=...} → GoodMem
 *       {@code GET /v1/memories:retrieve}
 * </ol>
 *
 * <p>All five calls share a single parent {@code goodmem-workflow} CLIENT span, so every span in
 * the chain (client → example server → GoodMem server) carries the same trace ID.
 *
 * <p>The client also keeps the original {@code GET /} call so the basic echo demo still works.
 */
public final class HttpClient {

  private static final OpenTelemetry openTelemetry = ExampleConfiguration.initOpenTelemetry();
  private static final Tracer tracer =
      openTelemetry.getTracer("io.opentelemetry.example.http.HttpClient");
  private static final ObjectMapper JSON = new ObjectMapper();

  private static final String SAMPLE_TEXT =
      "OpenTelemetry is an observability framework for cloud-native software. "
          + "It provides a single set of APIs, libraries, agents, and collector services "
          + "to capture distributed traces, metrics, and logs from your application.";

  private static final String SAMPLE_QUERY =
      "What is OpenTelemetry and what does it provide?";

  private final String serverUrl;

  HttpClient(String serverUrl) {
    this.serverUrl = serverUrl;
  }

  // ---------------------------------------------------------------------------
  //  Original hello-world request (kept for baseline demo)
  // ---------------------------------------------------------------------------

  private void makeHelloRequest() throws IOException {
    URL url = new URL(serverUrl + "/");
    Span span = tracer.spanBuilder("GET /").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "GET");
      span.setAttribute(UrlAttributes.URL_FULL, url.toURI().toString());
      HttpURLConnection con = openGet(url);
      int status = con.getResponseCode();
      span.setAttribute("http.status_code", status);
      String body = readBody(con);
      if (status >= 400) {
        span.setStatus(StatusCode.ERROR, "HTTP " + status);
      }
      System.out.println("[hello] status=" + status + " body=" + body);
    } catch (Exception e) {
      span.setStatus(StatusCode.ERROR, e.getMessage());
    } finally {
      span.end();
    }
  }

  // ---------------------------------------------------------------------------
  //  GoodMem getting-started workflow
  // ---------------------------------------------------------------------------

  /**
   * Runs the complete GoodMem getting-started workflow in a single parent CLIENT span, calling
   * each example-server endpoint individually so every GoodMem operation gets its own span.
   *
   * <p>All spans produced inside (server spans, GoodMem spans) share this span's trace ID,
   * demonstrating end-to-end trace context propagation across five distinct hops.
   */
  void runGoodmemWorkflow() {
    Span workflowSpan =
        tracer.spanBuilder("goodmem-workflow").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = workflowSpan.makeCurrent()) {

      // Step 1 – POST /goodmem/embedders  →  GoodMem POST /v1/embedders
      System.out.println("[workflow] Step 1 – create embedder");
      String embedderBody = callPost("/goodmem/embedders", "", workflowSpan);
      if (embedderBody == null) return;
      String embedderId = JSON.readTree(embedderBody).path("embedderId").asText(null);
      if (embedderId == null || embedderId.isBlank()) {
        fail(workflowSpan, "createEmbedder response missing embedderId: " + embedderBody);
        return;
      }
      System.out.println("[workflow] embedderId=" + embedderId);

      // Step 2 – POST /goodmem/spaces  →  GoodMem POST /v1/spaces
      System.out.println("[workflow] Step 2 – create space");
      String spacesBody = callPost(
          "/goodmem/spaces",
          JSON.writeValueAsString(Map.of("embedderId", embedderId)),
          workflowSpan);
      if (spacesBody == null) return;
      String spaceId = JSON.readTree(spacesBody).path("spaceId").asText(null);
      if (spaceId == null || spaceId.isBlank()) {
        fail(workflowSpan, "createSpace response missing spaceId: " + spacesBody);
        return;
      }
      System.out.println("[workflow] spaceId=" + spaceId);
      workflowSpan.setAttribute("goodmem.space.id", spaceId);

      // Step 3 – POST /goodmem/llms  →  GoodMem POST /v1/llms
      System.out.println("[workflow] Step 3 – create LLM");
      String llmBody = callPost("/goodmem/llms", "", workflowSpan);
      if (llmBody == null) return;
      String llmId = JSON.readTree(llmBody).path("llmId").asText(null);
      if (llmId == null || llmId.isBlank()) {
        fail(workflowSpan, "createLLM response missing llmId: " + llmBody);
        return;
      }
      System.out.println("[workflow] llmId=" + llmId);

      // Step 4 – POST /goodmem/memories?spaceId=...  →  GoodMem POST /v1/memories
      System.out.println("[workflow] Step 4 – ingest memory");
      String memoryBody = callPost(
          "/goodmem/memories?spaceId=" + spaceId, SAMPLE_TEXT, workflowSpan);
      if (memoryBody == null) return;
      System.out.println("[workflow] memoryId=" + JSON.readTree(memoryBody).path("memoryId").asText());

      // Step 5 – GET /goodmem/memories/retrieve?...  →  GoodMem GET /v1/memories:retrieve
      System.out.println("[workflow] Step 5 – retrieve: \"" + SAMPLE_QUERY + "\"");
      String retrievePath =
          "/goodmem/memories/retrieve?spaceId=" + spaceId + "&q=" + encode(SAMPLE_QUERY);
      String retrieveBody = callGet(retrievePath, workflowSpan);
      if (retrieveBody == null) return;
      System.out.println("[workflow] retrieve response:\n" + retrieveBody);

    } catch (IOException e) {
      workflowSpan.setStatus(StatusCode.ERROR, e.getMessage());
      System.err.println("[workflow] unexpected error: " + e.getMessage());
    } finally {
      workflowSpan.end();
    }
  }

  private static void fail(Span span, String message) {
    span.setStatus(StatusCode.ERROR, message);
    System.err.println("[workflow] " + message);
  }

  // ---------------------------------------------------------------------------
  //  Low-level HTTP helpers (each injects the current trace context)
  // ---------------------------------------------------------------------------

  /**
   * Issues {@code GET serverUrl+path}, injects W3C trace context, and returns the response body,
   * or {@code null} on HTTP error (span is marked as error).
   */
  private String callGet(String path, Span parentSpan) throws IOException {
    URL url = new URL(serverUrl + path);
    Span span = tracer.spanBuilder("GET " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "GET");
      span.setAttribute(UrlAttributes.URL_FULL, url.toURI().toString());
      HttpURLConnection con = openGet(url);
      int status = con.getResponseCode();
      span.setAttribute("http.status_code", status);
      String body = readBody(con);
      if (status >= 400) {
        span.setStatus(StatusCode.ERROR, "HTTP " + status);
        parentSpan.setStatus(StatusCode.ERROR, "GET " + path + " failed with " + status);
        System.err.println("[client] GET " + path + " → " + status + ": " + body);
        return null;
      }
      return body;
    } catch (Exception e) {
      span.setStatus(StatusCode.ERROR, e.getMessage());
      throw new IOException(e);
    } finally {
      span.end();
    }
  }

  /**
   * Issues {@code POST serverUrl+path} with the given body, injects W3C trace context, and returns
   * the response body, or {@code null} on HTTP error. An empty body is sent with no Content-Type.
   */
  private String callPost(String path, String body, Span parentSpan) throws IOException {
    URL url = new URL(serverUrl + path);
    Span span = tracer.spanBuilder("POST " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "POST");
      span.setAttribute(UrlAttributes.URL_FULL, url.toURI().toString());
      HttpURLConnection con = (HttpURLConnection) url.openConnection();
      con.setRequestMethod("POST");
      con.setDoOutput(true);
      if (!body.isEmpty()) {
        boolean isJson = body.trim().startsWith("{") || body.trim().startsWith("[");
        con.setRequestProperty(
            "Content-Type", isJson ? "application/json; charset=utf-8" : "text/plain; charset=utf-8");
      }
      injectTraceContext(con);
      try (OutputStream os = con.getOutputStream()) {
        os.write(body.getBytes(StandardCharsets.UTF_8));
      }
      int status = con.getResponseCode();
      span.setAttribute("http.status_code", status);
      String responseBody = readBody(con);
      if (status >= 400) {
        span.setStatus(StatusCode.ERROR, "HTTP " + status);
        parentSpan.setStatus(StatusCode.ERROR, "POST " + path + " failed with " + status);
        System.err.println("[client] POST " + path + " → " + status + ": " + responseBody);
        return null;
      }
      return responseBody;
    } catch (Exception e) {
      span.setStatus(StatusCode.ERROR, e.getMessage());
      throw new IOException(e);
    } finally {
      span.end();
    }
  }

  private HttpURLConnection openGet(URL url) throws IOException {
    HttpURLConnection con = (HttpURLConnection) url.openConnection();
    con.setRequestMethod("GET");
    injectTraceContext(con);
    return con;
  }

  /** Injects the current active span's W3C trace context into the request headers. */
  private void injectTraceContext(HttpURLConnection con) {
    ExtendedContextPropagators.getTextMapPropagationContext(openTelemetry.getPropagators())
        .forEach(con::setRequestProperty);
  }

  private static String readBody(HttpURLConnection con) throws IOException {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(con.getInputStream(), StandardCharsets.UTF_8))) {
      return reader.lines().collect(Collectors.joining("\n"));
    } catch (IOException e) {
      if (con.getErrorStream() != null) {
        try (BufferedReader reader =
            new BufferedReader(
                new InputStreamReader(con.getErrorStream(), StandardCharsets.UTF_8))) {
          return reader.lines().collect(Collectors.joining("\n"));
        }
      }
      throw e;
    }
  }

  private static String encode(String s) {
    return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  /**
   * Main entry point.
   *
   * <p>Environment variables (optional):
   * <ul>
   *   <li>{@code EXAMPLE_SERVER_URL} – base URL of the example server
   *       (default {@code http://127.0.0.1:9090})
   * </ul>
   */
  public static void main(String[] args) {
    String serverUrl =
        System.getenv().getOrDefault("EXAMPLE_SERVER_URL", "http://127.0.0.1:" + HttpServer.PORT);
    HttpClient client = new HttpClient(serverUrl);

    Thread t =
        new Thread(
            () -> {
              // First: one plain hello to confirm basic connectivity
              try {
                client.makeHelloRequest();
              } catch (IOException e) {
                System.err.println("[hello] failed: " + e.getMessage());
              }

              // Then: GoodMem workflow, repeated every 30 seconds
              while (true) {
                try {
                  client.runGoodmemWorkflow();
                  Thread.sleep(30_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  break;
                } catch (Exception e) {
                  System.err.println("[workflow] error: " + e.getMessage());
                  try {
                    Thread.sleep(5_000);
                  } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                  }
                }
              }
            });
    t.setDaemon(false);
    t.start();
  }
}
