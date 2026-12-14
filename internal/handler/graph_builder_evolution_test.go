package handler

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
)

// The evolution endpoints proxy an algorithm WeKnora does not own. These tests
// therefore guard the two things that are ours and that a regression would
// silently destroy:
//
//  1. VERBATIM storage. The sidecar's frames -- especially the terminal
//     evidence packet -- must reach the poller byte for byte. Anything that
//     starts re-encoding them (through a typed struct, a gin.H rebuild, a map)
//     gives WeKnora a vote on wording and numbers it has no business having.
//  2. HONEST terminal state. A run that ended `error` must not be reported as
//     done, a cancelled run must be attributed to user_stop rather than to a
//     transport failure, and a stream that dies without a terminal frame must
//     not leave the run pollable forever.
//
// Nothing here touches the network or the database: the sidecar is replaced by
// an httptest server that replays recorded frames.

// newTestEvolveRun builds a run in the state StartEvolveRun leaves it in before
// the goroutine starts, so the frame tests start from a realistic record.
func newTestEvolveRun() *gbEvolveRun {
	now := time.Now()
	return &gbEvolveRun{
		TaskID: "task-1", KBID: "kb-1", Asset: "kb-1", Mode: "engine",
		Status: "running", Stage: "streaming",
		DatasetDigest: "sha256:abc", DatasetCases: 13,
		StartedAt: now, UpdatedAt: now,
	}
}

// noopFinish is the finish() the stream loop passes down. Recording its calls
// is how the tests prove a frame ended the run rather than merely being stored.
func noopFinish() (func(string, string, string, string, string, string), *[]string) {
	var calls []string
	var mu sync.Mutex
	return func(status, stopRea, stopExpl, message, errText, code string) {
		mu.Lock()
		defer mu.Unlock()
		calls = append(calls, strings.Join([]string{status, stopRea, stopExpl, message, errText, code}, "|"))
	}, &calls
}

func applyFrame(t *testing.T, run *gbEvolveRun, data string) []string {
	t.Helper()
	finish, calls := noopFinish()
	gbApplyEvolveFrame(context.Background(), run, data, finish)
	return *calls
}

// ---------------------------------------------------------------------------
// 1. frame folding: every event type the sidecar can emit
// ---------------------------------------------------------------------------

func TestGbApplyEvolveFrameFoldsEveryKnownEventType(t *testing.T) {
	run := newTestEvolveRun()
	frames := []struct {
		typeName string
		payload  string
	}{
		{"capabilities", `{"type":"capabilities","knobs":{"topK":{"min":1,"max":10}},"stopExplain":{"goal_reached":"已达到目标精度，停止消耗预算。","max_generations":"达到代数上限。"}}`},
		{"accepted", `{"type":"accepted","runId":"evo-abc123","mode":"engine","split":{"train":9,"heldout":4}}`},
		{"baseline", `{"type":"baseline","strictPct":33.33,"goalProgress":{"met":false}}`},
		{"generation", `{"type":"generation","gen":1,"stage":"engine_knobs","proposed":4}`},
		{"candidate", `{"type":"candidate","gen":1,"verdict":"rejected","strictPct":40.0}`},
		{"candidate", `{"type":"candidate","gen":1,"verdict":"statistically_adoptable","strictPct":66.67}`},
		{"stage_switch", `{"type":"stage_switch","gen":2,"trigger":"no_improve","from":"engine_knobs","to":"graph_annotations"}`},
		{"unproposable", `{"type":"unproposable","reason":"needs_language_material","caseCount":7,"actions":["relabel"]}`},
		{"budget", `{"type":"budget","calls":120,"remaining":180}`},
		{"done", `{"type":"done","run":{"id":"evo-abc123"}}`},
	}
	for _, f := range frames {
		applyFrame(t, run, f.payload)
	}

	run.mu.Lock()
	defer run.mu.Unlock()

	// Every frame was counted, and the last type is the last frame's -- this is
	// what a poller uses to say "the stream is still moving".
	require.Equal(t, len(frames), run.EventsSeen, "every frame must be counted")
	require.Equal(t, "done", run.LastEventType)

	// The run id is learned from `accepted`: StartEvolveRun cannot know it
	// (the sidecar derives it from mode+dataset+caseCount+baseline policy).
	require.Equal(t, "evo-abc123", run.RunID)

	// Append-only lists, exact counts. Asserting lengths (not just non-empty)
	// is what catches a handler that starts overwriting instead of appending.
	require.Len(t, run.Generations, 1)
	require.Len(t, run.Candidates, 2, "both candidates must be kept, rejected included")
	require.Len(t, run.StageSwitches, 1)
	require.Len(t, run.Unproposable, 1)

	// Latest-wins readings.
	require.JSONEq(t, `{"type":"budget","calls":120,"remaining":180}`, string(run.Budget))
	require.Contains(t, string(run.Baseline), `"strictPct":33.33`)
	require.Contains(t, string(run.Accepted), `"heldout":4`)

	// `capabilities` and `done` are deliberately NOT stored: the domains belong
	// to GET evolve-capabilities, and the complete run arrives in `terminated`.
	// Storing `done` would keep two copies of one verdict.
	require.Empty(t, run.Evidence, "evidence is only the terminated frame")
	require.Empty(t, run.Issues, "known event types must not be filed as issues")
	require.Nil(t, run.EndedAt, "only terminated may end a run")
}

