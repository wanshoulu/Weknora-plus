package handler

// Graph-evolution orchestration (#212, P0-b).
//
// The evolution algorithm and its three HTTP endpoints live in the intent-engine
// sidecar (#209 scorer, #210 /evolve + /evolve/dataset + /evolve/capabilities).
// That sidecar is reachable only from inside the compose network
// (18091 -> 127.0.0.1 on the run host) and holds NO run registry: it has zero
// volume mounts, so a run record written there would vanish on redeploy while
// looking durable. Its POST /evolve is therefore request-scoped -- the SSE
// connection IS the run lifetime, and closing it stops the run cooperatively
// (server.js: `shouldStop: () => io.isClosed()`, stopReason `user_stop`).
//
// This file is the missing half: it keeps the run state WeKnora-side so the UI
// can poll after a page refresh, and it exposes the sidecar's domains through
// the same authenticated KB-scoped routes the rest of the graph-builder
// orchestration uses. Persistence is P0-cheap BY DESIGN and BY DISCLOSURE:
// an in-memory table that an app restart wipes. The frontend must say so
// ("本次运行记录仅存于服务内存，应用重启后丢失"). Postgres is P1-a.
//
// TWO CONTRACTS THIS FILE MUST NOT BREAK (both measured, probe215/probe215b):
//
//  1. The graph handed to the sidecar must be graph-builder's RAW
//     /api/org-graph/load document, NOT the canvas projection returned by
//     gbLoadCanvasGraph. Both derive the SAME question set (13 cases on the
//     live 223-graph), but the dataset `digest` DIFFERS (sha256:11733... vs
//     sha256:eb84d...). That digest is the fingerprint era axis: it is what
//     binds "these questions" to "this graph version", so a caller that
//     derives it one way and compares against a run that derived it the other
//     way is comparing across an invisible break. The canvas projection also
//     drops `metadata`, which deriveEvalDataset reads as the dataset version.
//  2. The graph is forwarded as json.RawMessage, byte for byte. The digest is
//     stable under key reordering and under a JSON round-trip (measured), so
//     this is not strictly required -- but re-encoding through a Go map buys
//     nothing and would silently make the digest depend on our own struct
//     tags the day someone adds a field.
//
// What this file deliberately does NOT do:
//   - No adoption, no write path. The sidecar guarantees run.adoption == nil
//     and the strongest verdict reachable is `statistically_adoptable`. Nothing
//     here may invent an apply action; the write-path gates (schema check,
//     reproducibility, production review) are P1-b and must land before any
//     "write as draft" button (P1-c).
//   - No thresholds, no domains, no verdict wording. Knob ranges, the 8 graph
//     actions, the 2 proposable ops and the stop-reason wording are proxied
//     verbatim from GET /evolve/capabilities. A second copy here is a second
//     source of truth waiting to drift -- the same failure #205 hit when the
//     proposer matched lowercase literals against mixed-case human labels.
//   - No run-id as the table key. runId is content-addressed
//     (evo-sha256(mode, dataset.digest, caseCount, policyKey)[7:27]): two
//     identical requests produce the SAME runId, so keying the registry on it
//     would silently overwrite the first run. The key is our own taskId.

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

const (
	// graphIntentEngineAddrEnv is the sidecar base URL, e.g.
	// "http://intent-engine:18091". The same variable the GRAPH_INTENT pipeline
	// stage and the search_graph_intent agent tool read, so the evolution
	// endpoints are inert exactly when intent recognition already is.
	graphIntentEngineAddrEnv = "GRAPH_INTENT_ENGINE_ADDR"

	// gbEvolveRunTTL bounds how long a FINISHED run stays queryable. Longer
	// than gbBuildTaskTTL (30m) on purpose: an evolution run takes minutes and
	// its output is evidence the user reads, exports and discusses -- pruning it
	// half an hour after `done` would delete the thing they came for. It is
	// still bounded, because this table is memory and a leaked run is a leak.
	gbEvolveRunTTL = 6 * time.Hour

	// gbEvolveStreamBudget caps one run. The sidecar's own budget
	// (maxMetricCalls, default 300) is the real limiter; this only stops a hung
	// upstream connection from pinning a goroutine forever. 2h covers the
	// measured worst case (hybrid strategy, ~1s per embedding call, 300 votes x
	// a large dataset) with a wide margin.
	gbEvolveStreamBudget = 2 * time.Hour

	// gbEvolveMaxFrameBytes bounds one SSE frame. The terminal `terminated`
	// frame carries the COMPLETE run object (branches, per-branch evidence,
	// coverage, fingerprint) -- that is the P0 evidence packet, and on a large
	// graph it is hundreds of kilobytes. bufio.Scanner's 64KB default would cut
	// it off mid-frame and lose the run's whole conclusion.
	gbEvolveMaxFrameBytes = 16 << 20

	// gbEvolveMaxBody bounds the request body of the non-streaming sidecar
	// calls. /evolve/dataset with includeCases returns the full case list, so
	// this is generous; it exists to bound memory, not to police the caller.
	gbEvolveMaxBody = 32 << 20

	// Collection caps. Each one is a memory bound on a list the sidecar appends
	// to. All are far above the defaults (4 candidates x 6 generations = 24),
	// so hitting one means the caller asked for an extreme run -- and the
	// `truncated` flags below say so instead of silently dropping the tail.
	gbEvolveMaxCandidates  = 4000
	gbEvolveMaxGenerations = 1000
	gbEvolveMaxIssues      = 200

	// gbEvolveConcurrentPerKB is how many runs one KB may have going at once.
	// One: a run spends real engine calls (budget x dataset size), the UI has a
	// single start button, and a second run against the same draft graph would
	// only confuse the evidence. Refusing loudly beats silently queueing.
	gbEvolveConcurrentPerKB = 1
)

// gbEvolveTaskIDPattern constrains the task id in a poll path. Same shape as
// gbTaskIDPattern: our own uuids, plus the sidecar's evo-<hex> run ids, which a
// caller may reasonably try to poll by.
var gbEvolveTaskIDPattern = gbTaskIDPattern

// ---------------------------------------------------------------------------
// run state
// ---------------------------------------------------------------------------

