package handler

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"

	"github.com/gin-gonic/gin"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/neo4j/neo4j-go-driver/v6/neo4j"
	"gorm.io/gorm"
)

const (
	// graphBuilderAddrEnv holds the base URL of the external graph-builder
	// service, e.g. "http://graph-builder:18090".
	graphBuilderAddrEnv = "GRAPH_BUILDER_ADDR"
	// graphBuilderTokenEnv is the shared secret for the internal service
	// call. Empty disables the upstream check (standalone graph-builder mode).
	graphBuilderTokenEnv = "GRAPH_BUILDER_SERVICE_TOKEN"
	// graphBuilderAutoApproveEnv opts into approving publish requests from
	// WeKnora. Off by default: graph-builder's REQUIRE_PUBLISH_APPROVAL is a
	// governance gate and must not be bypassed silently.
	graphBuilderAutoApproveEnv = "GRAPH_BUILDER_AUTO_APPROVE"

	graphBuilderKBHeader    = "X-WeKnora-KB-Id"
	graphBuilderTokenHeader = "X-Graph-Builder-Token"

	// gbTreeSpineEdgeType is the hierarchy relation every registered
	// graph-builder template declares first. gbTemplateJSON.toSchema uses it
	// on the write side; the template proxy uses it to backfill a snapshot
	// that predates layout.tree_edges, so the two sides cannot drift.
	gbTreeSpineEdgeType = "has_child"

	// gbMaxTemplateBodyBytes caps how much of a template snapshot the proxy
	// will buffer to normalize it. Production snapshots are <= ~37 KB, so the
	// cap only exists to keep a malformed upstream response from being read
	// without bound. Over the cap the body is passed through untouched.
	gbMaxTemplateBodyBytes = 8 << 20
)

// graphBuilderReadOnlyPaths is the allowlist of transparent-proxy endpoints.
// It mirrors frontend/src/api/graph-builder/index.ts exactly; every other
// upstream path is reached only through the in-process orchestration
// handlers, which resolve the KB grant first.
var graphBuilderReadOnlyPaths = map[string]struct{}{
	"templates": {},
	"template":  {},
}

// graph-builder asset ids are always "kb-" + a folded KB id. Validating the
// shape keeps /template?asset= from being used to probe arbitrary assets.
var gbAssetIDPattern = regexp.MustCompile(`^kb-[a-z0-9-]+$`)

// GraphBuilderProxyHandler reverse-proxies the allowlisted read-only paths
// under /api/v1/graph-builder/* to the external graph-builder service.
//
// Authentication is enforced by the standard /api/v1 middleware chain
// (JWT / X-API-Key) plus the guards in routes_graph.go. This handler adds the
// two things a catch-all route cannot get from middleware: it strips
// client-supplied scoping headers and re-injects server-derived ones, and it
// validates asset ids. graph-builder shares WeKnora's Neo4j instance through
// its own HTTP driver, so nothing on the Neo4j/bolt side changes here.
type GraphBuilderProxyHandler struct {
	proxy *httputil.ReverseProxy
	// addr is the graph-builder base URL; used by the orchestration endpoints
	// (see graph_builder_orchestrator.go). Empty when not configured.
	addr string
	// serviceToken authenticates WeKnora to graph-builder. It is injected by
	// the Director so a caller can never supply or override it.
	serviceToken string
	// autoApprove explicitly opts into approving publish requests on behalf
	// of a graph-builder operator. Defaults to false.
	autoApprove bool
	// client backs the orchestration REST calls. clientOnce makes the lazy
	// construction safe under concurrent builds (a plain nil check raced).
	client     *http.Client
	clientOnce sync.Once
	// writeLocks serialises the write paths per KB. graph-builder keeps its
	// draft/version state on disk, so two concurrent builds for one asset
	// would otherwise interleave and duplicate versions.
	writeLocks sync.Map
	// buildTasks caches async build task state (taskID -> *gbBuildTask).
	buildTasks sync.Map
	// enhanceTasks records which KB started an async enhance-proposal task
	// (taskID -> kbId), so polling one KB's task id through another KB's
	// route cannot read another tenant's LLM result.
	enhanceTasks sync.Map
	// evolveRuns holds graph-evolution run state (taskID -> *gbEvolveRun),
	// see graph_builder_evolution.go. The intent-engine sidecar keeps no run
	// registry (zero volume mounts) and its /evolve stream IS the run
	// lifetime, so the state that lets a refreshed page resume polling has to
	// live here. P0 is deliberately in-memory: an app restart wipes it, and
	// the endpoints say so (`persistence: "memory_only"`). Postgres is P1-a.
	evolveRuns sync.Map
	// evolveMu serialises the per-KB concurrency check and registration of a
	// new evolution run, so two simultaneous starts cannot both pass the cap.
	evolveMu sync.Mutex
	// intentAddr is the intent-engine sidecar base URL (evolution endpoints).
	// Empty when GRAPH_INTENT_ENGINE_ADDR is unset, which makes those actions
	// answer 503 with an actionable message instead of a dial error.
	intentAddr string
	// kbHandler + chunkRepo power the KB-level orchestration endpoints
	// (build / graph / versions / publish). Both may be nil in tests that
	// only exercise the transparent proxy.
	kbHandler *KnowledgeBaseHandler
	chunkRepo interfaces.ChunkRepository
	// neo4jDriver reads the deployment record (DeployMeta) that answers
	// "is this graph actually in Neo4j, and since when". graph-builder
	// exposes no such endpoint: deploy-progress needs a deployId the page
	// no longer has after a reload and resets to idle once the run ends.
	// Nil when NEO4J_ENABLE is not true, which makes the state "unknown"
	// rather than "not deployed".
	neo4jDriver neo4j.Driver
	// qualityDB persists one row per quality scan (graph_quality_scans) so
	// the quality tab can render score history. graph-builder itself only
	// keeps quality/scans/latest.json (prune keeps 1), so history lives here.
	// Nil in tests; the scan endpoint then skips recording and the history
	// endpoint answers 200 with an empty list instead of failing hard.
	qualityDB *gorm.DB
}