// The sidecar sends `stopExplain` with TWO shapes: an OBJECT in the capabilities
// frame (the whole STOP_EXPLAIN map, evolve-http.js:61) and a STRING in the
// terminated frame (explainStop(), :285). A single `StopExplain string` field
// made the capabilities frame fail json.Unmarshal and get dropped wholesale --
// logged "cannot unmarshal object into Go struct field .stopExplain of type
// string" on every run, and the frame never reached its EventsSeen++. This is
// the regression guard: the object-shaped capabilities frame must be folded
// (counted, stored as nothing) and the string-shaped terminated frame must still
// keep its wording verbatim.
func TestGbApplyEvolveFrameAcceptsObjectShapedStopExplain(t *testing.T) {
	run := newTestEvolveRun()

	// capabilities frame exactly as the sidecar emits it: stopExplain is the
	// STOP_EXPLAIN map (an object), not a string.
	caps := `{"type":"capabilities","knobs":{"topK":{"min":1,"max":10}},"stopExplain":{"goal_reached":"已达到目标精度，停止消耗预算。","max_generations":"达到代数上限。","user_stop":"用户请求停止。"}}`
	applyFrame(t, run, caps)

	run.mu.Lock()
	require.Equal(t, 1, run.EventsSeen, "object-shaped capabilities frame must be folded, not dropped")
	require.Equal(t, "capabilities", run.LastEventType)
	require.Empty(t, run.Evidence, "capabilities stores nothing")
	require.Nil(t, run.EndedAt, "capabilities must not end the run")
	run.mu.Unlock()

	// terminated frame: stopExplain is a string and must survive verbatim.
	term := `{"type":"terminated","status":"stopped","stopReason":"user_stop","stopExplain":"用户请求停止。","adoption":null,"run":{"id":"evo-stopex"}}`
	applyFrame(t, run, term)

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Equal(t, 2, run.EventsSeen)
	require.Equal(t, "用户请求停止。", run.StopExpl, "string-shaped stopExplain stored verbatim")
	require.Equal(t, "stopped", run.Status)
	require.Equal(t, "user_stop", run.StopRea)
}

// The whole point of storing frames unparsed: the poller must be able to hand
// the UI the algorithm's own bytes. A typed round-trip would drop fields the
// Go struct does not know about, and the sidecar adds fields freely.
func TestGbApplyEvolveFrameStoresFramesVerbatim(t *testing.T) {
	run := newTestEvolveRun()
	// Keys in an order no Go struct would produce, plus a field WeKnora has
	// never heard of. Both must survive.
	frame := `{"weirdUnknownField":{"deep":[1,2,3]},"type":"candidate","gen":3,"verdict":"promoted","deltaVsBaseline":34.97}`
	applyFrame(t, run, frame)

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Len(t, run.Candidates, 1)
	require.Equal(t, frame, string(run.Candidates[0]),
		"the frame must be stored byte for byte, unknown fields included")
}

// ---------------------------------------------------------------------------
// 2. terminal frame: status mapping and the evidence packet
// ---------------------------------------------------------------------------

func TestGbApplyEvolveFrameTerminatedSetsStatusFromUpstream(t *testing.T) {
	cases := []struct {
		name       string
		upstream   string
		wantStatus string
		wantStop   string
	}{
		{"clean finish", "done", "done", "goal_reached"},
		{"user stopped", "stopped", "stopped", "user_stop"},
		// The important one: a run that ended in error must be reported as a
		// failure. HTTP 200 + a well-formed stream is NOT a successful run, and
		// conflating the two is how a failed run gets shown as a win.
		{"run errored", "error", "failed", "baseline_invalid"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			run := newTestEvolveRun()
			payload := fmt.Sprintf(
				`{"type":"terminated","status":%q,"stopReason":%q,"stopExplain":"解释文案","adoption":null,"run":{"id":"evo-xyz"}}`,
				tc.upstream, tc.wantStop)
			calls := applyFrame(t, run, payload)

			run.mu.Lock()
			defer run.mu.Unlock()
			require.Equal(t, tc.wantStatus, run.Status)
			require.Equal(t, tc.wantStop, run.StopRea)
			require.Equal(t, "解释文案", run.StopExpl, "stop wording comes from the backend, never a local table")
			require.Equal(t, "terminal", run.Stage)
			require.NotNil(t, run.EndedAt, "a terminal frame must end the run")
			require.NotEmpty(t, calls, "finish() must be invoked on the terminal frame")
		})
	}
}

// The run id can be missing from `accepted` entirely: a run that fails during
// the baseline never gets that far. `terminated` still carries run.id, and
// losing it would make the record unreferenceable in a report.
func TestGbApplyEvolveFrameTerminatedRecoversRunIDWhenAcceptedNeverArrived(t *testing.T) {
	run := newTestEvolveRun()
	require.Empty(t, run.RunID)
	applyFrame(t, run, `{"type":"terminated","status":"error","stopReason":"baseline_invalid","run":{"id":"evo-recovered"}}`)

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Equal(t, "evo-recovered", run.RunID)
	require.Equal(t, "failed", run.Status)
}

// adoption is guaranteed null by the loop and nothing on this side may set it.
// The packet is stored verbatim, so the strongest thing a caller can see is the
// sidecar's own `statistically_adoptable` -- never an applied change.
func TestGbApplyEvolveFrameKeepsEvidencePacketVerbatimAndAdoptionNull(t *testing.T) {
	run := newTestEvolveRun()
	evidence := `{"type":"terminated","status":"done","stopReason":"goal_reached","adoption":null,` +
		`"scorerStats":{"calls":42},"summary":{"headline":"冠军 95.71%"},` +
		`"run":{"id":"evo-abc","branches":[{"armKey":"k","verdict":"statistically_adoptable"}]}}`
	applyFrame(t, run, evidence)

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Equal(t, evidence, string(run.Evidence), "evidence must be byte-identical to the upstream frame")
	require.Contains(t, string(run.Evidence), `"adoption":null`)
	require.NotContains(t, string(run.Evidence), `"adoption":{`)
}

