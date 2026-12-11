package handler

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"testing"

	"github.com/stretchr/testify/require"
)

// Guards for the template-proxy tree_edges backfill (#178).
//
// The left hierarchy panel (DomainTreePanel) builds its tree solely from the
// asset snapshot's layout.tree_edges and deliberately has no fallback, so a
// snapshot frozen before that field existed collapsed the panel into a flat
// per-type list with no expand/collapse. The transparent proxy now derives the
// spine from the snapshot's own declared edge_types, which fixes every asset
// at once instead of patching stored snapshots one by one.

func TestGBDeriveTemplateSpine(t *testing.T) {
	cases := []struct {
		name string
		data map[string]any
		want string
	}{
		{
			name: "has_child wins over declaration order",
			data: map[string]any{"edge_types": []any{
				map[string]any{"type": "related_to"},
				map[string]any{"type": "has_child"},
			}},
			want: "has_child",
		},
		{
			name: "falls back to first declared type",
			data: map[string]any{"edge_types": []any{
				map[string]any{"type": "reports_to"},
				map[string]any{"type": "collaborates_with"},
			}},
			want: "reports_to",
		},
		{
			name: "bare string list is accepted",
			data: map[string]any{"edge_types": []any{"combined_with", "has_child"}},
			want: "has_child",
		},
		{
			name: "key field accepted as type alias",
			data: map[string]any{"edge_types": []any{map[string]any{"key": "has_child"}}},
			want: "has_child",
		},
		{
			name: "blank and non-string entries are skipped",
			data: map[string]any{"edge_types": []any{
				map[string]any{"type": "  "},
				42,
				nil,
				map[string]any{"type": "has_child"},
			}},
			want: "has_child",
		},
		{name: "no edge_types declared", data: map[string]any{}, want: ""},
		{name: "empty edge_types", data: map[string]any{"edge_types": []any{}}, want: ""},
		{
			name: "all entries unusable",
			data: map[string]any{"edge_types": []any{nil, 42, map[string]any{}}},
			want: "",
		},
		{
			name: "edge_types not a list",
			data: map[string]any{"edge_types": "has_child"},
			want: "",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			require.Equal(t, tc.want, gbDeriveTemplateSpine(tc.data))
		})
	}
}

// templateResp builds a minimal successful upstream template response whose
// Request URL looks like the rewritten upstream path the hook matches on.
func templateResp(t *testing.T, envelope map[string]any) *http.Response {
	t.Helper()
	body, err := json.Marshal(envelope)
	require.NoError(t, err)
	return &http.Response{
		StatusCode:    http.StatusOK,
		Body:          io.NopCloser(bytes.NewReader(body)),
		Header:        http.Header{},
		Request:       &http.Request{URL: mustURL(t, "http://graph-builder:18090/api/org-graph/template?asset=kb-x")},
		ContentLength: int64(len(body)),
	}
}

func mustURL(t *testing.T, raw string) *url.URL {
	t.Helper()
	u, err := url.Parse(raw)
	require.NoError(t, err)
	return u
}

func decodedLayout(t *testing.T, resp *http.Response) map[string]any {
	t.Helper()
	raw, err := io.ReadAll(resp.Body)
	require.NoError(t, err)
	require.NoError(t, resp.Body.Close())
	var env map[string]any
	require.NoError(t, json.Unmarshal(raw, &env))
	data, ok := env["data"].(map[string]any)
	require.True(t, ok, "data must stay an object")
	layout, _ := data["layout"].(map[string]any)
	return layout
}

func TestGBNormalizeTemplateLayoutBackfillsMissingSpine(t *testing.T) {
	resp := templateResp(t, map[string]any{
		"success": true,
		"data": map[string]any{
			"template_id": "hr-org-v1",
			"edge_types":  []any{map[string]any{"type": "has_child"}},
			// legacy layout shape: no tree_edges at all
			"layout": map[string]any{"direction": "td", "level_gap": 90},
		},
	})

	gbNormalizeTemplateLayout(resp)

	layout := decodedLayout(t, resp)
	require.NotNil(t, layout)
	treeEdges, ok := layout["tree_edges"].([]any)
	require.True(t, ok, "tree_edges must be backfilled")
	require.Len(t, treeEdges, 1)
	edge, ok := treeEdges[0].(map[string]any)
	require.True(t, ok)
	require.Equal(t, "has_child", edge["type"])
	require.Equal(t, "source", edge["parent"])
	require.Equal(t, "source", layout["tree_parent"])
	// pre-existing layout keys must survive the rewrite
	require.Equal(t, "td", layout["direction"])
	require.Equal(t, float64(90), layout["level_gap"])
}

// An existing spine is authoritative: inventing one would show a confidently
// wrong hierarchy instead of the flat list the panel degrades to today.
func TestGBNormalizeTemplateLayoutLeavesHealthySnapshotsAlone(t *testing.T) {
	cases := map[string]map[string]any{
		"already has tree_edges": {
			"success": true,
			"data": map[string]any{
				"edge_types": []any{map[string]any{"type": "reports_to"}},
				"layout": map[string]any{
					"tree_edges":  []any{map[string]any{"type": "reports_to", "parent": "target"}},
					"tree_parent": "target",
				},
			},
		},
		"empty tree_edges list with no edge_types": {
			"success": true,
			"data": map[string]any{
				"layout": map[string]any{"tree_edges": []any{}, "direction": "td"},
			},
		},
		"no edge_types to derive from": {
			"success": true,
			"data":    map[string]any{"layout": map[string]any{"direction": "td"}},
		},
		"no layout and no edge_types": {
			"success": true,
			"data":    map[string]any{"template_id": "x"},
		},
		"error envelope has no data object": {
			"success": false,
			"error":   map[string]any{"code": "X", "message": "boom"},
		},
	}
	for name, envelope := range cases {
		t.Run(name, func(t *testing.T) {
			before, err := json.Marshal(envelope)
			require.NoError(t, err)

			resp := templateResp(t, envelope)
			gbNormalizeTemplateLayout(resp)

			after, err := io.ReadAll(resp.Body)
			require.NoError(t, err)
			require.Equal(t, string(before), string(after),
				"body must be passed through byte-identically")
			require.Equal(t, int64(len(after)), resp.ContentLength,
				"ContentLength must stay in sync with the restored body")
		})
	}
}

