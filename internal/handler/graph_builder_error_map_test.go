package handler

import (
	"errors"
	"net/http"
	"testing"

	"github.com/stretchr/testify/require"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
)

// Guards for the graph-builder error-class mapping (#179).
//
// Before this fix gbReadError recognized only 404 and flattened everything
// else onto 503 "service unavailable". graph-builder answers a malformed
// request with 400 plus an explicit code (ORG_GRAPH_TRIAGE_EMPTY,
// ORG_GRAPH_DOCUMENT_REQUIRED, ...), so an operator debugging our own request
// body was told the service was down.

// An upstream 400 is our own request being malformed, not an outage.
func TestGBReadErrorMapsClientErrorsToTheirOwnClass(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
	}{
		{"starter graph", errGraphNotBuilt, http.StatusNotFound},
		{
			name: "unknown asset",
			err:  &gbUpstreamError{Status: http.StatusNotFound, Body: `{"success":false}`},
			want: http.StatusNotFound,
		},
		{
			name: "bad request",
			err:  &gbUpstreamError{Status: http.StatusBadRequest, Body: `{"success":false}`},
			want: http.StatusBadRequest,
		},
		{
			name: "conflict",
			err:  &gbUpstreamError{Status: http.StatusConflict, Body: `{"success":false}`},
			want: http.StatusConflict,
		},
		{
			name: "forbidden",
			err:  &gbUpstreamError{Status: http.StatusForbidden, Body: `{"success":false}`},
			want: http.StatusForbidden,
		},
		{
			name: "unauthorized",
			err:  &gbUpstreamError{Status: http.StatusUnauthorized, Body: `{"success":false}`},
			want: http.StatusUnauthorized,
		},
		{
			name: "too many requests",
			err:  &gbUpstreamError{Status: http.StatusTooManyRequests, Body: `{"success":false}`},
			want: http.StatusTooManyRequests,
		},
		{
			name: "upstream 500 stays 503",
			err:  &gbUpstreamError{Status: http.StatusInternalServerError, Body: `boom`},
			want: http.StatusServiceUnavailable,
		},
		{
			name: "upstream 502 stays 503",
			err:  &gbUpstreamError{Status: http.StatusBadGateway, Body: `<html>502</html>`},
			want: http.StatusServiceUnavailable,
		},
		{
			name: "upstream 503",
			err:  &gbUpstreamError{Status: http.StatusServiceUnavailable, Body: `down`},
			want: http.StatusServiceUnavailable,
		},
		{
			name: "network failure",
			err:  apperrors.NewServiceUnavailableError("dial failed"),
			want: http.StatusServiceUnavailable,
		},
		{
			name: "decode failure",
			err:  errors.New("graph-builder GET /x: decode response: unexpected EOF"),
			want: http.StatusServiceUnavailable,
		},
		{
			name: "addr not configured",
			err:  apperrors.NewServiceUnavailableError("GRAPH_BUILDER_ADDR is not configured"),
			want: http.StatusServiceUnavailable,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := gbReadError(tc.err, "graph data unavailable")
			var appErr *apperrors.AppError
			require.True(t, errors.As(got, &appErr), "must stay a typed AppError")
			require.Equal(t, tc.want, appErr.HTTPCode)
			require.Contains(t, appErr.Message, "graph data unavailable",
				"the call-site context must survive the mapping")
		})
	}
}

// The operator-facing message must carry graph-builder's own reason, not a raw
// dump of the whole envelope.
func TestGBUpstreamMessageExtractsEnvelopeReason(t *testing.T) {
	cases := []struct {
		name   string
		method string
		status int
		body   string
		want   string
	}{
		{
			name:   "code and message",
			method: http.MethodPost,
			status: http.StatusBadRequest,
			body:   `{"success":false,"error":{"code":"ORG_GRAPH_TRIAGE_EMPTY","message":"缺少 text 字段（分诊内容为空）"}}`,
			want:   "HTTP 400 ORG_GRAPH_TRIAGE_EMPTY: 缺少 text 字段（分诊内容为空）",
		},
		{
			name:   "message without code",
			method: http.MethodGet,
			status: http.StatusNotFound,
			body:   `{"success":false,"error":{"message":"实体不存在：no-such-node"}}`,
			want:   "HTTP 404: 实体不存在：no-such-node",
		},
		{
			name:   "code without message falls back",
			method: http.MethodGet,
			status: http.StatusConflict,
			body:   `{"success":false,"error":{"code":"X"}}`,
			want:   "",
		},
		{
			name:   "blank message falls back",
			method: http.MethodGet,
			status: http.StatusConflict,
			body:   `{"success":false,"error":{"code":"X","message":"   "}}`,
			want:   "",
		},
		{
			name:   "html crash page falls back",
			method: http.MethodGet,
			status: http.StatusBadGateway,
			body:   `<html>502 Bad Gateway</html>`,
			want:   "",
		},
		{name: "empty body falls back", method: http.MethodGet, status: http.StatusServiceUnavailable, body: "", want: ""},
		{
			name:   "flat message field is not the envelope",
			method: http.MethodGet,
			status: http.StatusBadRequest,
			body:   `{"message":"flat"}`,
			want:   "",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			upstream := &gbUpstreamError{
				Method: tc.method,
				Path:   "/api/org-graph/document-triage",
				Status: tc.status,
				Body:   tc.body,
			}
			if tc.want == "" {
				// Fall back to the full formatted error: it is the only
				// evidence available when upstream did not use the envelope.
				require.Equal(t, upstream.Error(), gbUpstreamMessage(upstream))
				require.Contains(t, gbUpstreamMessage(upstream), tc.body)
				return
			}
			require.Equal(t, tc.want, gbUpstreamMessage(upstream))
		})
	}
}

// Publish keeps its dedicated 409 path that attaches the release-gate
// blockers as structured details. This asserts that path still wins, and that
// gbReadError alone no longer swallows the conflict class.
func TestGBUpstreamConflictStillWinsForPublish(t *testing.T) {
	err := &gbUpstreamError{
		Status: http.StatusConflict,
		Body:   `{"success":false,"error":{"message":"发布被拦截"},"details":{"topRules":[{"code":"R1"}]}}`,
	}
	conflict := gbUpstreamConflict(err)
	require.NotNil(t, conflict)
	require.Equal(t, http.StatusConflict, conflict.HTTPCode)
	require.Equal(t, "发布被拦截", conflict.Message)
	require.NotNil(t, conflict.Details, "blockers must stay structured")

	var appErr *apperrors.AppError
	require.True(t, errors.As(gbReadError(err, "release gate unavailable"), &appErr))
	require.Equal(t, http.StatusConflict, appErr.HTTPCode)
	require.Contains(t, appErr.Message, "发布被拦截")
}

// gbUpstreamConflict must stay a no-op for non-409 statuses so the publish
// path keeps falling through to its generic 500 handler.
func TestGBUpstreamConflictIgnoresOtherStatuses(t *testing.T) {
	for _, status := range []int{http.StatusBadRequest, http.StatusNotFound, http.StatusInternalServerError} {
		require.Nil(t, gbUpstreamConflict(&gbUpstreamError{Status: status, Body: "{}"}),
			"status %d must not be reported as a conflict", status)
	}
	require.Nil(t, gbUpstreamConflict(errors.New("plain failure")))
}