// gbEvolveRun is one evolution run as WeKnora knows it. The sidecar is the
// authority on the RUN (its `terminated` frame carries the complete object and
// is stored verbatim in Evidence); this struct is the authority on the
// CONNECTION (is it alive, can it be cancelled, what did the frames say so
// far).
//
// Every field read by a poller is written under mu, because the producing
// goroutine and any number of polling requests touch it concurrently. That is
// also why this struct carries NO json tags: it must never be marshalled
// directly (that would read every field without the lock). The wire shape is
// built by snapshot() / listItem(), which hold mu.
type gbEvolveRun struct {
	mu sync.Mutex

	// TaskID is the registry key and the only id a caller needs. RunID is the
	// sidecar's content-addressed run id -- reported, never used as a key
	// (identical requests produce identical run ids, so it would overwrite).
	TaskID   string
	RunID    string
	KBID     string
	Asset    string
	Mode     string
	Status   string // deriving | running | done | stopped | failed
	Stage    string // deriving | streaming | terminal
	Message  string
	Error    string
	Code     string
	StopRea  string
	StopExpl string

	// Run parameters, echoed so a poll response is self-describing: the UI can
	// show "what did I ask for" after a refresh without keeping its own copy.
	AllowPaidModel bool
	Options        gbEvolveEchoOpts

	// Dataset identity. Digest binds the question set to the graph version.
	DatasetDigest   string
	DatasetCases    int
	DatasetByCat    map[string]int
	DatasetBySubcat map[string]int
	DatasetSummary  any

	// Live readings, each overwritten by the newest frame of its kind.
	Baseline json.RawMessage
	Budget   json.RawMessage
	Accepted json.RawMessage

	// Append-only progress. Bounded by the caps above; the flag says when a
	// bound was hit rather than letting the tail vanish silently.
	Generations   []json.RawMessage
	Candidates    []json.RawMessage
	StageSwitches []json.RawMessage
	Unproposable  []json.RawMessage
	Issues        []json.RawMessage
	Truncated     bool
	EventsSeen    int
	LastEventType string

	// Evidence is the sidecar's terminal frame verbatim: status, stopReason,
	// stopExplain, adoption (always null), scorerStats, summary and the complete
	// run. This is what the UI exports as the P0 evidence packet, and storing it
	// unparsed means WeKnora cannot reshape a verdict it does not own.
	Evidence json.RawMessage

	StartedAt time.Time
	UpdatedAt time.Time
	EndedAt   *time.Time

	// cancel stops the upstream SSE connection, which is the sidecar's stop
	// signal. Non-nil for the whole life of a running run.
	cancel context.CancelFunc
	// stopRequested distinguishes "we cancelled" from "the connection died", so
	// the goroutine can report user_stop instead of a transport failure.
	stopRequested bool
}

// gbEvolveEchoOpts is the subset of run options echoed back to the caller.
// Deliberately a copy rather than the raw request: the sidecar normalizes and
// clamps, and echoing what the caller SENT would report a value the run never
// used. The authoritative post-normalization values arrive in the `accepted`
// frame and in Evidence.
type gbEvolveEchoOpts struct {
	MaxGenerations   any `json:"maxGenerations,omitempty"`
	NoImproveRounds  any `json:"noImproveRounds,omitempty"`
	CandidatesPerGen any `json:"candidatesPerGeneration,omitempty"`
	HeldoutFraction  any `json:"heldoutFraction,omitempty"`
	MaxMetricCalls   any `json:"maxMetricCalls,omitempty"`
	Goal             any `json:"goal,omitempty"`
	Policy           any `json:"policy,omitempty"`
	ParentPolicy     any `json:"parentPolicy,omitempty"`
}

func (r *gbEvolveRun) touch() {
	r.UpdatedAt = time.Now()
}

// snapshot copies the run for a poll response. Evidence and the frame lists are
// reference-shared on purpose (they are append-only and never mutated in place),
// so a poll does not copy hundreds of kilobytes; the mutex only has to protect
// the slice headers and the scalar fields.
func (r *gbEvolveRun) snapshot(includeEvidence bool) gin.H {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := gin.H{
		"task_id":                r.TaskID,
		"run_id":                 r.RunID,
		"kb_id":                  r.KBID,
		"asset":                  r.Asset,
		"mode":                   r.Mode,
		"status":                 r.Status,
		"stage":                  r.Stage,
		"message":                r.Message,
		"error":                  r.Error,
		"code":                   r.Code,
		"stop_reason":            r.StopRea,
		"stop_explain":           r.StopExpl,
		"allow_paid_model":       r.AllowPaidModel,
		"options":                r.Options,
		"dataset_digest":         r.DatasetDigest,
		"dataset_cases":          r.DatasetCases,
		"dataset_by_category":    r.DatasetByCat,
		"dataset_by_subcategory": r.DatasetBySubcat,
		"dataset_summary":        r.DatasetSummary,
		"baseline":               r.Baseline,
		"budget":                 r.Budget,
		"accepted":               r.Accepted,
		"generations":            r.Generations,
		"candidates":             r.Candidates,
		"stage_switches":         r.StageSwitches,
		"unproposable":           r.Unproposable,
		"issues":                 r.Issues,
		"truncated":              r.Truncated,
		"events_seen":            r.EventsSeen,
		"last_event_type":        r.LastEventType,
		"started_at":             r.StartedAt,
		"updated_at":             r.UpdatedAt,
		"ended_at":               r.EndedAt,
		// P0 disclosure: this record lives in process memory only. The frontend
		// renders it next to the run header so "the history is gone" is never a
		// surprise after a deploy.
		"persistence": "memory_only",
	}
	if includeEvidence {
		out["evidence"] = r.Evidence
	}
	return out
}

// listItem is the compact form used by the history list: enough to render a row
// and decide what to open, without shipping every run's evidence packet.
func (r *gbEvolveRun) listItem() gin.H {
	r.mu.Lock()
	defer r.mu.Unlock()
	return gin.H{
		"task_id":          r.TaskID,
		"run_id":           r.RunID,
		"kb_id":            r.KBID,
		"mode":             r.Mode,
		"status":           r.Status,
		"stop_reason":      r.StopRea,
		"stop_explain":     r.StopExpl,
		"dataset_digest":   r.DatasetDigest,
		"dataset_cases":    r.DatasetCases,
		"candidates":       len(r.Candidates),
		"generations":      len(r.Generations),
		"allow_paid_model": r.AllowPaidModel,
		"has_evidence":     len(r.Evidence) > 0,
		"started_at":       r.StartedAt,
		"updated_at":       r.UpdatedAt,
		"ended_at":         r.EndedAt,
		"persistence":      "memory_only",
	}
}

// ---------------------------------------------------------------------------
// registry
// ---------------------------------------------------------------------------

func (h *GraphBuilderProxyHandler) gbPutEvolveRun(r *gbEvolveRun) {
	h.evolveRuns.Store(r.TaskID, r)
	// Lazy TTL sweep, same shape as gbPutBuildTask: prune finished runs past the
	// retention window. A run still streaming is never swept, however old.
	now := time.Now()
	h.evolveRuns.Range(func(key, value any) bool {
		old, ok := value.(*gbEvolveRun)
		if !ok {
			return true
		}
		old.mu.Lock()
		finished := old.EndedAt != nil
		stale := finished && now.Sub(*old.EndedAt) > gbEvolveRunTTL
		old.mu.Unlock()
		if stale {
			h.evolveRuns.Delete(key)
		}
		return true
	})
}

