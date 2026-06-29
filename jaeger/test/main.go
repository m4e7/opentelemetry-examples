// Smoke test: GoodMem → OTel → Jaeger trace propagation.
//
// Starts the GoodMem stack with a Jaeger all-in-one collector layered on top
// via the overlay compose file, exercises the REST API to generate spans, then
// queries Jaeger's HTTP API to verify that spans arrived with the expected
// operation names and parent-child relationships.
//
// Usage:
//
//	go run . \
//	  --env-path      /path/to/goodmem/config/local_dev.env \
//	  --compose-base  /path/to/goodmem/docker-compose.yml \
//	  --compose-overlay /path/to/goodmem/docker-compose.jaeger.yml \
//	  [--keep-up] [--api-key gm_...]
//
// Flags / environment variables:
//
//	--env-path        GOODMEM_ENV_PATH        Fully qualified path to the Docker Compose env file.
//	--compose-base    GOODMEM_COMPOSE_BASE    Fully qualified path to the base docker-compose.yml.
//	--compose-overlay GOODMEM_COMPOSE_OVERLAY Fully qualified path to the Jaeger overlay compose file.
//	--goodmem-url     GOODMEM_REST_URL        GoodMem REST base URL (default http://localhost:8080).
//	--jaeger-url      JAEGER_QUERY_URL        Jaeger query base URL (default http://localhost:16686).
//	--api-key         GOODMEM_API_KEY         GoodMem API key. Leave empty on a fresh DB; the test
//	                                          bootstraps its own key via POST /v1/system/init.
//	--keep-up                                 Leave containers running after the test so you can
//	                                          inspect traces in the Jaeger UI.
package main

import (
	"bufio"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// ── ANSI colours ──────────────────────────────────────────────────────────────

const (
	colorGreen  = "\033[0;32m"
	colorRed    = "\033[0;31m"
	colorYellow = "\033[1;33m"
	colorCyan   = "\033[0;36m"
	colorReset  = "\033[0m"
)

// ── Jaeger HTTP API response types ────────────────────────────────────────────

type jaegerServicesResp struct {
	Data []string `json:"data"`
}

type jaegerSpan struct {
	OperationName string `json:"operationName"`
	References    []struct {
		RefType string `json:"refType"`
	} `json:"references"`
}

type jaegerTrace struct {
	Spans []jaegerSpan `json:"spans"`
}

type jaegerTracesResp struct {
	Data []jaegerTrace `json:"data"`
}

// ── GoodMem API types ─────────────────────────────────────────────────────────

type systemInitResp struct {
	AlreadyInitialized bool   `json:"alreadyInitialized"`
	APIKey             string `json:"apiKey"`
}

// ── Test output ───────────────────────────────────────────────────────────────

var failures int

func pass(msg string) {
	fmt.Printf("  %sPASS%s: %s\n", colorGreen, colorReset, msg)
}

func fail(msg string) {
	fmt.Fprintf(os.Stderr, "  %sFAIL%s: %s\n", colorRed, colorReset, msg)
	failures++
}

func info(msg string) {
	fmt.Printf("%sINFO%s: %s\n", colorCyan, colorReset, msg)
}

func step(msg string) {
	fmt.Printf("\n%s── %s ──%s\n", colorYellow, msg, colorReset)
}

// ── Helpers ───────────────────────────────────────────────────────────────────

// envOr returns flagVal if non-empty, then the named environment variable, then
// defaultVal.
func envOr(flagVal, envVar, defaultVal string) string {
	if flagVal != "" {
		return flagVal
	}
	if v := os.Getenv(envVar); v != "" {
		return v
	}
	return defaultVal
}

// loadEnvFile parses a KEY=VALUE file (comments and blank lines skipped) and
// returns a slice of "KEY=VALUE" strings. Shell variable references such as
// $HOME or ${HOME} are expanded using the current process environment.
func loadEnvFile(path string) ([]string, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()

	var pairs []string
	scanner := bufio.NewScanner(f)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		idx := strings.IndexByte(line, '=')
		if idx < 0 {
			continue
		}
		key := strings.TrimSpace(line[:idx])
		val := os.ExpandEnv(strings.TrimSpace(line[idx+1:]))
		pairs = append(pairs, key+"="+val)
	}
	return pairs, scanner.Err()
}

