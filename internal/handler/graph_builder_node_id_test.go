package handler

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
)

// Guards for the node-detail entity-id validation (#181).
//
// GetKBGraphNodeDetail used gbTaskIDPattern (^[A-Za-z0-9_-]{1,128}$), written
// for opaque enhancement-task tokens. Entity ids in this deployment are human
// labels, so that pattern rejected all 94 nodes of the one deployed graph and
// the endpoint was dead on arrival for every real request.
//
// These tests assert gbValidateEntityID directly. The earlier version of this
// file re-implemented the checks inside the test, which proved nothing: a
// mutation to the production predicate survived because the test never called
// it.

// The ids real graphs use must be accepted. These are actual node ids of the
// deployed 223-graph asset, not invented samples.
func TestGBValidateEntityIDAcceptsRealEntityIds(t *testing.T) {
	cases := []string{
		"余额查询",
		"储蓄账户账户余额查询",
		"e账户账户余额查询",
		"全额到账汇款（费用由汇款人全额承担）",
		"西联银星速汇解付",
		"node-1",
		"Node_2",
		"a",
		"数字人民币账户余额查询",
	}
	for _, id := range cases {
		t.Run(id, func(t *testing.T) {
			got, reason := gbValidateEntityID(id)
			require.Empty(t, reason, "real entity id %q must be accepted", id)
			require.Equal(t, id, got)
		})
	}
}

// Surrounding whitespace is trimmed, not rejected: query strings routinely
// carry a stray space and the upstream id has none.
func TestGBValidateEntityIDTrims(t *testing.T) {
	got, reason := gbValidateEntityID("  余额查询  ")
	require.Empty(t, reason)
	require.Equal(t, "余额查询", got)
}

func TestGBValidateEntityIDRejectsEmpty(t *testing.T) {
	for _, raw := range []string{"", "   ", "\t", "\n"} {
		got, reason := gbValidateEntityID(raw)
		require.NotEmpty(t, reason, "%q must be rejected", raw)
		require.Empty(t, got)
		require.Contains(t, reason, "missing node_id")
	}
}

// A "/" cannot be carried in a path segment at all: PathEscape yields %2F and
// upstream Tomcat answers 400. The reason must name that limitation, not send
// the operator hunting for a typo — this is a real node id in this deployment.
func TestGBValidateEntityIDRejectsUnencodableSeparators(t *testing.T) {
	cases := []string{
		"西联/银星速汇解付", // real node id: 1 of the 94 deployed nodes
		"back\\slash",
		"percent%2F",
		"%",
		"a/b",
	}
	for _, id := range cases {
		t.Run(id, func(t *testing.T) {
			got, reason := gbValidateEntityID(id)
			require.NotEmpty(t, reason, "%q must be rejected", id)
			require.Empty(t, got)
			require.Contains(t, reason, "cannot contain",
				"the reason must explain the upstream limitation, not just say 'invalid'")
		})
	}
}

// Traversal must stay rejected: relaxing the character class is not the same as
// removing validation.
func TestGBValidateEntityIDRejectsTraversal(t *testing.T) {
	// Ids whose ONLY problem is the ".." must be rejected by the traversal rule.
	for _, id := range []string{"traversal..id", "..", "a..b"} {
		t.Run(id, func(t *testing.T) {
			got, reason := gbValidateEntityID(id)
			require.NotEmpty(t, reason, "%q must be rejected", id)
			require.Empty(t, got)
			require.Contains(t, reason, "traversal")
		})
	}
	// "../secret" also carries a "/", so the separator rule fires first. It is
	// still rejected — assert that, and that either reason is acceptable, rather
	// than pinning an order the caller does not depend on.
	t.Run("../secret", func(t *testing.T) {
		got, reason := gbValidateEntityID("../secret")
		require.NotEmpty(t, reason, "must be rejected")
		require.Empty(t, got)
		require.True(t, strings.Contains(reason, "traversal") || strings.Contains(reason, "cannot contain"),
			"reason must explain a concrete limitation, got %q", reason)
	})
}

