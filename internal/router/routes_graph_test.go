package router

import (
	"net/http"
	"testing"

	"github.com/Tencent/WeKnora/internal/handler"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/gin-gonic/gin"
	"github.com/stretchr/testify/require"
)

func TestGraphSearchRouteCapability(t *testing.T) {
	gin.SetMode(gin.TestMode)
	g := &rbacGuards{}
	r := gin.New()
	RegisterGraphSearchRoutes(r.Group("/api/v1"), &handler.GraphSearchHandler{}, g)
	g.assertAPIKeyPoliciesMatchRoutes(r)
	policy := mustLookupAPIKeyPolicy(t, g, http.MethodPost, "/api/v1/knowledge-bases/:id/graph-search")
	require.True(t, policy.RequireFullAccess)
	require.True(t, policyHasCapability(policy, types.APIKeyCapabilityRetrieve))
	require.False(t, policyHasCapability(policy, types.APIKeyCapabilityChat))
	require.False(t, policyHasCapability(policy, types.APIKeyCapabilityIngest))
	require.False(t, policyHasCapability(policy, types.APIKeyCapabilityManageKnowledgeBases))
	require.Len(t, r.Routes(), 5)
	for _, route := range r.Routes() {
		switch route.Path {
		case "/api/v1/knowledge-bases/:id/graph-search":
			require.Equal(t, http.MethodPost, route.Method)
		case "/api/v1/knowledge-bases/:id/entity-graph":
			require.Equal(t, http.MethodGet, route.Method)
		case "/api/v1/knowledge-bases/:id/graph-neighbors",
			"/api/v1/knowledge-bases/:id/graph-path",
			"/api/v1/knowledge-bases/:id/graph-analytics":
			require.Equal(t, http.MethodGet, route.Method)
		default:
			t.Fatalf("unexpected route %s", route.Path)
		}
	}
	for _, path := range []string{
		"/api/v1/knowledge-bases/:id/graph-neighbors",
		"/api/v1/knowledge-bases/:id/graph-path",
		"/api/v1/knowledge-bases/:id/graph-analytics",
	} {
		policy := mustLookupAPIKeyPolicy(t, g, http.MethodGet, path)
		require.True(t, policy.RequireFullAccess, path)
		require.True(t, policyHasCapability(policy, types.APIKeyCapabilityRetrieve), path)
		require.False(t, policyHasCapability(policy, types.APIKeyCapabilityManageKnowledgeBases), path)
	}
}

// The transparent proxy must not expose upstream write/delete endpoints.
// All KB-scoped mutations are served by the six in-process orchestration
// endpoints, whose handlers resolve the KB grant.
func TestGraphBuilderRoutesExposeOnlyReadAndPOST(t *testing.T) {
	gin.SetMode(gin.TestMode)
	g := &rbacGuards{}
	r := gin.New()
	RegisterGraphBuilderRoutes(r.Group("/api/v1"), &handler.GraphBuilderProxyHandler{}, g)
	g.assertAPIKeyPoliciesMatchRoutes(r)

	methods := map[string]bool{}
	for _, route := range r.Routes() {
		methods[route.Method] = true
	}
	require.True(t, methods[http.MethodGet])
	require.True(t, methods[http.MethodPost])
	require.False(t, methods[http.MethodPut])
	require.False(t, methods[http.MethodPatch])
	require.False(t, methods[http.MethodDelete])
	require.Len(t, r.Routes(), 2)
}