// gbReserveEvolveRun atomically enforces the per-KB concurrent-run cap and
// registers the run. The old separate count-then-put let two starts both see
// zero running runs and launch past the cap.
func (h *GraphBuilderProxyHandler) gbReserveEvolveRun(r *gbEvolveRun) (int, bool) {
	h.evolveMu.Lock()
	defer h.evolveMu.Unlock()
	if n := h.gbCountRunningEvolveRuns(r.KBID); n >= gbEvolveConcurrentPerKB {
		return n, false
	}
	h.gbPutEvolveRun(r)
	return 0, true
}

func (h *GraphBuilderProxyHandler) gbLoadEvolveRun(taskID string) (*gbEvolveRun, bool) {
	value, ok := h.evolveRuns.Load(taskID)
	if !ok {
		return nil, false
	}
	r, ok := value.(*gbEvolveRun)
	return r, ok
}

// gbCountRunningEvolveRuns counts the runs of one KB that are still going.
func (h *GraphBuilderProxyHandler) gbCountRunningEvolveRuns(kbId string) int {
	n := 0
	h.evolveRuns.Range(func(_, value any) bool {
		r, ok := value.(*gbEvolveRun)
		if !ok {
			return true
		}
		r.mu.Lock()
		live := r.EndedAt == nil && r.Status != "failed"
		same := r.KBID == kbId
		r.mu.Unlock()
		if live && same {
			n++
		}
		return true
	})
	return n
}

// NOTE on `interrupted`: the design doc lists "mark running rows interrupted at
// startup" as part of P0-b. That requirement belongs to plan A (Postgres), where
// rows survive the process and a restart genuinely orphans them. This table is
// born empty on every process start, so there is nothing to mark -- implementing
// it here would add a function no caller can ever reach. The frontend still
// shows the honest disclosure ("memory_only"), which is the part that matters.

// ---------------------------------------------------------------------------
// sidecar plumbing
// ---------------------------------------------------------------------------

// gbIntentEngineAddr resolves the sidecar base URL. Read per call rather than
// frozen in the constructor so a test can point it at an httptest server, and
// so the failure message can name the exact variable the operator has to set.
func (h *GraphBuilderProxyHandler) gbIntentEngineAddr() string {
	if h.intentAddr != "" {
		return strings.TrimSuffix(strings.TrimSpace(h.intentAddr), "/")
	}
	return strings.TrimSuffix(strings.TrimSpace(os.Getenv(graphIntentEngineAddrEnv)), "/")
}

// gbEvolveUnavailable is the one refusal shape for "the sidecar is not there".
// Actionable by construction: names the object, what is missing, and the fix --
// the same discipline the config-error answers elsewhere in this file follow.
func gbEvolveUnavailable(detail string) error {
	return apperrors.NewServiceUnavailableError(fmt.Sprintf(
		"进化服务不可用：%s。%s 未配置或 intent-engine 容器未运行；该端点仅监听 compose 内网，"+
			"前端必须经 WeKnora 代理访问", detail, graphIntentEngineAddrEnv))
}

// ieCall POSTs/GETs the sidecar and decodes a plain JSON body. The sidecar does
// NOT use WeKnora's {success,data} envelope (it answers with the object
// directly, and errors as {error,message}), so this cannot reuse gbCall.
// A non-2xx is returned as *gbEvolveUpstreamError carrying the sidecar's own
// code and message, which the caller surfaces verbatim: the wording of a
// refusal is the sidecar's business, not ours.
func (h *GraphBuilderProxyHandler) ieCall(
	ctx context.Context, method, path string, body any, out any,
) error {
	addr := h.gbIntentEngineAddr()
	if addr == "" {
		return gbEvolveUnavailable("无法定位服务地址")
	}
	var reader io.Reader
	if body != nil {
		buf, err := json.Marshal(body)
		if err != nil {
			return apperrors.NewInternalServerError(fmt.Sprintf("encode intent-engine request: %v", err))
		}
		reader = bytes.NewReader(buf)
	}
	req, err := http.NewRequestWithContext(ctx, method, addr+path, reader)
	if err != nil {
		return apperrors.NewInternalServerError(fmt.Sprintf("build intent-engine request: %v", err))
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	req.Header.Set("Accept", "application/json")
	resp, err := h.gbClient().Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return gbEvolveUnavailable(fmt.Sprintf("连接失败（%v）", err))
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, gbEvolveMaxBody))
	if err != nil {
		return apperrors.NewServiceUnavailableError(fmt.Sprintf("intent-engine %s read body: %v", path, err))
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return &gbEvolveUpstreamError{
			Path:   path,
			Status: resp.StatusCode,
			Code:   gbExtractCode(raw),
			Body:   strings.TrimSpace(string(raw)),
		}
	}
	if out == nil {
		return nil
	}
	if err := json.Unmarshal(raw, out); err != nil {
		return apperrors.NewServiceUnavailableError(fmt.Sprintf(
			"intent-engine %s: decode response: %v", path, err))
	}
	return nil
}

// gbEvolveUpstreamError is a sidecar refusal with its own vocabulary intact.
type gbEvolveUpstreamError struct {
	Path   string
	Status int
	Code   string
	Body   string
}

func (e *gbEvolveUpstreamError) Error() string {
	return fmt.Sprintf("intent-engine %s: HTTP %d: %s", e.Path, e.Status, e.Body)
}

// gbExtractCode pulls `error` out of a sidecar error body without decoding the
// whole thing, so the code survives into our response even when the message is
// long or the body is not the shape we expect.
func gbExtractCode(raw []byte) string {
	var probe struct {
		Error string `json:"error"`
		Code  string `json:"code"`
	}
	if json.Unmarshal(raw, &probe) == nil {
		if probe.Error != "" {
			return probe.Error
		}
		if probe.Code != "" {
			return probe.Code
		}
	}
	return ""
}

// gbEvolveError maps a sidecar failure onto the WeKnora error contract. The
// sidecar's pre-flight answers 4xx with a code and a Chinese, actionable
// message written by the algorithm's author; rewording it here would create a
// second copy of that wording (which drifts), so the message passes through and
// only the STATUS CLASS is ours to choose.
func gbEvolveError(err error, what string) error {
	if errors.Is(err, errGraphNotBuilt) {
		return apperrors.NewNotFoundError(what + ": " + err.Error())
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return apperrors.NewServiceUnavailableError(what + ": 请求被取消或超时")
	}
	var up *gbEvolveUpstreamError
	if !errors.As(err, &up) {
		var appErr *apperrors.AppError
		if errors.As(err, &appErr) {
			return err
		}
		return apperrors.NewServiceUnavailableError(what + ": " + err.Error())
	}
	msg := up.Body
	if up.Code != "" {
		msg = fmt.Sprintf("%s [%s]", up.Body, up.Code)
	}
	switch {
	case up.Status == http.StatusNotFound:
		return apperrors.NewNotFoundError(what + ": " + msg)
	case up.Status >= 400 && up.Status < 500:
		return apperrors.NewBadRequestError(what + ": " + msg)
	default:
		return apperrors.NewServiceUnavailableError(what + ": " + msg)
	}
}

// ---------------------------------------------------------------------------
// graph fetch (raw org-graph document -- see contract note 1 at the top)
// ---------------------------------------------------------------------------

