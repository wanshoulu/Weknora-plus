package chatpipeline

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
)

// PluginGraphIntent runs the org-graph intent engine (graph-builder's
// intent-draft-trial, exposed by the intent-engine sidecar) over the
// graph-type knowledge bases selected for this turn. A matched intent is
// appended to the prompt as a dedicated context block — it never touches
// SearchResult, so rerank, merge, filter, citations and truncation are
// untouched by design.
type PluginGraphIntent struct {
	knowledgeBaseRepo interfaces.KnowledgeBaseRepository
	httpClient        *http.Client
	addr              string
	enabled           bool
}

// graphIntentTimeout bounds the sidecar call. The engine is pure in-process
// rules in "rules" mode; 10s is generous even with a slow cold start.
const graphIntentTimeout = 45 * time.Second

// NewPluginGraphIntent creates the plugin and registers it on the event
// manager. It is inert unless GRAPH_INTENT_ENGINE_ADDR is set.
func NewPluginGraphIntent(
	eventManager *EventManager,
	knowledgeBaseRepo interfaces.KnowledgeBaseRepository,
) *PluginGraphIntent {
	addr := strings.TrimSuffix(strings.TrimSpace(os.Getenv("GRAPH_INTENT_ENGINE_ADDR")), "/")
	res := &PluginGraphIntent{
		knowledgeBaseRepo: knowledgeBaseRepo,
		httpClient:        &http.Client{Timeout: graphIntentTimeout},
		addr:              addr,
		enabled:           addr != "",
	}
	if !res.enabled {
		logger.Infof(context.Background(),
			"[GraphIntent] GRAPH_INTENT_ENGINE_ADDR not set, graph intent stage is inert")
	}
	eventManager.Register(res)
	return res
}

// ActivationEvents returns the event this plugin responds to.
func (p *PluginGraphIntent) ActivationEvents() []types.EventType {
	return []types.EventType{types.GRAPH_INTENT}
}

// intentTrialCandidate mirrors the sidecar's candidate rows.
type intentTrialCandidate struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Score      int    `json:"score"`
	Type       string `json:"type"`
	IntentType string `json:"intentType"`
	// Per-path scores and the evidence lines the engine attached. Keeping them
	// lets the timeline show what each recall path contributed to this
	// candidate instead of only the blended score.
	LocalScore int `json:"localScore"`
	// A pointer, because null and 0 mean different things: null is "the
	// semantic path never scored this candidate" (rules-only strategy), 0 is a
	// real similarity of zero. Decoding null into a plain int silently turned
	// every unscored candidate into a zero-similarity one on the way out.
	SemanticScore *int     `json:"semanticScore"`
	Evidence      []string `json:"evidence"`
	// The engine emits these on every candidate; carrying them lets the timeline
	// say what a candidate is about instead of only its blended score.
	BusinessObject string `json:"businessObject"`
	Domain         string `json:"domain"`
	// Confusable neighbours the graph-reasoning stage attached, ordered with the
	// annotated ones first. Empty when the graph does not link this intent to
	// anything; absent (nil) when the stage was skipped or degraded.
	Confusable []intentTrialConfusable `json:"confusable"`
}

// intentTrialConfusable is one graph-annotated confusable neighbour. Note is
// the distinction rule written by the graph author, and may be empty when the
// edge carries no annotation.
type intentTrialConfusable struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Note string `json:"note"`
}

// intentTrialGraphBasis is an annotated rule the verdict was based on. The
// clarification text already quotes it; this is the machine-readable form so
// the timeline can cite its source.
type intentTrialGraphBasis struct {
	Name string `json:"name"`
	Note string `json:"note"`
}

