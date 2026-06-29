# HTTP Example

**Note:** This is an advanced scenario useful for people who want to *manually* instrument their own code.

This is a simple example that demonstrates how to use the OpenTelemetry SDK to *manually* instrument
a simple HTTP-based client/server application. The example creates the **root span** on the client
and sends the context over the HTTP request. On the server side, the example shows how to extract
the context and create a **child span** with an attached **span event**.

## GoodMem Smoke-Test Extension

The server and client have been extended to run the GoodMem
[getting-started workflow](https://docs.goodmem.ai/docs/get-started/nextsteps/) end-to-end as a
Phase-1 OTel smoke test.

### Trace propagation chain

```
HttpClient (CLIENT span)
  └─ HttpServer GET /goodmem/setup (SERVER span — extracts traceparent from client)
       ├─ GoodmemProxy POST /v1/embedders (CLIENT span → GoodMem SERVER span)
       ├─ GoodmemProxy POST /v1/spaces    (CLIENT span → GoodMem SERVER span)
       └─ GoodmemProxy POST /v1/llms      (CLIENT span → GoodMem SERVER span)
  └─ HttpServer POST /goodmem/ingest (SERVER span)
       └─ GoodmemProxy POST /v1/memories  (CLIENT span → GoodMem SERVER span)
  └─ HttpServer GET /goodmem/search  (SERVER span)
       └─ GoodmemProxy GET /v1/memories:retrieve (CLIENT span → GoodMem SERVER span)
```

All spans share the same **trace ID** — verifying that GoodMem's Phase-1 interceptors correctly
parent incoming spans to the upstream caller.

### Endpoints added to HttpServer (port 9090)

| Method | Path | Description |
|--------|------|-------------|
| `GET`  | `/`  | Echo "Hello World!" (original demo) |
| `GET`  | `/goodmem/setup` | Creates embedder + space + LLM; returns `{"embedderId","spaceId","llmId"}` |
| `POST` | `/goodmem/ingest?spaceId=UUID` | Ingests request body as a text memory; returns `{"memoryId"}` |
| `GET`  | `/goodmem/search?spaceId=UUID&q=...` | Semantic search; returns GoodMem NDJSON stream |

## How to Run

### Prerequisites

* Java 17+
* A running GoodMem server (default: `http://localhost:8080`)
* An OpenAI API key (used by GoodMem for text-embedding-3-small and gpt-4o)
* A GoodMem API key

### Environment variables

| Variable | Required | Default | Description |
|----------|----------|---------|-------------|
| `GOODMEM_API_KEY` | **yes** | — | API key for the GoodMem server (`x-api-key` header) |
| `OPENAI_API_KEY` | **yes** | — | OpenAI API key forwarded to GoodMem for embedder/LLM creation |
| `GOODMEM_URL` | no | `http://localhost:8080` | GoodMem server base URL |
| `EXAMPLE_SERVER_URL` | no | `http://127.0.0.1:9090` | Example server URL (used by the client) |

## 1 - Compile

```shell
../gradlew shadowJar
```

## 2 - Start the Server

### Option A: Default (log spans to stdout)

```shell
export GOODMEM_API_KEY=<your-goodmem-api-key>
export OPENAI_API_KEY=<your-openai-api-key>
# optional: export GOODMEM_URL=http://localhost:8080

java -cp ./build/libs/opentelemetry-examples-http-0.1.0-SNAPSHOT-all.jar \
     io.opentelemetry.example.http.HttpServer
```

Expected output:
```
Server ready on http://127.0.0.1:9090
  GoodMem target: http://localhost:8080
```

OTel spans are logged to stdout via `LabeledLoggingSpanExporter`. Verify that GoodMem SERVER
spans appear with a `parentSpanId` matching the example server's CLIENT span — confirming
end-to-end trace-context propagation.

### Option B: Export to Jaeger

To export spans to a Jaeger all-in-one collector (useful for visual trace inspection):

1. Start Jaeger all-in-one:
   ```shell
   docker run --rm -it --name jaeger \
     -e COLLECTOR_OTLP_ENABLED=true \
     -p 4317:4317 \
     -p 16686:16686 \
     jaegertracing/all-in-one:latest
   ```

2. Start the server with OTLP export enabled:
   ```shell
   export GOODMEM_API_KEY=<your-goodmem-api-key>
   export OPENAI_API_KEY=<your-openai-api-key>
   export OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:4317
   export OTEL_SERVICE_NAME=http-example  # optional
   
   java -cp ./build/libs/opentelemetry-examples-http-0.1.0-SNAPSHOT-all.jar \
        io.opentelemetry.example.http.HttpServer
   ```

3. View traces in the Jaeger UI: <http://localhost:16686>

Alternatively, use the GoodMem Jaeger overlay to run both GoodMem and Jaeger together in
Docker Compose. See `~/dev/goodmem/docker-compose.jaeger.yml` for setup details.

## 3 - Start the Client

```shell
java -cp ./build/libs/opentelemetry-examples-http-0.1.0-SNAPSHOT-all.jar \
     io.opentelemetry.example.http.HttpClient
```

The client runs the GoodMem workflow once and then repeats every 30 seconds.

- **Option A (stdout logging):** Spans are logged to stdout. Parent-child relationships can be
  verified by comparing `parentSpanId` values across log lines.
- **Option B (Jaeger export):** Spans appear in the Jaeger UI with full visualization of the
  trace tree, spans, events, and attributes.
