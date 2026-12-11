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

	apperrors "github.com/Tencent/WeKnora/internal/errors"
)

// Guards for the save:true write-back on the whole-graph passes (#181c).
//
// fill-gaps and resolve-entities answer with the *upstream* document shape
// ({id,type,properties}); the frontend holds the *canvas* shape
// ({id,name,props}). Making the frontend write back would mean reimplementing
// gbLoadCanvasGraph in reverse there, which is exactly the coupling the Go
// layer exists to absorb. So the Go layer saves the returned document itself —
// but only when the caller says so, because these passes are probes: silently
// rewriting a deployed asset's draft when an operator clicked "scan for gaps"
// would turn a read into a write.

func newSavePassHandler(t *testing.T, upstream *httptest.Server) *GraphBuilderProxyHandler {
	t.Helper()
	h := &GraphBuilderProxyHandler{client: upstream.Client()}
	h.addr = upstream.URL
	h.serviceToken = "svc-token"
	return h
}

// gbSaveRequested must be false unless the body carries a JSON true. Guessing
// yes would make every probe a write; that is the whole reason this is opt-in.
func TestGBSaveRequestedTruthTable(t *testing.T) {
	cases := []struct {
		name string
		body string
		want bool
	}{
		{"absent", `{}`, false},
		{"true", `{"save":true}`, true},
		{"false", `{"save":false}`, false},
		{"string true", `{"save":"true"}`, false},
		{"string TRUE", `{"save":"TRUE"}`, false},
		{"number 1", `{"save":1}`, false},
		{"null", `{"save":null}`, false},
		{"object", `{"save":{"yes":true}}`, false},
		{"array", `{"save":[true]}`, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var payload map[string]json.RawMessage
			require.NoError(t, json.Unmarshal([]byte(tc.body), &payload))
			require.Equal(t, tc.want, gbSaveRequested(payload),
				"save:%s must resolve to %v", tc.body, tc.want)
		})
	}

	// A payload whose save value is not decodable JSON at all cannot come out
	// of gbDecodeWholeGraphPayload, but gbSaveRequested is a guard and must not
	// panic or guess yes if it ever sees one.
	t.Run("undecodable value", func(t *testing.T) {
		payload := map[string]json.RawMessage{"save": json.RawMessage(`tru`)}
		require.False(t, gbSaveRequested(payload))
	})
	t.Run("empty raw value", func(t *testing.T) {
		payload := map[string]json.RawMessage{"save": json.RawMessage(``)}
		require.False(t, gbSaveRequested(payload))
	})
}

// gbSaveWholeGraphResult refuses to wipe a draft: a pass that returned no nodes
// and no edges must not be written, matching SaveKBGraphDraft's guard.
func TestGBSaveWholeGraphResultRefusesEmptyGraph(t *testing.T) {
	called := false
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	for name, out := range map[string]string{
		"empty arrays": `{"document":{"nodes":[],"edges":[]}}`,
		// nodes/edges present but null: gbAsAnySlice yields nothing for both,
		// which is the same wipe risk as empty arrays.
		"null nodes": `{"document":{"nodes":null,"edges":null}}`,
		// A document object carrying other metadata but no graph at all.
		"metadata only": `{"document":{"metadata":{"status":"draft"}}}`,
	} {
		t.Run(name, func(t *testing.T) {
			called = false
			saved, err := h.gbSaveWholeGraphResult(
				context.Background(), "kb-1", json.RawMessage(out))
			require.Error(t, err, "an empty graph must be refused, not saved")
			require.Nil(t, saved)
			require.False(t, called, "no save request may reach upstream")

			var appErr *apperrors.AppError
			require.ErrorAs(t, err, &appErr,
				"the refusal must stay a typed 400, not be flattened into a 503 outage")
			require.Equal(t, http.StatusBadRequest, appErr.HTTPCode)
		})
	}
}

// A document key that is entirely absent (or an empty object) is not the same
// as a wipe risk: the pass simply returned nothing to persist. That is reported,
// not raised, and — the part that matters — still writes nothing.
func TestGBSaveWholeGraphResultTreatsAbsentDocumentAsNoOp(t *testing.T) {
	called := false
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	for name, out := range map[string]string{
		"no document key": `{"fills":[]}`,
		"null document":   `{"document":null}`,
		"empty object":    `{"document":{}}`,
	} {
		t.Run(name, func(t *testing.T) {
			called = false
			saved, err := h.gbSaveWholeGraphResult(
				context.Background(), "kb-1", json.RawMessage(out))
			require.NoError(t, err, "nothing to save is not an error")
			require.Equal(t, false, saved["saved"])
			require.Contains(t, saved["reason"], "no document")
			require.False(t, called, "a no-op must not reach upstream either")
		})
	}
}

