/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

import static io.opentelemetry.api.common.AttributeKey.stringKey;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.incubator.trace.ExtendedSpanBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Example HTTP server that wraps the GoodMem getting-started workflow.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>{@code GET /} – echo "Hello World!" (original demo endpoint)
 *   <li>{@code GET /goodmem/setup} – creates embedder + space + LLM in GoodMem; returns their IDs
 *   <li>{@code POST /goodmem/ingest?spaceId=UUID} – ingests the request body as a text memory
 *   <li>{@code GET /goodmem/search?spaceId=UUID&q=...} – semantic search in a GoodMem space
 * </ul>
 *
 * <p>Every outbound call to GoodMem carries the current W3C {@code traceparent} header so that
 * GoodMem's Phase-1 OTel interceptors produce child spans in the same trace. The resulting
 * trace tree for a single client → server request looks like:
 *
 * <pre>
 * CLIENT span (HttpClient)
 *   └─ SERVER span (HttpServer, this class)
 *        ├─ CLIENT span → GoodMem SERVER span  (POST /v1/embedders)
 *        ├─ CLIENT span → GoodMem SERVER span  (POST /v1/spaces)
 *        └─ CLIENT span → GoodMem SERVER span  (POST /v1/llms)
 * </pre>
 *
 * <p>Required environment variables:
 * <ul>
 *   <li>{@code GOODMEM_URL} – GoodMem base URL (default {@code http://localhost:8080})
 *   <li>{@code GOODMEM_API_KEY} – API key for the GoodMem server
 *   <li>{@code OPENAI_API_KEY} – forwarded to GoodMem when registering embedders / LLMs
 * </ul>
 *
 * <p>Runs on port {@value #PORT} to avoid conflicting with GoodMem's default port 8080.
 */
public final class HttpServer {

  static final int PORT = 9090;

  private static final OpenTelemetry openTelemetry = ExampleConfiguration.initOpenTelemetry();
  private static final Tracer tracer =
      openTelemetry.getTracer("io.opentelemetry.example.http.HttpServer");
  private static final ObjectMapper JSON = new ObjectMapper();

  private final com.sun.net.httpserver.HttpServer server;

  private HttpServer() throws IOException {
    String goodmemUrl =
        System.getenv().getOrDefault("GOODMEM_URL", GoodmemProxy.DEFAULT_GOODMEM_URL);
    String goodmemApiKey = requireEnv("GOODMEM_API_KEY");
    String openAiApiKey = requireEnv("OPENAI_API_KEY");

    GoodmemProxy proxy = new GoodmemProxy(openTelemetry, goodmemUrl, goodmemApiKey);

    server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/", new HelloHandler());
    server.createContext("/goodmem/setup", new GoodmemSetupHandler(proxy, openAiApiKey));
    server.createContext("/goodmem/ingest", new GoodmemIngestHandler(proxy));
    server.createContext("/goodmem/search", new GoodmemSearchHandler(proxy));
    server.start();
    System.out.printf("Server ready on http://127.0.0.1:%d%n", PORT);
    System.out.printf("  GoodMem target: %s%n", goodmemUrl);
  }

  // ---------------------------------------------------------------------------
  //  GET /
  // ---------------------------------------------------------------------------

  private static class HelloHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("GET /"))
          .setParentFrom(
              openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("component", "http");
                span.setAttribute("http.method", "GET");
                span.setAttribute("http.scheme", "http");
                span.setAttribute("http.host", "localhost:" + PORT);
                span.setAttribute("http.target", "/");
                span.addEvent("Start Processing");
                String response = "Hello World!";
                writeResponse(exchange, 200, response);
                Attributes attrs = Attributes.of(stringKey("answer"), response);
                span.addEvent("Finish Processing", attrs);
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  GET /goodmem/setup
  //  Creates embedder + space + LLM in GoodMem and returns their UUIDs.
  // ---------------------------------------------------------------------------

  private static class GoodmemSetupHandler implements HttpHandler {

    private final GoodmemProxy proxy;
    private final String openAiApiKey;

    GoodmemSetupHandler(GoodmemProxy proxy, String openAiApiKey) {
      this.proxy = proxy;
      this.openAiApiKey = openAiApiKey;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("GET /goodmem/setup"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "GET");
                span.setAttribute("http.target", "/goodmem/setup");
                try {
                  String embedderId = proxy.createEmbedder(openAiApiKey);
                  span.setAttribute("goodmem.embedder.id", embedderId);

                  String spaceId = proxy.createSpace(embedderId);
                  span.setAttribute("goodmem.space.id", spaceId);

                  String llmId = proxy.createLLM(openAiApiKey);
                  span.setAttribute("goodmem.llm.id", llmId);

                  String body =
                      JSON.writeValueAsString(
                          Map.of("embedderId", embedderId, "spaceId", spaceId, "llmId", llmId));
                  writeResponse(exchange, 200, body);
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeResponse(exchange, 502, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
                }
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/ingest?spaceId=UUID
  //  Ingests the request body (plain text) as a GoodMem memory.
  // ---------------------------------------------------------------------------

  private static class GoodmemIngestHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    GoodmemIngestHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("POST /goodmem/ingest"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "POST");
                span.setAttribute("http.target", "/goodmem/ingest");
                try {
                  String spaceId = queryParam(exchange, "spaceId");
                  if (spaceId == null || spaceId.isBlank()) {
                    writeResponse(exchange, 400, "{\"error\":\"missing spaceId query param\"}");
                    return;
                  }
                  String text =
                      new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                  if (text.isBlank()) {
                    writeResponse(exchange, 400, "{\"error\":\"request body is empty\"}");
                    return;
                  }
                  String memoryId = proxy.createMemory(spaceId, text);
                  span.setAttribute("goodmem.memory.id", memoryId);
                  writeResponse(
                      exchange, 201, JSON.writeValueAsString(Map.of("memoryId", memoryId)));
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeResponse(exchange, 502, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
                }
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  GET /goodmem/search?spaceId=UUID&q=...
  //  Runs a semantic search and streams the NDJSON result back to the client.
  // ---------------------------------------------------------------------------

  private static class GoodmemSearchHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    GoodmemSearchHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("GET /goodmem/search"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "GET");
                span.setAttribute("http.target", "/goodmem/search");
                try {
                  String spaceId = queryParam(exchange, "spaceId");
                  String query = queryParam(exchange, "q");
                  if (spaceId == null || spaceId.isBlank()) {
                    writeResponse(exchange, 400, "{\"error\":\"missing spaceId query param\"}");
                    return;
                  }
                  if (query == null || query.isBlank()) {
                    writeResponse(exchange, 400, "{\"error\":\"missing q query param\"}");
                    return;
                  }
                  span.setAttribute("goodmem.search.query", query);
                  span.setAttribute("goodmem.search.space_id", spaceId);
                  String results = proxy.search(spaceId, query);
                  writeResponse(exchange, 200, results);
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeResponse(exchange, 502, "{\"error\":\"" + escapeJson(e.getMessage()) + "\"}");
                }
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  Utility helpers
  // ---------------------------------------------------------------------------

  /** Flattens multi-value headers to a single-value map for OTel propagator extraction. */
  private static Map<String, String> flatHeaders(HttpExchange exchange) {
    return exchange.getRequestHeaders().entrySet().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().get(0)));
  }

  /** Returns the first value of a query parameter, or {@code null} if absent. */
  private static String queryParam(HttpExchange exchange, String name) {
    String query = exchange.getRequestURI().getQuery();
    if (query == null) return null;
    for (String pair : query.split("&")) {
      int eq = pair.indexOf('=');
      if (eq < 0) continue;
      String key = pair.substring(0, eq);
      if (key.equals(name)) {
        return pair.substring(eq + 1);
      }
    }
    return null;
  }

  private static void writeResponse(HttpExchange exchange, int status, String body)
      throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(bytes);
    }
    System.out.printf("Served %s %s → %d%n", exchange.getRequestMethod(),
        exchange.getRequestURI(), status);
  }

  private static String escapeJson(String s) {
    if (s == null) return "";
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }

  private static String requireEnv(String name) {
    String value = System.getenv(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("Required environment variable not set: " + name);
    }
    return value;
  }

  private void stop() {
    server.stop(0);
  }

  /**
   * Main entry point. Required environment variables: {@code GOODMEM_API_KEY},
   * {@code OPENAI_API_KEY}. Optional: {@code GOODMEM_URL} (default {@code http://localhost:8080}).
   */
  public static void main(String[] args) throws Exception {
    final HttpServer s = new HttpServer();
    Runtime.getRuntime().addShutdownHook(new Thread(s::stop));
  }
}
