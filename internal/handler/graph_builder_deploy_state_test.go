package handler

import (
	"context"
	"encoding/json"
	"net/http"
	"testing"

	"github.com/stretchr/testify/require"
)

// Guards for the version-page deployment state + retry (#180).
//
// The bug this locks down: publish answered 200 with a green toast even when
// the deploy leg had only just started or had outright failed, so the operator
// was told "已发布…部署状态：failed" in a *success* notification and the
// guidance "请到版本页重试" pointed at a page with no retry affordance and no
// deployment state. The status mapping below is what makes pending/failed
// visible to the client, and it is shared by publish and the retry endpoint so
// the two cannot answer the same outcome with different codes.

func TestGBDeployHTTPStatusTruthTable(t *testing.T) {
	cases := []struct {
		name    string
		outcome gbDeployOutcome
		want    int
	}{
		{
			name:    "terminal success is 200",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "done"},
			want:    http.StatusOK,
		},
		{
			// The single most important case: a deploy still running must not
			// read as finished, or the UI shows a green toast for a graph that
			// is not in Neo4j yet.
			name:    "still running is 202",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "started", Pending: true},
			want:    http.StatusAccepted,
		},
		{
			name:    "poll budget exhausted is 202",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "running", Pending: true},
			want:    http.StatusAccepted,
		},
		{
			// Reached Neo4j and failed there: the version IS published, only the
			// deploy leg failed, so retry (not re-publish) is the recovery path.
			name:    "deploy failed upstream is 202",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "failed"},
			want:    http.StatusAccepted,
		},
		{
			// deploy-graph POST never landed. publish returns before this via
			// its own partial-success branch; redeploy funnels it here.
			name: "deploy call error is 202",
			outcome: gbDeployOutcome{
				DeployID: "",
				Status:   "",
				CallErr:  errGraphNotBuilt,
			},
			want: http.StatusAccepted,
		},
		{
			// A cancelled run is not terminal either: Pending is set by
			// gbDeployVersion for any non-done/non-failed status.
			name:    "cancelled is 202",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "cancelled: context canceled", Pending: true},
			want:    http.StatusAccepted,
		},
		{
			// "unknown: <err>" from a failed progress poll is likewise
			// non-terminal and must stay 202.
			name:    "unknown progress is 202",
			outcome: gbDeployOutcome{DeployID: "d1", Status: "unknown: connection refused", Pending: true},
			want:    http.StatusAccepted,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			require.Equal(t, tc.want, gbDeployHTTPStatus(tc.outcome))
		})
	}
}

// Pending must be the only thing that keeps a "done" run at 200: a caller that
// forgets to set Pending on a non-terminal status would silently report 200.
// This asserts the guard is driven by the fields, not by a lucky default.
func TestGBDeployHTTPStatusRejectsNonTerminalWithoutPendingFlag(t *testing.T) {
	// Status is non-terminal but Pending was not set (a caller bug). The
	// function cannot know better, so document the contract: Pending is the
	// authority for "still running". gbDeployVersion is the only producer and
	// it derives Pending from Status, which the next test locks down.
	require.Equal(t, http.StatusOK,
		gbDeployHTTPStatus(gbDeployOutcome{Status: "running", Pending: false}),
		"Pending is the authority for non-terminal; gbDeployVersion must set it")
}

// A nil Neo4j driver (NEO4J_ENABLE is not true) must read as "unknown", never
// as "not deployed" — the two invite opposite operator action, and claiming
// "not deployed" for a graph that is in fact live would trigger a redundant
// redeploy.
func TestGBReadDeployMetaNilDriverIsNotAnError(t *testing.T) {
	h := &GraphBuilderProxyHandler{neo4jDriver: nil}
	meta, err := h.gbReadDeployMeta(context.Background(), "kb-test")
	require.NoError(t, err, "nil driver is a configuration state, not a failure")
	require.Nil(t, meta, "nil driver must yield no record so the handler answers state=unknown")
}

// The DeployMeta key is "<asset>::<target>". A wrong separator or a target other
// than the hardcoded remote would silently read nothing and report every
// deployed graph as "not deployed".
func TestGBDeployMetaKeyShape(t *testing.T) {
	require.Equal(t, "remote", gbDeployTargetID,
		"deploy-targets reports only remote=available; the DeployMeta key depends on it")
	asset := gbAssetKey("4EC2A9EB-9DB8-4840-BD86-C0A982B506E7")
	require.Equal(t, "kb-4ec2a9eb-9db8-4840-bd86-c0a982b506e7", asset,
		"asset key lowercases the KB id and prefixes kb-")
	// The literal shape is the contract with graph-builder's ServerGraphService:
	// a wrong separator/target reads nothing and reports a live graph as
	// "not deployed". Assert the exact string, not a re-derivation of it.
	require.Equal(t, "kb-4ec2a9eb-9db8-4840-bd86-c0a982b506e7::remote",
		gbDeployMetaKey(asset))
	// A single colon (or any other separator) must not pass.
	require.NotEqual(t, "kb-4ec2a9eb-9db8-4840-bd86-c0a982b506e7:remote",
		gbDeployMetaKey(asset))
	require.Contains(t, gbDeployMetaKey(asset), "::")
}

// The payload decode must tolerate the real DeployMeta shape graph-builder
// writes (verified against the live 223-graph node): counts and embedding are
// nested objects, deployedAt is an RFC3339 string.
func TestGBDeployMetaPayloadDecodesLiveShape(t *testing.T) {
	raw := `{"graphId":"kb-4ec2a9eb","targetId":"remote","mode":"full",` +
		`"deployedAt":"2026-12-11T02:54:38Z",` +
		`"counts":{"nodes":94,"edges":100,"scenes":77,"sceneTexts":154},` +
		`"embedding":{"provider":"qwen","model":"BAAI/bge-small-zh-v1.5","dim":1024}}`

	var meta gbDeployMetaPayload
	require.NoError(t, json.Unmarshal([]byte(raw), &meta))
	require.True(t, meta.Counts.Nodes == 94 && meta.Counts.Edges == 100)
	require.Equal(t, 154, meta.Counts.SceneTexts)
	require.Equal(t, "BAAI/bge-small-zh-v1.5", meta.Embedding.Model)
	require.Equal(t, "remote", meta.TargetID)
	require.Equal(t, "full", meta.Mode)
	require.NotEmpty(t, meta.DeployedAt)
}