// compose runs "docker compose <args>" with workDir as the working directory,
// inheriting stdout/stderr. extraEnv entries are appended to the current process
// environment so that docker compose can expand variables from the env file
// without those variables needing to be exported in the caller's shell.
func compose(workDir string, extraEnv []string, args ...string) error {
	cmd := exec.Command("docker", append([]string{"compose"}, args...)...)
	cmd.Dir = workDir
	cmd.Env = append(os.Environ(), extraEnv...)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	return cmd.Run()
}

// poll calls fn repeatedly with interval until it returns nil or timeout lapses.
func poll(timeout, interval time.Duration, fn func() error) error {
	deadline := time.Now().Add(timeout)
	for {
		if err := fn(); err == nil {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("timed out after %s", timeout)
		}
		time.Sleep(interval)
	}
}

// get issues an HTTP GET and returns the response body. headers is optional.
func get(url string, headers map[string]string) ([]byte, int, error) {
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return nil, 0, err
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	return body, resp.StatusCode, err
}

// post issues an HTTP POST with a JSON body and returns the response body.
func post(url, jsonBody string) ([]byte, int, error) {
	req, err := http.NewRequest(http.MethodPost, url, strings.NewReader(jsonBody))
	if err != nil {
		return nil, 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, 0, err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	return body, resp.StatusCode, err
}

// ── Main ──────────────────────────────────────────────────────────────────────

func main() {
	fEnvPath := flag.String("env-path", "", "Fully qualified path to the Docker Compose env file (e.g. .../config/local_dev.env)")
	fComposePath := flag.String("compose-base", "", "Fully qualified path to the base docker-compose.yml")
	fComposeOverlay := flag.String("compose-overlay", "", "Fully qualified path to the Jaeger overlay docker-compose file")
	fGoodmemURL := flag.String("goodmem-url", "", "GoodMem REST base URL")
	fJaegerURL := flag.String("jaeger-url", "", "Jaeger query base URL")
	fAPIKey := flag.String("api-key", "", "GoodMem API key")
	fKeepUp := flag.Bool("keep-up", false, "Leave containers running after the test")
	flag.Parse()

	envPath := envOr(*fEnvPath, "GOODMEM_ENV_PATH", "")
	composePath := envOr(*fComposePath, "GOODMEM_COMPOSE_BASE", "")
	composeOverlay := envOr(*fComposeOverlay, "GOODMEM_COMPOSE_OVERLAY", "")
	goodmemREST := envOr(*fGoodmemURL, "GOODMEM_REST_URL", "http://localhost:8080")
	jaegerQuery := envOr(*fJaegerURL, "JAEGER_QUERY_URL", "http://localhost:16686")
	apiKey := envOr(*fAPIKey, "GOODMEM_API_KEY", "")

	var missing []string
	if envPath == "" {
		missing = append(missing, "--env-path / GOODMEM_ENV_PATH")
	}
	if composePath == "" {
		missing = append(missing, "--compose-base / GOODMEM_COMPOSE_BASE")
	}
	if composeOverlay == "" {
		missing = append(missing, "--compose-overlay / GOODMEM_COMPOSE_OVERLAY")
	}
	if len(missing) > 0 {
		fmt.Fprintln(os.Stderr, "ERROR: missing required arguments:")
		for _, m := range missing {
			fmt.Fprintln(os.Stderr, "  "+m)
		}
		os.Exit(1)
	}

	// Verify docker compose v2 is available.
	if err := exec.Command("docker", "compose", "version").Run(); err != nil {
		fmt.Fprintln(os.Stderr, "ERROR: docker compose v2 plugin is required")
		os.Exit(1)
	}

	// The working directory for docker compose is the directory that contains the
	// base compose file; that is also where relative paths inside the file resolve.
	workDir := filepath.Dir(composePath)

	// Load the env file so docker compose can expand ${POSTGRES_USER} etc.
	localEnv, err := loadEnvFile(envPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: cannot read %s: %v\n", envPath, err)
		os.Exit(1)
	}

	// ── Cleanup ──────────────────────────────────────────────────────────────────
	defer func() {
		fmt.Println()
		if *fKeepUp {
			info("Leaving containers running.  Jaeger UI: " + jaegerQuery)
			info("To stop: docker compose -f " + composePath + " -f " + composeOverlay + " down")
			return
		}
		info("Stopping containers...")
		_ = compose(workDir, localEnv, "-f", composePath, "-f", composeOverlay, "down", "--timeout", "10")
	}()

	// ── Start the stack ───────────────────────────────────────────────────────────
	step("Starting GoodMem + Jaeger")
	err = compose(workDir, localEnv, "-f", composePath, "-f", composeOverlay, "up", "db", "server", "jaeger", "--detach")
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: docker compose up failed: %v\n", err)
		os.Exit(1)
	}
	info("Containers started.")

	// ── Wait for Jaeger ───────────────────────────────────────────────────────────
	step("Waiting for Jaeger")
	info("Polling " + jaegerQuery + "/api/services ...")
	err = poll(90*time.Second, 2*time.Second, func() error {
		_, code, err := get(jaegerQuery+"/api/services", nil)
		if err != nil || code != 200 {
			return fmt.Errorf("not ready")
		}
		return nil
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "ERROR: Jaeger did not become ready within 90s")
		os.Exit(1)
	}
	pass("Jaeger query API is ready")

	// ── Wait for GoodMem ──────────────────────────────────────────────────────────
	step("Waiting for GoodMem server")
	info("Polling " + goodmemREST + "/readyz ...")
	err = poll(180*time.Second, 3*time.Second, func() error {
		_, code, err := get(goodmemREST+"/readyz", nil)
		if err != nil || code != 200 {
			return fmt.Errorf("not ready")
		}
		return nil
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "ERROR: GoodMem server did not become ready within 180s")
		os.Exit(1)
	}
	pass("GoodMem server is ready")

	// ── Obtain an API key ─────────────────────────────────────────────────────────
	//
	// POST /v1/system/init is idempotent: on a fresh DB it creates the root user
	// and returns the API key; when already initialized it returns alreadyInitialized=true.
	step("Obtaining API key")
	initBody, _, err := post(goodmemREST+"/v1/system/init", "{}")
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: /v1/system/init request failed: %v\n", err)
		os.Exit(1)
	}
	var initResp systemInitResp
	if err := json.Unmarshal(initBody, &initResp); err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: cannot parse /v1/system/init response: %v\n", err)
		os.Exit(1)
	}
	switch {
	case !initResp.AlreadyInitialized && initResp.APIKey != "":
		apiKey = initResp.APIKey
		pass("System initialized; using root API key from /v1/system/init")
	case !initResp.AlreadyInitialized:
		fmt.Fprintln(os.Stderr, "ERROR: /v1/system/init did not return an API key")
		os.Exit(1)
	case apiKey == "":
		fmt.Fprintln(os.Stderr, "ERROR: system is already initialized — set GOODMEM_API_KEY or --api-key")
		os.Exit(1)
	default:
		pass("System already initialized; using API key from environment")
	}

	authHdr := map[string]string{"x-api-key": apiKey}

	// ── Generate traces ───────────────────────────────────────────────────────────
	//
	// Each call creates an HTTP root span in GoodmemJavalinServer ("METHOD /path")
	// and gRPC child spans from GrpcTelemetry as the REST→gRPC bridge executes.
	step("Generating traces")
	tracedEndpoints := []string{"/v1/spaces", "/v1/users", "/v1/apikeys"}
	for _, ep := range tracedEndpoints {
		if _, _, err := get(goodmemREST+ep, authHdr); err != nil {
			info(fmt.Sprintf("  GET %s — warning: %v", ep, err))
		} else {
			info("  GET " + ep)
		}
	}
	pass("API calls completed")

	// ── Wait for the OTel BatchSpanProcessor to flush ─────────────────────────────
	//
	// The BatchSpanProcessor buffers spans and exports them on a schedule. The
	// default OTEL_BSP_SCHEDULE_DELAY is 5 000 ms. Waiting 12 s covers at least
	// two export cycles and accounts for network round-trips to the Jaeger collector.
	step("Waiting for OTel batch flush (~12 s)")
	time.Sleep(12 * time.Second)
	pass("Flush wait complete")

	// ── Query Jaeger ──────────────────────────────────────────────────────────────
	step("Querying Jaeger")

	svcBody, _, err := get(jaegerQuery+"/api/services", nil)
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: querying Jaeger services: %v\n", err)
		os.Exit(1)
	}
	var svcResp jaegerServicesResp
	_ = json.Unmarshal(svcBody, &svcResp)

	tracesBody, _, err := get(jaegerQuery+"/api/traces?service=goodmem-server&limit=50", nil)
	if err != nil {
		fmt.Fprintf(os.Stderr, "ERROR: querying Jaeger traces: %v\n", err)
		os.Exit(1)
	}
	var tracesResp jaegerTracesResp
	_ = json.Unmarshal(tracesBody, &tracesResp)

	// Build a set of unique operation names seen across all returned spans.
	opNames := make(map[string]bool)
	for _, t := range tracesResp.Data {
		for _, s := range t.Spans {
			opNames[s.OperationName] = true
		}
	}

	// ── Check 1: goodmem-server in Jaeger service list ────────────────────────────
	step("Check 1 — service registration")
	svcFound := false
	for _, svc := range svcResp.Data {
		if svc == "goodmem-server" {
			svcFound = true
			break
		}
	}
	if svcFound {
		pass("'goodmem-server' is registered as a service in Jaeger")
	} else {
		fail(fmt.Sprintf("'goodmem-server' NOT listed in Jaeger (found: %v)", svcResp.Data))
	}

	// ── Check 2: at least one trace exists ────────────────────────────────────────
	step("Check 2 — trace count")
	if n := len(tracesResp.Data); n > 0 {
		pass(fmt.Sprintf("Found %d trace(s) for goodmem-server in Jaeger", n))
	} else {
		fail("No traces found for goodmem-server — OTLP export may have failed")
	}

	// ── Check 3: expected HTTP root span names ────────────────────────────────────
	step("Check 3 — HTTP root span names")
	for _, ep := range tracedEndpoints {
		opName := "GET " + ep
		if opNames[opName] {
			pass(fmt.Sprintf("HTTP span found: %q", opName))
		} else {
			fail(fmt.Sprintf("HTTP span NOT found: %q", opName))
		}
	}

	// ── Check 4: gRPC child spans (REST→gRPC bridge) ──────────────────────────────
	step("Check 4 — gRPC child spans (REST→gRPC bridge)")
	var grpcOps []string
	for name := range opNames {
		if strings.HasPrefix(name, "goodmem.v1.") {
			grpcOps = append(grpcOps, name)
		}
	}
	if len(grpcOps) > 0 {
		pass("gRPC spans found:")
		for _, name := range grpcOps {
			info("    " + name)
		}
	} else {
		fail("No gRPC spans (goodmem.v1.*) found — trace context may not propagate across the REST→gRPC bridge")
	}

	// ── Check 5: multi-span traces confirm parent-child relationships ──────────────
	step("Check 5 — parent-child span relationships")
	multiSpan := 0
	for _, t := range tracesResp.Data {
		if len(t.Spans) > 1 {
			multiSpan++
		}
	}
	if multiSpan > 0 {
		pass(fmt.Sprintf("%d trace(s) contain multiple spans — parent-child context propagation confirmed", multiSpan))
	} else {
		fail("All traces contain only one span — child spans may be missing or created under a separate trace")
	}

	// ── Summary ───────────────────────────────────────────────────────────────────
	fmt.Println()
	fmt.Println("══════════════════════════════════════════════════════")
	if failures == 0 {
		fmt.Printf("%s  SMOKE TEST PASSED%s\n", colorGreen, colorReset)
		fmt.Println("  All checks succeeded. GoodMem spans are visible in Jaeger.")
		fmt.Println("  Jaeger UI: " + jaegerQuery)
		fmt.Println("══════════════════════════════════════════════════════")
	} else {
		fmt.Fprintf(os.Stderr, "%s  SMOKE TEST FAILED: %d check(s) did not pass%s\n", colorRed, failures, colorReset)
		fmt.Fprintln(os.Stderr, "  Review output above; inspect Jaeger UI: "+jaegerQuery)
		fmt.Fprintln(os.Stderr, "══════════════════════════════════════════════════════")
		os.Exit(1)
	}
}
