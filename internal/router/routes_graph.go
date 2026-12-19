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
	g.apiKeyRoute(r, http.MethodGet, "/knowledge-bases/:id/graph-neighbors",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), g.KBAccessRead("id"), h.Neighbors)
	g.apiKeyRoute(r, http.MethodGet, "/knowledge-bases/:id/graph-path",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), g.KBAccessRead("id"), h.ShortestPath)
	g.apiKeyRoute(r, http.MethodGet, "/knowledge-bases/:id/graph-analytics",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), g.KBAccessRead("id"), h.Analytics)
}

// RegisterGraphBuilderRoutes mounts the graph-builder proxy under
// /api/v1/graph-builder.
//
// The guard choice follows the repo matrix in rbac.go ("CHOOSING THE RIGHT
// GUARD"): reads need Viewer + a retrieve-capable API key, mutations need
// Contributor + a knowledge-base-management key. The catch-all has no :id
// path param, so the exact KB grant is resolved in
// GraphBuilderProxyHandler.Handle with resolveHandlerKBAccessFor — the same
// helper the six in-process orchestration endpoints already use.
//
// Only GET and POST are registered on purpose. The upstream exposes ~50
// endpoints, including DELETE /assets/{id}, /publish and /deploy-graph;
// exposing them through a transparent catch-all would let any Contributor
// rewrite a graph that is not theirs. Every mutation the UI needs is carried
// by build / save-draft / publish / rollback, which resolve the KB grant
// before touching graph-builder. PUT/PATCH/DELETE therefore have no WeKnora
// route and return 404 from gin instead of reaching the upstream.
func RegisterGraphBuilderRoutes(r *gin.RouterGroup, h *handler.GraphBuilderProxyHandler, g *rbacGuards) {
	if h == nil {
		return
	}
	g.apiKeyRoute(r, http.MethodGet, "/graph-builder/*path",
		apiKeyRetrieve(apiKeyFullAccess()), g.Viewer(), h.Handle)
	g.apiKeyRoute(r, http.MethodPost, "/graph-builder/*path",
		apiKeyManageKnowledgeBases(apiKeyFullAccess()), g.Contributor(), h.Handle)
}
