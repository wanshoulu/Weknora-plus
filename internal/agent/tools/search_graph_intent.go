package tools

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/Tencent/WeKnora/internal/utils"
)

// graphIntentTimeout bounds one sidecar /trial call. Hybrid mode embeds
// candidates on a local bge service; 15s is generous even on a cold start.
const graphIntentTimeout = 15 * time.Second

var searchGraphIntentTool = BaseTool{
	name: ToolSearchGraphIntent,
	description: "Recognize the business intent behind a user question against graph-type knowledge bases " +
		"(schema-mode intent graphs). Runs multi-path recall — keyword, vector and fused scoring with an " +
		"optional adjudication pass — over the graph's INTENT nodes and returns the best intent with its " +
		"score, match status (matched / clarify / no_match), human-readable evidence and the intent's " +
		"fulfillment reference when configured. This is the right tool for questions that name a business " +
		"action or task on a graph KB (for example \"transfer money to Zhang San\", \"check my credit card " +
		"bill\") where chunk search returns nothing because the KB has no documents. Returns per-KB results " +
		"in the same order as knowledge_base_ids.",
	schema: utils.GenerateSchema[SearchGraphIntentInput](),
}

// SearchGraphIntentInput defines the input parameters for search_graph_intent.
type SearchGraphIntentInput struct {
	KnowledgeBaseIDs []string `json:"knowledge_base_ids" jsonschema:"Array of kb://N knowledge base handles to trial"`
	Query            string   `json:"query" jsonschema:"The user question to recognize"`
}

// graphIntentHit is one KB's recognition result.
type graphIntentHit struct {
	KBID         string   `json:"kb_id"`
	KBName       string   `json:"kb_name"`
	Status       string   `json:"status"`
	Intent       string   `json:"intent,omitempty"`
	IntentID     string   `json:"intent_id,omitempty"`
	Score        int      `json:"score,omitempty"`
	IntentCount  int      `json:"intent_count"`
	Evidence     []string `json:"evidence,omitempty"`
	Reason       string   `json:"reason,omitempty"`
	Alternatives []string `json:"alternatives,omitempty"`
	Err          string   `json:"error,omitempty"`
}

// SearchGraphIntentTool trials user questions against graph-builder intent
// graphs via the intent-engine sidecar. It complements search_knowledge:
// graph-only KBs (schema-mode graphs without documents) have no chunks, so
// text retrieval always comes back empty — this tool is the only way a
// smart-reasoning agent can act on them.
type SearchGraphIntentTool struct {
	BaseTool
	knowledgeBaseService interfaces.KnowledgeBaseService
	searchTargets        types.SearchTargets
	scopeEnforced        bool
	httpClient           *http.Client
}

// NewSearchGraphIntentTool creates the tool. The variadic searchTargets
// enables the agent authorization boundary (fails closed when absent).
func NewSearchGraphIntentTool(
	knowledgeBaseService interfaces.KnowledgeBaseService,
	searchTargets ...types.SearchTargets,
) *SearchGraphIntentTool {
	tool := &SearchGraphIntentTool{
		BaseTool:             searchGraphIntentTool,
		knowledgeBaseService: knowledgeBaseService,
		httpClient:           &http.Client{Timeout: graphIntentTimeout},
	}
	if len(searchTargets) > 0 {
		tool.searchTargets = searchTargets[0]
		tool.scopeEnforced = true
	}
	return tool
}

// sidecarRequest is the /trial payload.
type sidecarRequest struct {
	Graph        map[string]any `json:"graph"`
	Query        string         `json:"query"`
	Policy       map[string]any `json:"policy,omitempty"`
	GraphProfile map[string]any `json:"graphProfile,omitempty"`
}

// sidecarCandidate mirrors one candidate row of the sidecar response.
type sidecarCandidate struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	Score int    `json:"score"`
}

// sidecarSegment mirrors one query segment of the sidecar response.
type sidecarSegment struct {
	Status     string             `json:"status"`
	Candidates []sidecarCandidate `json:"candidates"`
	Evidence   []string           `json:"evidence"`
	Reason     string             `json:"reason"`
}

// sidecarResponse is the trimmed sidecar reply.
type sidecarResponse struct {
	Status      string           `json:"status"`
	IntentCount int              `json:"intentCount"`
	Segments    []sidecarSegment `json:"segments"`
	Reason      string           `json:"reason"`
}

// toolGraphProfileForKB mirrors the pipeline's graphProfileForKB: intent
// family sends nothing (pre-profile contract), other families send the entity
// profile so the engine reads their nodes as records. Kept local because the
// pipeline package imports the tools package, not the other way around.
func toolGraphProfileForKB(kb *types.KnowledgeBase) map[string]any {
	if kb == nil {
		return nil
	}
	if kb.GraphTemplateFamily() == types.GraphTemplateFamilyIntent {
		return nil
	}
	return map[string]any{
		"bridge":             "raw",
		"nodeTypes":          nil,
		"textField":          "title",
		"utteranceFields":    []string{"title"},
		"semanticFields":     []string{"title", "job_title", "skills", "bio"},
		"intentTypeField":    nil,
		"objectField":        nil,
		"substrMatch":        true,
		"transferHeuristics": false,
		"bareTopicMaxLen":    8,
		"profileNotes":       "entity-family graph: raw nodes, title-keyed, no intent vocabulary",
	}
}