// Numeric fields must not be re-encoded as float64 (level_gap would turn into
// 90e+00-style output on larger values), so the decoder uses json.Number.
func TestGBNormalizeTemplateLayoutKeepsNumbersByteStable(t *testing.T) {
	body := `{"success":true,"data":{"edge_types":[{"type":"has_child"}],` +
		`"layout":{"level_gap":12345678901234567890,"score":1.5}}}`
	resp := templateRespRaw(t, body)

	gbNormalizeTemplateLayout(resp)

	raw, err := io.ReadAll(resp.Body)
	require.NoError(t, err)
	require.Contains(t, string(raw), `"level_gap":12345678901234567890`,
		"big integers must not be re-encoded through float64; got %s", string(raw))
	require.Contains(t, string(raw), `"score":1.5`)
	require.Contains(t, string(raw), `"tree_edges"`)
}

func templateRespRaw(t *testing.T, body string) *http.Response {
	t.Helper()
	return &http.Response{
		StatusCode:    http.StatusOK,
		Body:          io.NopCloser(bytes.NewReader([]byte(body))),
		Header:        http.Header{},
		Request:       &http.Request{URL: mustURL(t, "http://graph-builder:18090/api/org-graph/template")},
		ContentLength: int64(len(body)),
	}
}

// A normalization failure must never turn a working read into an empty body:
// the original bytes are always restored.
func TestGBNormalizeTemplateLayoutSurvivesMalformedBodies(t *testing.T) {
	cases := map[string]string{
		"not json":         "<html>gateway 502</html>",
		"truncated json":   `{"success":true,"data":{"layout":`,
		"data is a string": `{"success":true,"data":"hr-org-v1"}`,
		"layout is a list": `{"success":true,"data":{"layout":[1,2]}}`,
		"empty body":       "",
		"json scalar":      `42`,
		"json null":        `null`,
	}
	for name, body := range cases {
		t.Run(name, func(t *testing.T) {
			resp := templateRespRaw(t, body)
			require.NotPanics(t, func() { gbNormalizeTemplateLayout(resp) })
			got, err := io.ReadAll(resp.Body)
			require.NoError(t, err)
			require.Equal(t, body, string(got), "original bytes must be restored")
			require.Equal(t, int64(len(body)), resp.ContentLength)
		})
	}
}

// Upstream answers chunked today, but a compressed body cannot be rewritten
// without decoding it first — pass it through untouched.
func TestGBNormalizeTemplateLayoutSkipsCompressedBody(t *testing.T) {
	resp := templateResp(t, map[string]any{
		"success": true,
		"data":    map[string]any{"edge_types": []any{map[string]any{"type": "has_child"}}},
	})
	resp.Header.Set("Content-Encoding", "gzip")
	resp.Body = io.NopCloser(bytes.NewReader([]byte("\x1f\x8b\x08\x00compressed")))

	gbNormalizeTemplateLayout(resp)

	got, err := io.ReadAll(resp.Body)
	require.NoError(t, err)
	require.Equal(t, "\x1f\x8b\x08\x00compressed", string(got))
}

func TestGBNormalizeTemplateLayoutIgnoresNilBody(t *testing.T) {
	resp := &http.Response{StatusCode: http.StatusOK, Header: http.Header{}}
	require.NotPanics(t, func() { gbNormalizeTemplateLayout(resp) })
	require.Nil(t, resp.Body)
}

// The body cap exists only to keep a malformed upstream response from being
// buffered without bound. Over the cap the normalizer declines to rewrite —
// but the client must still receive the complete body, including the part that
// was never read into the buffer.
func TestGBNormalizeTemplateLayoutPassesOversizedBodyThrough(t *testing.T) {
	// cap + 1 is what the LimitedReader stops at; the extra bytes stay unread
	// on the upstream stream and must be re-chained, not dropped.
	unreadTail := []byte(`TAIL-THAT-MUST-NOT-BE-TRUNCATED`)
	body := bytes.Repeat([]byte("x"), gbMaxTemplateBodyBytes+1)
	body = append(body, unreadTail...)

	resp := templateRespRaw(t, string(body))
	// Upstream advertised a length that only covers the buffered prefix; if the
	// normalizer failed to clear it the client would stop reading early.
	resp.Header.Set("Content-Length", strconv.Itoa(gbMaxTemplateBodyBytes+1))

	gbNormalizeTemplateLayout(resp)

	got, err := io.ReadAll(resp.Body)
	require.NoError(t, err)
	require.Len(t, got, len(body), "oversized body must arrive complete")
	require.True(t, bytes.HasSuffix(got, unreadTail),
		"the unread remainder must be re-chained, not truncated")
	require.Equal(t, int64(-1), resp.ContentLength,
		"a re-chained stream has no known length; it must not advertise a stale one")
	require.Empty(t, resp.Header.Get("Content-Length"),
		"a stale Content-Length header would truncate the client's read")
}