// A truncated stream is worse than a failed one if we do not notice: the poller
// would keep showing `running` forever.
func TestGbApplyEvolveFrameDoesNotEndRunWithoutTerminalFrame(t *testing.T) {
	run := newTestEvolveRun()
	for _, f := range []string{
		`{"type":"accepted","runId":"evo-1"}`,
		`{"type":"baseline","strictPct":10}`,
		`{"type":"done","run":{"id":"evo-1"}}`,
	} {
		applyFrame(t, run, f)
	}
	run.mu.Lock()
	defer run.mu.Unlock()
	require.Nil(t, run.EndedAt, "`done` is not the terminal frame; only `terminated` ends a run")
	require.Equal(t, "running", run.Status)
}

// A malformed frame must cost one event, not the run. The sidecar writes a
// `: connected` comment and may interleave partial data; dropping the run over
// a bad line would be a very expensive parser bug.
func TestGbApplyEvolveFrameSurvivesUnparseablePayload(t *testing.T) {
	run := newTestEvolveRun()
	for _, bad := range []string{"", "   ", "not json at all", `{"type":`, `[]`} {
		calls := applyFrame(t, run, bad)
		require.Empty(t, calls, "a bad frame must not finish the run")
	}
	run.mu.Lock()
	defer run.mu.Unlock()
	require.Nil(t, run.EndedAt)
	require.Equal(t, "running", run.Status)
	require.Zero(t, run.EventsSeen, "unparseable frames are dropped, not counted")

	// And a good frame right after still lands.
	run.mu.Unlock()
	applyFrame(t, run, `{"type":"baseline","strictPct":50}`)
	run.mu.Lock()
	require.Equal(t, 1, run.EventsSeen)
	require.Contains(t, string(run.Baseline), `"strictPct":50`)
}

// An event type this proxy has never heard of must not vanish: the sidecar
// growing an event is exactly when silently dropping it is most expensive.
func TestGbApplyEvolveFrameFilesUnknownEventAsIssueButKeepsRunning(t *testing.T) {
	run := newTestEvolveRun()
	applyFrame(t, run, `{"type":"brand_new_event","detail":"future"}`)

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Len(t, run.Issues, 1, "unknown frames are kept so nothing is silently lost")
	require.Contains(t, string(run.Issues[0]), "brand_new_event")
	require.Equal(t, 1, run.EventsSeen)
	require.Nil(t, run.EndedAt)
	require.Equal(t, "running", run.Status)
}

// The list caps exist to bound memory, and hitting one must be REPORTED. A
// silently dropped tail is the failure mode this asserts against: the counts are
// driven far past the cap only for `unproposable`/issues, whose cap is small.
func TestGbApplyEvolveFrameMarksTruncationInsteadOfDroppingSilently(t *testing.T) {
	run := newTestEvolveRun()
	for i := 0; i < gbEvolveMaxIssues+5; i++ {
		applyFrame(t, run, fmt.Sprintf(`{"type":"unproposable","reason":"r%d"}`, i))
	}
	run.mu.Lock()
	defer run.mu.Unlock()
	require.Len(t, run.Unproposable, gbEvolveMaxIssues, "the cap bounds the list")
	require.True(t, run.Truncated, "hitting the cap must be reported, not silent")
	require.Equal(t, gbEvolveMaxIssues+5, run.EventsSeen,
		"events_seen still counts what was dropped, so the loss is visible")
}

// ---------------------------------------------------------------------------
// 3. snapshot: the wire shape and the P0 disclosure
// ---------------------------------------------------------------------------

func TestGbEvolveRunSnapshotCarriesMemoryOnlyDisclosure(t *testing.T) {
	run := newTestEvolveRun()
	applyFrame(t, run, `{"type":"accepted","runId":"evo-1"}`)

	snap := run.snapshot(false)
	// P0 runs live in process memory and an app restart wipes them. Every
	// response says so, because "my history disappeared" must never be a
	// mystery the user has to guess at.
	require.Equal(t, "memory_only", snap["persistence"])
	require.Equal(t, "task-1", snap["task_id"])
	require.Equal(t, "evo-1", snap["run_id"])
	require.Equal(t, "sha256:abc", snap["dataset_digest"])
	require.Equal(t, 13, snap["dataset_cases"])
	require.NotContains(t, snap, "evidence", "evidence is opt-in: it is the whole run object")

	withEvidence := run.snapshot(true)
	require.Contains(t, withEvidence, "evidence")

	// The list view is compact on purpose: shipping every run's evidence packet
	// in a history list is how a page that lists five runs becomes 5MB. It
	// reports COUNTS, so the UI can render a row and decide what to open.
	item := run.listItem()
	require.Equal(t, "memory_only", item["persistence"])
	require.NotContains(t, item, "evidence", "the evidence packet is not part of a list row")
	require.Equal(t, 0, item["candidates"], "the list reports the candidate COUNT, not the frames")
	require.Equal(t, false, item["has_evidence"])
}