// intentTrialSegment mirrors one query segment with its candidates.
// intentTrialJudgment is the model's raw verdict for one segment. decide() folds
// only reason/clarification into the segment, which hides whether the judge
// accepted the top-scoring candidate or overruled it; keeping the raw judgment
// alongside lets the timeline show the choice, the overrule and the question the
// model wanted to ask.
type intentTrialJudgment struct {
	ID       string `json:"id"`
	Clarify  bool   `json:"clarify"`
	Question string `json:"question"`
	Reason   string `json:"reason"`
	// The blended ranking the judge was handed, so an overrule is visible
	// without the consumer re-deriving which id scored highest.
	TopCandidateID   string `json:"topCandidateId"`
	TopCandidateName string `json:"topCandidateName"`
}

type intentTrialSegment struct {
	Text           string                 `json:"text"`
	Status         string                 `json:"status"`
	Candidates     []intentTrialCandidate `json:"candidates"`
	Reason         string                 `json:"reason"`
	Clarification  string                 `json:"clarification"`
	InferredAction string                 `json:"inferredAction"`
	SelectedID     string                 `json:"selectedId"`
	// Nil when no judge ran (rules-only strategy, model off, or a degraded call),
	// so the timeline can say the verdict came from scores alone.
	Judgment *intentTrialJudgment `json:"judgment"`
	// The graph annotations the verdict drew on. Empty (not nil) for matched and
	// no_match verdicts, which by construction cite no graph rule.
	GraphBasis []intentTrialGraphBasis `json:"graphBasis"`
}

// intentTrialPolicy echoes the thresholds the verdict was decided against, so
// the timeline can say why a score cleared or missed the bar.
type intentTrialPolicy struct {
	Strategy         string `json:"strategy"`
	TopK             int    `json:"topK"`
	MatchThreshold   int    `json:"matchThreshold"`
	ClarifyThreshold int    `json:"clarifyThreshold"`
	AmbiguityMargin  int    `json:"ambiguityMargin"`
}

// intentTrialStats counts what each recall path actually moved on.
//
// The flat counters are what the prompt stage and the older timeline rows read.
// The nested blocks are per-path detail, and each is a pointer because nil means
// "this path never ran" (skipped or degraded), which is a different statement
// from an all-zero block that ran and found nothing.
type intentTrialStats struct {
	ScoredCandidates int `json:"scoredCandidates"`
	LocalHits        int `json:"localHits"`
	SemanticPool     int `json:"semanticPool"`
	Shortlisted      int `json:"shortlisted"`
	Judged           int `json:"judged"`

	Local    *intentTrialStatsLocal    `json:"local"`
	Graph    *intentTrialStatsGraph    `json:"graph"`
	Semantic *intentTrialStatsSemantic `json:"semantic"`
	Model    *intentTrialStatsModel    `json:"model"`
}

// intentTrialStatsLocal is what the literal path matched, as opposed to how
// many of the ~1800 intents it scored. The slices are bounded samples
// (LOCAL_SAMPLE_MAX in the engine), not dumps.
type intentTrialStatsLocal struct {
	ExactExpressions  int      `json:"exactExpressions"`
	NearExpressions   int      `json:"nearExpressions"`
	ObjectHits        int      `json:"objectHits"`
	PartialObjectHits int      `json:"partialObjectHits"`
	NegativeHits      int      `json:"negativeHits"`
	ActionMismatches  int      `json:"actionMismatches"`
	QualifierGaps     int      `json:"qualifierGaps"`
	Expressions       []string `json:"expressions"`
	Objects           []string `json:"objects"`
	Negatives         []string `json:"negatives"`
	Actions           []string `json:"actions"`
	Topics            []string `json:"topics"`
}

// intentTrialStatsGraph is what the graph-reasoning stage walked and attached.
// Confusable pairs are the reasoning input; equivalent (same_as) pairs are
// counted but never used, and ContradictoryPairs is how many pairs the graph
// labels both ways at once -- a data defect the stage reports instead of
// resolving by guesswork.
type intentTrialStatsGraph struct {
	EdgesScanned         int `json:"edgesScanned"`
	HierarchyEdges       int `json:"hierarchyEdges"`
	ConfusableUsable     int `json:"confusableUsable"`
	ConfusableDangling   int `json:"confusableDangling"`
	EquivalentUsable     int `json:"equivalentUsable"`
	EquivalentDangling   int `json:"equivalentDangling"`
	ContradictoryPairs   int `json:"contradictoryPairs"`
	AnnotatedNeighbors   int `json:"annotatedNeighbors"`
	IntentsWithNeighbors int `json:"intentsWithNeighbors"`
	// How many shortlisted candidates ended up carrying confusable neighbours.
	AnnotatedCandidates int `json:"annotatedCandidates"`
}