// kbIntentStrategy returns the KB's configured recall strategy for the
// sidecar policy; "off" means the KB explicitly opted out of intent
// recognition and the tool reports it instead of calling.
func kbIntentStrategy(kb *types.KnowledgeBase) string {
	if kb == nil {
		return types.GraphIntentStrategyHybrid
	}
	return kb.EffectiveGraphIntentStrategy()
}

// loadIntentGraph fetches the draft graph document from graph-builder.
func (t *SearchGraphIntentTool) loadIntentGraph(ctx context.Context, kbID string) (map[string]any, error) {
	addr := strings.TrimSpace(os.Getenv("GRAPH_BUILDER_ADDR"))
	token := strings.TrimSpace(os.Getenv("GRAPH_BUILDER_SERVICE_TOKEN"))
	if addr == "" || token == "" {
		return nil, fmt.Errorf("graph-builder addr/token not configured")
	}
	asset := "kb-" + foldGraphAssetID(kbID)
	url := strings.TrimSuffix(addr, "/") + "/api/org-graph/load?asset=" + asset
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Graph-Builder-Token", token)
	resp, err := t.httpClient.Do(req)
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
		return nil, fmt.Errorf("decode %s: %w", asset, err)
	}
	return map[string]any{
		"nodes": wrapped.Data.Nodes,
		"edges": wrapped.Data.Edges,
	}, nil
}

// foldGraphAssetID mirrors the pipeline plugin's asset id derivation
// (lowercase, every non [a-z0-9-] run becomes a single dash).
func foldGraphAssetID(kbID string) string {
	var b strings.Builder
	prevDash := true
	for _, r := range strings.ToLower(kbID) {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-':
			b.WriteRune(r)
			prevDash = false
		case !prevDash:
			b.WriteRune('-')
			prevDash = true
		}
	}
	return strings.Trim(b.String(), "-")
}

