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
    server.createContext("/goodmem/embedders", new CreateEmbedderHandler(proxy, voyageApiKey));
    server.createContext("/goodmem/spaces", new CreateSpaceHandler(proxy));
    server.createContext("/goodmem/llms", new CreateLLMHandler(proxy, anthropicApiKey));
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
  //  POST /goodmem/embedders  →  POST /v1/embedders
  //  The OpenAI API key is read from the server's environment, not the request.
  // ---------------------------------------------------------------------------

  private static class CreateEmbedderHandler implements HttpHandler {

    private final GoodmemProxy proxy;
    private final String voyageApiKey;

    CreateEmbedderHandler(GoodmemProxy proxy, String voyageApiKey) {
      this.proxy = proxy;
      this.voyageApiKey = voyageApiKey;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("POST /goodmem/embedders"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "POST");
                span.setAttribute("http.target", "/goodmem/embedders");
                try {
                  String embedderId = proxy.createEmbedder(voyageApiKey);
                  span.setAttribute("goodmem.embedder.id", embedderId);
                  writeResponse(
                      exchange, 201, JSON.writeValueAsString(Map.of("embedderId", embedderId)));
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/spaces  →  POST /v1/spaces
  //  Request body: {"embedderId": "<uuid>"}
  // ---------------------------------------------------------------------------

  private static class CreateSpaceHandler implements HttpHandler {

    private final GoodmemProxy proxy;

    CreateSpaceHandler(GoodmemProxy proxy) {
      this.proxy = proxy;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("POST /goodmem/spaces"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "POST");
                span.setAttribute("http.target", "/goodmem/spaces");
                try {
                  byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
                  JsonNode body = JSON.readTree(bodyBytes);
                  String embedderId = body.path("embedderId").asText(null);
                  if (embedderId == null || embedderId.isBlank()) {
                    writeResponse(
                        exchange, 400, "{\"error\":\"request body must contain embedderId\"}");
                    return;
                  }
                  String spaceId = proxy.createSpace(embedderId);
                  span.setAttribute("goodmem.space.id", spaceId);
                  writeResponse(
                      exchange, 201, JSON.writeValueAsString(Map.of("spaceId", spaceId)));
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
    }
  }

  // ---------------------------------------------------------------------------
  //  POST /goodmem/llms  →  POST /v1/llms
  //  The OpenAI API key is read from the server's environment, not the request.
  // ---------------------------------------------------------------------------

  private static class CreateLLMHandler implements HttpHandler {

    private final GoodmemProxy proxy;
    private final String openAiApiKey;

    CreateLLMHandler(GoodmemProxy proxy, String openAiApiKey) {
      this.proxy = proxy;
      this.openAiApiKey = openAiApiKey;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      ((ExtendedSpanBuilder) tracer.spanBuilder("POST /goodmem/llms"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "POST");
                span.setAttribute("http.target", "/goodmem/llms");
                try {
                  String llmId = proxy.createLLM(openAiApiKey);
                  span.setAttribute("goodmem.llm.id", llmId);
                  writeResponse(
                      exchange, 201, JSON.writeValueAsString(Map.of("llmId", llmId)));
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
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
      ((ExtendedSpanBuilder) tracer.spanBuilder("POST /goodmem/memories"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "POST");
                span.setAttribute("http.target", "/goodmem/memories");
                try {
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
                            exchange,
                            400,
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
                  writeResponse(
                      exchange, 201, JSON.writeValueAsString(Map.of("memoryId", memoryId)));
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
                }
              });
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
      ((ExtendedSpanBuilder) tracer.spanBuilder("GET /goodmem/memories/retrieve"))
          .setParentFrom(openTelemetry.getPropagators(), flatHeaders(exchange))
          .setSpanKind(SpanKind.SERVER)
          .startAndRun(
              () -> {
                Span span = Span.current();
                span.setAttribute("http.method", "GET");
                span.setAttribute("http.target", "/goodmem/memories/retrieve");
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
                  span.setAttribute("goodmem.retrieve.query", query);
                  span.setAttribute("goodmem.retrieve.space_id", spaceId);
                  String results = proxy.search(spaceId, query);
                  writeResponse(exchange, 200, results);
                } catch (IOException e) {
                  span.setStatus(StatusCode.ERROR, e.getMessage());
                  writeErrorResponse(exchange, 502, e.getMessage());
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