// intentTrialStatsSemantic is what the vector path cost and what it moved.
// Caps count only candidates whose score was actually lowered by a cap, so the
// number means something instead of restating a flag.
type intentTrialStatsSemantic struct {
	Pool             int                      `json:"pool"`
	Embedded         int                      `json:"embedded"`
	SemanticMax      int                      `json:"semanticMax"`
	SemanticMean     int                      `json:"semanticMean"`
	SemanticEvidence int                      `json:"semanticEvidence"`
	RankChanges      int                      `json:"rankChanges"`
	Caps             *intentTrialSemanticCaps `json:"caps"`
	TopSemantic      []intentTrialSemanticTop `json:"topSemantic"`
}

type intentTrialSemanticCaps struct {
	ActionMismatch int `json:"actionMismatch"`
	Negative       int `json:"negative"`
	QualifierGap   int `json:"qualifierGap"`
}

type intentTrialSemanticTop struct {
	Name          string `json:"name"`
	SemanticScore int    `json:"semanticScore"`
	LocalScore    int    `json:"localScore"`
	Score         int    `json:"score"`
}

// intentTrialStatsModel is which candidates the judge actually saw and what it
// returned. Submitted is recorded before the call, so it survives a failure and
// shows what was sent when the verdict could not be produced.
type intentTrialStatsModel struct {
	Submitted []intentTrialModelSubmitted `json:"submitted"`
	// Omitted when the judge never answered.
	Judged   *int   `json:"judged"`
	Degraded string `json:"degraded"`
}

type intentTrialModelSubmitted struct {
	Name  string `json:"name"`
	Score int    `json:"score"`
}

// intentTrialResult is the trimmed view of the sidecar response.
type intentTrialResult struct {
	Status        string               `json:"status"`
	IntentCount   int                  `json:"intentCount"`
	Segments      []intentTrialSegment `json:"segments"`
	Reason        string               `json:"reason"`
	IntentNodeCnt int                  `json:"intent_node_count"`
	Model         string               `json:"model"`
	Stages        map[string]string    `json:"stages"`
	StageTimings  map[string]int64     `json:"stageTimings"`
	Stats         intentTrialStats     `json:"stats"`
	Policy        intentTrialPolicy    `json:"policy"`
	Shape         string               `json:"shape"`
}

