/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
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
  private final String serverUrl;

  private static final List<String> PDF_PATHS = List.of(
      "/home/mogab/Downloads/1603.09320v4.pdf",
      "/home/mogab/Downloads/1911.05722v3.pdf",
      "/home/mogab/Downloads/2112.09118v4.pdf",
      "/home/mogab/Downloads/2310.09497v2.pdf",
      "/home/mogab/Downloads/2406.12045v1.pdf",
      "/home/mogab/Downloads/2504.11468v1.pdf",
      "/home/mogab/Downloads/2505.02466v1.pdf",
      "/home/mogab/Downloads/2506.08276v2.pdf",
      "/home/mogab/Downloads/2508.06600v1.pdf",
      "/home/mogab/Downloads/2601.20789v3.pdf",
      "/home/mogab/Downloads/2603.04384v3.pdf",
      "/home/mogab/Downloads/2603.10165v1.pdf",
      "/home/mogab/Downloads/2603.15031v1.pdf",
      "/home/mogab/Downloads/2603.20278v1.pdf",
      "/home/mogab/Downloads/2603.28052v1.pdf",
      "/home/mogab/Downloads/2604.02268v2.pdf",
      "/home/mogab/Downloads/2605.06944v2.pdf"
  );

  private static final List<String> QUERIES = List.of(
      "What problem is this paper solving?",
      "What is the major contribution of this paper?"
  );

  HttpClient(String serverUrl) {
    this.serverUrl = serverUrl;
  }

  // ---------------------------------------------------------------------------
  //  Original hello-world request (kept for baseline demo)
  // ---------------------------------------------------------------------------

  private void makeHelloRequest() throws IOException {
    URI uri = URI.create(serverUrl + "/");
    // URL url = new URL(serverUrl + "/");
    Span span = tracer.spanBuilder("GET /").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "GET");
      span.setAttribute(UrlAttributes.URL_FULL, uri.toString());
      HttpURLConnection con = openGet(uri);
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

  record GoodmemIds(
    List<String> embedderIds,
    List<String> spaceIds,
    List<String> llmIds) { }

  /**
   * Runs the complete GoodMem getting-started workflow in a single parent CLIENT span, calling
   * each example-server endpoint individually so every GoodMem operation gets its own span.
   *
   * <p>All spans produced inside (server spans, GoodMem spans) share this span's trace ID,
   * demonstrating end-to-end trace context propagation across five distinct hops.
   */
  GoodmemIds runGoodmemCreateWorkflow() {
    Span workflowSpan =
        tracer.spanBuilder("goodmem-create-workflow").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = workflowSpan.makeCurrent()) {

      // Step 1 – POST /goodmem/embedders  →  GoodMem POST /v1/embedders
      System.out.println("[workflow] Step 1 - create embedder");
      String embedderBody = callPost("/goodmem/embedders", "", workflowSpan);
      if (embedderBody == null) return null;
      String embedderId = JSON.readTree(embedderBody).path("embedderId").asText(null);
      if (embedderId == null || embedderId.isBlank()) {
        fail(workflowSpan, "createEmbedder response missing embedderId: " + embedderBody);
        return null;
      }
      System.out.println("[workflow] embedderId=" + embedderId);

      // Step 2 – POST /goodmem/spaces  →  GoodMem POST /v1/spaces
      System.out.println("[workflow] Step 2 - create space");
      String spacesBody = callPost(
          "/goodmem/spaces",
          JSON.writeValueAsString(Map.of("embedderId", embedderId)),
          workflowSpan);
      if (spacesBody == null) return null;
      String spaceId = JSON.readTree(spacesBody).path("spaceId").asText(null);
      if (spaceId == null || spaceId.isBlank()) {
        fail(workflowSpan, "createSpace response missing spaceId: " + spacesBody);
        return null;
      }
      System.out.println("[workflow] spaceId=" + spaceId);
      workflowSpan.setAttribute("goodmem.space.id", spaceId);

      // Step 3 – POST /goodmem/llms  →  GoodMem POST /v1/llms
      System.out.println("[workflow] Step 3 - create LLM");
      String llmBody = callPost("/goodmem/llms", "", workflowSpan);
      if (llmBody == null) return null;
      String llmId = JSON.readTree(llmBody).path("llmId").asText(null);
      if (llmId == null || llmId.isBlank()) {
        fail(workflowSpan, "createLLM response missing llmId: " + llmBody);
        return null;
      }
      System.out.println("[workflow] llmId=" + llmId);

      return new GoodmemIds(List.of(embedderId), List.of(spaceId), List.of(llmId));

    } catch (IOException e) {
      workflowSpan.setStatus(StatusCode.ERROR, e.getMessage());
      System.err.println("[workflow] unexpected error: " + e.getMessage());
    } finally {
      workflowSpan.end();
    }
    return null;
  }

  /**
   * Ingests one PDF file and runs all queries against it, each under its own parent CLIENT span.
   *
   * @param ids IDs produced by {@link #runGoodmemCreateWorkflow()}
   * @param pdfPath absolute path to the PDF file to ingest
   */
  void runGoodmemMemoryWorkflow(GoodmemIds ids, String pdfPath) {
    Span workflowSpan =
        tracer.spanBuilder("goodmem-memory-workflow").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = workflowSpan.makeCurrent()) {

      String spaceId = ids.spaceIds.get(0);
      workflowSpan.setAttribute("goodmem.pdf.path", pdfPath);

      // Step 4 – POST /goodmem/memories?spaceId=...  →  GoodMem POST /v1/memories
      System.out.println("[workflow] Step 4 - ingest PDF: " + pdfPath);
      byte[] pdfBytes = Files.readAllBytes(Path.of(pdfPath));
      String b64 = Base64.getEncoder().encodeToString(pdfBytes);
      String requestBody = JSON.writeValueAsString(
          Map.of("originalContentB64", b64, "contentType", "application/pdf"));
      String memoryBody = callPost(
          "/goodmem/memories?spaceId=" + spaceId, requestBody, workflowSpan);
      if (memoryBody == null) return;
      System.out.println("[workflow] memoryId=" + JSON.readTree(memoryBody).path("memoryId").asText());

      // Step 5 – run each query
      for (String query : QUERIES) {
        System.out.println("[workflow] Step 5 - retrieve: \"" + query + "\"");
        String retrievePath =
            "/goodmem/memories/retrieve?spaceId=" + spaceId + "&q=" + encode(query);
        String retrieveBody = callGet(retrievePath, workflowSpan);
        if (retrieveBody == null) return;
        System.out.println("[workflow] retrieve response:\n" + retrieveBody);
      }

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
    URI uri = URI.create(serverUrl + path);
    Span span = tracer.spanBuilder("GET " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "GET");
      span.setAttribute(UrlAttributes.URL_FULL, uri.toString());
      HttpURLConnection con = openGet(uri);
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
    URI uri = URI.create(serverUrl + path);
    Span span = tracer.spanBuilder("POST " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "POST");
      span.setAttribute(UrlAttributes.URL_FULL, uri.toString());
      HttpURLConnection con = (HttpURLConnection) uri.toURL().openConnection();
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

  private HttpURLConnection openGet(URI uri) throws IOException {
    HttpURLConnection con = (HttpURLConnection) uri.toURL().openConnection();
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
   *       (default {@code http://127.0.0.1:8090})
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

              var ids = client.runGoodmemCreateWorkflow();
              if (ids == null) {
                System.err.println("[createWorkflow] error");
                return;
              }

              // Ingest each PDF and run queries, pausing 30 s between papers
              for (int i = 0; i < PDF_PATHS.size(); i++) {
                try {
                  client.runGoodmemMemoryWorkflow(ids, PDF_PATHS.get(i));
                  if (i < PDF_PATHS.size() - 1) {
                    Thread.sleep(30_000);
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  break;
                } catch (Exception e) {
                  System.err.println("[memoryWorkflow] error: " + e.getMessage());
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