// NewGraphBuilderProxyHandler builds the reverse proxy from
// GRAPH_BUILDER_ADDR. When the variable is unset or unparseable the handler
// still constructs successfully and answers every request with an explicit
// 503, keeping the route registered (no 404s) while making the
// misconfiguration obvious to clients.
func NewGraphBuilderProxyHandler(
	kbHandler *KnowledgeBaseHandler,
	chunkRepo interfaces.ChunkRepository,
	neo4jDriver neo4j.Driver,
	qualityDB *gorm.DB,
) *GraphBuilderProxyHandler {
	h := &GraphBuilderProxyHandler{
		serviceToken: strings.TrimSpace(os.Getenv(graphBuilderTokenEnv)),
		intentAddr:   strings.TrimSpace(os.Getenv(graphIntentEngineAddrEnv)),
		autoApprove:  strings.EqualFold(strings.TrimSpace(os.Getenv(graphBuilderAutoApproveEnv)), "true"),
		kbHandler:    kbHandler,
		chunkRepo:    chunkRepo,
		neo4jDriver:  neo4jDriver,
		qualityDB:    qualityDB,
	}
	if h.intentAddr == "" {
		// Warn once, same as GRAPH_BUILDER_ADDR below: the graph-evolution
		// actions are inert without it, and the pipeline's GRAPH_INTENT stage
		// already logs the same fact, so an operator sees one consistent story.
		logger.Warnf(context.Background(),
			"[GraphBuilderProxy] %s is not set, graph-evolution routes will respond 503",
			graphIntentEngineAddrEnv)
	}
	addr := strings.TrimSpace(os.Getenv(graphBuilderAddrEnv))
	if addr == "" {
		logger.Warnf(context.Background(),
			"[GraphBuilderProxy] %s is not set, graph-builder routes will respond 503",
			graphBuilderAddrEnv)
		return h
	}
	target, err := url.Parse(addr)
	if err != nil || target.Scheme == "" || target.Host == "" {
		logger.Errorf(context.Background(),
			"[GraphBuilderProxy] invalid %s %q, graph-builder routes will respond 503",
			graphBuilderAddrEnv, addr)
		return h
	}
	h.addr = addr
	proxy := httputil.NewSingleHostReverseProxy(target)
	// graph-builder serves its REST surface under /api/org-graph while the
	// WeKnora route is /api/v1/graph-builder/*: rewrite the path so the
	// transparent proxy (templates, template snapshots) reaches upstream.
	base := strings.TrimSuffix(target.Path, "/")
	proxy.Director = func(req *http.Request) {
		req.URL.Scheme = target.Scheme
		req.URL.Host = target.Host
		rest := strings.TrimPrefix(req.URL.Path, "/api/v1/graph-builder")
		if rest == "" {
			rest = "/"
		}
		req.URL.Path = base + "/api/org-graph" + rest
		req.Host = target.Host
		if h.serviceToken != "" {
			req.Header.Set(graphBuilderTokenHeader, h.serviceToken)
		}
	}
	// Template snapshots frozen before the library gained layout.tree_edges
	// leave the frontend hierarchy panel without a spine: DomainTreePanel
	// builds its tree solely from tree_edges and deliberately has no
	// fallback, so the left panel collapses into a flat per-type list with no
	// expand/collapse. Normalizing on the way out fixes every asset at once
	// instead of patching stored snapshots one by one, and it keeps working
	// if an old-format snapshot is ever restored or re-registered.
	proxy.ModifyResponse = func(resp *http.Response) error {
		if resp.Request != nil && resp.Request.URL != nil &&
			isTemplateProxyPath(resp.Request.URL.Path) &&
			resp.StatusCode == http.StatusOK {
			gbNormalizeTemplateLayout(resp)
		}
		return nil
	}
	proxy.ErrorHandler = func(w http.ResponseWriter, r *http.Request, err error) {
		logger.Errorf(r.Context(), "[GraphBuilderProxy] upstream %s request failed: %v", addr, err)
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusBadGateway)
		_, _ = w.Write([]byte(`{"success":false,"error":{` +
			`"code":"GRAPH_BUILDER_UNAVAILABLE","message":"graph-builder service is unreachable"}}`))
	}
	h.proxy = proxy
	return h
}