// gbLoadRawGraph fetches graph-builder's /api/org-graph/load document and
// returns its `data` member as raw JSON bytes.
//
// This is NOT gbLoadCanvasGraph. That helper projects the document into the
// canvas shape (properties -> props, title -> name) for the editor; feeding the
// projection to the sidecar derives a dataset with a DIFFERENT digest
// (probe215: sha256:11733... raw vs sha256:eb84d... canvas for the same graph),
// and the digest is the fingerprint era axis that decides whether two runs are
// comparable. The raw document also carries `metadata`, which deriveEvalDataset
// reads as the dataset's graph version.
//
// RawMessage keeps the upstream bytes exactly, so the digest cannot start
// depending on our own field names.
func (h *GraphBuilderProxyHandler) gbLoadRawGraph(ctx context.Context, asset string) (json.RawMessage, error) {
	// gbCall already unwraps the {success,data} envelope and maps upstream
	// statuses through gbUpstreamError, so `raw` receives the CONTENTS of data.
	// Unmarshalling into a json.RawMessage copies the bytes verbatim -- which is
	// the whole point (contract note 2).
	var raw json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/load?asset="+asset, nil, &raw); err != nil {
		return nil, err
	}
	if len(raw) == 0 {
		return nil, errGraphNotBuilt
	}
	// Same emptiness rules gbLoadCanvasGraph applies, checked on the raw bytes
	// rather than through that helper's projection.
	var probe struct {
		Nodes     []json.RawMessage `json:"nodes"`
		Edges     []json.RawMessage `json:"edges"`
		IsStarter bool              `json:"is_starter"`
	}
	if err := json.Unmarshal(raw, &probe); err != nil {
		return nil, fmt.Errorf("decode graph document: %w", err)
	}
	if probe.IsStarter || len(probe.Nodes) == 0 {
		// A starter template is an empty scaffold, not a graph: deriving a
		// dataset from it would answer EVAL_GRAPH_EMPTY, which reads like a
		// sidecar bug rather than "this KB has no graph yet".
		return nil, errGraphNotBuilt
	}
	return raw, nil
}

// gbEvolveFamilyGate rejects a KB whose graph cannot be read as intents.
//
// Note the predicate is GraphTemplateFamily, NOT IsIntentFamilyGraph: the
// latter also requires the KB's runtime intent strategy to be non-off, which is
// a question-answering setting. Evolution measures the graph's self-consistency
// and searches engine knobs; it must stay available on a KB whose live strategy
// is rules-only or off, otherwise turning off intent recognition would silently
// disable the tool that tells you whether to turn it back on.
func gbEvolveFamilyGate(kb *types.KnowledgeBase) error {
	if kb == nil {
		return apperrors.NewNotFoundError("knowledge base not found")
	}
	if family := kb.GraphTemplateFamily(); family != types.GraphTemplateFamilyIntent {
		return apperrors.NewBadRequestError(fmt.Sprintf(
			"进化只适用于意图族（intent）图谱知识库，当前为 %s 族：%s 族图谱的节点不是意图词汇，"+
				"自动派生题库与多数票测量对它没有意义", family, family))
	}
	return nil
}

// ---------------------------------------------------------------------------
// actions
// ---------------------------------------------------------------------------

// GetEvolveCapabilities proxies GET /evolve/capabilities verbatim.
//
// Verbatim is the point: knob domains, the 8 graph actions, which 2 are
// deterministically proposable, the paid-model list and the stop-reason wording
// all live in the algorithm. A copy here would drift, and #205 already paid for
// exactly that (mixed-case human labels matched against lowercase literals:
// green on hand-written fixtures, never firing on production data).
func (h *GraphBuilderProxyHandler) GetEvolveCapabilities(c *gin.Context, kbId string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	var caps json.RawMessage
	if err := h.ieCall(c.Request.Context(), http.MethodGet, "/evolve/capabilities", nil, &caps); err != nil {
		_ = c.Error(gbEvolveError(err, "evolve capabilities unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": caps})
}

// DeriveEvolveDataset derives the evaluation question set from the KB's current
// draft graph and reports the digest that binds it to this graph version.
//
// includeCases defaults FALSE: 13 cases here and 163 on a large graph are
// payload the list view never renders. Pass includeCases=true only when the
// caller means to hand the dataset straight back (which, in P0, only
// evolve-start does -- and it does so server-side, so the cases never cross the
// browser).
func (h *GraphBuilderProxyHandler) DeriveEvolveDataset(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	grant, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer)
	if !ok {
		return
	}
	if err := gbEvolveFamilyGate(grant.KnowledgeBase); err != nil {
		_ = c.Error(err)
		return
	}
	payload, ok := h.gbEvolveOptions(c, 1<<20)
	if !ok {
		return
	}
	graph, err := h.gbLoadRawGraph(ctx, gbAssetKey(kbId))
	if err != nil {
		_ = c.Error(gbEvolveError(err, "derive evolve dataset unavailable"))
		return
	}
	body := gin.H{"graph": graph}
	// Forward only the derivation-relevant knobs. `graph` is ours to supply and
	// must not be caller-overridable: a caller-supplied graph would produce a
	// digest that no longer names this KB's graph.
	for _, k := range []string{"graphProfile", "limits", "topK", "datasetId", "version", "includeCases"} {
		if v, present := payload[k]; present {
			body[k] = v
		}
	}
	var out json.RawMessage
	if err := h.ieCall(ctx, http.MethodPost, "/evolve/dataset", body, &out); err != nil {
		_ = c.Error(gbEvolveError(err, "derive evolve dataset unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": out})
}

// gbEvolveOptions reads a JSON object body, defaulting to empty. Caller-supplied
// `asset` / `operator` are dropped: scoping is derived from the route's KB.
func (h *GraphBuilderProxyHandler) gbEvolveOptions(c *gin.Context, limit int64) (map[string]json.RawMessage, bool) {
	if c.Request.Body == nil {
		return map[string]json.RawMessage{}, true
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, limit)
	raw, err := io.ReadAll(c.Request.Body)
	if err != nil {
		_ = c.Error(apperrors.NewBadRequestError("read request body"))
		return nil, false
	}
	if len(bytes.TrimSpace(raw)) == 0 {
		return map[string]json.RawMessage{}, true
	}
	var payload map[string]json.RawMessage
	if err := json.Unmarshal(raw, &payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("请求体必须是 JSON 对象"))
		return nil, false
	}
	delete(payload, "asset")
	delete(payload, "operator")
	// `graph` and `dataset` are server-derived (contract note 1). Accepting them
	// from the caller would let a run be measured against a graph nobody can see
	// in the canvas, and the digest would no longer name this KB's version.
	delete(payload, "graph")
	delete(payload, "document")
	delete(payload, "dataset")
	delete(payload, "datasetRef")
	return payload, true
}

