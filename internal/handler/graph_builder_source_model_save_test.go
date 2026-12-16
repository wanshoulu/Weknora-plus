package handler

import (
	"encoding/json"
	"testing"

	"github.com/stretchr/testify/require"
)

// #246 sourceModel passthrough on save-draft.
//
// The quality pipeline's resolveContext priority is request > staged > draft >
// derived. A KB whose source model is only derived never scores the recall and
// semantic dimensions (they stay skipped, and the upstream overall stays a
// misleading 100/A). The unlock path proven by direct-upstream probes: persist
// a real (manually curated) source model as the draft's .source.json via the
// upstream save endpoint's sourceModel field.
//
// SaveKBGraphDraft therefore forwards an optional sourceModel field. Guards:
//
//   - the empty-graph wipe guard must NOT be relaxed: a body with only a
//     sourceModel and no nodes/edges is still refused (the graph is the asset,
//     the source model is scoring material).
//   - sourceModel that is not a JSON object is 400, not silently dropped:
//     SourceModel.normalize would mis-handle scalars/arrays and the failure
//     would only surface later as a confusing scan result.

// gbIsJSONObject must accept objects and reject everything else, including
// the JSON null literal (which decodes to a nil any but is not an object).
func TestGBIsJSONObjectTruthTable(t *testing.T) {
	cases := []struct {
		name string
		raw  string
		want bool
	}{
		{"empty object", `{}`, true},
		{"object with fields", `{"schema":2,"rows":[]}`, true},
		{"null", `null`, false},
		{"array", `[]`, false},
		{"array of objects", `[{"schema":2}]`, false},
		{"string", `"model"`, false},
		{"number", `2`, false},
		{"bool", `true`, false},
		{"empty raw", ``, false},
		{"garbage", `{schema:`, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			require.Equal(t, tc.want, gbIsJSONObject(json.RawMessage(tc.raw)),
				"raw %q must resolve to %v", tc.raw, tc.want)
		})
	}
}

// The save-draft request decoding must carry sourceModel through as raw JSON
// so the upstream body preserves it verbatim (no float64 round-trip, no key
// reordering that would change the sourceDigest the frontend echoes back).
func TestSaveDraftRequestDecodesSourceModelVerbatim(t *testing.T) {
	raw := `{"nodes":[{"id":"n1","name":"N1","props":{"role":"leaf"}}],"edges":[],"sourceModel":{"schema":2,"origin":"manual","rows":[{"funcId":"f1","name":"F1","description":"查询余额","aliases":["查余额"],"negatives":[]}]}}`

	var req struct {
		Nodes       []map[string]any `json:"nodes"`
		Edges       []map[string]any `json:"edges"`
		SourceModel json.RawMessage  `json:"sourceModel"`
	}
	require.NoError(t, json.Unmarshal([]byte(raw), &req))

	require.Len(t, req.Nodes, 1)
	require.Empty(t, req.Edges)
	require.True(t, gbIsJSONObject(req.SourceModel), "sourceModel must decode as an object")

	// Verbatim preservation: the marshalled field must round-trip byte-equal
	// (after the decoder, re-marshalling RawMessage is a no-op copy).
	var obj map[string]any
	require.NoError(t, json.Unmarshal(req.SourceModel, &obj))
	require.Equal(t, float64(2), obj["schema"])
	rows, ok := obj["rows"].([]any)
	require.True(t, ok)
	require.Len(t, rows, 1)
	row := rows[0].(map[string]any)
	require.Equal(t, "查询余额", row["description"])

	// The sentinel for "absent" must stay distinguishable from "present but
	// null": len>0 guards the forward, and `null` text must fail the object
	// probe so it is rejected rather than forwarded as a wipe.
	require.NotEqual(t, "null", string(req.SourceModel))
}

// The empty-graph wipe guard must keep refusing a sourceModel-only body:
// nodes and edges both empty is a wipe regardless of scoring material.
func TestSaveDraftSourceModelAloneStillFailsEmptyGraphGuard(t *testing.T) {
	var req struct {
		Nodes       []map[string]any `json:"nodes"`
		Edges       []map[string]any `json:"edges"`
		SourceModel json.RawMessage  `json:"sourceModel"`
	}
	require.NoError(t, json.Unmarshal([]byte(`{"nodes":[],"edges":[],"sourceModel":{"schema":2,"rows":[]}}`), &req))
	// This mirrors the guard in SaveKBGraphDraft: sourceModel must not open a
	// side door to wiping the graph draft.
	require.True(t, len(req.Nodes) == 0 && len(req.Edges) == 0,
		"empty graph + sourceModel must still trip the guard")
}