// gbClient returns the shared HTTP client. sync.Once replaces the previous
// unsynchronised lazy init, which raced when two builds started together.
func (h *GraphBuilderProxyHandler) gbClient() *http.Client {
	h.clientOnce.Do(func() {
		if h.client == nil {
			h.client = &http.Client{Timeout: gbHTTPTimeout}
		}
	})
	return h.client
}

// gbLockFor serialises all write paths of one KB (see writeLocks).
func (h *GraphBuilderProxyHandler) gbLockFor(key string) *sync.Mutex {
	v, _ := h.writeLocks.LoadOrStore(key, &sync.Mutex{})
	return v.(*sync.Mutex)
}

// Handle forwards an allowlisted read-only request to graph-builder, or
// dispatches a KB-scoped orchestration endpoint in-process.
func (h *GraphBuilderProxyHandler) Handle(c *gin.Context) {
	if h.proxy == nil {
		c.JSON(http.StatusServiceUnavailable, gin.H{
			"success": false,
			"error": gin.H{
				"code":    "GRAPH_BUILDER_NOT_CONFIGURED",
				"message": "graph-builder service is not configured",
			},
		})
		return
	}
	// KB-scoped orchestration endpoints (build/graph/versions/publish) are
	// served in-process; everything else keeps proxying untouched.
	if h.dispatchGraphBuilderOrchestration(c) {
		return
	}
	rest := strings.Trim(c.Param("path"), "/")
	if !graphBuilderPathAllowed(c.Request.Method, rest) {
		_ = c.Error(apperrors.NewForbiddenError(
			"this graph-builder endpoint is not exposed through WeKnora"))
		return
	}
	if rest == "template" && !gbAssetIDPattern.MatchString(c.Query("asset")) {
		_ = c.Error(apperrors.NewBadRequestError("invalid graph-builder asset id"))
		return
	}

	// A caller must never be able to choose the KB scope or the service
	// credential. Strip both, then re-inject only server-derived values.
	// User JWT/Cookie are not needed by an internal service and are removed
	// here too, so a session token is never copied into graph-builder logs.
	c.Request.Header.Del(graphBuilderKBHeader)
	c.Request.Header.Del(graphBuilderTokenHeader)
	c.Request.Header.Del("Authorization")
	c.Request.Header.Del("Cookie")
	if kbID := graphBuilderKBID(c); kbID != "" {
		c.Request.Header.Set(graphBuilderKBHeader, kbID)
	}
	h.proxy.ServeHTTP(c.Writer, c.Request)
}

// graphBuilderPathAllowed implements the transparent-proxy allowlist. The
// frontend only needs template discovery; all writes go through the six
// orchestration endpoints and never reach this function.
func graphBuilderPathAllowed(method, rest string) bool {
	if method != http.MethodGet {
		return false
	}
	first := strings.SplitN(rest, "/", 2)[0]
	_, ok := graphBuilderReadOnlyPaths[first]
	return ok
}

// isTemplateProxyPath reports whether an upstream path is the single-asset
// template snapshot endpoint. The Director rewrites /api/v1/graph-builder/*
// onto /api/org-graph/*, so this matches on the rewritten path. Only that one
// endpoint carries layout.tree_edges; the /templates discovery list does not.
func isTemplateProxyPath(path string) bool {
	return strings.HasSuffix(strings.TrimSuffix(path, "/"), "/api/org-graph/template")
}