// The happy path: the document is POSTed to /api/org-graph/save in the upstream
// shape, verbatim — no canvas mapping is applied on the way back.
func TestGBSaveWholeGraphResultSavesUpstreamShapeVerbatim(t *testing.T) {
	var gotPath string
	var gotBody map[string]any
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		_ = json.NewDecoder(r.Body).Decode(&gotBody)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := `{"document":{"metadata":{"status":"draft"},` +
		`"nodes":[{"id":"储蓄账户账户余额查询","type":"LEAF","properties":{"title":"储蓄账户账户余额查询"}}],` +
		`"edges":[{"id":"edge-0","source":"余额查询","target":"储蓄账户账户余额查询","type":"has_child"}]},` +
		`"merges":[]}`
	saved, err := h.gbSaveWholeGraphResult(context.Background(), "kb-1", json.RawMessage(out))
	require.NoError(t, err)
	require.Equal(t, "/api/org-graph/save", gotPath)
	require.Equal(t, true, saved["saved"])
	require.Equal(t, 1, saved["nodes"])
	require.Equal(t, 1, saved["edges"])

	require.Equal(t, "kb-1", gotBody["asset"])
	doc, ok := gotBody["document"].(map[string]any)
	require.True(t, ok, "document must be posted as an object")
	nodes, ok := doc["nodes"].([]any)
	require.True(t, ok)
	require.Len(t, nodes, 1)
	node := nodes[0].(map[string]any)
	// The upstream shape has properties, not props: if anything had run the
	// canvas mapping on the way back, this key would be gone.
	require.Contains(t, node, "properties")
	require.NotContains(t, node, "props")
	require.Equal(t, "储蓄账户账户余额查询", node["id"])
}

// An upstream save failure is classified, and the answer must not claim success.
func TestGBSaveWholeGraphResultClassifiesUpstreamFailure(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"success":false,"error":{"message":"disk full"}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := `{"document":{"nodes":[{"id":"a","type":"LEAF","properties":{}}],"edges":[]}}`
	saved, err := h.gbSaveWholeGraphResult(context.Background(), "kb-1", json.RawMessage(out))
	require.Error(t, err)
	require.Nil(t, saved)

	var upstreamErr *gbUpstreamError
	require.ErrorAs(t, err, &upstreamErr,
		"an upstream failure must stay identifiable as such")
	require.Equal(t, http.StatusInternalServerError, upstreamErr.Status)
}

// A result that is not an object cannot carry the outcome; it is returned
// untouched rather than being corrupted into something the client misreads.
func TestGBMergeSavedIntoDataLeavesNonObjectsAlone(t *testing.T) {
	out := json.RawMessage(`[1,2,3]`)
	got := gbMergeSavedIntoData(out, gin.H{"saved": true})
	require.JSONEq(t, `[1,2,3]`, string(got))

	got = gbMergeSavedIntoData(json.RawMessage(`"plain"`), gin.H{"saved": true})
	require.JSONEq(t, `"plain"`, string(got))
}

// The saved block must be readable from the same envelope as fills/merges/stats,
// and the pass's own fields must survive the merge.
func TestGBMergeSavedIntoDataFoldsOutcomeIn(t *testing.T) {
	out := json.RawMessage(`{"document":{"nodes":[],"edges":[]},"fills":[],"stats":{"gaps":0}}`)
	got := gbMergeSavedIntoData(out, gin.H{"saved": true, "nodes": 94, "edges": 111})

	var data map[string]any
	require.NoError(t, json.Unmarshal(got, &data))
	require.Contains(t, data, "fills", "the pass result must not lose its own fields")
	require.Contains(t, data, "stats")
	require.Contains(t, data, "document")
	savedRaw, err := json.Marshal(data["saved"])
	require.NoError(t, err)
	require.JSONEq(t, `{"saved":true,"nodes":94,"edges":111}`, string(savedRaw))
}

// ---------------------------------------------------------------------------
// End to end through the answer helper: this is what the handler actually calls,
// so it pins "no save flag => no write" as well as the save-on-request path.
// ---------------------------------------------------------------------------

