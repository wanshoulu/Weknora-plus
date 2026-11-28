package handler

import (
	"context"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"

	"github.com/gin-gonic/gin"

	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
)

// graphBuilderAddrEnv holds the base URL of the external graph-builder
// service, e.g. "http://graph-builder:3000".
const graphBuilderAddrEnv = "GRAPH_BUILDER_ADDR"

// GraphBuilderProxyHandler reverse-proxies /api/v1/graph-builder/* to the
// external graph-builder service. It adds no business logic: authentication
// is enforced by the standard /api/v1 middleware chain (JWT / X-API-Key), the
// Authorization header is forwarded untouched, and X-WeKnora-KB-Id is
// injected whenever a KB id can be recovered from the request. graph-builder
// shares WeKnora's Neo4j instance through its own HTTP driver, so nothing on
// the Neo4j/bolt side changes here.
type GraphBuilderProxyHandler struct {
	proxy *httputil.ReverseProxy
	// addr is the graph-builder base URL; used by the orchestration endpoints
	// (see graph_builder_orchestrator.go). Empty when not configured.
	addr string
	// client backs the orchestration REST calls; lazily created on first use.
	client *http.Client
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
	addr := strings.TrimSpace(os.Getenv(graphBuilderAddrEnv))
	if addr == "" {
		logger.Warnf(context.Background(),
			"[GraphBuilderProxy] %s is not set, graph-builder routes will respond 503",
			graphBuilderAddrEnv)
		return &GraphBuilderProxyHandler{kbHandler: kbHandler, chunkRepo: chunkRepo}
	}
	target, err := url.Parse(addr)
	if err != nil || target.Scheme == "" || target.Host == "" {
		logger.Errorf(context.Background(),
			"[GraphBuilderProxy] invalid %s %q, graph-builder routes will respond 503",
			graphBuilderAddrEnv, addr)
		return &GraphBuilderProxyHandler{}
	}
	proxy := httputil.NewSingleHostReverseProxy(target)
	// graph-builder serves its REST surface under /api/org-graph while the
	// WeKnora route is /api/v1/graph-builder/*: rewrite the path so the
	// transparent proxy (templates, status probes, ...) reaches upstream.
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
	}
	proxy.ErrorHandler = func(w http.ResponseWriter, r *http.Request, err error) {
		logger.Errorf(r.Context(), "[GraphBuilderProxy] upstream %s request failed: %v", addr, err)
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(http.StatusBadGateway)
		_, _ = w.Write([]byte(`{"success":false,"error":{` +
			`"code":"GRAPH_BUILDER_UNAVAILABLE","message":"graph-builder service is unreachable"}}`))
	}
	return &GraphBuilderProxyHandler{
		proxy:     proxy,
		addr:      addr,
		kbHandler: kbHandler,
		chunkRepo: chunkRepo,
	}
}

// Handle forwards the incoming request to the graph-builder service.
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
	if kbID := graphBuilderKBID(c); kbID != "" {
		c.Request.Header.Set("X-WeKnora-KB-Id", kbID)
	}
	// httputil.ReverseProxy clones the request, so the Authorization header
	// and any injected X-WeKnora-KB-Id are forwarded as-is to the upstream.
	h.proxy.ServeHTTP(c.Writer, c.Request)
}

// graphBuilderKBID best-effort extracts a knowledge-base id so the downstream
// service can scope its work: explicit path params first (specific routes may
// be registered with :id params later), then query parameters, then the
// common /graph-builder/kb/<id>/... shape of the catch-all proxy path.
func graphBuilderKBID(c *gin.Context) string {
	for _, name := range []string{"kb_id", "knowledge_base_id", "id"} {
		if v := c.Param(name); v != "" {
			return v
		}
	}
	for _, name := range []string{"kb_id", "knowledge_base_id", "id"} {
		if v := c.Query(name); v != "" {
			return v
		}
	}
	rest := strings.TrimPrefix(c.Param("path"), "/")
	if strings.HasPrefix(rest, "kb/") {
		if seg := strings.SplitN(strings.TrimPrefix(rest, "kb/"), "/", 2); seg[0] != "" {
			return seg[0]
		}
	}
	return ""
}
