/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

import static io.opentelemetry.api.common.AttributeKey.stringKey;

import com.fasterxml.jackson.databind.JsonNode;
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
 * <p>Each endpoint maps 1-to-1 to a GoodMem REST endpoint, acting as a thin proxy that injects
 * W3C trace context so GoodMem's Phase-1 OTel interceptors produce child spans in the same trace.
 *
 * <p>Endpoint mapping:
 * <pre>
 *   POST /goodmem/embedders          → POST /v1/embedders
 *   POST /goodmem/spaces             → POST /v1/spaces
 *   POST /goodmem/llms               → POST /v1/llms
 *   POST /goodmem/memories           → POST /v1/memories
 *   GET  /goodmem/memories/retrieve  → GET  /v1/memories:retrieve
 * </pre>
 *
 * <p>The resulting trace tree for one complete workflow looks like:
 * <pre>
 *   CLIENT (HttpClient) ─ goodmem-workflow
 *     ├─ CLIENT POST /goodmem/embedders
 *     │    └─ SERVER /goodmem/embedders → CLIENT POST /v1/embedders → GoodMem SERVER span
 *     ├─ CLIENT POST /goodmem/spaces
 *     │    └─ SERVER /goodmem/spaces    → CLIENT POST /v1/spaces    → GoodMem SERVER span
 *     ├─ CLIENT POST /goodmem/llms
 *     │    └─ SERVER /goodmem/llms      → CLIENT POST /v1/llms      → GoodMem SERVER span
 *     ├─ CLIENT POST /goodmem/memories
 *     │    └─ SERVER /goodmem/memories  → CLIENT POST /v1/memories  → GoodMem SERVER span
 *     └─ CLIENT GET  /goodmem/memories/retrieve
 *          └─ SERVER /goodmem/memories/retrieve → CLIENT GET /v1/memories:retrieve → GoodMem SERVER span
 * </pre>
 *
 * <p>Required environment variables:
 * <ul>
 *   <li>{@code GOODMEM_API_KEY} – API key for the GoodMem server ({@code x-api-key} header)
 *   <li>{@code OPENAI_API_KEY} – forwarded to GoodMem when registering embedders and LLMs
 * </ul>
 * Optional: {@code GOODMEM_URL} (default {@code http://localhost:8080}).
 *
 * <p>Runs on port {@value #PORT} to avoid conflicting with GoodMem's default port 8080.
 */
public final class HttpServer {

  static final int PORT = 8090;

  private static final OpenTelemetry openTelemetry = ExampleConfiguration.initOpenTelemetry();
  private static final Tracer tracer =
      openTelemetry.getTracer("io.opentelemetry.example.http.HttpServer");
  private static final ObjectMapper JSON = new ObjectMapper();

  private final com.sun.net.httpserver.HttpServer server;

  private HttpServer() throws IOException {
    String goodmemUrl =
        System.getenv().getOrDefault("GOODMEM_URL", GoodmemProxy.DEFAULT_GOODMEM_URL);
    String goodmemApiKey = requireEnv("GOODMEM_API_KEY");
    int len = goodmemApiKey.length();
    System.out.printf("GoodMem API Key: %s...%s\n", 
        goodmemApiKey.substring(0, 4), goodmemApiKey.substring(len - 4, len));
    String voyageApiKey = requireEnv("VOYAGE_API_KEY");
    String anthropicApiKey = requireEnv("ANTHROPIC_API_KEY");

    GoodmemProxy proxy = new GoodmemProxy(openTelemetry, goodmemUrl, goodmemApiKey);

    server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(PORT), 0);
    server.createContext("/", new HelloHandler());
    server.createContext("/goodmem/embedders", new EmbedderHandler(proxy, voyageApiKey));
    server.createContext("/goodmem/spaces", new SpaceHandler(proxy));
    server.createContext("/goodmem/llms", new LLMHandler(proxy, anthropicApiKey));
    server.createContext("/goodmem/memories/retrieve", new RetrieveMemoryHandler(proxy));
    // "/goodmem/memories" is registered after "/goodmem/memories/retrieve" so the longer
    // prefix matches first when the JDK dispatcher resolves contexts.
    server.createContext("/goodmem/memories", new CreateMemoryHandler(proxy));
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
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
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
  //  POST /goodmem/embedders          → POST   /v1/embedders
  //  DELETE /goodmem/embedders/{id}   → DELETE /v1/embedders/{id}
  //  The Voyage API key is read from the server's environment, not the request.
  // ---------------------------------------------------------------------------

  private static class EmbedderHandler implements HttpHandler {

    private final GoodmemProxy proxy;
    private final String voyageApiKey;

    EmbedderHandler(GoodmemProxy proxy, String voyageApiKey) {
      this.proxy = proxy;
      this.voyageApiKey = voyageApiKey;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      String method = exchange.getRequestMethod();
      ((ExtendedSpanBuilder) tracer.spanBuilder(method + " /goodmem/embedders"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", method);
                span.setAttribute("http.target", exchange.getRequestURI().getPath());
                try {
                  if ("POST".equals(method)) {
                    handlePost(exchange, span);
                  } else if ("DELETE".equals(method)) {
                    handleDelete(exchange);
                  } else {
                    throw new IOException("Method not allowed: " + method);
                  }
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }

    private void handlePost(HttpExchange exchange, Span span) throws IOException {
      String embedderId = proxy.createEmbedder(voyageApiKey);
      span.setAttribute("goodmem.embedder.id", embedderId);
      writeResponse(exchange, 201, JSON.writeValueAsString(Map.of("embedderId", embedderId)));
    }

    private void handleDelete(HttpExchange exchange) throws IOException {
      String id = trailingPathSegment(exchange, "/goodmem/embedders/");
      if (id == null) {
        writeResponse(exchange, 400, "{\"error\":\"missing embedder id in path\"}");
        return;
      }
      proxy.deleteEmbedder(id);
      writeNoContentResponse(exchange);
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/spaces             → POST   /v1/spaces
  //  DELETE /goodmem/spaces/{id}      → DELETE /v1/spaces/{id}
  //  Request body for POST: {"embedderId": "<uuid>"}
  // ---------------------------------------------------------------------------

  private static class SpaceHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    SpaceHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      String method = exchange.getRequestMethod();
      ((ExtendedSpanBuilder) tracer.spanBuilder(method + " /goodmem/spaces"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", method);
                span.setAttribute("http.target", exchange.getRequestURI().getPath());
                try {
                  if ("POST".equals(method)) {
                    handlePost(exchange, span);
                  } else if ("DELETE".equals(method)) {
                    handleDelete(exchange);
                  } else {
                    throw new IOException("Method not allowed: " + method);
                  }
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }

    private void handlePost(HttpExchange exchange, Span span) throws IOException {
      byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
      JsonNode body = JSON.readTree(bodyBytes);
      String embedderId = body.path("embedderId").asText(null);
      if (embedderId == null || embedderId.isBlank()) {
        writeResponse(exchange, 400, "{\"error\":\"request body must contain embedderId\"}");
        return;
      }
      String spaceId = proxy.createSpace(embedderId);
      span.setAttribute("goodmem.space.id", spaceId);
      writeResponse(exchange, 201, JSON.writeValueAsString(Map.of("spaceId", spaceId)));
    }

    private void handleDelete(HttpExchange exchange) throws IOException {
      String id = trailingPathSegment(exchange, "/goodmem/spaces/");
      if (id == null) {
        writeResponse(exchange, 400, "{\"error\":\"missing space id in path\"}");
        return;
      }
      proxy.deleteSpace(id);
      writeNoContentResponse(exchange);
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/llms               → POST   /v1/llms
  //  DELETE /goodmem/llms/{id}        → DELETE /v1/llms/{id}
  //  The Anthropic API key is read from the server's environment, not the request.
  // ---------------------------------------------------------------------------

  private static class LLMHandler implements HttpHandler {

    private final GoodmemProxy proxy;
    private final String anthropicApiKey;

    LLMHandler(GoodmemProxy proxy, String anthropicApiKey) {
      this.proxy = proxy;
      this.anthropicApiKey = anthropicApiKey;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      String method = exchange.getRequestMethod();
      ((ExtendedSpanBuilder) tracer.spanBuilder(method + " /goodmem/llms"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", method);
                span.setAttribute("http.target", exchange.getRequestURI().getPath());
                try {
                  if ("POST".equals(method)) {
                    handlePost(exchange, span);
                  } else if ("DELETE".equals(method)) {
                    handleDelete(exchange);
                  } else {
                    throw new IOException("Method not allowed: " + method);
                  }
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }

    private void handlePost(HttpExchange exchange, Span span) throws IOException {
      String llmId = proxy.createLLM(anthropicApiKey);
      span.setAttribute("goodmem.llm.id", llmId);
      writeResponse(exchange, 201, JSON.writeValueAsString(Map.of("llmId", llmId)));
    }

    private void handleDelete(HttpExchange exchange) throws IOException {
      String id = trailingPathSegment(exchange, "/goodmem/llms/");
      if (id == null) {
        writeResponse(exchange, 400, "{\"error\":\"missing llm id in path\"}");
        return;
      }
      proxy.deleteLLM(id);
      writeNoContentResponse(exchange);
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/memories?spaceId=UUID  →  POST /v1/memories
  //  Request body: plain text to store as a memory.
  // ---------------------------------------------------------------------------

  private static class CreateMemoryHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    CreateMemoryHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      String method = exchange.getRequestMethod();
      ((ExtendedSpanBuilder) tracer.spanBuilder(method + " /goodmem/memories"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", method);
                span.setAttribute("http.target", "/goodmem/memories");
                try {
                  if ("POST".equals(method)) {
                    handlePost(exchange, span);
                  } else {
                    throw new IOException("Method not allowed: " + method);
                  }
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }

    private void handlePost(HttpExchange exchange, Span span) throws IOException {
      String spaceId = queryParam(exchange, "spaceId");
      if (spaceId == null || spaceId.isBlank()) {
        writeResponse(exchange, 400, "{\"error\":\"missing spaceId query param\"}");
        return;
      }
      byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
      if (bodyBytes.length == 0) {
        writeResponse(exchange, 400, "{\"error\":\"request body is empty\"}");
        return;
      }
      String contentTypeHeader = exchange.getRequestHeaders().getFirst("Content-Type");
      String memoryId;
      if (contentTypeHeader != null && contentTypeHeader.startsWith("application/json")) {
        JsonNode body = JSON.readTree(bodyBytes);
        String b64 = body.path("originalContentB64").asText(null);
        String mimeType = body.path("contentType").asText("application/octet-stream");
        if (b64 != null && !b64.isBlank()) {
          byte[] content = java.util.Base64.getDecoder().decode(b64);
          memoryId = proxy.createMemoryBinary(spaceId, content, mimeType);
        } else {
          String text = body.path("originalContent").asText(null);
          if (text == null || text.isBlank()) {
            writeResponse(
                exchange, 400,
                "{\"error\":\"body must contain originalContent or originalContentB64\"}");
            return;
          }
          memoryId = proxy.createMemory(spaceId, text);
        }
      } else {
        String text = new String(bodyBytes, StandardCharsets.UTF_8);
        memoryId = proxy.createMemory(spaceId, text);
      }
      span.setAttribute("goodmem.memory.id", memoryId);
      writeResponse(exchange, 201, JSON.writeValueAsString(Map.of("memoryId", memoryId)));
    }
  }

  // ---------------------------------------------------------------------------
  //  GET /goodmem/memories/retrieve?spaceId=UUID&q=...  →  GET /v1/memories:retrieve
  //  Streams the NDJSON response back to the caller unchanged.
  // ---------------------------------------------------------------------------

  private static class RetrieveMemoryHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    RetrieveMemoryHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      String method = exchange.getRequestMethod();
      ((ExtendedSpanBuilder) tracer.spanBuilder(method + " /goodmem/memories/retrieve"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", method);
                span.setAttribute("http.target", "/goodmem/memories/retrieve");
                try {
                  if ("GET".equals(method)) {
                    handleGet(exchange, span);
                  } else {
                    throw new IOException("Method not allowed: " + method);
                  }
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }

    private void handleGet(HttpExchange exchange, Span span) throws IOException {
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
      span.setAttribute("goodmem.retrieve.query", query);
      span.setAttribute("goodmem.retrieve.space_id", spaceId);
      String results = proxy.search(spaceId, query);
      writeResponse(exchange, 200, results);
    }
  }

  // ---------------------------------------------------------------------------
  //  Utility helpers
  // ---------------------------------------------------------------------------

  /**
   * Returns the path segment after {@code prefix}, or {@code null} if the request URI does not
   * start with {@code prefix} or the trailing segment is blank.
   *
   * <p>Example: prefix {@code "/goodmem/embedders/"}, URI {@code "/goodmem/embedders/abc-123"}
   * → {@code "abc-123"}.
   */
  private static String trailingPathSegment(HttpExchange exchange, String prefix) {
    String path = exchange.getRequestURI().getPath();
    if (!path.startsWith(prefix)) return null;
    String segment = path.substring(prefix.length());
    return segment.isBlank() ? null : segment;
  }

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
      if (pair.substring(0, eq).equals(name)) {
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
    System.out.printf(
        "Served %s %s → %d%n", exchange.getRequestMethod(), exchange.getRequestURI(), status);
  }

  private static void writeNoContentResponse(HttpExchange exchange) throws IOException {
    exchange.sendResponseHeaders(204, -1);
    System.out.printf(
        "Served %s %s → 204%n", exchange.getRequestMethod(), exchange.getRequestURI());
  }

  private static void writeErrorResponse(HttpExchange exchange, int status, String message)
      throws IOException {
    String safe = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
    writeResponse(exchange, status, "{\"error\":\"" + safe + "\"}");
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
   * Main entry point. 
   * 
   * <p>Required env vars: 
   * - {@code GOODMEM_API_KEY}
   * - {@code OPENAI_API_KEY}
   * 
   * <p>Optional env vars:
   * - {@code GOODMEM_URL} (default {@code "http://localhost:8080"}).
   */
  public static void main(String[] args) throws Exception {
    final HttpServer s = new HttpServer();
    Runtime.getRuntime().addShutdownHook(new Thread(s::stop));
  }
}