// StartEvolveRun derives the dataset, registers a task and streams the run in a
// background goroutine, returning {task_id} immediately.
//
// Async is not an optimization here, it is the whole design: the sidecar's run
// lifetime IS its SSE connection, so a synchronous proxy would tie the run to
// one browser tab -- refreshing the page mid-run would stop the run. Holding the
// connection server-side decouples them: the goroutine owns the stream, the UI
// polls, and a refresh costs nothing.
func (h *GraphBuilderProxyHandler) StartEvolveRun(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	grant, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor)
	if !ok {
		return
	}
	if err := gbEvolveFamilyGate(grant.KnowledgeBase); err != nil {
		_ = c.Error(err)
		return
	}
	if h.gbIntentEngineAddr() == "" {
		_ = c.Error(gbEvolveUnavailable("无法定位服务地址"))
		return
	}

	payload, ok := h.gbEvolveOptions(c, 1<<20)
	if !ok {
		return
	}
	asset := gbAssetKey(kbId)
	graph, err := h.gbLoadRawGraph(ctx, asset)
	if err != nil {
		_ = c.Error(gbEvolveError(err, "start evolve run unavailable"))
		return
	}

	// mode is required and the sidecar's own vocabulary; forward it untouched
	// and let its pre-flight produce the wording. We only check presence, so a
	// typo is reported by the algorithm rather than paraphrased here.
	mode := ""
	if v, present := payload["mode"]; present {
		_ = json.Unmarshal(v, &mode)
	}

	// 1. Derive the dataset server-side, WITH cases. The sidecar refuses a
	//    datasetRef (no volume to store one against), so the cases have to be
	//    inlined into /evolve -- and inlining them here keeps a 163-case payload
	//    off the browser entirely.
	run := &gbEvolveRun{
		TaskID: uuid.NewString(), KBID: kbId, Asset: asset, Mode: mode,
		Status: "deriving", Stage: "deriving", Message: "正在从当前草稿图谱派生评测题库",
		StartedAt: time.Now(), UpdatedAt: time.Now(),
	}
	if v, present := payload["allowPaidModel"]; present {
		var b bool
		if json.Unmarshal(v, &b) == nil {
			run.AllowPaidModel = b
		}
	}
	run.Options = gbEvolveEchoOptsFromPayload(payload)
	if n, reserved := h.gbReserveEvolveRun(run); !reserved {
		_ = c.Error(apperrors.NewConflictError(fmt.Sprintf(
			"该知识库已有 %d 个进化运行正在进行；一次运行会消耗真实引擎调用预算，"+
				"请等待它结束或先停止它", n)))
		return
	}

	deriveBody := gin.H{"graph": graph, "includeCases": true}
	for _, k := range []string{"graphProfile", "limits", "topK", "datasetId", "version"} {
		if v, present := payload[k]; present {
			deriveBody[k] = v
		}
	}
	var derived struct {
		Digest        string          `json:"digest"`
		CaseCount     int             `json:"caseCount"`
		ByCategory    map[string]int  `json:"byCategory"`
		BySubcategory map[string]int  `json:"bySubcategory"`
		Summary       any             `json:"summary"`
		Dataset       json.RawMessage `json:"dataset"`
	}
	// Derived under the REQUEST context on purpose: if the caller is already
	// gone there is no run to stream, and a derivation that cannot be reported
	// is wasted work.
	if err := h.ieCall(ctx, http.MethodPost, "/evolve/dataset", deriveBody, &derived); err != nil {
		run.mu.Lock()
		run.Status, run.Stage = "failed", "terminal"
		run.Message = "派生评测题库失败"
		run.Code, run.Error = gbEvolveUpstreamCode(err), err.Error()
		now := time.Now()
		run.EndedAt = &now
		run.touch()
		run.mu.Unlock()
		_ = c.Error(gbEvolveError(err, "start evolve run: 派生题库失败"))
		return
	}
	if len(derived.Dataset) == 0 {
		run.mu.Lock()
		run.Status, run.Stage = "failed", "terminal"
		run.Message = "派生题库未返回 cases（includeCases 未生效？）"
		run.Code = "DATASET_MISSING"
		now := time.Now()
		run.EndedAt = &now
		run.touch()
		run.mu.Unlock()
		_ = c.Error(apperrors.NewServiceUnavailableError(
			"start evolve run: intent-engine 未在 /evolve/dataset 响应中返回 dataset（需要 includeCases:true）"))
		return
	}

	// 2. Optional digest check. When the UI derived a dataset to show the user
	//    "163 questions, single 94 / multi 46", a start against a graph that
	//    changed since would silently measure a DIFFERENT question set than the
	//    one on screen. The digest is exactly that binding, so compare it and
	//    refuse rather than proceed -- this is the "no silent comparability
	//    break" rule applied at the API boundary.
	if want, present := payload["datasetDigest"]; present {
		var wantDigest string
		if json.Unmarshal(want, &wantDigest) == nil && wantDigest != "" && wantDigest != derived.Digest {
			run.mu.Lock()
			run.Status, run.Stage = "failed", "terminal"
			run.Message = "题库 digest 与请求不一致，拒绝启动"
			run.Code = "DATASET_DIGEST_MISMATCH"
			run.DatasetDigest = derived.Digest
			now := time.Now()
			run.EndedAt = &now
			run.touch()
			run.mu.Unlock()
			_ = c.Error(apperrors.NewConflictError(fmt.Sprintf(
				"题库已变化：请求声称 digest=%s，当前草稿图谱派生得到 %s。"+
					"请重新派生题库后再启动（digest 绑定题库与图谱版本，不一致即不可比）",
				wantDigest, derived.Digest)))
			return
		}
	}

	run.mu.Lock()
	run.DatasetDigest = derived.Digest
	run.DatasetCases = derived.CaseCount
	run.DatasetByCat = derived.ByCategory
	run.DatasetBySubcat = derived.BySubcategory
	run.DatasetSummary = derived.Summary
	run.Status, run.Stage = "running", "streaming"
	run.Message = fmt.Sprintf("题库已派生（%d 题，digest %s），正在运行", derived.CaseCount, shortDigest(derived.Digest))
	run.touch()
	run.mu.Unlock()

	// 3. Stream in the background. The request context dies on return, so this
	//    MUST be a detached context with its own budget -- the same reason
	//    BuildKBGraph's async path passes context.Background().
	streamCtx, cancel := context.WithTimeout(context.Background(), gbEvolveStreamBudget)
	run.mu.Lock()
	run.cancel = cancel
	run.mu.Unlock()

	go h.runEvolveStream(streamCtx, cancel, run, graph, derived.Dataset, payload)

	c.JSON(http.StatusAccepted, gin.H{
		"success": true,
		"data": gin.H{
			"task_id":                run.TaskID,
			"status":                 "running",
			"mode":                   run.Mode,
			"dataset_digest":         derived.Digest,
			"dataset_cases":          derived.CaseCount,
			"dataset_by_category":    derived.ByCategory,
			"dataset_by_subcategory": derived.BySubcategory,
			"dataset_summary":        derived.Summary,
			// run_id is not known yet: the sidecar computes it from
			// mode+dataset+caseCount+baseline policy and reports it in the
			// `accepted` frame. Poll picks it up.
			"run_id":      "",
			"persistence": "memory_only",
		},
	})
}