// Control characters and spaces could forge a header or break upstream parsing.
func TestGBValidateEntityIDRejectsControlAndSpace(t *testing.T) {
	cases := map[string]string{
		"newline":     "a\nb",
		"crlf inject": "a\r\nX-Evil: 1",
		"tab":         "a\tb",
		"space":       "a b",
		"null byte":   "a\x00b",
		"DEL":         "a\x7fb",
		"ansi escape": "\x1b[31m",
		"inner space": "余额 查询",
	}
	for name, id := range cases {
		t.Run(name, func(t *testing.T) {
			got, reason := gbValidateEntityID(id)
			require.NotEmpty(t, reason, "%q must be rejected", id)
			require.Empty(t, got)
		})
	}
}

// The length bound keeps a hostile id from becoming an absurd request line.
func TestGBValidateEntityIDRejectsOverlong(t *testing.T) {
	ok := strings.Repeat("图", 170) // 510 bytes: under the bound
	got, reason := gbValidateEntityID(ok)
	require.Empty(t, reason, "510 bytes must be accepted")
	require.Equal(t, ok, got)

	long := strings.Repeat("图", 171) // 513 bytes: over the bound
	got, reason = gbValidateEntityID(long)
	require.NotEmpty(t, reason, "513 bytes must be rejected")
	require.Empty(t, got)
	require.Contains(t, reason, "512")
}

// gbHasControlOrSpace is the predicate the validator delegates to; lock its own
// behaviour so a change there cannot silently widen the accepted set.
func TestGBHasControlOrSpace(t *testing.T) {
	require.False(t, gbHasControlOrSpace("储蓄账户账户余额查询"))
	require.False(t, gbHasControlOrSpace("abc-1_2"))
	require.False(t, gbHasControlOrSpace(""))
	require.True(t, gbHasControlOrSpace("a b"))
	require.True(t, gbHasControlOrSpace("a\nb"))
	require.True(t, gbHasControlOrSpace("a\x00b"))
}

// ---------------------------------------------------------------------------
// Path-building guards. gbValidateEntityID deliberately does NOT reject '?' or
// '#': real entity labels can carry them. They are only safe in the upstream
// URL because gbEntityDetailPath percent-escapes the segment. Drop the escape
// and a '?' starts a query string, a '#' a fragment — the upstream path is
// truncated and the wrong (or no) entity is addressed. These lock the escape.
// ---------------------------------------------------------------------------

func TestGBEntityDetailPathEscapesReservedChars(t *testing.T) {
	q, reason := gbEntityDetailPath("4ec2a9eb-9db8-4840-bd86-c0a982b506e7", "余额?查询#1")
	require.Empty(t, reason, "'?' and '#' are valid label characters, not rejected")
	require.Contains(t, q, "%3F", "'?' must be percent-escaped, not left raw")
	require.Contains(t, q, "%23", "'#' must be percent-escaped, not left raw")
	require.NotContains(t, q, "?查询", "a raw '?' would start a query string")
	require.NotContains(t, q, "#1", "a raw '#' would start a fragment")
	require.True(t, strings.HasPrefix(q,
		"/api/org-graph/assets/kb-4ec2a9eb-9db8-4840-bd86-c0a982b506e7/entities/"),
		"unexpected path %q", q)
}

