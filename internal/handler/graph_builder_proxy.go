package handler

import (
	"context"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"regexp"
	"strings"
	"sync"

	"github.com/gin-gonic/gin"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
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
	// kbHandler + chunkRepo power the KB-level orchestration endpoints
	// (build / graph / versions / publish). Both may be nil in tests that
	// only exercise the transparent proxy.
	kbHandler *KnowledgeBaseHandler
	chunkRepo interfaces.ChunkRepository
}

// NewGraphBuilderProxyHandler builds the reverse proxy from
// GRAPH_BUILDER_ADDR. When the variable is unset or unparseable the handler
// still constructs successfully and answers every request with an explicit
// 503, keeping the route registered (no 404s) while making the
// misconfiguration obvious to clients.
func NewGraphBuilderProxyHandler(
	kbHandler *KnowledgeBaseHandler,
	chunkRepo interfaces.ChunkRepository,
) *GraphBuilderProxyHandler {
	h := &GraphBuilderProxyHandler{
		serviceToken: strings.TrimSpace(os.Getenv(graphBuilderTokenEnv)),
		autoApprove:  strings.EqualFold(strings.TrimSpace(os.Getenv(graphBuilderAutoApproveEnv)), "true"),
		kbHandler:    kbHandler,
		chunkRepo:    chunkRepo,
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
