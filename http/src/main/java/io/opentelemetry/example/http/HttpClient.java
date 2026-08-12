/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.example.http;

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

  record ResearchPaper(
    String pdfPath,
    String title,
    String contributionName
  ) { }

  private static final List<ResearchPaper> PDF_PATHS = List.of(
      new ResearchPaper(
        "/home/mogab/Downloads/1603.09320v4.pdf", 
        "Efficient and robust approximate nearest neighbor search using Hierarchical Navigable Small World graphs", 
        "Hierarchical Navigable Small Worlds"),
      new ResearchPaper(
        "/home/mogab/Downloads/1911.05722v3.pdf", 
        "Momentum Contrast for Unsupervised Visual Representation Learning", 
        "Momentum Contrast (MoCo)"),
      new ResearchPaper(
        "/home/mogab/Downloads/2112.09118v4.pdf", 
        "Unsupervised Dense Information Retrieval with Contrastive Learning", 
        "dense retriever training with contrastive learning"),
      new ResearchPaper(
        "/home/mogab/Downloads/2310.09497v2.pdf", 
        "A Setwise Approach for Effective and Highly Efficient Zero-shot Ranking with Large Language Models", 
        "the Setwise prompting approach"),
      new ResearchPaper(
        "/home/mogab/Downloads/2406.12045v1.pdf", 
        "τ-bench: A Benchmark for Tool-Agent-User Interaction in Real-World Domains", 
        "the tau-bench benchmark"),
      new ResearchPaper(
        "/home/mogab/Downloads/2504.11468v1.pdf", 
        "SFT or RL? An Early Investigation into Training R1-Like Reasoning Large Vision-Language Models", 
        "VLAA-Thinking"),
      new ResearchPaper(
        "/home/mogab/Downloads/2505.02466v1.pdf", 
        "Tevatron 2.0: Unified Document Retrieval Toolkit across Scale, Language, and Modality", 
        "Tevatron 2.0 and OmniEmbed"),
      new ResearchPaper(
        "/home/mogab/Downloads/2506.08276v2.pdf", 
        "LEANN: A LOW-STORAGE OVERHEAD VECTOR INDEX", 
        "LEANN"),
      new ResearchPaper(
        "/home/mogab/Downloads/2508.06600v1.pdf", 
        "BrowseComp-Plus: A More Fair and Transparent Evaluation Benchmark of Deep-Research Agent", 
        "the BrowseComp-Plus benchmark"),
      new ResearchPaper(
        "/home/mogab/Downloads/2601.20789v3.pdf", 
        "SERA: Soft-Verified Efficient Repository Agents", 
        "SERA (Soft-verified Efficient Repository Agents)"),
      new ResearchPaper(
        "/home/mogab/Downloads/2603.04384v3.pdf", 
        "AgentIR: Reasoning-Aware Retrieval for Deep Research Agents", 
        "Reasoning-aware retrieval and DR-Synth (deep research synthesis)"),
      new ResearchPaper(
        "/home/mogab/Downloads/2603.10165v1.pdf", 
        "OpenClaw-RL: Train Any Agent Simply by Talking", 
        "OpenClaw-RL and Hindsight guided on-policy distillation"),
      new ResearchPaper(
        "/home/mogab/Downloads/2603.15031v1.pdf", 
        "ATTENTION RESIDUALS",
        "Attention residuals (AttnRes) and Block attention residuals (AttnRes)"),
      new ResearchPaper(
        "/home/mogab/Downloads/2603.20278v1.pdf", 
        "OpenResearcher: A Fully Open Pipeline for Long-Horizon Deep Research Trajectory Synthesis", 
        "OpenResearcher"),
      new ResearchPaper(
        "/home/mogab/Downloads/2603.28052v1.pdf", 
        "Meta-Harness: End-to-End Optimization of Model Harnesses", 
        "Meta-Harness"),
      new ResearchPaper(
        "/home/mogab/Downloads/2604.02268v2.pdf", 
        "SKILL0: In-Context Agentic Reinforcement Learning for Skill Internalization", 
        "SKILL0"),
      new ResearchPaper(
        "/home/mogab/Downloads/2605.06944v2.pdf", 
        "AIMIP Phase 1: systematic evaluations of AI weather and climate models", 
        "the AI weather and climate model intercomparison project (AIMIP)")
  );

  private static final List<String> QUERY_PATTERNS = List.of(
      "What problem is the paper \"%s\" solving?",
      "What is/are the major contribution of the technology: %s?"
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
    String embedderId = null;
    String spaceId = null;
    try (Scope ignored = workflowSpan.makeCurrent()) {

      // Step 1 – POST /goodmem/embedders  →  GoodMem POST /v1/embedders
      System.out.println("[workflow] Step 1 - create embedder");
      String embedderBody = callPost("/goodmem/embedders", "", workflowSpan);
      if (embedderBody == null) return null;
      embedderId = JSON.readTree(embedderBody).path("embedderId").asText(null);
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
      if (spacesBody == null) {
        System.out.println("[workflow] rolling back: deleting embedder " + embedderId);
        callDelete("/goodmem/embedders/" + embedderId, workflowSpan);
        return null;
      }
      spaceId = JSON.readTree(spacesBody).path("spaceId").asText(null);
      if (spaceId == null || spaceId.isBlank()) {
        fail(workflowSpan, "createSpace response missing spaceId: " + spacesBody);
        System.out.println("[workflow] rolling back: deleting embedder " + embedderId);
        callDelete("/goodmem/embedders/" + embedderId, workflowSpan);
        return null;
      }
      System.out.println("[workflow] spaceId=" + spaceId);
      workflowSpan.setAttribute("goodmem.space.id", spaceId);

      // Step 3 – POST /goodmem/llms  →  GoodMem POST /v1/llms
      System.out.println("[workflow] Step 3 - create LLM");
      String llmBody = callPost("/goodmem/llms", "", workflowSpan);
      if (llmBody == null) {
        System.out.println("[workflow] rolling back: deleting space " + spaceId + " and embedder " + embedderId);
        callDelete("/goodmem/spaces/" + spaceId, workflowSpan);
        callDelete("/goodmem/embedders/" + embedderId, workflowSpan);
        return null;
      }
      String llmId = JSON.readTree(llmBody).path("llmId").asText(null);
      if (llmId == null || llmId.isBlank()) {
        fail(workflowSpan, "createLLM response missing llmId: " + llmBody);
        System.out.println("[workflow] rolling back: deleting space " + spaceId + " and embedder " + embedderId);
        callDelete("/goodmem/spaces/" + spaceId, workflowSpan);
        callDelete("/goodmem/embedders/" + embedderId, workflowSpan);
        return null;
      }
      System.out.println("[workflow] llmId=" + llmId);

      return new GoodmemIds(List.of(embedderId), List.of(spaceId), List.of(llmId));

    } catch (IOException e) {
      workflowSpan.setStatus(StatusCode.ERROR, e.getMessage());
      System.err.println("[workflow] unexpected error: " + e.getMessage());
      if (spaceId != null) {
        System.out.println("[workflow] rolling back: deleting space " + spaceId);
        callDelete("/goodmem/spaces/" + spaceId, workflowSpan);
      }
      if (embedderId != null) {
        System.out.println("[workflow] rolling back: deleting embedder " + embedderId);
        callDelete("/goodmem/embedders/" + embedderId, workflowSpan);
      }
      return null;

    } finally {
      workflowSpan.end();
    }
  }

  /**
   * Ingests one PDF file and runs all queries against it, each under its own parent CLIENT span.
   *
   * @param ids IDs produced by {@link #runGoodmemCreateWorkflow()}
   * @param pdfPath absolute path to the PDF file to ingest
   */
  void runGoodmemMemoryWorkflow(GoodmemIds ids, ResearchPaper paper) {
    Span workflowSpan =
        tracer.spanBuilder("goodmem-memory-workflow").setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = workflowSpan.makeCurrent()) {

      String spaceId = ids.spaceIds.get(0);
      workflowSpan.setAttribute("goodmem.pdf.path", paper.pdfPath);

      // Step 4 – POST /goodmem/memories?spaceId=...  →  GoodMem POST /v1/memories
      System.out.println("[workflow] Step 4 - ingest PDF: " + paper.pdfPath);
      byte[] pdfBytes = Files.readAllBytes(Path.of(paper.pdfPath));
      String b64 = Base64.getEncoder().encodeToString(pdfBytes);
      String requestBody = JSON.writeValueAsString(
          Map.of("originalContentB64", b64, "contentType", "application/pdf"));
      String memoryBody = callPost(
          "/goodmem/memories?spaceId=" + spaceId, requestBody, workflowSpan);
      if (memoryBody == null) return;
      System.out.println("[workflow] memoryId=" + JSON.readTree(memoryBody).path("memoryId").asText());

      // Step 5 – run each query
      String query = String.format(QUERY_PATTERNS.get(0), paper.title);
      System.out.println("[workflow] Step 5a - retrieve: \n\"" + query + "\"");
      String retrievePath =
        "/goodmem/memories/retrieve?spaceId=" + spaceId + "&q=" + encode(query);
      String retrieveBody = callGet(retrievePath, workflowSpan);
      if (retrieveBody == null) {
        System.out.println("[memoryWorkflow] no response received");
        return;
      }
      System.out.println("[workflow] retrieve response:\n" + retrieveBody);

      query = String.format(QUERY_PATTERNS.get(1), paper.contributionName);
      System.out.println("[workflow] Step 5b - retrieve: \n\"" + query + "\"");
      retrievePath =
        "/goodmem/memories/retrieve?spaceId=" + spaceId + "&q=" + encode(query);
      retrieveBody = callGet(retrievePath, workflowSpan);
      if (retrieveBody == null) {
        System.out.println("[memoryWorkflow] no response received");
        return;
      }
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

  /**
   * Issues {@code DELETE serverUrl+path}, injects W3C trace context. Used for rollback cleanup;
   * logs failures but does not propagate them (best-effort delete).
   */
  private void callDelete(String path, Span parentSpan) {
    URI uri = URI.create(serverUrl + path);
    Span span = tracer.spanBuilder("DELETE " + path).setSpanKind(SpanKind.CLIENT).startSpan();
    try (Scope ignored = span.makeCurrent()) {
      span.setAttribute(HttpAttributes.HTTP_REQUEST_METHOD, "DELETE");
      span.setAttribute(UrlAttributes.URL_FULL, uri.toString());
      HttpURLConnection con = (HttpURLConnection) uri.toURL().openConnection();
      con.setRequestMethod("DELETE");
      injectTraceContext(con);
      int status = con.getResponseCode();
      span.setAttribute("http.status_code", status);
      if (status >= 400) {
        span.setStatus(StatusCode.ERROR, "HTTP " + status);
        System.err.println("[client] DELETE " + path + " → " + status + " (rollback failed)");
      }
    } catch (Exception e) {
      span.setStatus(StatusCode.ERROR, e.getMessage());
      System.err.println("[client] DELETE " + path + " failed (rollback): " + e.getMessage());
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

    Thread t = new Thread(() -> {
        // First: one plain hello to confirm basic connectivity
        try {
            client.makeHelloRequest();
        } catch (IOException e) {
            System.err.println("[hello] failed: " + e.getMessage());
        }

        // GoodmemIds ids = client.runGoodmemCreateWorkflow();
        // if (ids == null) {
        //     System.err.println("[createWorkflow] error");
        //     return;
        // }
        GoodmemIds ids = new GoodmemIds(
            List.of("019eb8a7-1986-74c1-8985-397275cea5ba") /* Embedder ID(s) */, 
            List.of("019eb8a7-19c8-7503-9886-35d549279738") /* Space ID(s) */, 
            List.of("019eb8a7-19fe-73ab-ac00-4b95fb0e298f") /* Language Model ID(s) */);

        // Ingest each PDF and run queries,
        // pausing for 15 seconds between papers
        for (int i = 0; i < PDF_PATHS.size(); i++) {
        try {
            client.runGoodmemMemoryWorkflow(ids, PDF_PATHS.get(i));
            if (i < PDF_PATHS.size() - 1) {
                Thread.sleep(15_000);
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