// gbEvolveEchoOptsFromPayload copies the run options for the echo. Values stay
// as RawMessage-derived `any` so no clamping logic is duplicated here.
func gbEvolveEchoOptsFromPayload(payload map[string]json.RawMessage) gbEvolveEchoOpts {
	var opts gbEvolveEchoOpts
	get := func(key string) any {
		v, present := payload[key]
		if !present {
			return nil
		}
		var out any
		if json.Unmarshal(v, &out) != nil {
			return nil
		}
		return out
	}
	opts.MaxGenerations = get("maxGenerations")
	opts.NoImproveRounds = get("noImproveRounds")
	opts.CandidatesPerGen = get("candidatesPerGeneration")
	opts.HeldoutFraction = get("heldoutFraction")
	opts.Goal = get("goal")
	opts.Policy = get("policy")
	opts.ParentPolicy = get("parentPolicy")
	if b, ok := get("budget").(map[string]any); ok {
		opts.MaxMetricCalls = b["maxMetricCalls"]
	}
	return opts
}

func gbEvolveUpstreamCode(err error) string {
	var up *gbEvolveUpstreamError
	if errors.As(err, &up) {
		return up.Code
	}
	return ""
}

func shortDigest(d string) string {
	d = strings.TrimPrefix(d, "sha256:")
	if len(d) > 8 {
		return d[:8]
	}
	return d
}

// runEvolveStream consumes the sidecar's SSE stream and folds it into the run
// record. It owns the connection, so it also owns the terminal state: whatever
// happens -- clean `terminated` frame, upstream error frame, transport failure,
// cancellation, budget expiry -- the run ends exactly once and is marked
// finished, so no poller can wait forever on a dead run.
func (h *GraphBuilderProxyHandler) runEvolveStream(
	ctx context.Context,
	cancel context.CancelFunc,
	run *gbEvolveRun,
	graph json.RawMessage,
	dataset json.RawMessage,
	payload map[string]json.RawMessage,
) {
	defer cancel()

	finish := func(status, stopRea, stopExpl, message, errText, code string) {
		run.mu.Lock()
		defer run.mu.Unlock()
		if run.EndedAt != nil {
			return // already terminal: first writer wins
		}
		run.Status, run.Stage = status, "terminal"
		if message != "" {
			run.Message = message
		}
		if stopRea != "" {
			run.StopRea = stopRea
		}
		if stopExpl != "" {
			run.StopExpl = stopExpl
		}
		if errText != "" {
			run.Error = errText
		}
		if code != "" {
			run.Code = code
		}
		now := time.Now()
		run.EndedAt = &now
		run.touch()
	}

	body := gin.H{"graph": graph, "dataset": dataset}
	if run.Mode != "" {
		body["mode"] = run.Mode
	}
	// Forward the algorithm's own knobs untouched. Each is validated and
	// clamped by the sidecar's normalizeRunOptions; re-implementing the ranges
	// here would be a second copy that drifts.
	for _, k := range []string{
		"policy", "goal", "fingerprint", "maxGenerations", "noImproveRounds",
		"candidatesPerGeneration", "heldoutFraction", "budget", "parentPolicy",
		"confirmAdoptable", "stopOnGoal", "stopOnAdoptable", "env",
		"graphProfile", "concurrency", "allowPaidModel",
	} {
		if v, present := payload[k]; present {
			body[k] = v
		}
	}
	buf, err := json.Marshal(body)
	if err != nil {
		finish("failed", "", "", "编码进化请求失败", err.Error(), "ENCODE_FAILED")
		return
	}

	addr := h.gbIntentEngineAddr()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, addr+"/evolve", bytes.NewReader(buf))
	if err != nil {
		finish("failed", "", "", "构造进化请求失败", err.Error(), "REQUEST_FAILED")
		return
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream")

	// No timeout on the client: a run legitimately takes minutes, and the
	// context carries the budget. This mirrors AuditStreamKBGraph, which also
	// bypasses the timeout client for a long-lived upstream stream.
	client := &http.Client{}
	resp, err := client.Do(req)
	if err != nil {
		if run.muStopRequested() {
			finish("stopped", "user_stop", "已按请求停止运行", "运行已停止", "", "")
			return
		}
		finish("failed", "", "", "连接进化服务失败", err.Error(), "UPSTREAM_UNREACHABLE")
		logger.Errorf(ctx, "[graph-evolution] task=%s upstream connect failed: %v", run.TaskID, err)
		return
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 8192))
		msg := strings.TrimSpace(string(raw))
		if run.muStopRequested() {
			finish("stopped", "user_stop", "已按请求停止运行", "运行已停止", "", "")
			return
		}
		// The sidecar validates BEFORE opening the stream, so a 4xx here is a
		// refusal with its own code and wording. Surface both: the UI shows the
		// algorithm's message, and the code stays machine-readable.
		finish("failed", "", "", "进化服务拒绝了本次运行", msg, gbExtractCode(raw))
		logger.Errorf(ctx, "[graph-evolution] task=%s upstream HTTP %d: %s", run.TaskID, resp.StatusCode, msg)
		return
	}

	// Parse SSE frames: `event: <type>` + one or more `data: <json>` lines,
	// terminated by a blank line. Lines starting with ':' are comments (the
	// sidecar writes ": connected" to flush headers immediately).
	scanner := bufio.NewScanner(resp.Body)
	scanner.Buffer(make([]byte, 0, 64*1024), gbEvolveMaxFrameBytes)
	var dataLines []string
	flush := func() {
		if len(dataLines) == 0 {
			return
		}
		joined := strings.Join(dataLines, "\n")
		dataLines = dataLines[:0]
		gbApplyEvolveFrame(ctx, run, joined, finish)
	}
	for scanner.Scan() {
		line := scanner.Text()
		if line == "" {
			flush()
			continue
		}
		if strings.HasPrefix(line, ":") {
			continue // comment frame
		}
		if strings.HasPrefix(line, "data:") {
			dataLines = append(dataLines, strings.TrimSpace(strings.TrimPrefix(line, "data:")))
			continue
		}
		// `event:` and anything else are ignored: the type is also inside the
		// JSON payload (the sidecar writes it redundantly on purpose), so the
		// payload alone is authoritative.
	}
	flush()
	if err := scanner.Err(); err != nil {
		if errors.Is(err, bufio.ErrTooLong) {
			finish("failed", "", "", fmt.Sprintf(
				"进化事件帧超过 %d 字节上限，流被中断", gbEvolveMaxFrameBytes), err.Error(), "FRAME_TOO_LARGE")
		} else if run.muStopRequested() {
			finish("stopped", "user_stop", "已按请求停止运行", "运行已停止", "", "")
		} else if ctx.Err() != nil {
			finish("failed", "", "", "进化运行超出时间预算，已中断", ctx.Err().Error(), "STREAM_BUDGET")
		} else {
			finish("failed", "", "", "读取进化事件流失败", err.Error(), "STREAM_READ_FAILED")
		}
		return
	}
	// Stream ended with no terminal frame: the sidecar always writes
	// `terminated` before ending, so an empty EOF means the connection died.
	run.mu.Lock()
	ended := run.EndedAt != nil
	stop := run.stopRequested
	run.mu.Unlock()
	switch {
	case ended:
		// gbApplyEvolveFrame already recorded the terminal frame.
	case stop:
		finish("stopped", "user_stop", "已按请求停止运行", "运行已停止", "", "")
	case ctx.Err() != nil:
		finish("failed", "", "", "进化运行超出时间预算，已中断", ctx.Err().Error(), "STREAM_BUDGET")
	default:
		finish("failed", "", "", "进化事件流提前结束，未收到终态帧", "", "STREAM_TRUNCATED")
	}
}

