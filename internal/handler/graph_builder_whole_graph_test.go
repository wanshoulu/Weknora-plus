package handler

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/stretchr/testify/require"
)

// Guards for the whole-graph passes (#181): fill-gaps and resolve-entities.
//
// Both take a *complete* upstream-shaped document ({id, type, properties}) and
// return a rewritten one. The frontend only ever holds the mapped canvas shape
// gbLoadCanvasGraph returns ({id, name, type, props}), so before this fix the
// endpoints were wired but unusable from the UI — every call came back
// ORG_GRAPH_DOCUMENT_REQUIRED. The orchestration layer now loads the draft
// itself, which is what these tests lock down.

func newWholeGraphRecorder(body string) (*gin.Context, *httptest.ResponseRecorder) {
	gin.SetMode(gin.TestMode)
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/kbs/kb-1/fill-gaps",
		strings.NewReader(body))
	c.Request.Header.Set("Content-Type", "application/json")
	return c, w
}

// An empty body is what the UI sends and means "run against the current
// draft". Treating it as a 400 would make the buttons unusable again.
func TestGBDecodeWholeGraphPayloadAcceptsEmptyBody(t *testing.T) {
	c, w := newWholeGraphRecorder("")
	payload, ok := gbDecodeWholeGraphPayload(c, "fill-gaps")
	require.True(t, ok, "empty body must be accepted, not rejected as malformed")
	require.NotNil(t, payload)
	require.Empty(t, payload)
	require.Empty(t, w.Body.String(), "no error should be written for an empty body")
}

func TestGBDecodeWholeGraphPayloadAcceptsEmptyObject(t *testing.T) {
	c, _ := newWholeGraphRecorder("{}")
	payload, ok := gbDecodeWholeGraphPayload(c, "resolve-entities")
	require.True(t, ok)
	require.Empty(t, payload)
}

// A malformed body is the caller's mistake, not an upstream outage: it must be
// a 400 (this is the behaviour #179 established and #181 must not regress).
func TestGBDecodeWholeGraphPayloadRejectsMalformedBody(t *testing.T) {
	c, _ := newWholeGraphRecorder("{not json")
	payload, ok := gbDecodeWholeGraphPayload(c, "fill-gaps")
	require.False(t, ok)
	require.Nil(t, payload)
	// c.Errors (not the recorder) is where gin handlers accumulate errors.
	require.Len(t, c.Errors, 1, "must surface exactly one 400-class error")
	require.ErrorContains(t, c.Errors[0].Err, "fill-gaps",
		"the error must name the failing pass so the operator knows which call broke")
}

// An explicit document from the caller wins and no upstream call is made. This
// is what keeps the curl-level contract working and, crucially, what stops the
// handler from silently discarding a caller's own edits.
func TestGBWholeGraphBodyPrefersCallerDocument(t *testing.T) {
	// A handler with no address cannot reach upstream: if gbWholeGraphBody
	// tried to load the draft this test would fail instead of passing silently.
	h := &GraphBuilderProxyHandler{}
	callerDoc := json.RawMessage(`{"nodes":[{"id":"n1"}],"edges":[]}`)
	payload := map[string]json.RawMessage{
		"document": callerDoc,
		"dryRun":   json.RawMessage(`true`),
	}
	body, err := h.gbWholeGraphBody(context.Background(), "kb-asset", payload)
	require.NoError(t, err)
	require.Equal(t, "kb-asset", body["asset"])
	require.Equal(t, callerDoc, body["document"], "caller document must be forwarded verbatim")
	require.Contains(t, body, "dryRun", "extra caller options must pass through")
}

// A caller-supplied asset must never override the KB id in the path: that would
// let one KB's request rewrite another KB's draft.
func TestGBWholeGraphBodyIgnoresCallerAsset(t *testing.T) {
	h := &GraphBuilderProxyHandler{}
	payload := map[string]json.RawMessage{
		"asset":    json.RawMessage(`"kb-someone-else"`),
		"document": json.RawMessage(`{"nodes":[],"edges":[]}`),
	}
	body, err := h.gbWholeGraphBody(context.Background(), "kb-authoritative", payload)
	require.NoError(t, err)
	require.Equal(t, "kb-authoritative", body["asset"],
		"the path KB id is authoritative; a caller-supplied asset must be dropped")
}

// document:null must be treated as absent (load the draft), not forwarded as a
// null document — upstream would answer DOCUMENT_REQUIRED again.
func TestGBWholeGraphBodyTreatsNullDocumentAsAbsent(t *testing.T) {
	// No upstream address and no document to load: the error must be the
	// load failure, proving it went down the load path rather than
	// forwarding null.
	h := &GraphBuilderProxyHandler{}
	payload := map[string]json.RawMessage{"document": json.RawMessage(`null`)}
	_, err := h.gbWholeGraphBody(context.Background(), "kb-asset", payload)
	require.Error(t, err, "null document must fall through to loading the draft")
}

// With no draft at all the caller must get an error (mapped by gbReadError),
// not a silent empty-document request that upstream would reject confusingly.
func TestGBLoadDraftDocumentErrorsWhenNothingIsLoaded(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		require.Contains(t, r.URL.RawQuery, "asset=kb-asset")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"nodes":[],"edges":[],"loaded_from":"draft"}}`))
	}))
	defer upstream.Close()

	h := &GraphBuilderProxyHandler{client: upstream.Client()}
	h.addr = upstream.URL
	h.serviceToken = "t"
	_, err := h.gbLoadDraftDocument(context.Background(), "kb-asset")
	require.ErrorIs(t, err, errGraphNotBuilt,
		"an empty draft is 'nothing to fix', which gbReadError maps to 404 not 503")
}

// The happy path must assemble the upstream document shape from the loaded
// parts: {metadata, nodes, edges} with nodes still as raw {id,type,properties}.
func TestGBLoadDraftDocumentAssemblesUpstreamShape(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{
			"metadata":{"kb_id":"kb-1","status":"draft"},
			"nodes":[{"id":"余额查询","type":"DOMAIN","properties":{"title":"余额查询"}}],
			"edges":[{"id":"edge-0","source":"余额查询","target":"储蓄","type":"has_child"}],
			"loaded_from":"draft"
		}}`))
	}))
	defer upstream.Close()

	h := &GraphBuilderProxyHandler{client: upstream.Client()}
	h.addr = upstream.URL
	h.serviceToken = "t"
	doc, err := h.gbLoadDraftDocument(context.Background(), "kb-asset")
	require.NoError(t, err)
	require.Contains(t, doc, "metadata")
	require.Contains(t, doc, "nodes")
	require.Contains(t, doc, "edges")

	nodes, ok := doc["nodes"].([]json.RawMessage)
	require.True(t, ok, "nodes must stay raw upstream objects, not the mapped canvas shape")
	require.Len(t, nodes, 1)
	var node map[string]any
	require.NoError(t, json.Unmarshal(nodes[0], &node))
	require.Contains(t, node, "properties", "upstream nodes carry properties, not props")
	require.NotContains(t, node, "name", "the mapped 'name' field must not leak upstream")
}