// OnEvent trials the selected graph KBs and stores matched intents for the
// prompt stage. Failures degrade silently: a graph KB that has no engine,
// no graph, or an outage must never block an otherwise-normal answer.
func (p *PluginGraphIntent) OnEvent(ctx context.Context,
	eventType types.EventType, chatManage *types.ChatManage, next func() *PluginError,
) *PluginError {
	if !p.enabled || chatManage == nil || !chatManage.NeedsRetrieval() {
		return next()
	}

	// Only graph-type KBs in this turn's targets participate. SearchTargets
	// already carries the access checks; reuse it verbatim.
	graphKBIDs := map[string]bool{}
	var ordered []string
	for _, target := range chatManage.SearchTargets {
		if target == nil || target.KnowledgeBaseID == "" {
			continue
		}
		if graphKBIDs[target.KnowledgeBaseID] {
			continue
		}
		graphKBIDs[target.KnowledgeBaseID] = true
		ordered = append(ordered, target.KnowledgeBaseID)
	}
	if len(ordered) == 0 {
		return next()
	}

	kbs, err := p.knowledgeBaseRepo.GetKnowledgeBaseByIDs(ctx, ordered)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntent] list KBs failed: %v", err)
		return next()
	}
	for _, kb := range kbs {
		logger.Debugf(ctx, "[GraphIntent] candidate kb=%s type=%s mode=%s", kb.ID, kb.Type, kb.GraphBuildMode)
	}

	query := chatManage.Query
	if rewritten := strings.TrimSpace(chatManage.RewriteQuery); rewritten != "" {
		query = rewritten
	}

	var payloads []types.GraphIntentHit
	for _, kb := range kbs {
		if kb == nil || kb.Type != types.KnowledgeBaseTypeGraph {
			continue
		}
		if kb.GraphBuildMode != types.GraphBuildModeSchema {
			// Native-mode graphs live in Neo4j and are consumed by the
			// entity search stage; only schema-mode (graph-builder) graphs
			// belong to this engine.
			continue
		}
		if kb.GraphIntentStrategy == types.GraphIntentStrategyOff {
			// Explicit opt-out: the KB admin disabled intent recognition.
			logger.Debugf(ctx, "[GraphIntent] kb=%s strategy=off, skipped", kb.ID)
			continue
		}
		hit, ok := p.trialKB(ctx, kb, query)
		if ok {
			payloads = append(payloads, hit)
		}
	}

	if len(payloads) > 0 {
		chatManage.GraphIntentHits = payloads
		logger.Infof(ctx, "[GraphIntent] matched %d intent(s) for session %s",
			len(payloads), chatManage.SessionID)
	}
	return next()
}

// trialKB fetches the KB's graph-builder draft graph, feeds it through the
// sidecar, and returns the best intent when it is usable (matched, or a
// clarify hit at a confident score).
func (p *PluginGraphIntent) trialKB(ctx context.Context,
	kb *types.KnowledgeBase, query string,
) (types.GraphIntentHit, bool) {
	graph, err := p.loadGraph(ctx, kb.ID)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntent] load graph KB %s: %v", kb.ID, err)
		return types.GraphIntentHit{}, false
	}
	// Empty / unknown values fall back to the full fusion engine.
	strategy := kb.EffectiveGraphIntentStrategy()
	res, err := p.trial(ctx, graph, query, strategy)
	if err != nil {
		logger.Warnf(ctx, "[GraphIntent] trial KB %s (strategy %s): %v", kb.ID, strategy, err)
		return types.GraphIntentHit{}, false
	}

	seg := firstUsableSegment(res)
	if seg == nil {
		logger.Debugf(ctx, "[GraphIntent] no usable intent KB %s q=%q", kb.ID, query)
		return types.GraphIntentHit{}, false
	}
	top := seg.Candidates[0]
	// clarify candidates below 60 are guesses; only confident ones help.
	if res.Status == "clarify" && top.Score < 60 {
		return types.GraphIntentHit{}, false
	}
	ev := buildEvidence(seg)
	return types.GraphIntentHit{
		KBID:     kb.ID,
		KBName:   kb.Name,
		Intent:   top.Name,
		Score:    top.Score,
		Status:   seg.Status,
		Evidence: ev,
	}, true
}

// firstUsableSegment picks the first segment that carries a candidate.
func firstUsableSegment(res *intentTrialResult) *intentTrialSegment {
	for i := range res.Segments {
		if len(res.Segments[i].Candidates) > 0 {
			return &res.Segments[i]
		}
	}
	return nil
}

// buildEvidence renders the human-readable score line for the prompt.
func buildEvidence(seg *intentTrialSegment) string {
	if len(seg.Candidates) == 0 {
		return ""
	}
	top := seg.Candidates[0]
	parts := []string{fmt.Sprintf("%s(%d分)", top.Name, top.Score)}
	if len(seg.Candidates) > 1 {
		second := seg.Candidates[1]
		parts = append(parts, fmt.Sprintf("备选:%s(%d分)", second.Name, second.Score))
	}
	return strings.Join(parts, "，")
}