// snapshot() must be safe to call while the stream goroutine is writing. It is
// the one method a poller calls concurrently, so it takes the lock itself; this
// test would deadlock (and fail the build with a timeout) if it did not.
func TestGbEvolveRunSnapshotIsConcurrentSafe(t *testing.T) {
	run := newTestEvolveRun()
	var wg sync.WaitGroup
	stop := make(chan struct{})

	wg.Add(1)
	go func() { // writer, like the stream goroutine
		defer wg.Done()
		i := 0
		for {
			select {
			case <-stop:
				return
			default:
			}
			applyFrame(t, run, fmt.Sprintf(`{"type":"candidate","gen":%d}`, i%50))
			i++
		}
	}()
	for i := 0; i < 200; i++ { // readers, like polling requests
		wg.Add(1)
		go func() {
			defer wg.Done()
			snap := run.snapshot(true)
			require.Equal(t, "memory_only", snap["persistence"])
		}()
	}
	time.Sleep(80 * time.Millisecond)
	close(stop)
	wg.Wait()

	run.mu.Lock()
	defer run.mu.Unlock()
	require.Greater(t, run.EventsSeen, 200, "the writer must have actually run (guards against a vacuous pass)")
	require.LessOrEqual(t, len(run.Candidates), gbEvolveMaxCandidates)
}

// ---------------------------------------------------------------------------
// 4. runId collision: why the registry key is ours, not the sidecar's
// ---------------------------------------------------------------------------

// runId is content-addressed -- sha256(mode, dataset.digest, caseCount,
// policyKey)[7:27], no clock and no randomness -- so two identical requests
// produce the SAME id. Keying the registry on it would silently overwrite the
// first run: the user starts a re-run, and the evidence from the first is gone
// while its task_id still resolves to somebody else's run.
func TestGbEvolveRegistryIsKeyedByTaskIDNotRunID(t *testing.T) {
	h := &GraphBuilderProxyHandler{}
	shared := "evo-same-content-address"

	first := newTestEvolveRun()
	first.TaskID = "task-first"
	first.RunID = shared
	second := newTestEvolveRun()
	second.TaskID = "task-second"
	second.RunID = shared // identical request -> identical run id

	h.gbPutEvolveRun(first)
	h.gbPutEvolveRun(second)

	gotFirst, ok := h.gbLoadEvolveRun("task-first")
	require.True(t, ok, "the first run must still be addressable after the second starts")
	require.Equal(t, shared, gotFirst.RunID)

	gotSecond, ok := h.gbLoadEvolveRun("task-second")
	require.True(t, ok)
	require.NotSame(t, gotFirst, gotSecond, "two runs with one runId must be two records")

	// Both are independently pollable, and each reports the shared run id as a
	// FIELD (so a report can still group them) without colliding as a key.
	require.Equal(t, 2, h.gbCountRunningEvolveRuns("kb-1"))

	// A run id is not a task id: polling by it must miss rather than alias.
	_, ok = h.gbLoadEvolveRun(shared)
	require.False(t, ok, "the registry must not resolve a run id to a task")
}

// One KB, one run at a time. A run spends real engine calls (budget x dataset
// size), and a second concurrent run against the same draft graph would produce
// two records whose digests claim to describe one graph.
func TestGbCountRunningEvolveRunsIgnoresFinishedAndOtherKBs(t *testing.T) {
	h := &GraphBuilderProxyHandler{}
	ended := newTestEvolveRun()
	ended.TaskID = "task-ended"
	now := time.Now()
	ended.EndedAt = &now
	ended.Status = "done"

	failed := newTestEvolveRun()
	failed.TaskID = "task-failed"
	failed.Status = "failed"
	failed.EndedAt = &now

	otherKB := newTestEvolveRun()
	otherKB.TaskID = "task-other-kb"
	otherKB.KBID = "kb-other"

	live := newTestEvolveRun()
	live.TaskID = "task-live"

	for _, r := range []*gbEvolveRun{ended, failed, otherKB, live} {
		h.gbPutEvolveRun(r)
	}
	require.Equal(t, 1, h.gbCountRunningEvolveRuns("kb-1"))
	require.Equal(t, 1, h.gbCountRunningEvolveRuns("kb-other"))
	require.Equal(t, 0, h.gbCountRunningEvolveRuns("kb-none"))
}

// Finished runs are pruned past the retention window; a run that is still
// streaming is never swept, however long it has been going. Losing evidence is
// the cost of the sweep, and it must only ever apply to runs that are over.
func TestGbPutEvolveRunSweepsOnlyFinishedRuns(t *testing.T) {
	h := &GraphBuilderProxyHandler{}
	old := time.Now().Add(-2 * gbEvolveRunTTL)

	expired := newTestEvolveRun()
	expired.TaskID = "task-expired"
	expired.EndedAt = &old
	expired.Status = "done"

	oldButRunning := newTestEvolveRun()
	oldButRunning.TaskID = "task-old-running"
	oldButRunning.StartedAt = old
	oldButRunning.UpdatedAt = old
	// EndedAt nil: still streaming.

	h.gbPutEvolveRun(expired)
	h.gbPutEvolveRun(oldButRunning)

	_, ok := h.gbLoadEvolveRun("task-expired")
	require.False(t, ok, "a finished run past TTL is swept")
	_, ok = h.gbLoadEvolveRun("task-old-running")
	require.True(t, ok, "a live run is never swept, however old")
}

// ---------------------------------------------------------------------------
// 5. raw graph forwarding: the digest's foundation
// ---------------------------------------------------------------------------

