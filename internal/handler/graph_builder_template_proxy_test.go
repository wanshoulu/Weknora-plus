package handler

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/stretchr/testify/require"
)

// legacyTemplateBody is what an asset snapshot frozen before the template
// library gained layout.tree_edges looks like on the wire.
const legacyTemplateBody = `{"success":true,"data":{"template_id":"hr-org-v1",` +
	`"edge_types":[{"type":"has_child","label":"组织层级"},{"type":"reports_to"}],` +
	`"layout":{"direction":"td","level_gap":90}}}`

// newProdTemplateProxy builds the handler through the production constructor
// so the Director path rewrite AND the ModifyResponse normalization hook are
// the real ones. A test that installed its own hook would keep passing after
// the production hook was deleted.
func newProdTemplateProxy(t *testing.T, upstreamURL string) *GraphBuilderProxyHandler {
	t.Helper()
	t.Setenv(graphBuilderAddrEnv, upstreamURL)
	t.Setenv(graphBuilderTokenEnv, "internal-token")
	h := NewGraphBuilderProxyHandler(nil, nil, nil, nil)
	require.NotNil(t, h.proxy, "constructor must build a proxy from GRAPH_BUILDER_ADDR")
	require.NotNil(t, h.proxy.ModifyResponse, "proxy must install the template normalizer")
	return h
}

// getThroughProxy drives one real HTTP roundtrip through h.Handle and returns
// the body exactly as the frontend receives it.
func getThroughProxy(t *testing.T, h *GraphBuilderProxyHandler, gbPath, target string) (int, string) {
	t.Helper()
	front := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, _ := gin.CreateTestContext(w)
		c.Request = httptest.NewRequest(http.MethodGet, target, r.Body)
		c.Request = r.WithContext(c.Request.Context())
		c.Params = gin.Params{{Key: "path", Value: gbPath}}
		h.Handle(c)
	}))
	defer front.Close()

	resp, err := http.DefaultClient.Get(front.URL + target)
	require.NoError(t, err)
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	require.NoError(t, err)
	return resp.StatusCode, string(raw)
}

func layoutOf(t *testing.T, body string) map[string]any {
	t.Helper()
	var env map[string]any
	require.NoError(t, json.Unmarshal([]byte(body), &env), "body=%s", body)
	data, ok := env["data"].(map[string]any)
	require.True(t, ok, "data must stay an object; body=%s", body)
	layout, _ := data["layout"].(map[string]any)
	return layout
}

// End-to-end guard for #178: the backfill has to be reachable through the
// transparent proxy, not merely callable in isolation. Deleting the
// ModifyResponse hook fails this test even though the unit tests pass.
func TestGraphBuilderTemplateProxyBackfillsTreeSpine(t *testing.T) {
	gin.SetMode(gin.TestMode)
	var seenPath string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenPath = r.URL.Path
		w.Header().Set("Content-Type", "application/json;charset=UTF-8")
		_, _ = w.Write([]byte(legacyTemplateBody))
	}))
	defer upstream.Close()

	target := "/api/v1/graph-builder/template?asset=kb-793c5aea-bfaa-4c8b-943f-3b42b4f61145"
	status, body := getThroughProxy(t, newProdTemplateProxy(t, upstream.URL), "/template", target)

	require.Equal(t, http.StatusOK, status, "body=%s", body)
	require.Equal(t, "/api/org-graph/template", seenPath, "Director must rewrite the path")

	layout := layoutOf(t, body)
	require.NotNil(t, layout, "layout must survive the roundtrip")
	treeEdges, ok := layout["tree_edges"].([]any)
	require.True(t, ok, "tree_edges must be backfilled through the proxy; layout=%v", layout)
	require.Len(t, treeEdges, 1)
	edge, ok := treeEdges[0].(map[string]any)
	require.True(t, ok)
	require.Equal(t, "has_child", edge["type"])
	require.Equal(t, "source", edge["parent"])
	require.Equal(t, "source", layout["tree_parent"])
	// legacy layout keys must survive the rewrite
	require.Equal(t, "td", layout["direction"])
	require.Equal(t, float64(90), layout["level_gap"])
	// the rest of the template must survive too
	require.Contains(t, body, "hr-org-v1")
	require.Contains(t, body, "组织层级")
}