func TestGBAnswerWholeGraphPassSkipsSaveByDefault(t *testing.T) {
	var paths []string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		paths = append(paths, r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := json.RawMessage(`{"document":{"nodes":[{"id":"a","type":"LEAF","properties":{}}],"edges":[]}}`)
	for _, body := range []string{`{}`, `{"save":false}`, `{"save":"true"}`} {
		t.Run(body, func(t *testing.T) {
			paths = nil
			var payload map[string]json.RawMessage
			require.NoError(t, json.Unmarshal([]byte(body), &payload))

			gin.SetMode(gin.TestMode)
			w := httptest.NewRecorder()
			c, _ := gin.CreateTestContext(w)
			c.Request = httptest.NewRequest(http.MethodPost, "/fill-gaps", nil)

			h.gbAnswerWholeGraphPass(c, context.Background(), "kb-1", payload, out, "fill-gaps")

			require.Equal(t, http.StatusOK, w.Code)
			require.Empty(t, paths, "a probe must not write: %s should trigger no upstream call", body)
			// The pass result is still answered in full, minus the saved block.
			require.NotContains(t, w.Body.String(), "saved")
			require.Contains(t, w.Body.String(), "document")
		})
	}
}

func TestGBAnswerWholeGraphPassSavesWhenAsked(t *testing.T) {
	var paths []string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		paths = append(paths, r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := json.RawMessage(`{"document":{"nodes":[{"id":"a","type":"LEAF","properties":{}}],"edges":[]},"fills":[]}`)
	var payload map[string]json.RawMessage
	require.NoError(t, json.Unmarshal([]byte(`{"save":true}`), &payload))

	gin.SetMode(gin.TestMode)
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/fill-gaps", nil)

	h.gbAnswerWholeGraphPass(c, context.Background(), "kb-1", payload, out, "fill-gaps")

	require.Equal(t, http.StatusOK, w.Code)
	require.Equal(t, []string{"/api/org-graph/save"}, paths)
	require.Contains(t, w.Body.String(), `"saved":true`, "the answer must carry the save outcome")
	require.Contains(t, w.Body.String(), "fills", "and keep the pass result")
}

// An empty graph coming back from a pass must surface as a 400, not a 503:
// the operator needs "your graph would be wiped", not "graph-builder is down".
func TestGBAnswerWholeGraphPassKeepsEmptyGraphAs400(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"saved":true}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := json.RawMessage(`{"document":{"nodes":[],"edges":[]}}`)
	var payload map[string]json.RawMessage
	require.NoError(t, json.Unmarshal([]byte(`{"save":true}`), &payload))

	gin.SetMode(gin.TestMode)
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/fill-gaps", nil)

	h.gbAnswerWholeGraphPass(c, context.Background(), "kb-1", payload, out, "fill-gaps")

	require.Len(t, c.Errors, 1)
	var appErr *apperrors.AppError
	require.ErrorAs(t, c.Errors[0].Err, &appErr)
	require.Equal(t, http.StatusBadRequest, appErr.HTTPCode,
		"the refusal must not be flattened into a 503 outage")
	require.Contains(t, appErr.Message, "empty graph")
}

// An upstream save failure surfaces as a classified outage that names the pass.
func TestGBAnswerWholeGraphPassClassifiesSaveFailure(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`boom`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	out := json.RawMessage(`{"document":{"nodes":[{"id":"a","type":"LEAF","properties":{}}],"edges":[]}}`)
	var payload map[string]json.RawMessage
	require.NoError(t, json.Unmarshal([]byte(`{"save":true}`), &payload))

	gin.SetMode(gin.TestMode)
	w := httptest.NewRecorder()
	c, _ := gin.CreateTestContext(w)
	c.Request = httptest.NewRequest(http.MethodPost, "/fill-gaps", nil)

	h.gbAnswerWholeGraphPass(c, context.Background(), "kb-1", payload, out, "fill-gaps")

	require.Len(t, c.Errors, 1)
	msg := c.Errors[0].Err.Error()
	require.Contains(t, msg, "fill-gaps result could not be saved",
		"the failure must name which pass could not be persisted")
	var appErr *apperrors.AppError
	require.ErrorAs(t, c.Errors[0].Err, &appErr)
	require.Equal(t, http.StatusServiceUnavailable, appErr.HTTPCode)
}

// gbWholeGraphBody must not leak our own "save" control key to the upstream
// pass, which has no idea what to do with it.
func TestGBWholeGraphBodyDoesNotForwardSave(t *testing.T) {
	// The fake /load must return a non-empty draft: gbLoadDraftDocument treats
	// "no nodes and no edges" as errGraphNotBuilt, and this test is about what
	// reaches the pass, not about the missing-draft path.
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"nodes":[` +
			`{"id":"余额查询","type":"DOMAIN","properties":{"title":"余额查询"}}],` +
			`"edges":[]}}`))
	}))
	defer upstream.Close()
	h := newSavePassHandler(t, upstream)

	var payload map[string]json.RawMessage
	require.NoError(t, json.Unmarshal(
		[]byte(`{"save":true,"dryRun":false}`), &payload))

	body, err := h.gbWholeGraphBody(context.Background(), "kb-1", payload)
	require.NoError(t, err)
	require.Equal(t, "kb-1", body["asset"])
	require.NotContains(t, body, "save", "our control key must not reach upstream")
	require.Contains(t, body, "dryRun", "real pass options still do")

	// document was loaded from upstream (the fake returns empty nodes/edges).
	raw, err := json.Marshal(body["document"])
	require.NoError(t, err)
	require.False(t, strings.Contains(string(raw), `"save"`),
		"the assembled document must not carry the control key either")
}