// gbNormalizeTemplateLayout backfills layout.tree_edges on a graph-builder
// template response when the asset snapshot predates that field.
//
// The rewrite is deliberately conservative: any parse failure, an unexpected
// envelope, a compressed body, or a template that declares no edge types at
// all leaves the original bytes untouched. A missing spine degrades the left
// panel to a flat list, which is what happens today; inventing one would show
// a confidently wrong hierarchy instead.
func gbNormalizeTemplateLayout(resp *http.Response) {
	if resp.Body == nil || resp.Header.Get("Content-Encoding") != "" {
		return
	}
	upstream := resp.Body
	// Read one byte past the cap so an oversized body is detected without
	// buffering all of it.
	raw, err := io.ReadAll(io.LimitReader(upstream, gbMaxTemplateBodyBytes+1))
	if err != nil || len(raw) > gbMaxTemplateBodyBytes {
		// Hand back everything consumed plus whatever is still unread, so a
		// body we decline to normalize is never truncated for the client. The
		// total length is now unknown: say so rather than advertise a length
		// that no longer matches the stream.
		resp.Body = io.NopCloser(io.MultiReader(bytes.NewReader(raw), upstream))
		resp.ContentLength = -1
		resp.Header.Del("Content-Length")
		return
	}
	// The whole body is buffered from here on, so the upstream stream is
	// drained and can be closed.
	_ = upstream.Close()
	// restore hands the client exactly what upstream sent, so a normalization
	// failure can never turn a working read into an empty body.
	restore := func() {
		resp.Body = io.NopCloser(bytes.NewReader(raw))
		resp.ContentLength = int64(len(raw))
	}

	// UseNumber keeps numeric fields (layout.level_gap and friends) byte-stable
	// through the round trip instead of re-encoding them as float64.
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var env map[string]any
	if err := dec.Decode(&env); err != nil {
		restore()
		return
	}
	data, _ := env["data"].(map[string]any)
	if data == nil {
		restore()
		return
	}
	layout, _ := data["layout"].(map[string]any)
	if existing, ok := layout["tree_edges"].([]any); ok && len(existing) > 0 {
		restore()
		return
	}
	spine := gbDeriveTemplateSpine(data)
	if spine == "" {
		restore()
		return
	}
	if layout == nil {
		layout = map[string]any{}
	}
	layout["tree_edges"] = []any{map[string]any{"type": spine, "parent": "source"}}
	if _, ok := layout["tree_parent"].(string); !ok {
		layout["tree_parent"] = "source"
	}
	data["layout"] = layout
	env["data"] = data

	patched, err := json.Marshal(env)
	if err != nil {
		restore()
		return
	}
	resp.Body = io.NopCloser(bytes.NewReader(patched))
	resp.ContentLength = int64(len(patched))
	// Upstream answers chunked, so there is normally no length to keep in
	// sync; set both anyway so a future upstream that does send Content-Length
	// cannot leave the client reading a stale length.
	resp.Header.Del("Transfer-Encoding")
	resp.Header.Set("Content-Length", strconv.Itoa(len(patched)))
}

// gbDeriveTemplateSpine picks the hierarchy edge type from a template's
// declared edge_types, mirroring gbTemplateJSON.toSchema: has_child when
// declared, otherwise the first declared type. Both the object form
// ({"type": ...}, what graph-builder emits) and a bare string list are
// accepted so a template format change cannot silently disable the backfill.
// Returns "" when nothing is declared.
func gbDeriveTemplateSpine(data map[string]any) string {
	rawTypes, _ := data["edge_types"].([]any)
	declared := make([]string, 0, len(rawTypes))
	for _, item := range rawTypes {
		var key string
		switch v := item.(type) {
		case string:
			key = v
		case map[string]any:
			if s, ok := v["type"].(string); ok {
				key = s
			} else if s, ok := v["key"].(string); ok {
				key = s
			}
		}
		if key = strings.TrimSpace(key); key != "" {
			declared = append(declared, key)
		}
	}
	for _, t := range declared {
		if t == gbTreeSpineEdgeType {
			return t
		}
	}
	if len(declared) > 0 {
		return declared[0]
	}
	return ""
}

// graphBuilderKBID best-effort extracts a knowledge-base id so the downstream
// service can scope its work: explicit path params first (specific routes may
// be registered with :id params later), then an explicit kb_id query
// parameter, then the common /graph-builder/kb/<id>/... shape. Ambiguous
// "id" query keys are deliberately not accepted.
func graphBuilderKBID(c *gin.Context) string {
	for _, name := range []string{"kb_id", "knowledge_base_id"} {
		if v := c.Param(name); v != "" {
			return v
		}
	}
	if v := c.Query("kb_id"); v != "" {
		return v
	}
	if v := c.Query("knowledge_base_id"); v != "" {
		return v
	}
	rest := strings.TrimPrefix(c.Param("path"), "/")
	if strings.HasPrefix(rest, "kb/") {
		if seg := strings.SplitN(strings.TrimPrefix(rest, "kb/"), "/", 2); seg[0] != "" {
			return seg[0]
		}
	}
	return ""
}
