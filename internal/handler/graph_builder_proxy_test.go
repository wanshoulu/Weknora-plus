package handler

import (
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"strings"
	"testing"
	"unicode/utf8"

	"github.com/gin-gonic/gin"
	"github.com/stretchr/testify/require"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
)

// gbMaxSourceChars is a byte budget. Cutting a Chinese string at an
// arbitrary byte offset used to emit an invalid UTF-8 tail into the docx.
func TestGBTruncateUTF8KeepsValidRunes(t *testing.T) {
	src := strings.Repeat("中文abc", 200)
	for _, max := range []int{1, 2, 3, 7, 101, 1000} {
		out, truncated := gbTruncateUTF8(src, max)
		require.True(t, truncated)
		require.True(t, utf8.ValidString(out), "max=%d", max)
		require.LessOrEqual(t, len(out), max)
		require.True(t, strings.HasPrefix(src, out))
	}
	whole, truncated := gbTruncateUTF8("中文", 6)
	require.False(t, truncated)
	require.Equal(t, "中文", whole)
}

// An upstream outage must not be reported as "no graph yet", otherwise the
// frontend renders a healthy-looking empty/demo canvas during a failure.
func TestGBReadErrorSeparatesNotBuiltFromOutage(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
	}{
		{"starter graph", errGraphNotBuilt, http.StatusNotFound},
		{"unknown asset", &gbUpstreamError{Status: http.StatusNotFound, Body: "missing"}, http.StatusNotFound},
		{"upstream 503", &gbUpstreamError{Status: http.StatusServiceUnavailable, Body: "down"}, http.StatusServiceUnavailable},
		{"network failure", apperrors.NewServiceUnavailableError("dial failed"), http.StatusServiceUnavailable},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := gbReadError(tc.err, "graph data unavailable")
			var appErr *apperrors.AppError
			require.True(t, errors.As(got, &appErr))
			require.Equal(t, tc.want, appErr.HTTPCode)
		})
	}
}

func TestGraphBuilderTransparentProxyIsReadOnlyAllowlist(t *testing.T) {
	require.True(t, graphBuilderPathAllowed(http.MethodGet, "templates"))
	require.True(t, graphBuilderPathAllowed(http.MethodGet, "template"))
	require.False(t, graphBuilderPathAllowed(http.MethodGet, "assets"))
	require.False(t, graphBuilderPathAllowed(http.MethodGet, "assets/kb-x"))
	require.False(t, graphBuilderPathAllowed(http.MethodGet, "status"))
	require.False(t, graphBuilderPathAllowed(http.MethodDelete, "templates"))
	require.False(t, graphBuilderPathAllowed(http.MethodPost, "publish"))
	require.True(t, gbAssetIDPattern.MatchString("kb-8bc5f318-3e5b"))
	require.False(t, gbAssetIDPattern.MatchString("../../etc/passwd"))
}

func TestGraphBuilderProxyRewritesClientSuppliedHeaders(t *testing.T) {
	gin.SetMode(gin.TestMode)
	var seen http.Header
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen = r.Header.Clone()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"success":true,"data":{}}`))
	}))
	defer upstream.Close()

	target, err := url.Parse(upstream.URL)
	require.NoError(t, err)
	h := &GraphBuilderProxyHandler{
		proxy:        httputil.NewSingleHostReverseProxy(target),
		serviceToken: "internal-token",
	}
	h.proxy.Director = func(req *http.Request) {
		req.URL.Scheme = target.Scheme
		req.URL.Host = target.Host
		req.Header.Set(graphBuilderTokenHeader, h.serviceToken)
	}

	// ReverseProxy demands http.CloseNotifier, which httptest.ResponseRecorder
	// does not implement; drive a real HTTP roundtrip instead of a recorder.
	front := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, _ := gin.CreateTestContext(w)
		c.Request = httptest.NewRequest(http.MethodGet,
			"/api/v1/graph-builder/templates?kb_id=kb-allowed", r.Body)
		c.Request = r.WithContext(c.Request.Context())
		c.Params = gin.Params{{Key: "path", Value: "/templates"}}
		h.Handle(c)
	}))
	defer front.Close()

	req, err := http.NewRequest(http.MethodGet, front.URL+"/proxy?kb_id=kb-allowed", nil)
	require.NoError(t, err)
	req.Header.Set(graphBuilderKBHeader, "attacker-kb")
	req.Header.Set(graphBuilderTokenHeader, "attacker-token")
	req.Header.Set("Authorization", "Bearer user-jwt")
	req.Header.Set("Cookie", "session=x")
	resp, err := http.DefaultClient.Do(req)
	require.NoError(t, err)
	defer resp.Body.Close()
	body, err := io.ReadAll(resp.Body)
	require.NoError(t, err)

	require.Equal(t, http.StatusOK, resp.StatusCode)
	require.Equal(t, "kb-allowed", seen.Get(graphBuilderKBHeader))
	require.Equal(t, "internal-token", seen.Get(graphBuilderTokenHeader))
	require.Empty(t, seen.Get("Authorization"))
	require.Empty(t, seen.Get("Cookie"))
	require.Contains(t, string(body), "success")
}

func TestGraphBuilderProxyRejectsUnlistedPathsAndBadAssets(t *testing.T) {
	gin.SetMode(gin.TestMode)
	h := &GraphBuilderProxyHandler{
		proxy: httputil.NewSingleHostReverseProxy(&url.URL{Scheme: "http", Host: "127.0.0.1:1"}),
	}
	cases := []struct {
		name   string
		path   string
		params gin.Params
		want   int
	}{
		{"asset enumeration", "/api/v1/graph-builder/assets",
			gin.Params{{Key: "path", Value: "/assets"}}, http.StatusForbidden},
		{"invalid asset id", "/api/v1/graph-builder/template?asset=../../etc/passwd",
			gin.Params{{Key: "path", Value: "/template"}}, http.StatusBadRequest},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := httptest.NewRecorder()
			c, _ := gin.CreateTestContext(w)
			c.Request = httptest.NewRequest(http.MethodGet, tc.path, nil)
			c.Params = tc.params
			h.Handle(c)
			require.Len(t, c.Errors, 1)
			var appErr *apperrors.AppError
			require.True(t, errors.As(c.Errors[0].Err, &appErr))
			require.Equal(t, tc.want, appErr.HTTPCode)
		})
	}
}