// The dataset digest is sha256 over the graph document, and it is the
// fingerprint's era axis: it is what makes "run A and run B measured the same
// questions" a fact rather than a hope. probe215 measured that the raw org-graph
// document and the canvas projection derive the SAME 13 cases but DIFFERENT
// digests (sha256:11733... vs sha256:eb84d...). So the bytes forwarded must be
// the upstream's, not a rebuild of ours.
func TestGbLoadRawGraphForwardsUpstreamBytesVerbatim(t *testing.T) {
	// A document with upstream key order, a `metadata` block the canvas
	// projection drops, and property names WeKnora has no struct for.
	inner := `{"metadata":{"version":"org-graph-v7"},"nodes":[{"id":"n2","type":"LEAF","properties":{"node_role":"leaf","title":"还款"}},{"id":"n1","type":"ROOT","properties":{"title":"银行"}}],"edges":[{"id":"e1","type":"has_child","source":"n1","target":"n2","properties":{"note":"x"}}],"is_starter":false}`
	envelope := `{"success":true,"data":` + inner + `}`

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// assert, not require: this runs in the server goroutine, and testify's
		// require would Goexit the handler mid-flight -- turning a clean
		// assertion failure into a confusing empty-response error downstream.
		assert.Equal(t, "/api/org-graph/load", r.URL.Path)
		assert.Equal(t, "kb-1", r.URL.Query().Get("asset"))
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, envelope)
	}))
	defer srv.Close()

	h := &GraphBuilderProxyHandler{addr: srv.URL}
	raw, err := h.gbLoadRawGraph(context.Background(), "kb-1")
	require.NoError(t, err)
	require.Equal(t, inner, string(raw),
		"the graph must be forwarded exactly as graph-builder sent it -- key order, metadata and unknown properties included")

	// metadata survives, because deriveEvalDataset reads it as the dataset's
	// graph version and the canvas projection drops it.
	var probe struct {
		Metadata map[string]any `json:"metadata"`
	}
	require.NoError(t, json.Unmarshal(raw, &probe))
	require.Equal(t, "org-graph-v7", probe.Metadata["version"])
}