// trialKB recognizes one KB's intent for the query.
func (t *SearchGraphIntentTool) trialKB(ctx context.Context, kbID, query string) graphIntentHit {
	hit := graphIntentHit{KBID: kbID, Status: "no_match", IntentCount: 0}
	kb, err := t.knowledgeBaseService.GetKnowledgeBaseByIDOnly(ctx, kbID)
	if err != nil {
		hit.Err = "kb not found"
		return hit
	}
	hit.KBName = kb.Name
	// Family gate (mirrors the chat pipeline's IsIntentFamilyGraph): the intent
	// engine answers classification questions over intent-family graphs. An
	// entity- or general-family graph — native-mode graphs included, since their
	// nodes are LLM-extracted entities — carries no INTENT vocabulary, so
	// trialling it used to come back as a silent no_match indistinguishable from
	// a legitimate empty answer. A saved agent can reach this tool directly,
	// bypassing the pipeline gate, so it has to refuse the same way.
	if kb.Type != types.KnowledgeBaseTypeGraph {
		hit.Err = "not a graph KB"
		return hit
	}
	if family := kb.GraphTemplateFamily(); family != types.GraphTemplateFamilyIntent && family != types.GraphTemplateFamilyEntity {
		hit.Err = fmt.Sprintf("%s-family graph: intent recognition supports intent- and entity-family graphs", family)
		return hit
	}
	if strategy := kbIntentStrategy(kb); strategy == types.GraphIntentStrategyOff {
		hit.Err = "intent recognition disabled for this knowledge base"
		return hit
	}
	graph, err := t.loadIntentGraph(ctx, kbID)
	if err != nil {
		hit.Err = err.Error()
		return hit
	}
	// Per-KB thresholds ride with the strategy, mirroring the chat pipeline's
	// trialTopKStream: omit them (not send zero) so an unconfigured KB keeps
	// the engine default and the wire payload is unchanged from before.
	policy := map[string]any{"strategy": kbIntentStrategy(kb), "topK": 5}
	if v := kb.EffectiveGraphIntentMatchThreshold(); v > 0 {
		policy["matchThreshold"] = v
	}
	if v := kb.EffectiveGraphIntentClarifyThreshold(); v > 0 {
		policy["clarifyThreshold"] = v
	}
	body := sidecarRequest{
		Graph:        graph,
		Query:        query,
		Policy:       policy,
		GraphProfile: toolGraphProfileForKB(kb),
	}
	buf, err := json.Marshal(body)
	if err != nil {
		hit.Err = err.Error()
		return hit
	}
	addr := strings.TrimSuffix(strings.TrimSpace(os.Getenv("GRAPH_INTENT_ENGINE_ADDR")), "/")
	if addr == "" {
		hit.Err = "intent engine not configured"
		return hit
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, addr+"/trial", bytes.NewReader(buf))
	if err != nil {
		hit.Err = err.Error()
		return hit
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := t.httpClient.Do(req)
	if err != nil {
		hit.Err = err.Error()
		return hit
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		hit.Err = fmt.Sprintf("trial HTTP %d", resp.StatusCode)
		return hit
	}
	var wrapped struct {
		Success bool            `json:"success"`
		Data    sidecarResponse `json:"data"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&wrapped); err != nil {
		hit.Err = err.Error()
		return hit
	}
	res := wrapped.Data
	hit.Status = res.Status
	hit.IntentCount = res.IntentCount
	for _, seg := range res.Segments {
		if len(seg.Candidates) == 0 {
			continue
		}
		top := seg.Candidates[0]
		hit.Intent = top.Name
		hit.IntentID = top.ID
		hit.Score = top.Score
		hit.Evidence = seg.Evidence
		hit.Reason = seg.Reason
		if len(seg.Candidates) > 1 {
			alts := make([]string, 0, len(seg.Candidates)-1)
			for _, c := range seg.Candidates[1:] {
				alts = append(alts, fmt.Sprintf("%s(%d)", c.Name, c.Score))
			}
			hit.Alternatives = alts
		}
		break
	}
	return hit
}

// Execute runs intent recognition across the requested KBs.
func (t *SearchGraphIntentTool) Execute(ctx context.Context, args json.RawMessage) (*types.ToolResult, error) {
	var input SearchGraphIntentInput
	if err := json.Unmarshal(args, &input); err != nil {
		return &types.ToolResult{Success: false, Error: fmt.Sprintf("Failed to parse args: %v", err)}, err
	}
	if input.Query == "" {
		return &types.ToolResult{Success: false, Error: "query is required"}, fmt.Errorf("query is required")
	}
	if len(input.KnowledgeBaseIDs) == 0 {
		return &types.ToolResult{Success: false, Error: "knowledge_base_ids is required"}, fmt.Errorf("knowledge_base_ids is required")
	}
	if len(input.KnowledgeBaseIDs) > 10 {
		return &types.ToolResult{Success: false, Error: "knowledge_base_ids must contain at most 10 KB IDs"}, fmt.Errorf("too many KB IDs")
	}
	if t.scopeEnforced {
		if err := validateKnowledgeBaseIDsInSearchTargets(t.searchTargets, input.KnowledgeBaseIDs); err != nil {
			return &types.ToolResult{Success: false, Error: err.Error()}, err
		}
	}
	// kb://N handles are already decoded to real KB IDs by the model-context
	// registry (DecodeToolCalls -> walkJSON) before Execute runs, mirroring
	// query_knowledge_graph; validateKnowledgeBaseIDsInSearchTargets above
	// rejects anything the registry could not resolve.
	kbIDs := input.KnowledgeBaseIDs

	hits := make([]graphIntentHit, 0, len(kbIDs))
	for _, kbID := range kbIDs {
		hits = append(hits, t.trialKB(ctx, kbID, input.Query))
	}

	var b strings.Builder
	b.WriteString("Graph intent recognition results:\n")
	usable := 0
	for _, h := range hits {
		b.WriteString(fmt.Sprintf("\n- KB %s (%s)", h.KBName, h.KBID))
		if h.Err != "" {
			b.WriteString(fmt.Sprintf(": %s\n", h.Err))
			continue
		}
		switch h.Status {
		case "matched":
			usable++
			b.WriteString(fmt.Sprintf(": MATCHED intent \"%s\" (score %d)", h.Intent, h.Score))
			if len(h.Evidence) > 0 {
				b.WriteString("; evidence: " + strings.Join(h.Evidence, "; "))
			}
			if len(h.Alternatives) > 0 {
				b.WriteString("; alternatives: " + strings.Join(h.Alternatives, ", "))
			}
			b.WriteString("\n")
		case "clarify":
			usable++
			b.WriteString(fmt.Sprintf(": CLARIFY — best guess \"%s\" (score %d)", h.Intent, h.Score))
			if len(h.Evidence) > 0 {
				b.WriteString("; evidence: " + strings.Join(h.Evidence, "; "))
			}
			if len(h.Alternatives) > 0 {
				b.WriteString("; alternatives: " + strings.Join(h.Alternatives, ", "))
			}
			b.WriteString("; ask the user to confirm before acting\n")
		default:
			b.WriteString(fmt.Sprintf(": no matching intent (%d intents in graph)\n", h.IntentCount))
		}
	}
	if usable == 0 {
		b.WriteString("\nNo confident intent matched. If the KB also has documents, try search_knowledge; otherwise ask the user to rephrase.")
	}
	data := map[string]interface{}{"hits": hits}
	return &types.ToolResult{Success: true, Output: b.String(), Data: data}, nil
}
