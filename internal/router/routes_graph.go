package router

import (
	"net/http"

	"github.com/Tencent/WeKnora/internal/handler"
	"github.com/gin-gonic/gin"
)

// RegisterGraphSearchRoutes is a read-only KB content route, even though the
// query is POSTed. Role, API-key capability and exact KB grant are independent.
func RegisterGraphSearchRoutes(r *gin.RouterGroup, h *handler.GraphSearchHandler, g *rbacGuards) {
	if h == nil {
		return
	}
	g.apiKeyRoute(r, http.MethodPost, "/knowledge-bases/:id/graph-search",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), g.KBAccessRead("id"), h.Search)
	// 原生实体图浏览（通用建图模式的图谱 tab）— read-only，与 graph-search 同档鉴权。
	g.apiKeyRoute(r, http.MethodGet, "/knowledge-bases/:id/entity-graph",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), g.KBAccessRead("id"), h.GetEntityGraph)
}

// RegisterGraphBuilderRoutes mounts the graph-builder reverse proxy under
// /api/v1/graph-builder. All methods run behind the same Auth middleware
// chain as every other /api/v1 route: JWT sessions pass the API-key gate,
// X-API-Key callers are admitted via apiKeyAny() because the proxied surface
// mixes reads and writes, and JWT role guards demand Viewer for reads and
// Contributor for mutations. No KBAccess guard here — proxy paths are
// arbitrary; a recoverable KB id is forwarded to graph-builder via the
// X-WeKnora-KB-Id header instead.
func RegisterGraphBuilderRoutes(r *gin.RouterGroup, h *handler.GraphBuilderProxyHandler, g *rbacGuards) {
	if h == nil {
		return
	}
	g.apiKeyRoute(r, http.MethodGet, "/graph-builder/*path", apiKeyAny(), g.Viewer(), h.Handle)
	g.apiKeyRoute(r, http.MethodPost, "/graph-builder/*path", apiKeyAny(), g.Contributor(), h.Handle)
	g.apiKeyRoute(r, http.MethodPut, "/graph-builder/*path", apiKeyAny(), g.Contributor(), h.Handle)
	g.apiKeyRoute(r, http.MethodPatch, "/graph-builder/*path", apiKeyAny(), g.Contributor(), h.Handle)
	g.apiKeyRoute(r, http.MethodDelete, "/graph-builder/*path", apiKeyAny(), g.Contributor(), h.Handle)
}