// muStopRequested reads the cancellation flag under the lock.
func (r *gbEvolveRun) muStopRequested() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.stopRequested
}

// gbJSONString decodes a JSON string value verbatim, returning "" for any
// non-string JSON (object, number, null) or an absent field. The sidecar sends
// the same `stopExplain` key with two shapes -- a STRING in the terminated
// frame and an OBJECT (the whole STOP_EXPLAIN map) in the capabilities frame.
// A single `StopExplain string` field made json.Unmarshal reject the
// capabilities frame wholesale: it was dropped, logged as unparseable, and
// never reached its EventsSeen++. json.RawMessage accepts both shapes; this
// helper recovers the string the terminated case needs and stays silent on the
// object form.
func gbJSONString(raw json.RawMessage) string {
	if len(raw) == 0 {
		return ""
	}
	var s string
	if err := json.Unmarshal(raw, &s); err != nil {
		return ""
	}
	return s
}

// gbApplyEvolveFrame folds one SSE data payload into the run record.
//
// Storage policy: the sidecar's own `terminated` frame is kept VERBATIM as the
// evidence packet, and per-event lists keep the frames verbatim too. Nothing
// here interprets a verdict, recomputes a score or rewrites a stop reason --
// the algorithm owns that vocabulary and a second implementation would drift.
//
// A free function, not a method: it touches no handler state, so it stays
// testable without standing up a GraphBuilderProxyHandler.
func gbApplyEvolveFrame(
	ctx context.Context,
	run *gbEvolveRun,
	data string,
	finish func(status, stopRea, stopExpl, message, errText, code string),
) {
	data = strings.TrimSpace(data)
	if data == "" {
		return
	}
	var frame struct {
		Type        string          `json:"type"`
		RunID       string          `json:"runId"`
		Code        string          `json:"code"`
		Message     string          `json:"message"`
		Status      string          `json:"status"`
		StopReason  string          `json:"stopReason"`
		StopExplain json.RawMessage `json:"stopExplain"`
		Run         json.RawMessage `json:"run"`
	}
	if err := json.Unmarshal([]byte(data), &frame); err != nil {
		logger.Warnf(ctx, "[graph-evolution] task=%s dropped an unparseable frame (%d bytes): %v",
			run.TaskID, len(data), err)
		return
	}
	raw := json.RawMessage(data)

	run.mu.Lock()
	run.EventsSeen++
	run.LastEventType = frame.Type
	switch frame.Type {
	case "accepted":
		run.Accepted = raw
		if frame.RunID != "" {
			run.RunID = frame.RunID
		}
		run.Message = "运行已被接受，开始测量基线"
	case "baseline":
		run.Baseline = raw
		run.Message = "基线已测量，开始搜索候选"
	case "generation":
		if len(run.Generations) < gbEvolveMaxGenerations {
			run.Generations = append(run.Generations, raw)
		} else {
			run.Truncated = true
		}
	case "candidate":
		if len(run.Candidates) < gbEvolveMaxCandidates {
			run.Candidates = append(run.Candidates, raw)
		} else {
			run.Truncated = true
		}
	case "stage_switch":
		if len(run.StageSwitches) < gbEvolveMaxGenerations {
			run.StageSwitches = append(run.StageSwitches, raw)
		} else {
			run.Truncated = true
		}
	case "unproposable":
		if len(run.Unproposable) < gbEvolveMaxIssues {
			run.Unproposable = append(run.Unproposable, raw)
		} else {
			run.Truncated = true
		}
	case "budget":
		run.Budget = raw
	case "capabilities":
		// Domains are re-sent on every run so a late-joining UI can render
		// without a second round trip. Nothing to store: the poll response is
		// not the place to duplicate what GET evolve-capabilities already owns.
	case "done":
		// The loop's own completion marker. The authoritative evidence arrives
		// in `terminated`, which also carries the complete run object; storing
		// both would keep two copies of one verdict.
	case "error":
		if len(run.Issues) < gbEvolveMaxIssues {
			run.Issues = append(run.Issues, raw)
		}
		run.Message = "运行报告了错误：" + firstNonEmpty(frame.Message, frame.Code)
	case "terminated":
		run.Evidence = raw
		run.StopRea = frame.StopReason
		// `stopExplain` is a STRING in the terminated frame (explainStop) but an
		// OBJECT in the capabilities frame (the STOP_EXPLAIN map). The field is
		// json.RawMessage so both shapes parse; gbJSONString recovers the string
		// here and yields "" for the object, which this case never receives.
		stopExplStr := gbJSONString(frame.StopExplain)
		run.StopExpl = stopExplStr
		if len(frame.Run) > 0 {
			// Keep the sidecar's run id if `accepted` never arrived (a run can
			// fail before it, e.g. baseline_invalid).
			if run.RunID == "" {
				var idProbe struct {
					ID string `json:"id"`
				}
				if json.Unmarshal(frame.Run, &idProbe) == nil {
					run.RunID = idProbe.ID
				}
			}
		}
		now := time.Now()
		run.EndedAt = &now
		// Status comes from the sidecar's own run object, not from our guesses.
		// A run can legitimately end `error` (baseline_invalid) and still have
		// been served correctly -- conflating transport success with run success
		// is how a failed run gets reported as a win.
		switch frame.Status {
		case "done":
			run.Status = "done"
			run.Message = "运行完成"
		case "stopped":
			run.Status = "stopped"
			run.Message = "运行已停止：" + firstNonEmpty(stopExplStr, frame.StopReason)
		case "error":
			run.Status = "failed"
			run.Message = "运行以错误结束：" + firstNonEmpty(stopExplStr, frame.StopReason)
		default:
			run.Status = "done"
			run.Message = "运行结束（上游状态 " + firstNonEmpty(frame.Status, "unknown") + "）"
		}
		run.Stage = "terminal"
		run.touch()
	default:
		// An unknown event type is kept out of the typed lists but still
		// counted: if the sidecar grows an event we do not know, the evidence
		// packet (stored verbatim above on `terminated`) still carries it, and
		// events_seen says the stream was richer than we rendered.
		if len(run.Issues) < gbEvolveMaxIssues {
			run.Issues = append(run.Issues, raw)
		}
	}
	run.touch()
	run.mu.Unlock()

	if frame.Type == "terminated" {
		// finish() is a no-op once EndedAt is set, so calling it after recording
		// the terminal frame only covers the case where the frame itself was
		// missing a status.
		run.mu.Lock()
		status, stopRea, stopExpl, msg := run.Status, run.StopRea, run.StopExpl, run.Message
		run.mu.Unlock()
		finish(status, stopRea, stopExpl, msg, "", "")
	}
}