// A snapshot that already declares a spine must reach the frontend unchanged —
// the backfill must never override what the template library says.
func TestGraphBuilderTemplateProxyPassesHealthySpineThrough(t *testing.T) {
	gin.SetMode(gin.TestMode)
	healthy := `{"success":true,"data":{"template_id":"custom-v1",` +
		`"edge_types":[{"type":"reports_to"}],` +
		`"layout":{"tree_edges":[{"type":"reports_to","parent":"target"}],"tree_parent":"target"}}}`
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json;charset=UTF-8")
		_, _ = w.Write([]byte(healthy))
	}))
	defer upstream.Close()

	status, body := getThroughProxy(t, newProdTemplateProxy(t, upstream.URL),
		"/template", "/api/v1/graph-builder/template?asset=kb-87ed8e79")
	require.Equal(t, http.StatusOK, status)
	require.JSONEq(t, healthy, body, "healthy snapshot must pass through byte-for-byte")

	layout := layoutOf(t, body)
	require.Equal(t, "target", layout["tree_parent"])
}

// Non-template paths must never be rewritten, even when their body happens to
// look normalizable.
func TestGraphBuilderTemplatesListIsNotNormalized(t *testing.T) {
	gin.SetMode(gin.TestMode)
	// Deliberately object-shaped with edge_types and no tree_edges: if the
	// normalizer ran on this path it would inject a spine.
	listBody := `{"success":true,"data":{"edge_types":[{"type":"has_child"}],"layout":{"direction":"td"}}}`
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json;charset=UTF-8")
		_, _ = w.Write([]byte(listBody))
	}))
	defer upstream.Close()

	status, body := getThroughProxy(t, newProdTemplateProxy(t, upstream.URL),
		"/templates", "/api/v1/graph-builder/templates")
	require.Equal(t, http.StatusOK, status)
	require.JSONEq(t, listBody, body, "the discovery list must not be normalized")
}

// An upstream error must keep its status and body: the normalizer only touches
// 200 template responses.
func TestGraphBuilderTemplateProxyPassesUpstreamErrorsThrough(t *testing.T) {
	gin.SetMode(gin.TestMode)
	errBody := `{"success":false,"error":{"code":"ORG_GRAPH_ASSET_NOT_FOUND","message":"图谱资产不存在"}}`
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json;charset=UTF-8")
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write([]byte(errBody))
	}))
	defer upstream.Close()

	status, body := getThroughProxy(t, newProdTemplateProxy(t, upstream.URL),
		"/template", "/api/v1/graph-builder/template?asset=kb-missing")
	require.Equal(t, http.StatusNotFound, status)
	require.JSONEq(t, errBody, body)
}

// The path predicate decides which responses get rewritten, so both directions
// matter: too narrow and the backfill silently never runs, too wide and the
// discovery list gets a fabricated spine.
func TestIsTemplateProxyPath(t *testing.T) {
	cases := []struct {
		path string
		want bool
	}{
		{"/api/org-graph/template", true},
		{"/api/org-graph/template/", true},
		{"/api/org-graph/templates", false},
		{"/api/org-graph/templates/", false},
		{"/api/org-graph/load", false},
		{"/api/org-graph/deploy-preview", false},
		{"/api/org-graph/assets/kb-x/entities/y", false},
		{"/api/v1/graph-builder/template", false}, // pre-rewrite path must not match
		{"/template", false},
		{"", false},
	}
	for _, tc := range cases {
		t.Run(tc.path, func(t *testing.T) {
			require.Equal(t, tc.want, isTemplateProxyPath(tc.path))
		})
	}
}