// End to end: the reserved characters must survive as part of the path segment
// the upstream decodes, never as a query/fragment split.
func TestGBFetchEntityDetailKeepsReservedCharsInPath(t *testing.T) {
	var gotPath, gotQuery string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotQuery = r.URL.RawQuery
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"node":{"id":"x"}}}`))
	}))
	defer upstream.Close()
	h := newEntityDetailHandler(t, upstream)

	_, err := h.gbFetchEntityDetail(context.Background(), "kb-1", "余额?查询#1")
	require.NoError(t, err)
	require.Contains(t, gotPath, "余额?查询#1",
		"the whole id must land in the decoded path segment")
	require.Empty(t, gotQuery,
		"nothing may be split off into a query string")
}

// ---------------------------------------------------------------------------
// Call-site guards. Testing gbValidateEntityID alone left a gap: the handler
// could validate with something else entirely and every test above would still
// pass. These drive the function the handler actually calls, against a fake
// upstream, and assert both the answer and the request that went out.
// ---------------------------------------------------------------------------

func newEntityDetailHandler(t *testing.T, upstream *httptest.Server) *GraphBuilderProxyHandler {
	t.Helper()
	h := &GraphBuilderProxyHandler{client: upstream.Client()}
	h.addr = upstream.URL
	h.serviceToken = "svc-token"
	return h
}

// The real regression: a Chinese entity id must reach upstream. Under
// gbTaskIDPattern this was rejected before any request was made, which is why
// node-detail returned 400 for all 94 nodes of the deployed graph.
func TestGBFetchEntityDetailReachesUpstreamForRealIds(t *testing.T) {
	// RequestURI, not URL.Path: net/http decodes URL.Path before the handler
	// sees it, so asserting on that would pass for a raw, unescaped id too and
	// the escape guarantee would be untested.
	var gotPath, gotRawURI string
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotRawURI = r.RequestURI
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{"node":{"id":"x"}}}`))
	}))
	defer upstream.Close()
	h := newEntityDetailHandler(t, upstream)

	out, err := h.gbFetchEntityDetail(context.Background(),
		"4ec2a9eb-9db8-4840-bd86-c0a982b506e7", "储蓄账户账户余额查询")
	require.NoError(t, err, "a real entity id must not be rejected")
	require.NotEmpty(t, out)

	// The id must arrive percent-escaped and under the asset prefix.
	require.True(t, strings.HasPrefix(gotPath, "/api/org-graph/assets/kb-4ec2a9eb-9db8-4840-bd86-c0a982b506e7/entities/"),
		"unexpected upstream path %q", gotPath)
	escaped := url.PathEscape("储蓄账户账户余额查询")
	require.Contains(t, gotRawURI, escaped, "the wire form must be percent-escaped")
	require.NotContains(t, gotRawURI, "储蓄账户账户余额查询",
		"a raw id on the wire is parsed as path separators upstream")
	require.Contains(t, gotPath, "储蓄账户账户余额查询",
		"after decoding, upstream must see the id verbatim")
}

// Dangerous ids must be rejected *before* the upstream is contacted: a request
// that leaves the process is a request an attacker could aim somewhere else.
func TestGBFetchEntityDetailRejectsBeforeCallingUpstream(t *testing.T) {
	called := false
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusOK)
	}))
	defer upstream.Close()
	h := newEntityDetailHandler(t, upstream)

	for name, id := range map[string]string{
		"empty":         "",
		"slash":         "西联/银星速汇解付",
		"traversal":     "..",
		"crlf":          "a\r\nX-Evil: 1",
		"encoded slash": "%2F",
	} {
		t.Run(name, func(t *testing.T) {
			called = false
			out, err := h.gbFetchEntityDetail(context.Background(), "kb-1", id)
			require.Error(t, err, "%q must be rejected", id)
			require.Nil(t, out)
			require.False(t, called, "%q must be rejected before any upstream call", id)
			require.Contains(t, err.Error(), "node_id",
				"the error must name the offending parameter")
		})
	}
}

// An upstream failure must be classified by gbReadError (the #179 contract),
// not flattened into a bare pass-through of the raw *gbUpstreamError.
func TestGBFetchEntityDetailClassifiesUpstreamErrors(t *testing.T) {
	// A 404 keeps the upstream's own reason; the "node detail unavailable"
	// prefix is what gbReadError adds. Asserting only on the upstream message
	// would also pass for a bare pass-through (its Error() carries the body),
	// so the prefix is the part that actually pins the classification.
	t.Run("404 keeps upstream reason", func(t *testing.T) {
		upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"success":false,"error":{"code":"ORG_GRAPH_ENTITY_NOT_FOUND","message":"节点不存在"}}`))
		}))
		defer upstream.Close()
		h := newEntityDetailHandler(t, upstream)

		_, err := h.gbFetchEntityDetail(context.Background(), "kb-1", "余额查询")
		require.Error(t, err)
		require.Contains(t, err.Error(), "节点不存在",
			"the upstream reason must survive, not be replaced by a generic message")
		require.Contains(t, err.Error(), "node detail unavailable",
			"the error must carry gbReadError's classification prefix, not be a bare pass-through")
	})

	// A 500 is not a 404: gbReadError maps it to a 503 outage. A bare
	// pass-through would surface the raw upstream error with no such mapping,
	// so this is the case that distinguishes "classified" from "passed through".
	t.Run("500 becomes a classified outage", func(t *testing.T) {
		upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte(`boom`))
		}))
		defer upstream.Close()
		h := newEntityDetailHandler(t, upstream)

		_, err := h.gbFetchEntityDetail(context.Background(), "kb-1", "余额查询")
		require.Error(t, err)
		require.Contains(t, err.Error(), "node detail unavailable",
			"a 500 must be classified by gbReadError, carrying its 'what' prefix")
	})
}