// NOTE: firstNonEmpty is NOT defined here -- the package already has it
// (graph_builder_orchestrator.go), and a second definition would not compile.
// Reusing it keeps one wording rule for "pick the first non-blank string".

// GetEvolveRun polls one run. Access was checked when the run started; here we
// require Viewer plus a well-formed id, matching GetBuildTask / GetEnhanceTask.
//
// ?include_evidence=false (default) keeps the response small while a run is
// going; the evidence packet is fetched explicitly for the summary view and for
// the export action.
func (h *GraphBuilderProxyHandler) GetEvolveRun(c *gin.Context, kbId, taskID string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	if !gbEvolveTaskIDPattern.MatchString(taskID) {
		_ = c.Error(apperrors.NewBadRequestError("invalid evolve task id"))
		return
	}
	run, ok := h.gbLoadEvolveRun(taskID)
	if !ok || run.KBID != kbId {
		// Same message for "unknown id" and "another KB's id": telling them apart
		// would turn the poll endpoint into an id oracle.
		_ = c.Error(apperrors.NewNotFoundError(
			"进化运行记录不存在或已过期（P0 运行记录仅存于服务内存，应用重启后丢失）"))
		return
	}
	includeEvidence := strings.EqualFold(strings.TrimSpace(c.Query("include_evidence")), "true")
	c.JSON(http.StatusOK, gin.H{"success": true, "data": run.snapshot(includeEvidence)})
}

// ListEvolveRuns reports this KB's runs, newest first. P0 keeps them in memory,
// so this list is exactly "what this process has seen since it started" and the
// response says so -- an empty list after a deploy is honest, not a bug.
func (h *GraphBuilderProxyHandler) ListEvolveRuns(c *gin.Context, kbId string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	limit := 50
	if v := strings.TrimSpace(c.Query("limit")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 && n <= 200 {
			limit = n
		}
	}
	items := make([]gin.H, 0, 8)
	runs := make([]*gbEvolveRun, 0, 8)
	h.evolveRuns.Range(func(_, value any) bool {
		r, ok := value.(*gbEvolveRun)
		if !ok || r.KBID != kbId {
			return true
		}
		runs = append(runs, r)
		return true
	})
	sort.Slice(runs, func(i, j int) bool {
		return runs[i].StartedAt.After(runs[j].StartedAt)
	})
	for i, r := range runs {
		if i >= limit {
			break
		}
		items = append(items, r.listItem())
	}
	c.JSON(http.StatusOK, gin.H{
		"success": true,
		"data": gin.H{
			"runs":        items,
			"total":       len(runs),
			"persistence": "memory_only",
			"note":        "P0 运行记录仅存于服务内存：应用重启后历史清空，这是已知限制而非故障",
		},
	})
}

// StopEvolveRun cancels the upstream SSE connection, which IS the sidecar's stop
// signal: server.js wires `shouldStop: () => io.isClosed()` and the loop polls
// it before every vote, so the run stops burning engine calls and terminates
// with stopReason `user_stop`.
//
// There is no "stop" request to send -- the sidecar holds no run registry to
// address one to. Closing the connection is the protocol. The consequence, and
// the reason the status is set here rather than read back: once we cancel, we
// can no longer read the sidecar's terminal frame, so WE assert user_stop. That
// is honest (we caused it) and it is the only option.
func (h *GraphBuilderProxyHandler) StopEvolveRun(c *gin.Context, kbId string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	payload, ok := h.gbEvolveOptions(c, 64<<10)
	if !ok {
		return
	}
	taskID := ""
	if v, present := payload["taskId"]; present {
		_ = json.Unmarshal(v, &taskID)
	}
	if taskID == "" {
		taskID = strings.TrimSpace(c.Query("task_id"))
	}
	if !gbEvolveTaskIDPattern.MatchString(taskID) {
		_ = c.Error(apperrors.NewBadRequestError("invalid evolve task id"))
		return
	}
	run, ok := h.gbLoadEvolveRun(taskID)
	if !ok || run.KBID != kbId {
		_ = c.Error(apperrors.NewNotFoundError(
			"进化运行记录不存在或已过期（P0 运行记录仅存于服务内存，应用重启后丢失）"))
		return
	}

	run.mu.Lock()
	alreadyEnded := run.EndedAt != nil
	status := run.Status
	stopRea := run.StopRea
	run.stopRequested = true
	cancelFn := run.cancel
	run.mu.Unlock()

	if alreadyEnded {
		// Idempotent: stopping a finished run is not an error, and reporting it
		// as one would make the UI's stop button look broken after a race.
		c.JSON(http.StatusOK, gin.H{
			"success": true,
			"data": gin.H{
				"task_id": taskID, "status": status, "stop_reason": stopRea,
				"already_ended": true,
				"message":       "该运行在停止请求到达前已结束，未做任何改动",
			},
		})
		return
	}
	if cancelFn != nil {
		cancelFn()
	}
	// Mark the terminal state here: the cancel closes the stream, so the
	// goroutine's read loop returns an error rather than a `terminated` frame
	// and cannot report the sidecar's own wording.
	now := time.Now()
	run.mu.Lock()
	if run.EndedAt == nil {
		run.Status, run.Stage = "stopped", "terminal"
		run.StopRea = "user_stop"
		run.StopExpl = "用户请求停止：已断开与 intent-engine 的 SSE 连接，上游循环在下一次投票前检测到断开并协作式停止"
		run.Message = "已按请求停止运行"
		run.EndedAt = &now
		run.touch()
	}
	snap := gin.H{
		"task_id":      run.TaskID,
		"run_id":       run.RunID,
		"status":       run.Status,
		"stop_reason":  run.StopRea,
		"stop_explain": run.StopExpl,
		"message":      run.Message,
		// Honest about what we do and do not know: the frames already received
		// are kept, but the sidecar's own terminal frame will not arrive on a
		// connection we closed.
		"events_seen":  run.EventsSeen,
		"candidates":   len(run.Candidates),
		"generations":  len(run.Generations),
		"has_evidence": len(run.Evidence) > 0,
		"note":         "停止即断开上游连接：已收到的事件保留，上游终态帧不会再到达",
		"persistence":  "memory_only",
	}
	run.mu.Unlock()
	c.JSON(http.StatusOK, gin.H{"success": true, "data": snap})
}