// loadGraph fetches the draft graph document from graph-builder using the
// same addressing/token contract as the graph-builder proxy handler.
func (p *PluginGraphIntent) loadGraph(ctx context.Context, kbID string) (map[string]any, error) {
	addr := strings.TrimSpace(os.Getenv("GRAPH_BUILDER_ADDR"))
	token := strings.TrimSpace(os.Getenv("GRAPH_BUILDER_SERVICE_TOKEN"))
	if addr == "" || token == "" {
		return nil, fmt.Errorf("graph-builder addr/token not configured")
	}
	asset := "kb-" + gbFoldID(kbID)
	url := strings.TrimSuffix(addr, "/") + "/api/org-graph/load?asset=" + asset
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Graph-Builder-Token", token)
	resp, err := p.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		return nil, fmt.Errorf("no graph for asset %s", asset)
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("load %s: HTTP %d", asset, resp.StatusCode)
	}
	var wrapped struct {
		Success bool `json:"success"`
		Data    struct {
			Nodes []json.RawMessage `json:"nodes"`
			Edges []json.RawMessage `json:"edges"`
		} `json:"data"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&wrapped); err != nil {
		return nil, err
	}
	nodes := make([]map[string]any, 0, len(wrapped.Data.Nodes))
	for _, raw := range wrapped.Data.Nodes {
		var n map[string]any
		if json.Unmarshal(raw, &n) == nil {
			nodes = append(nodes, n)
		}
	}
	edges := make([]map[string]any, 0, len(wrapped.Data.Edges))
	for _, raw := range wrapped.Data.Edges {
		var e map[string]any
		if json.Unmarshal(raw, &e) == nil {
			edges = append(edges, e)
		}
	}
	if len(nodes) == 0 {
		return nil, fmt.Errorf("graph empty for asset %s", asset)
	}
	return map[string]any{"nodes": nodes, "edges": edges}, nil
}

// gbFoldID mirrors the proxy handler's asset id derivation (lowercase, every
// non [a-z0-9-] run becomes a single dash).
func gbFoldID(kbID string) string {
	var b strings.Builder
	prevDash := true // leading dashes collapse away
	for _, r := range strings.ToLower(kbID) {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-' {
			b.WriteRune(r)
			prevDash = false
		} else if !prevDash {
			b.WriteRune('-')
			prevDash = true
		}
	}
	return strings.Trim(b.String(), "-")
}

// trial calls the intent-engine sidecar. strategy is the KB's graph intent
// recall policy ("rules" / "semantic" / "hybrid"); "off" never reaches here.
func (p *PluginGraphIntent) trial(ctx context.Context, graph map[string]any, query, strategy string) (*intentTrialResult, error) {
	return p.trialTopK(ctx, graph, query, strategy, 5)
}

// trialTopK calls the engine with an explicit recall breadth; the engine
// clamps topK into 1..10 (policyOptions). topX is the consumer contract:
// the verdict lists up to topK candidates as-is.
func (p *PluginGraphIntent) trialTopK(ctx context.Context, graph map[string]any, query, strategy string, topK int) (*intentTrialResult, error) {
	return p.trialTopKStream(ctx, graph, query, strategy, topK, nil)
}

// trialStageEvent is one line of the engine's NDJSON progress channel. State is
// "running" when a path begins and the path's own flag ("ok", "skipped",
// "unavailable" or "degraded: reason") when it ends.
type trialStageEvent struct {
	Stage   string         `json:"stage"`
	State   string         `json:"state"`
	Ms      int64          `json:"ms"`
	Summary map[string]any `json:"summary"`
}

// trialTopKStream is trialTopK with an optional progress callback: each stage
// the engine finishes is handed to onStage as it arrives instead of after the
// whole trial. A nil onStage keeps the single-shot behaviour, and any failure of
// the callback itself is ignored -- progress is a presentation concern and must
// never cost the user a verdict.
//
// Falls back to the non-streaming endpoint when the engine does not offer it
// (404) or answers with something other than NDJSON, so an older sidecar still
// resolves intents instead of failing the turn.
func (p *PluginGraphIntent) trialTopKStream(ctx context.Context, graph map[string]any, query, strategy string, topK int, onStage func(trialStageEvent)) (*intentTrialResult, error) {
	if topK < 1 {
		topK = 1
	}
	if topK > 10 {
		topK = 10
	}
	body := map[string]any{
		"graph":  graph,
		"query":  query,
		"policy": map[string]any{"strategy": strategy, "topK": topK},
	}
	buf, err := json.Marshal(body)
	if err != nil {
		return nil, err
	}

	streaming := onStage != nil
	endpoint := "/trial"
	if streaming {
		endpoint = "/trial/stream"
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, p.addr+endpoint, bytes.NewReader(buf))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if streaming {
		req.Header.Set("Accept", "application/x-ndjson")
	}
	resp, err := p.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if streaming && resp.StatusCode == http.StatusNotFound {
		// The deferred Close handles this body; retry on the endpoint every
		// engine version has always served.
		return p.trialTopKStream(ctx, graph, query, strategy, topK, nil)
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("trial HTTP %d", resp.StatusCode)
	}

	// A non-NDJSON answer means an older engine served the single-shot contract
	// on this path; decode it as such rather than failing on a framing mismatch.
	if streaming && !strings.Contains(resp.Header.Get("Content-Type"), "ndjson") {
		var fallback struct {
			Success bool              `json:"success"`
			Data    intentTrialResult `json:"data"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&fallback); err != nil {
			return nil, err
		}
		return &fallback.Data, nil
	}

	if !streaming {
		var wrapped struct {
			Success bool              `json:"success"`
			Data    intentTrialResult `json:"data"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&wrapped); err != nil {
			return nil, err
		}
		return &wrapped.Data, nil
	}

	// NDJSON: stage lines as they land, then one result line carrying exactly
	// what /trial returns. Read line by line so a stage is relayed the moment
	// the engine writes it; json.Decoder streams too but cannot be told where
	// one object ended, which is what makes the flush timing observable.
	scanner := bufio.NewScanner(resp.Body)
	// The result line carries the whole verdict including every candidate and
	// its evidence, far past the 64KB default buffer.
	scanner.Buffer(make([]byte, 0, 64*1024), 16*1024*1024)
	var result *intentTrialResult
	var resultErr error
	for scanner.Scan() {
		line := bytes.TrimSpace(scanner.Bytes())
		if len(line) == 0 {
			continue
		}
		var envelope struct {
			Type    string          `json:"type"`
			Success bool            `json:"success"`
			Error   string          `json:"error"`
			Message string          `json:"message"`
			Data    json.RawMessage `json:"data"`
			Stage   string          `json:"stage"`
			State   string          `json:"state"`
			Ms      int64           `json:"ms"`
			Summary map[string]any  `json:"summary"`
		}
		if err := json.Unmarshal(line, &envelope); err != nil {
			continue
		}
		switch envelope.Type {
		case "stage":
			onStage(trialStageEvent{
				Stage:   envelope.Stage,
				State:   envelope.State,
				Ms:      envelope.Ms,
				Summary: envelope.Summary,
			})
		case "result":
			if !envelope.Success {
				msg := envelope.Message
				if msg == "" {
					msg = envelope.Error
				}
				if msg == "" {
					msg = "engine reported failure"
				}
				resultErr = fmt.Errorf("%s", msg)
				continue
			}
			var data intentTrialResult
			if err := json.Unmarshal(envelope.Data, &data); err != nil {
				resultErr = err
				continue
			}
			result = &data
		}
	}
	if err := scanner.Err(); err != nil && resultErr == nil {
		resultErr = err
	}
	if resultErr != nil {
		return nil, resultErr
	}
	if result == nil {
		return nil, fmt.Errorf("trial stream ended without a result line")
	}
	return result, nil
}