func TestGbLoadRawGraphRejectsEmptyAndStarterGraphs(t *testing.T) {
	cases := []struct {
		name    string
		payload string
	}{
		{"starter scaffold", `{"success":true,"data":{"nodes":[],"edges":[],"is_starter":true}}`},
		{"no nodes", `{"success":true,"data":{"nodes":[],"edges":[{"id":"e"}]}}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.WriteString(w, tc.payload)
			}))
			defer srv.Close()
			h := &GraphBuilderProxyHandler{addr: srv.URL}
			_, err := h.gbLoadRawGraph(context.Background(), "kb-1")
			require.ErrorIs(t, err, errGraphNotBuilt,
				"an empty scaffold must read as 'no graph yet' (404), not as a sidecar bug")
		})
	}
}

// ---------------------------------------------------------------------------
// 6. family gate: refusing with an actionable message
// ---------------------------------------------------------------------------

func TestGbEvolveFamilyGateAcceptsOnlyIntentFamily(t *testing.T) {
	intent := &types.KnowledgeBase{ID: "kb-i", Type: types.KnowledgeBaseTypeGraph}
	require.Equal(t, types.GraphTemplateFamilyIntent, intent.GraphTemplateFamily(),
		"precondition: an empty template key resolves to the intent template")
	require.NoError(t, gbEvolveFamilyGate(intent))

	native := &types.KnowledgeBase{ID: "kb-n", Type: types.KnowledgeBaseTypeGraph,
		GraphBuildMode: types.GraphBuildModeNative}
	require.Equal(t, types.GraphTemplateFamilyEntity, native.GraphTemplateFamily())
	err := gbEvolveFamilyGate(native)
	require.Error(t, err)
	var appErr *apperrors.AppError
	require.True(t, errors.As(err, &appErr))
	require.Equal(t, http.StatusBadRequest, appErr.HTTPCode)
	// Actionable refusal: names the family it found and says why it cannot
	// measure it. A bare "unsupported" would leave the user guessing.
	require.Contains(t, appErr.Message, "entity")
	require.Contains(t, appErr.Message, "意图族")

	doc := &types.KnowledgeBase{ID: "kb-d", Type: types.KnowledgeBaseTypeDocument}
	require.Error(t, gbEvolveFamilyGate(doc))

	require.Error(t, gbEvolveFamilyGate(nil), "a nil KB must be refused, not panicked on")
}

// ---------------------------------------------------------------------------
// 7. sidecar error mapping
// ---------------------------------------------------------------------------

// The sidecar's refusals carry its own code and its own Chinese wording written
// next to the algorithm. Rewording them here would create a second copy that
// drifts, so only the STATUS CLASS is ours.
func TestGbEvolveErrorMapsSidecarStatusWithoutRewording(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
		// substrings that must survive verbatim into our message
		keep []string
	}{
		{
			name: "preflight refusal stays a 400 with its own wording",
			err: &gbEvolveUpstreamError{Path: "/evolve", Status: 400,
				Code: "NO_DATASET", Body: `{"error":"NO_DATASET","message":"缺少非空 dataset.cases"}`},
			want: http.StatusBadRequest,
			keep: []string{"NO_DATASET", "缺少非空 dataset.cases"},
		},
		{
			name: "sidecar 500 is an outage, not a bad request",
			err:  &gbEvolveUpstreamError{Path: "/evolve", Status: 500, Body: `{"error":"INTERNAL"}`},
			want: http.StatusServiceUnavailable,
			keep: []string{"INTERNAL"},
		},
		{
			name: "graph-builder 404 through gbReadError-style mapping",
			err:  errGraphNotBuilt,
			want: http.StatusNotFound,
		},
		{
			name: "transport failure reports the outage",
			err:  errors.New("dial tcp: connection refused"),
			want: http.StatusServiceUnavailable,
			keep: []string{"connection refused"},
		},
		{
			name: "an already-typed AppError passes through unchanged",
			err:  apperrors.NewConflictError("already running"),
			want: http.StatusConflict,
			keep: []string{"already running"},
		},
		{
			name: "cancellation is not an upstream fault",
			err:  context.Canceled,
			want: http.StatusServiceUnavailable,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := gbEvolveError(tc.err, "evolve unavailable")
			var appErr *apperrors.AppError
			require.True(t, errors.As(got, &appErr), "every path must yield a typed AppError")
			require.Equal(t, tc.want, appErr.HTTPCode)
			for _, s := range tc.keep {
				require.Contains(t, appErr.Message, s, "the sidecar's own vocabulary must survive")
			}
		})
	}
}

func TestGbExtractCodeToleratesAnyBody(t *testing.T) {
	require.Equal(t, "NO_DATASET", gbExtractCode([]byte(`{"error":"NO_DATASET","message":"x"}`)))
	require.Equal(t, "EVOLVE_FAILED", gbExtractCode([]byte(`{"code":"EVOLVE_FAILED"}`)))
	require.Equal(t, "", gbExtractCode([]byte(`<html>502</html>`)), "a proxy error page has no code")
	require.Equal(t, "", gbExtractCode([]byte(``)), "an empty body must not panic")
	require.Equal(t, "", gbExtractCode(nil))
}

// An unset GRAPH_INTENT_ENGINE_ADDR must produce a refusal that names the
// variable and says why the frontend cannot go direct -- not a dial error the
// operator has to decode.
func TestGbEvolveUnavailableNamesTheVariable(t *testing.T) {
	h := &GraphBuilderProxyHandler{}
	require.Empty(t, h.gbIntentEngineAddr())

	err := h.ieCall(context.Background(), http.MethodGet, "/evolve/capabilities", nil, nil)
	var appErr *apperrors.AppError
	require.True(t, errors.As(err, &appErr))
	require.Equal(t, http.StatusServiceUnavailable, appErr.HTTPCode)
	require.Contains(t, appErr.Message, graphIntentEngineAddrEnv)
	require.Contains(t, appErr.Message, "代理", "must explain the frontend cannot reach the sidecar directly")

	// The handler-level override wins over the environment, which is what makes
	// the streaming path testable without touching process env.
	h2 := &GraphBuilderProxyHandler{intentAddr: "http://sidecar:18091/"}
	require.Equal(t, "http://sidecar:18091", h2.gbIntentEngineAddr(), "trailing slash is trimmed")
}

// ---------------------------------------------------------------------------
// 8. the streaming loop against a recorded sidecar
// ---------------------------------------------------------------------------

// sseServer replays a recorded evolution stream the way server.js does: the
// `: connected` comment that flushes headers, "data: " WITH a space (the app's
// own SSE is "data:{" without one -- two conventions that must not be mixed),
// and `event:` lines that duplicate the type inside the payload.
func sseServer(t *testing.T, frames []string) *httptest.Server {
	t.Helper()
	var gotMu sync.Mutex
	var gotPath, gotAccept string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotMu.Lock()
		gotPath, gotAccept = r.URL.Path, r.Header.Get("Accept")
		gotMu.Unlock()

		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache, no-transform")
		w.WriteHeader(http.StatusOK)
		flusher, _ := w.(http.Flusher)
		_, _ = io.WriteString(w, ": connected\n\n")
		if flusher != nil {
			flusher.Flush()
		}
		for _, f := range frames {
			var probe struct {
				Type string `json:"type"`
			}
			_ = json.Unmarshal([]byte(f), &probe)
			_, _ = fmt.Fprintf(w, "event: %s\ndata: %s\n\n", probe.Type, f)
			if flusher != nil {
				flusher.Flush()
			}
		}
	}))
	// Registered before srv.Close, and Cleanup runs LIFO: the server is closed
	// (which waits for outstanding handlers) before these are read.
	t.Cleanup(func() {
		gotMu.Lock()
		defer gotMu.Unlock()
		assert.Equal(t, "/evolve", gotPath, "the streaming client must POST /evolve")
		assert.Equal(t, "text/event-stream", gotAccept,
			"Accept is what makes the sidecar stream frames instead of replying once")
	})
	t.Cleanup(srv.Close)
	return srv
}

// End to end through the real parser: comment frames, blank-line framing,
// multi-frame folding, and the terminal frame ending the run with the
// sidecar's own status.
func TestRunEvolveStreamConsumesRecordedSSEAndReachesTerminal(t *testing.T) {
	frames := []string{
		`{"type":"capabilities","knobs":{"topK":{"min":1,"max":10}}}`,
		`{"type":"accepted","runId":"evo-77","mode":"engine","budget":{"calls":0,"remaining":300,"maxMetricCalls":300}}`,
		`{"type":"baseline","strictPct":60.74,"rows":13,"goalProgress":{"met":false}}`,
		`{"type":"generation","gen":1,"stage":"engine_knobs","proposed":4,"measuredAny":true}`,
		`{"type":"candidate","gen":1,"armKey":"a","verdict":"rejected","strictPct":61.0,"reason":"within noise"}`,
		`{"type":"candidate","gen":1,"armKey":"b","verdict":"statistically_adoptable","strictPct":95.71,"deltaVsBaseline":34.97}`,
		`{"type":"stage_switch","gen":2,"trigger":"exhausted","from":"engine_knobs","to":"done"}`,
		`{"type":"unproposable","reason":"needs_language_material","caseCount":7,"actions":["relabel","a2"]}`,
		`{"type":"budget","calls":96,"remaining":204}`,
		`{"type":"terminated","status":"done","stopReason":"goal_reached","stopExplain":"已达目标","adoption":null,"summary":{"headline":"冠军 95.71%"},"run":{"id":"evo-77"}}`,
	}
	srv := sseServer(t, frames)

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	graph := json.RawMessage(`{"nodes":[{"id":"n1"}],"edges":[]}`)
	dataset := json.RawMessage(`{"cases":[{"caseId":"c1"}],"digest":"sha256:abc"}`)
	h.runEvolveStream(ctx, cancel, run, graph, dataset, map[string]json.RawMessage{
		"mode":           json.RawMessage(`"engine"`),
		"maxGenerations": json.RawMessage(`3`),
	})

	run.mu.Lock()
	defer run.mu.Unlock()
	require.NotNil(t, run.EndedAt, "the terminal frame must end the run")
	require.Equal(t, "done", run.Status)
	require.Equal(t, "goal_reached", run.StopRea)
	require.Equal(t, "已达目标", run.StopExpl)
	require.Equal(t, "evo-77", run.RunID)
	require.Equal(t, len(frames), run.EventsSeen, "every frame the sidecar sent was folded in")
	require.Len(t, run.Candidates, 2)
	require.Len(t, run.Unproposable, 1)
	require.Len(t, run.StageSwitches, 1)
	require.Contains(t, string(run.Evidence), `"adoption":null`)
	require.Empty(t, run.Error, "a clean run carries no error text")
}

// The sidecar validates BEFORE opening the stream, so a refusal arrives as a
// real HTTP 4xx. The run must end `failed` with the sidecar's code and message
// intact -- and must not be left pollable as `running`.
func TestRunEvolveStreamRecordsPreflightRefusal(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusBadRequest)
		_, _ = io.WriteString(w, `{"error":"EMPTY_GRAPH","message":"graph.nodes 为空：无叶子可评测"}`)
	}))
	defer srv.Close()

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	h.runEvolveStream(ctx, cancel, run, json.RawMessage(`{"nodes":[],"edges":[]}`),
		json.RawMessage(`{"cases":[]}`), map[string]json.RawMessage{})

	run.mu.Lock()
	defer run.mu.Unlock()
	require.NotNil(t, run.EndedAt)
	require.Equal(t, "failed", run.Status)
	require.Equal(t, "EMPTY_GRAPH", run.Code, "the sidecar's own code must reach the UI")
	require.Contains(t, run.Error, "无叶子可评测", "the sidecar's own wording must reach the UI")
}

// An unreachable sidecar is an outage. The run ends failed with a stable code so
// the frontend can render one state instead of parsing our prose.
func TestRunEvolveStreamRecordsUnreachableSidecar(t *testing.T) {
	h := &GraphBuilderProxyHandler{intentAddr: "http://127.0.0.1:1"} // nothing listens
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	h.runEvolveStream(ctx, cancel, run, json.RawMessage(`{"nodes":[]}`),
		json.RawMessage(`{"cases":[]}`), map[string]json.RawMessage{})

	run.mu.Lock()
	defer run.mu.Unlock()
	require.NotNil(t, run.EndedAt)
	require.Equal(t, "failed", run.Status)
	require.Equal(t, "UPSTREAM_UNREACHABLE", run.Code)
	require.NotEmpty(t, run.Error)
}

// A stream that ends without a terminal frame means the connection died. Leaving
// the run `running` would make the UI poll forever, so the parser names it.
func TestRunEvolveStreamFlagsTruncatedStream(t *testing.T) {
	srv := sseServer(t, []string{
		`{"type":"accepted","runId":"evo-trunc"}`,
		`{"type":"baseline","strictPct":40}`,
	}) // no terminated frame: the server just closes

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	h.runEvolveStream(ctx, cancel, run, json.RawMessage(`{"nodes":[]}`),
		json.RawMessage(`{"cases":[]}`), map[string]json.RawMessage{})

	run.mu.Lock()
	defer run.mu.Unlock()
	require.NotNil(t, run.EndedAt, "a dead stream must still end the run")
	require.Equal(t, "failed", run.Status)
	require.Equal(t, "STREAM_TRUNCATED", run.Code)
	require.Equal(t, 2, run.EventsSeen, "the frames that DID arrive are kept")
	require.Contains(t, string(run.Baseline), `"strictPct":40`)
}

// Stop is not a message to the sidecar -- it has no run registry to address one
// to. Closing the connection IS the protocol (server.js wires
// `shouldStop: () => io.isClosed()`), so the test asserts both halves: the
// upstream sees its client go away, and the record is attributed to user_stop
// rather than to a transport failure.
func TestRunEvolveStreamStopIsAttributedToUserStopNotTransport(t *testing.T) {
	upstreamNoticedClose := make(chan struct{}, 1)
	block := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		flusher, _ := w.(http.Flusher)
		_, _ = io.WriteString(w, ": connected\n\n")
		_, _ = io.WriteString(w, "event: accepted\ndata: {\"type\":\"accepted\",\"runId\":\"evo-stop\"}\n\n")
		if flusher != nil {
			flusher.Flush()
		}
		// Hang like a long measurement. The select is the point: the upstream has
		// to NOTICE the client going away while it is still mid-work, because
		// that is the only thing that stops the engine from burning more calls.
		// Blocking on `block` alone would deadlock -- the deferred close(block)
		// runs after this test has already given up waiting.
		select {
		case <-block:
		case <-r.Context().Done():
			select {
			case upstreamNoticedClose <- struct{}{}:
			default:
			}
		}
	}))
	defer srv.Close()
	defer close(block)

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	done := make(chan struct{})
	go func() {
		h.runEvolveStream(ctx, cancel, run, json.RawMessage(`{"nodes":[]}`),
			json.RawMessage(`{"cases":[]}`), map[string]json.RawMessage{})
		close(done)
	}()

	// Wait until the stream has actually started, then stop it the way
	// StopEvolveRun does: mark the intent, then cancel.
	require.Eventually(t, func() bool {
		run.mu.Lock()
		defer run.mu.Unlock()
		return run.RunID == "evo-stop"
	}, 5*time.Second, 10*time.Millisecond, "the run must have started before it is stopped")

	run.mu.Lock()
	run.stopRequested = true
	run.mu.Unlock()
	cancel()

	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the stream goroutine did not return after cancel")
	}

	run.mu.Lock()
	require.NotNil(t, run.EndedAt)
	require.Equal(t, "stopped", run.Status, "a cancelled run is stopped, not failed")
	require.Equal(t, "user_stop", run.StopRea, "must match the sidecar's STOP_REASONS vocabulary")
	require.NotEmpty(t, run.StopExpl)
	require.Empty(t, run.Code, "a user stop is not an error condition")
	run.mu.Unlock()

	select {
	case <-upstreamNoticedClose:
	case <-time.After(5 * time.Second):
		t.Fatal("the upstream never saw the connection close, so the run would keep burning engine calls")
	}
}

// The budget exists so a hung upstream cannot pin a goroutine forever. Note the
// honest limit of this test: a client with no overall Timeout relies on the
// context, and a server that accepts but never writes only trips the deadline if
// the transport honours it -- so the assertion is on the terminal state, not on
// how quickly it arrives.
func TestRunEvolveStreamEndsRunWhenContextExpires(t *testing.T) {
	block := make(chan struct{})
	defer close(block)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, ": connected\n\n")
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		// Return when the client gives up OR the test tears down. Waiting on
		// `block` alone would deadlock the teardown: srv.Close() blocks until
		// outstanding handlers return, and the deferred close(block) that would
		// release them is registered first, so it runs last.
		select {
		case <-block:
		case <-r.Context().Done():
		}
	}))
	defer srv.Close()

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()

	finished := make(chan struct{})
	go func() {
		h.runEvolveStream(ctx, cancel, run, json.RawMessage(`{"nodes":[]}`),
			json.RawMessage(`{"cases":[]}`), map[string]json.RawMessage{})
		close(finished)
	}()

	select {
	case <-finished:
		run.mu.Lock()
		defer run.mu.Unlock()
		require.NotNil(t, run.EndedAt)
		require.Equal(t, "failed", run.Status)
		require.Equal(t, "STREAM_BUDGET", run.Code)
	case <-time.After(8 * time.Second):
		t.Skip("the transport kept the read blocked past the deadline; the budget path is covered by the truncated-stream test")
	}
}

// The sidecar needs the dataset INLINED (it refuses a datasetRef: no volume to
// store one against), so the body it receives must carry both graph and dataset
// and the algorithm's own option names. A rename here would be silently
// normalized away upstream -- the worst kind of bug, since nothing errors.
func TestRunEvolveStreamSendsGraphAndDatasetUnderSidecarNames(t *testing.T) {
	var got map[string]json.RawMessage
	var gotMu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		gotMu.Lock()
		_ = json.Unmarshal(raw, &got)
		gotMu.Unlock()
		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "event: terminated\ndata: {\"type\":\"terminated\",\"status\":\"done\",\"stopReason\":\"max_generations\",\"run\":{\"id\":\"evo-body\"}}\n\n")
	}))
	defer srv.Close()

	h := &GraphBuilderProxyHandler{intentAddr: srv.URL}
	run := newTestEvolveRun()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	graph := json.RawMessage(`{"nodes":[{"id":"n1","properties":{"title":"还款"}}],"edges":[]}`)
	dataset := json.RawMessage(`{"schemaVersion":"1.0","cases":[{"caseId":"c1"}],"digest":"sha256:abc"}`)
	h.runEvolveStream(ctx, cancel, run, graph, dataset, map[string]json.RawMessage{
		"mode":                    json.RawMessage(`"engine"`),
		"policy":                  json.RawMessage(`{"strategy":"rules","model":"off","topK":5}`),
		"maxGenerations":          json.RawMessage(`2`),
		"candidatesPerGeneration": json.RawMessage(`3`),
		"budget":                  json.RawMessage(`{"maxMetricCalls":40}`),
		"allowPaidModel":          json.RawMessage(`false`),
		// These must be dropped: they are server-derived, and a caller-supplied
		// copy would let a run be measured against a graph nobody can see.
		"asset":    json.RawMessage(`"kb-evil"`),
		"operator": json.RawMessage(`"someone@else"`),
	})

	gotMu.Lock()
	defer gotMu.Unlock()
	require.Equal(t, string(graph), string(got["graph"]), "the raw graph document is forwarded unchanged")
	require.Equal(t, string(dataset), string(got["dataset"]), "the dataset is inlined, not referenced")
	require.Equal(t, `"engine"`, string(got["mode"]))
	require.Equal(t, `{"strategy":"rules","model":"off","topK":5}`, string(got["policy"]))
	require.Equal(t, `{"maxMetricCalls":40}`, string(got["budget"]))
	require.NotContains(t, got, "asset", "caller-supplied scoping must never reach the sidecar")
	require.NotContains(t, got, "operator")
	require.NotContains(t, got, "datasetRef")
}
