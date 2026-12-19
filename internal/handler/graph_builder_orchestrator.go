package handler

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/Tencent/WeKnora/internal/application/access"
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/neo4j/neo4j-go-driver/v6/neo4j"
)

// graph-builder orchestration endpoints dispatched from the /graph-builder
// catch-all proxy. Mapping contract: one graph-builder asset per KB, asset id
// "kb-{kbId}" (lower-cased, characters outside [a-z0-9-] folded to '-').
//
// Routes (all under /api/v1/graph-builder, permission follows routes_graph.go):
//   POST /kbs/{kbId}/build       -> ExtractKBGraph      (Contributor)
//   GET  /kbs/{kbId}/graph       -> GetKBGraphData      (Viewer)
//   GET  /kbs/{kbId}/versions    -> ListKBGraphVersions (Viewer)
//   POST /kbs/{kbId}/publish     -> PublishKBGraph      (Contributor)
//   POST /kbs/{kbId}/save-draft  -> SaveKBGraphDraft    (Editor)
//   POST /kbs/{kbId}/rollback    -> RollbackKBGraph     (Editor)

const (
	gbTemplateID      = "intent-graph-v4"
	gbTemplateVersion = "1.0.0"
	gbMaxSourceChars  = 190000 // parse-document truncates at 190000 anyway; cap before base64
	// LLM extraction scales with document size: a 75k-char doc took ~3min
	// in practice, and the 120s cap aborted the WeKnora-side save step
	// while graph-builder was still mid-extract. 10 minutes covers the
	// gbMaxSourceChars ceiling with margin; the frontend build call
	// matches this with its own 130s->610s timeout.
	gbHTTPTimeout      = 600 * time.Second
	gbDeployPollEvery  = 2 * time.Second
	gbDeployPollBudget = 60 * time.Second
	// gbDeployTargetID is the only deploy target this installation offers
	// (deploy-targets reports remote=available, hg-remote=false because
	// there is no HugeGraph+Milvus pair). publish already hardcodes it;
	// the DeployMeta key is "<asset>::<targetId>".
	gbDeployTargetID = "remote"
	// gbBuildTaskTTL bounds how long a finished build task stays queryable.
	gbBuildTaskTTL = 30 * time.Minute
)

// gbAssetKeyPattern folds KB ids into graph-builder asset ids.
var gbAssetKeyPattern = regexp.MustCompile(`[^a-z0-9-]+`)

// gbTaskIDPattern constrains enhancement task ids passed to the upstream
// task poller: opaque tokens, hex or uuid-ish, no traversal characters.
var gbTaskIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

// gbSnapshotFilePattern constrains draft snapshot filenames upstream hands
// out: draft-<timestamp>-<digest>.json shape, no traversal characters.
var gbSnapshotFilePattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,200}\.json$`)

// errGraphNotBuilt means the asset exists but carries no graph content yet.
// It is the only read failure that maps to 404; an unreachable or failing
// graph-builder must surface as 503 so callers never mistake an outage for
// "the user has not built a graph yet".
var errGraphNotBuilt = errors.New("graph not built yet for this knowledge base")

// gbTruncateUTF8 cuts s to at most maxBytes without splitting a multi-byte
// rune. len(s) is a byte count, so slicing at maxBytes used to be able to
// emit an invalid UTF-8 tail into the generated docx.
func gbTruncateUTF8(s string, maxBytes int) (string, bool) {
	if len(s) <= maxBytes {
		return s, false
	}
	cut := maxBytes
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut], true
}

// gbReadError maps a graph-builder failure onto the WeKnora error contract.
//
// The status class matters for triage. graph-builder answers a malformed
// request with 400 plus an explicit code (ORG_GRAPH_TRIAGE_EMPTY,
// ORG_GRAPH_DOCUMENT_REQUIRED, ...), but flattening every non-404 onto 503
// told the operator "the service is down" when the real cause was our own
// request body. Client errors now pass through with their own class, and 503
// stays reserved for genuine outages and upstream 5xx.
//
// Publish keeps its dedicated gbUpstreamConflict path, which runs first and
// attaches the release-gate blockers as structured details; a 409 that
// reaches this function is mapped to 409 without those details, which is
// still more accurate than the 503 it used to become.
func gbReadError(err error, what string) error {
	if errors.Is(err, errGraphNotBuilt) {
		return apperrors.NewNotFoundError(what + ": " + err.Error())
	}
	var upstream *gbUpstreamError
	if !errors.As(err, &upstream) {
		// A transport failure, a decode failure or an already-typed AppError:
		// nothing here distinguishes causes, so report the outage.
		return apperrors.NewServiceUnavailableError(what + ": " + err.Error())
	}
	msg := what + ": " + gbUpstreamMessage(upstream)
	switch upstream.Status {
	case http.StatusNotFound:
		return apperrors.NewNotFoundError(msg)
	case http.StatusBadRequest:
		return apperrors.NewBadRequestError(msg)
	case http.StatusConflict:
		return apperrors.NewConflictError(msg)
	case http.StatusForbidden:
		return apperrors.NewForbiddenError(msg)
	case http.StatusUnauthorized:
		return apperrors.NewUnauthorizedError(msg)
	case http.StatusTooManyRequests:
		return apperrors.NewTooManyRequestsError(msg)
	default:
		return apperrors.NewServiceUnavailableError(msg)
	}
}

// gbUpstreamMessage extracts graph-builder's own reason from its error
// envelope {"success":false,"error":{"code","message"}} so the client reads
// "缺少 text 字段（分诊内容为空）" instead of a raw HTTP dump. Anything that is
// not the envelope (an upstream crash page, a proxy 502) falls back to the
// full formatted error, which is the only evidence available.
func gbUpstreamMessage(upstream *gbUpstreamError) string {
	var env struct {
		Error struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"error"`
	}
	if json.Unmarshal([]byte(upstream.Body), &env) == nil {
		if message := strings.TrimSpace(env.Error.Message); message != "" {
			if code := strings.TrimSpace(env.Error.Code); code != "" {
				return fmt.Sprintf("HTTP %d %s: %s", upstream.Status, code, message)
			}
			return fmt.Sprintf("HTTP %d: %s", upstream.Status, message)
		}
	}
	return upstream.Error()
}

type gbExtractedEntity struct {
	Name        string         `json:"name"`
	Type        string         `json:"type"`
	Description string         `json:"description"`
	Fields      map[string]any `json:"fields"`
}

type gbExtractedRelation struct {
	Source string `json:"source"`
	Type   string `json:"type"`
	Target string `json:"target"`
}

// dispatchGraphBuilderOrchestration routes /kbs/{kbId}/(build|graph|versions|publish|quality-scan)
// to the orchestration handlers. It returns false when the request does not
// match, in which case the caller falls through to the transparent proxy.
func (h *GraphBuilderProxyHandler) dispatchGraphBuilderOrchestration(c *gin.Context) bool {
	path := strings.Trim(c.Param("path"), "/")
	segs := strings.Split(path, "/")
	if len(segs) == 4 && segs[0] == "kbs" && segs[1] != "" && segs[2] == "enhance-task" && segs[3] != "" {
		h.GetEnhanceTask(c, segs[1], segs[3])
		return true
	}
	if len(segs) == 4 && segs[0] == "kbs" && segs[1] != "" && segs[2] == "build-task" && segs[3] != "" {
		h.GetBuildTask(c, segs[1], segs[3])
		return true
	}
	// /kbs/{id}/evolve-task/{taskId} — graph-evolution run poll. The task id
	// is ours (a uuid), and the sidecar's content-addressed run id is accepted
	// too because a caller who read it off a previous response will try it.
	if len(segs) == 4 && segs[0] == "kbs" && segs[1] != "" && segs[2] == "evolve-task" && segs[3] != "" {
		h.GetEvolveRun(c, segs[1], segs[3])
		return true
	}
	// /kbs/{id}/diff/{from}?to=... — version strings are upstream tokens.
	if len(segs) == 4 && segs[0] == "kbs" && segs[1] != "" && segs[2] == "diff" && segs[3] != "" {
		h.GetVersionDiff(c, segs[1], segs[3])
		return true
	}
	if len(segs) != 3 || segs[0] != "kbs" || segs[1] == "" {
		return false
	}
	kbId, action := segs[1], segs[2]
	switch {
	case action == "build" && c.Request.Method == http.MethodPost:
		h.BuildKBGraph(c, kbId)
	case action == "graph" && c.Request.Method == http.MethodGet:
		h.GetKBGraphData(c, kbId)
	case action == "deploy-status" && c.Request.Method == http.MethodGet:
		h.GetDeployStatus(c, kbId)
	case action == "deploy-state" && c.Request.Method == http.MethodGet:
		h.GetKBDeployState(c, kbId)
	case action == "deploy" && c.Request.Method == http.MethodPost:
		h.DeployKBGraph(c, kbId)
	case action == "versions" && c.Request.Method == http.MethodGet:
		h.ListKBGraphVersions(c, kbId)
	case action == "publish" && c.Request.Method == http.MethodPost:
		h.PublishKBGraph(c, kbId)
	case action == "save-draft" && c.Request.Method == http.MethodPost:
		h.SaveKBGraphDraft(c, kbId)
	case action == "rollback" && c.Request.Method == http.MethodPost:
		h.RollbackKBGraph(c, kbId)
	case action == "quality-scan" && c.Request.Method == http.MethodPost:
		h.QualityScanKBGraph(c, kbId)
	case action == "release-gate" && c.Request.Method == http.MethodPost:
		h.ReleaseGateKBGraph(c, kbId)
	case action == "quality-history" && c.Request.Method == http.MethodGet:
		h.GetQualityScanHistory(c, kbId)
	case action == "quality-ignores" && c.Request.Method == http.MethodGet:
		h.GetQualityIgnores(c, kbId)
	case action == "quality-ignores" && c.Request.Method == http.MethodPost:
		h.UpdateQualityIgnore(c, kbId)
	case action == "enhance-start" && c.Request.Method == http.MethodPost:
		h.StartEnhanceProposals(c, kbId)
	case action == "review-decide" && c.Request.Method == http.MethodPost:
		h.DecideReview(c, kbId)
	case action == "review-apply" && c.Request.Method == http.MethodPost:
		h.ApplyReview(c, kbId)
	case action == "node-review" && c.Request.Method == http.MethodPost:
		h.NodeReview(c, kbId)
	case action == "draft-history" && c.Request.Method == http.MethodGet:
		h.GetDraftHistory(c, kbId)
	case action == "draft-restore" && c.Request.Method == http.MethodPost:
		h.RestoreDraftSnapshot(c, kbId)
	case action == "source-export" && c.Request.Method == http.MethodPost:
		h.ExportSourceModel(c, kbId)
	case action == "ontology" && c.Request.Method == http.MethodGet:
		h.ExportKBGraphOntology(c, kbId)
	case action == "audit-stream" && c.Request.Method == http.MethodPost:
		h.AuditStreamKBGraph(c, kbId)
	case action == "validate" && c.Request.Method == http.MethodPost:
		h.ValidateKBGraph(c, kbId)
	case action == "document-triage" && c.Request.Method == http.MethodPost:
		h.DocumentTriageKB(c, kbId)
	case action == "fill-gaps" && c.Request.Method == http.MethodPost:
		h.FillGapsKBGraph(c, kbId)
	case action == "resolve-entities" && c.Request.Method == http.MethodPost:
		h.ResolveEntitiesKBGraph(c, kbId)
	case action == "content" && c.Request.Method == http.MethodGet:
		h.GetKBGraphContent(c, kbId)
	case action == "node-detail" && c.Request.Method == http.MethodGet:
		h.GetKBGraphNodeDetail(c, kbId)
	case action == "deploy-preview" && c.Request.Method == http.MethodPost:
		h.DeployPreviewKBGraph(c, kbId)
	// Graph evolution (#212). Domains are proxied verbatim from the sidecar so
	// the frontend renders the algorithm's own vocabulary instead of a copy
	// that drifts; only evolve-start/evolve-stop mutate, hence Editor.
	case action == "evolve-capabilities" && c.Request.Method == http.MethodGet:
		h.GetEvolveCapabilities(c, kbId)
	case action == "evolve-dataset" && c.Request.Method == http.MethodPost:
		h.DeriveEvolveDataset(c, kbId)
	case action == "evolve-start" && c.Request.Method == http.MethodPost:
		h.StartEvolveRun(c, kbId)
	case action == "evolve-runs" && c.Request.Method == http.MethodGet:
		h.ListEvolveRuns(c, kbId)
	case action == "evolve-stop" && c.Request.Method == http.MethodPost:
		h.StopEvolveRun(c, kbId)
	default:
		return false
	}
	return true
}

// resolveOrchestratedKB applies the same KB access resolution as the other
// handler-level endpoints (own / org-shared / shared-agent), with the role
// aligned to the catch-all guard (Viewer for GET, Editor for POST).
func (h *GraphBuilderProxyHandler) resolveOrchestratedKB(c *gin.Context, kbId string, role types.OrgMemberRole) (*access.KBAccess, bool) {
	grant, err := resolveHandlerKBAccessFor(c, kbId,
		h.kbHandler.service, h.kbHandler.kbShareService, h.kbHandler.agentShareService, role)
	if err != nil {
		_ = c.Error(err)
		return nil, false
	}
	// native（通用自动建图）模式下 schema 画布编排不可用：图数据由原生抽取管线
	// 维护，画布/版本/发布操作没有意义；切回 schema 模式后恢复。
	if grant.KnowledgeBase != nil && grant.KnowledgeBase.IsNativeGraphBuild() {
		_ = c.Error(apperrors.NewBadRequestError(
			"该图谱知识库当前为通用自动建图模式，模板画布与版本功能不可用；请在知识库设置中切换回模板建图模式"))
		return nil, false
	}
	return grant, true
}

// gbAssetKey maps a KB id to its graph-builder asset id deterministically.
func gbAssetKey(kbId string) string {
	return "kb-" + gbAssetKeyPattern.ReplaceAllString(strings.ToLower(kbId), "-")
}

// ---------------------------------------------------------------------------
// template schema: derived from the asset's template snapshot
// ---------------------------------------------------------------------------

// gbFieldSpec mirrors one node-type field declaration of a graph-builder
// template (node_types[].fields[]): the release gate rejects properties a
// type does not declare, so normalization needs the full whitelist plus the
// required-field defaults.
type gbFieldSpec struct {
	Key      string
	Type     string // "string" | "enum" | "tags" | "multiline" | ...
	Required bool
	Default  any
}

// gbTemplateSchema is the working subset of a graph-builder template derived
// from the asset's template snapshot (GET /api/org-graph/template?asset=):
// allowed node/edge types, per-type property whitelist with required-field
// defaults, and the tree-skeleton roles the normalizer needs (root type,
// demote type for extra roots, leaf type, tree edge type). Any template that
// follows the tree-skeleton family (node_types + edge_types + layout.
// tree_edges) drops in without code changes; gbFallbackSchema reproduces the
// legacy intent-graph-v4 behavior when the snapshot is unavailable.
type gbTemplateSchema struct {
	TemplateID      string
	TemplateVersion string
	NodeTypes       []string // declared order, e.g. ROOT, DOMAIN, CATEGORY, LEAF
	nodeCanon       map[string]string
	nodeFields      map[string][]gbFieldSpec
	edgeFields      map[string][]gbFieldSpec
	allowedEdges    map[string]bool
	edgeTypes       []string
	rootType        string
	demoteType      string
	leafType        string
	treeEdgeType    string
	fallbackEdge    string
	synthScenes     bool
}

// canonNode folds a raw node type onto the declared canonical name; unknown
// types land on the leaf tier (deepest declared node type) like the legacy
// "unknown -> LEAF" fold.
func (s *gbTemplateSchema) canonNode(raw string) string {
	if canon, ok := s.nodeCanon[strings.ToUpper(strings.TrimSpace(raw))]; ok {
		return canon
	}
	return s.leafType
}

// canonEdge folds a raw edge type onto a declared one; unknown types land on
// the fallback edge (related_to for the intent template) so non-tree relations
// never mutate the hierarchy.
func (s *gbTemplateSchema) canonEdge(raw string) string {
	if v := strings.TrimSpace(raw); s.allowedEdges[v] {
		return v
	}
	return s.fallbackEdge
}

func (s *gbTemplateSchema) fields(nodeType string) []gbFieldSpec {
	return s.nodeFields[nodeType]
}

func (s *gbTemplateSchema) allowedProps(nodeType string) map[string]bool {
	allowed := map[string]bool{}
	for _, f := range s.nodeFields[nodeType] {
		allowed[f.Key] = true
	}
	return allowed
}

func (s *gbTemplateSchema) allowedEdgeProps(edgeType string) map[string]bool {
	allowed := map[string]bool{}
	for _, f := range s.edgeFields[edgeType] {
		allowed[f.Key] = true
	}
	return allowed
}

type gbTemplateFieldJSON struct {
	Key         string         `json:"key"`
	Label       string         `json:"label,omitempty"`
	Type        string         `json:"type"`
	Required    bool           `json:"required"`
	Default     any            `json:"default"`
	Options     json.RawMessage `json:"options,omitempty"`
	Constraints map[string]any `json:"constraints,omitempty"`
}

type gbTemplateNodeTypeJSON struct {
	Type   string                `json:"type"`
	Fields []gbTemplateFieldJSON `json:"fields"`
}

type gbTemplateEdgeTypeJSON struct {
	Type        string                `json:"type"`
	SourceTypes []string              `json:"source_types"`
	TargetTypes []string              `json:"target_types"`
	Fields      []gbTemplateFieldJSON `json:"fields"`
}

// gbTemplateJSON is the subset of the graph-builder template wire format the
// orchestrator consumes. Registration snapshots the full template next to the
// asset (graphs/org/custom/<asset>/template.json), so every build/save/publish
// derives its schema from the same source the release gate validates against.
type gbTemplateJSON struct {
	TemplateID      string                   `json:"template_id"`
	TemplateVersion string                   `json:"template_version"`
	Name            string                   `json:"name,omitempty"`
	Description     string                   `json:"description,omitempty"`
	NodeTypes       []gbTemplateNodeTypeJSON `json:"node_types"`
	EdgeTypes       []gbTemplateEdgeTypeJSON `json:"edge_types"`
	Layout          struct {
		TreeEdges []struct {
			Type string `json:"type"`
		} `json:"tree_edges"`
	} `json:"layout"`
}

// toSchema derives the normalization schema from a parsed template:
//   - root/leaf types come from the tree edge's source/target asymmetry
//     (ROOT appears as source only, LEAF as target only for intent-graph-v4),
//   - the demote type is the first declared type after the root,
//   - the fallback edge is "related_to" when declared, else the first
//     non-tree edge, else the tree edge itself,
//   - scene synthesis only applies when the leaf tier declares a scenes
//     field (the release pipeline vectorizes LEAF.scenes).
func (t *gbTemplateJSON) toSchema() *gbTemplateSchema {
	s := &gbTemplateSchema{
		TemplateID:      firstNonEmpty(t.TemplateID, gbTemplateID),
		TemplateVersion: firstNonEmpty(t.TemplateVersion, gbTemplateVersion),
		nodeCanon:       map[string]string{},
		nodeFields:      map[string][]gbFieldSpec{},
		edgeFields:      map[string][]gbFieldSpec{},
		allowedEdges:    map[string]bool{},
	}
	for _, nt := range t.NodeTypes {
		canon := strings.TrimSpace(nt.Type)
		if canon == "" {
			continue
		}
		if _, dup := s.nodeCanon[strings.ToUpper(canon)]; dup {
			continue
		}
		s.nodeCanon[strings.ToUpper(canon)] = canon
		s.NodeTypes = append(s.NodeTypes, canon)
		fields := make([]gbFieldSpec, 0, len(nt.Fields))
		for _, f := range nt.Fields {
			key := strings.TrimSpace(f.Key)
			if key == "" {
				continue
			}
			fields = append(fields, gbFieldSpec{
				Key:      key,
				Type:     strings.TrimSpace(f.Type),
				Required: f.Required,
				Default:  f.Default,
			})
		}
		s.nodeFields[canon] = fields
	}
	for _, et := range t.EdgeTypes {
		v := strings.TrimSpace(et.Type)
		if v == "" || s.allowedEdges[v] {
			continue
		}
		s.allowedEdges[v] = true
		s.edgeTypes = append(s.edgeTypes, v)
		edgeFields := make([]gbFieldSpec, 0, len(et.Fields))
		for _, f := range et.Fields {
			key := strings.TrimSpace(f.Key)
			if key == "" {
				continue
			}
			edgeFields = append(edgeFields, gbFieldSpec{
				Key:      key,
				Type:     strings.TrimSpace(f.Type),
				Required: f.Required,
				Default:  f.Default,
			})
		}
		s.edgeFields[v] = edgeFields
	}

	s.treeEdgeType = gbTreeSpineEdgeType
	// 先判空再取下标：if 条件里两个表达式都会求值，TreeEdges 为空时 [0] 越界 panic
	// （HR 等非意图模板 layout 无 tree_edges 时必崩——E2E 实证）
	if len(t.Layout.TreeEdges) > 0 {
		if v := strings.TrimSpace(t.Layout.TreeEdges[0].Type); v != "" {
			s.treeEdgeType = v
		}
	}
	if !s.allowedEdges[s.treeEdgeType] && len(s.edgeTypes) > 0 {
		s.treeEdgeType = s.edgeTypes[0]
	}
	sources, targets := map[string]bool{}, map[string]bool{}
	for _, et := range t.EdgeTypes {
		if strings.TrimSpace(et.Type) != s.treeEdgeType {
			continue
		}
		for _, v := range et.SourceTypes {
			sources[strings.ToUpper(strings.TrimSpace(v))] = true
		}
		for _, v := range et.TargetTypes {
			targets[strings.ToUpper(strings.TrimSpace(v))] = true
		}
	}
	s.rootType, s.leafType = firstNonEmpty(s.NodeTypes...), lastOf(s.NodeTypes)
	var rootOnly, leafOnly []string
	for _, n := range s.NodeTypes {
		upper := strings.ToUpper(n)
		switch {
		case sources[upper] && !targets[upper]:
			rootOnly = append(rootOnly, n)
		case targets[upper] && !sources[upper]:
			leafOnly = append(leafOnly, n)
		}
	}
	if len(rootOnly) > 0 {
		s.rootType = rootOnly[0]
	}
	if len(leafOnly) > 0 {
		s.leafType = leafOnly[len(leafOnly)-1]
	}
	s.demoteType = s.leafType
	for _, n := range s.NodeTypes {
		if strings.ToUpper(n) != strings.ToUpper(s.rootType) {
			s.demoteType = n
			break
		}
	}

	s.fallbackEdge = "related_to"
	if !s.allowedEdges[s.fallbackEdge] {
		for _, e := range s.edgeTypes {
			if e != s.treeEdgeType {
				s.fallbackEdge = e
				break
			}
		}
	}
	if !s.allowedEdges[s.fallbackEdge] {
		s.fallbackEdge = s.treeEdgeType
	}
	for _, f := range s.nodeFields[s.leafType] {
		if f.Key == "scenes" {
			s.synthScenes = true
		}
	}
	return s
}

func lastOf(values []string) string {
	if len(values) == 0 {
		return ""
	}
	return values[len(values)-1]
}

// gbFallbackSchema mirrors the intent-graph-v4 declaration subset, so a
// missing/unreachable template snapshot degrades to the exact legacy
// behavior instead of failing the build.
func gbFallbackSchema() *gbTemplateSchema {
	tier := func(nodeRole string, extra ...gbTemplateFieldJSON) gbTemplateNodeTypeJSON {
		return gbTemplateNodeTypeJSON{
			Type: "",
			Fields: append([]gbTemplateFieldJSON{
				{Key: "title", Type: "string", Required: true},
				{Key: "func_id", Type: "string"},
				{Key: "node_role", Type: "enum", Required: true, Default: nodeRole},
			}, extra...),
		}
	}
	domain := tier("domain",
		gbTemplateFieldJSON{Key: "description", Type: "multiline"},
		gbTemplateFieldJSON{Key: "scope_in", Type: "tags", Required: true, Default: []any{}},
		gbTemplateFieldJSON{Key: "scope_out", Type: "tags"},
		gbTemplateFieldJSON{Key: "navigation_terms", Type: "tags"},
		gbTemplateFieldJSON{Key: "menu", Type: "string"},
		gbTemplateFieldJSON{Key: "business_objects", Type: "tags"},
		gbTemplateFieldJSON{Key: "policies", Type: "tags"},
		gbTemplateFieldJSON{Key: "observability", Type: "string"},
		gbTemplateFieldJSON{Key: "scenes", Type: "multiline"},
		gbTemplateFieldJSON{Key: "lifecycle", Type: "enum"},
	)
	domain.Type = "DOMAIN"
	category := domain
	category.Type = "CATEGORY"
	category.Fields = append([]gbTemplateFieldJSON(nil), domain.Fields...)
	category.Fields[2] = gbTemplateFieldJSON{Key: "node_role", Type: "enum", Required: true, Default: "category"}
	leaf := domain
	leaf.Type = "LEAF"
	leaf.Fields = append([]gbTemplateFieldJSON(nil), domain.Fields...)
	leaf.Fields[2] = gbTemplateFieldJSON{Key: "node_role", Type: "enum", Required: true, Default: "leaf"}
	tpl := gbTemplateJSON{
		TemplateID:      gbTemplateID,
		TemplateVersion: gbTemplateVersion,
		NodeTypes: []gbTemplateNodeTypeJSON{
			{
				Type: "ROOT",
				Fields: []gbTemplateFieldJSON{
					{Key: "title", Type: "string", Required: true},
					{Key: "func_id", Type: "string"},
					{Key: "node_role", Type: "enum", Required: true, Default: "root"},
					{Key: "lifecycle", Type: "enum"},
				},
			},
			domain, category, leaf,
		},
		EdgeTypes: []gbTemplateEdgeTypeJSON{
			{Type: "has_child", SourceTypes: []string{"ROOT", "DOMAIN", "CATEGORY"}, TargetTypes: []string{"DOMAIN", "CATEGORY", "LEAF"}},
			{Type: "same_as"},
			{Type: "confusable_with"},
			{Type: "related_to"},
		},
	}
	tpl.Layout.TreeEdges = append(tpl.Layout.TreeEdges, struct {
		Type string `json:"type"`
	}{Type: "has_child"})
	return tpl.toSchema()
}

// gbLoadAssetTemplateProfile fetches the asset's template snapshot and
// returns the "profile" section the template declares about itself (domain /
// capabilities / engine / generate rules / UI hints). The template JSON is
// the single mounting point for that domain knowledge — WeKnora keeps no
// per-template tables of its own. An unreachable snapshot or a template
// without a profile section returns nil with a warning instead of an error:
// the profile only steers family and capability routing, so losing it
// degrades to the KB-level fallback and must never block a build.
func (h *GraphBuilderProxyHandler) gbLoadAssetTemplateProfile(ctx context.Context, asset string) *types.GraphTemplateProfile {
	var tpl struct {
		Profile *types.GraphTemplateProfile `json:"profile"`
	}
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/template?asset="+asset, nil, &tpl); err != nil {
		logger.Warn(ctx, fmt.Sprintf(
			"[graph-builder orchestration] template snapshot of %s unavailable, profile not frozen: %v", asset, err))
		return nil
	}
	if tpl.Profile == nil {
		logger.Warn(ctx, fmt.Sprintf(
			"[graph-builder orchestration] template snapshot of %s declares no profile section, family routing falls back", asset))
		return nil
	}
	return tpl.Profile
}

// gbLoadAssetSchema fetches the asset's template snapshot and derives the
// normalization schema from it. The snapshot is authoritative: the asset was
// registered with a specific templateKey, and the release gate validates
// against the same snapshot, so builds stay consistent no matter what the
// template library looks like later.
func (h *GraphBuilderProxyHandler) gbLoadAssetSchema(ctx context.Context, asset string) (*gbTemplateSchema, error) {
	var tpl gbTemplateJSON
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/template?asset="+asset, nil, &tpl); err != nil {
		return nil, err
	}
	if len(tpl.NodeTypes) == 0 {
		return nil, fmt.Errorf("graph-builder template snapshot of %s declares no node types", asset)
	}
	return tpl.toSchema(), nil
}

// gbAssetRegistered reports whether the graph-builder asset already exists
// (a status probe failing for any reason counts as "not registered").
func (h *GraphBuilderProxyHandler) gbAssetRegistered(ctx context.Context, asset string) bool {
	var status struct {
		AssetID string `json:"assetId"`
	}
	return h.gbCall(ctx, http.MethodGet, "/api/org-graph/status?asset="+asset, nil, &status) == nil
}

// gbValidateTemplateKey checks a requested template key against the
// graph-builder template library so typos fail fast with a 400 instead of a
// 500 from asset registration. An unreachable library returns nil: the
// registration call will surface the real error.
func (h *GraphBuilderProxyHandler) gbValidateTemplateKey(ctx context.Context, key string) error {
	var library struct {
		Templates []struct {
			Key string `json:"key"`
		} `json:"templates"`
	}
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/templates", nil, &library); err != nil {
		return nil
	}
	for _, t := range library.Templates {
		if t.Key == key {
			return nil
		}
	}
	return apperrors.NewBadRequestError(fmt.Sprintf("graph-builder 模板 %q 不存在，请检查模板库", key))
}

// resolveKBTemplateBinding decides which template library key the KB's
// graph-builder asset is registered with. When the asset already exists, an
// explicitly requested template_key switches the asset's template snapshot
// (PATCH /assets) and is persisted on the KB, so a user template choice in the
// build drawer really takes effect. If no key is requested, the asset's bound
// template is kept. The chosen key is persisted on the KB before registration.
func (h *GraphBuilderProxyHandler) resolveKBTemplateBinding(ctx context.Context, kb *types.KnowledgeBase, requested, asset string) (string, error) {
	if kb == nil {
		return types.DefaultGraphTemplateKey, nil
	}
	key := strings.TrimSpace(requested)
	if h.gbAssetRegistered(ctx, asset) {
		if key != "" && key != strings.TrimSpace(kb.GraphTemplateKey) {
			// 用户在构建抽屉里显式切换了模板：资产快照必须同步换掉，
			// 否则抽取/保存/发布门禁仍按旧 schema 走，用户选择就成了假控件。
			if err := h.gbValidateTemplateKey(ctx, key); err != nil {
				return "", err
			}
			var switched struct {
				Updated bool `json:"updated"`
			}
			patchPath := "/api/org-graph/assets/" + asset
			if err := h.gbCall(ctx, http.MethodPatch, patchPath, gin.H{"templateKey": key}, &switched); err != nil {
				return "", fmt.Errorf("切换图谱模板失败: %w", err)
			}
			if _, err := h.kbHandler.service.SetGraphTemplateKey(ctx, kb.ID, key); err != nil {
				logger.Warn(ctx, fmt.Sprintf(
					"[graph-builder orchestration] persist switched template %q for KB %s failed: %v", key, kb.ID, err))
			}
			logger.Info(ctx, fmt.Sprintf(
				"[graph-builder orchestration] template switched to %q for asset %s", key, asset))
			return key, nil
		}
		// Legacy rows created before template profiles were frozen onto the KB
		// carry an empty profile and would resolve their family through the
		// key→family table (defaulting to intent) even when the asset was
		// actually built from an entity template. Hydrate the snapshot from the
		// asset and persist it so routing matches what built the graph.
		if kb.GraphTemplateProfile == nil {
			if profile := h.gbLoadAssetTemplateProfile(ctx, asset); profile != nil {
				if err := h.kbHandler.service.SetGraphTemplateProfile(ctx, kb.ID, profile); err != nil {
					logger.Warn(ctx, fmt.Sprintf(
						"[graph-builder orchestration] hydrate template profile for legacy KB %s failed: %v", kb.ID, err))
				} else {
					kb.GraphTemplateProfile = profile
				}
			}
		}
		return kb.EffectiveGraphTemplateKey(), nil
	}
	if key == "" {
		key = kb.EffectiveGraphTemplateKey()
	}
	if err := h.gbValidateTemplateKey(ctx, key); err != nil {
		return "", err
	}
	if key != strings.TrimSpace(kb.GraphTemplateKey) {
		if _, err := h.kbHandler.service.SetGraphTemplateKey(ctx, kb.ID, key); err != nil {
			// 落库失败不阻断建图：注册仍按该 key 进行，仅记录告警。
			logger.Warn(ctx, fmt.Sprintf(
				"[graph-builder orchestration] persist graph template key %q for KB %s failed: %v", key, kb.ID, err))
		}
	}
	return key, nil
}

// ---------------------------------------------------------------------------
// graph-builder REST client
// ---------------------------------------------------------------------------

// gbUpstreamError carries a non-2xx graph-builder response so callers can
// branch on the status code (e.g. the publish release gate's 409) and parse
// the original body instead of re-parsing the formatted message.
type gbUpstreamError struct {
	Method string
	Path   string
	Status int
	Body   string
}

func (e *gbUpstreamError) Error() string {
	return fmt.Sprintf("graph-builder %s %s: HTTP %d: %s", e.Method, e.Path, e.Status, e.Body)
}

// gbUpstreamConflict converts a 409 graph-builder response into a typed HTTP
// 409 AppError that carries the upstream body to the client (the release gate
// rejection includes the blockers detail: code/message/topRules). Returns nil
// when the error is not an upstream 409.
func gbUpstreamConflict(err error) *apperrors.AppError {
	var upstream *gbUpstreamError
	if !errors.As(err, &upstream) || upstream.Status != http.StatusConflict {
		return nil
	}
	message := "graph-builder request rejected (409)"
	code := ""
	var body map[string]any
	if json.Unmarshal([]byte(upstream.Body), &body) == nil {
		if errObj, ok := body["error"].(map[string]any); ok {
			if msg, ok := errObj["message"].(string); ok && strings.TrimSpace(msg) != "" {
				message = strings.TrimSpace(msg)
			}
			if c, ok := errObj["code"].(string); ok && strings.TrimSpace(c) != "" {
				code = strings.TrimSpace(c)
			}
		}
		if details, ok := body["details"]; ok && details != nil {
			if m, ok := details.(map[string]any); ok && code != "" {
				if _, exists := m["code"]; !exists {
					m["code"] = code
				}
			}
			return apperrors.NewConflictError(message).WithDetails(details)
		}
	}
	details := gin.H{"raw": upstream.Body}
	if code != "" {
		details["code"] = code
	}
	return apperrors.NewConflictError(message).WithDetails(details)
}

// gbCall performs one graph-builder call under the configured address. The
// upstream error body is passed through verbatim so operators see the real
// failure reason.
func (h *GraphBuilderProxyHandler) gbCall(ctx context.Context, method, path string, body any, out any) error {
	addr := strings.TrimSuffix(strings.TrimSpace(h.addr), "/")
	if addr == "" {
		return apperrors.NewServiceUnavailableError("GRAPH_BUILDER_ADDR is not configured")
	}
	var reader io.Reader
	if body != nil {
		buf, err := json.Marshal(body)
		if err != nil {
			return apperrors.NewInternalServerError(fmt.Sprintf("encode graph-builder request: %v", err))
		}
		reader = bytes.NewReader(buf)
	}
	req, err := http.NewRequestWithContext(ctx, method, addr+path, reader)
	if err != nil {
		return apperrors.NewInternalServerError(fmt.Sprintf("build graph-builder request: %v", err))
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if h.serviceToken != "" {
		req.Header.Set(graphBuilderTokenHeader, h.serviceToken)
	}
	resp, err := h.gbClient().Do(req)
	if err != nil {
		return apperrors.NewServiceUnavailableError(fmt.Sprintf("graph-builder %s %s unreachable: %v", method, path, err))
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8<<20))
	if err != nil {
		return apperrors.NewServiceUnavailableError(fmt.Sprintf("graph-builder %s %s read body: %v", method, path, err))
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return &gbUpstreamError{
			Method: method,
			Path:   path,
			Status: resp.StatusCode,
			Body:   strings.TrimSpace(string(raw)),
		}
	}
	if out == nil {
		return nil
	}
	var envelope struct {
		Success bool            `json:"success"`
		Data    json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(raw, &envelope); err != nil {
		return fmt.Errorf("graph-builder %s %s: decode response: %v", method, path, err)
	}
	if !envelope.Success {
		return fmt.Errorf("graph-builder %s %s: %s", method, path, strings.TrimSpace(string(raw)))
	}
	if len(envelope.Data) > 0 && out != nil {
		if err := json.Unmarshal(envelope.Data, out); err != nil {
			return fmt.Errorf("graph-builder %s %s: decode data: %v", method, path, err)
		}
	}
	return nil
}

// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// Async build task state. The synchronous build pipeline (pull chunks ->
// parse -> LLM extract -> save) is unchanged; the async wrapper runs it in a
// background goroutine with a detached context and reports coarse real stages.
// ---------------------------------------------------------------------------

type gbBuildTask struct {
	mu        sync.Mutex
	ID        string    `json:"task_id"`
	KBID      string    `json:"kb_id"`
	Status    string    `json:"status"`   // running | done | failed
	Stage     string    `json:"stage"`    // queued | loading | parsing | extracting | saving | done
	Progress  int       `json:"progress"` // 0..100, coarse real stage
	Message   string    `json:"message"`
	Result    gin.H     `json:"result,omitempty"`
	Error     string    `json:"error,omitempty"`
	StartedAt time.Time `json:"started_at"`
	UpdatedAt time.Time `json:"updated_at"`
}

func (t *gbBuildTask) update(stage string, progress int, message string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.Stage, t.Progress, t.Message = stage, progress, message
	t.UpdatedAt = time.Now()
}

func (t *gbBuildTask) snapshot() gbBuildTask {
	t.mu.Lock()
	defer t.mu.Unlock()
	cp := *t
	// Only hide the payload while the task is still running. Once done, the
	// frontend needs the result (node/edge counts, version hint) from this
	// same polling response to render the completion screen.
	if t.Status != "done" {
		cp.Result = nil
	}
	return cp
}

func (h *GraphBuilderProxyHandler) gbPutBuildTask(t *gbBuildTask) {
	h.buildTasks.Store(t.ID, t)
	// Lazy TTL sweep: prune finished tasks older than the retention window.
	now := time.Now()
	h.buildTasks.Range(func(key, value any) bool {
		old, ok := value.(*gbBuildTask)
		if !ok {
			return true
		}
		old.mu.Lock()
		stale := (old.Status == "done" || old.Status == "failed") && now.Sub(old.UpdatedAt) > gbBuildTaskTTL
		old.mu.Unlock()
		if stale {
			h.buildTasks.Delete(key)
		}
		return true
	})
}

// POST /kbs/{kbId}/build
// ---------------------------------------------------------------------------

func (h *GraphBuilderProxyHandler) BuildKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	// graph-builder keeps draft/version state on disk; two builds on the same
	// asset can otherwise interleave and produce duplicate draft versions.
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	grant, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor)
	if !ok {
		return
	}

	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	var req struct {
		DocumentIDs []string `json:"document_ids"`
		// TemplateKey selects the schema template for this KB. If the asset
		// already exists, requesting a different key switches its template
		// snapshot; empty keeps the KB's bound template (or the default).
		TemplateKey string `json:"template_key"`
		// Async asks the orchestration to return a task id and run the build
		// in the background. The synchronous path stays the default for API
		// clients that expect the full build result inline.
		Async bool `json:"async"`
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid build request body"))
		return
	}
	req.DocumentIDs = uniqueStrings(req.DocumentIDs)
	if len(req.DocumentIDs) == 0 || len(req.DocumentIDs) > 50 {
		_ = c.Error(apperrors.NewBadRequestError("document_ids must contain 1..50 document ids"))
		return
	}

	// Async mode: return a task id immediately and run the expensive pipeline
	// in the background. The request context is cancelled on return, so the
	// goroutine MUST use a detached context with its own timeout.
	if req.Async {
		task := &gbBuildTask{
			ID: uuid.NewString(), KBID: kbId, Status: "running", Stage: "queued",
			Progress: 0, Message: "queued", StartedAt: time.Now(), UpdatedAt: time.Now(),
		}
		h.gbPutBuildTask(task)
		go h.runBuildTask(context.Background(), task, grant, req.DocumentIDs, req.TemplateKey)
		c.JSON(http.StatusAccepted, gin.H{
			"success": true,
			"data":    gin.H{"task_id": task.ID, "status": "running"},
		})
		return
	}

	asset := gbAssetKey(kbId)
	templateKey, err := h.resolveKBTemplateBinding(ctx, grant.KnowledgeBase, req.TemplateKey, asset)
	if err != nil {
		_ = c.Error(err)
		return
	}
	if err := h.ensureGraphBuilderAsset(ctx, asset, kbId, templateKey); err != nil {
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, "graph-builder asset registration failed"))
		return
	}
	// Freeze the template profile snapshot onto the KB row. This runs after
	// ensureGraphBuilderAsset - not inside resolveKBTemplateBinding - because
	// the template endpoint resolves by asset, and on a first build the asset
	// only exists from registration onwards. Every build re-freezes, so a
	// template switched in resolveKBTemplateBinding swaps the snapshot in the
	// same request (otherwise family routing would keep answering for the old
	// template), and legacy rows without a snapshot self-heal on their next
	// build. Persistence failure only warns: a missing snapshot degrades the
	// family to its fallback, it is not a build-stopping fault.
	if profile := h.gbLoadAssetTemplateProfile(ctx, asset); profile != nil {
		if err := h.kbHandler.service.SetGraphTemplateProfile(ctx, kbId, profile); err != nil {
			logger.Warn(ctx, fmt.Sprintf(
				"[graph-builder orchestration] persist template profile snapshot for KB %s failed: %v", kbId, err))
		} else {
			// Keep the in-memory KB consistent so anything later in this
			// request reads the new family without a reload.
			grant.KnowledgeBase.GraphTemplateProfile = profile
		}
	}
	// The normalization schema always follows the asset's template snapshot,
	// never the request: save/publish validate against the same snapshot.
	schema, err := h.gbLoadAssetSchema(ctx, asset)
	if err != nil {
		_ = c.Error(gbReadError(err, "template schema unavailable"))
		return
	}

	// 1. Pull chunk text for every document, ordered by chunk index.
	var builder strings.Builder
	totalDocs := 0
	skippedDocs := 0
	for _, docID := range req.DocumentIDs {
		// Reaching the source cap means the remaining documents cannot be
		// represented. Count them and report them instead of silently
		// dropping them with a bare break.
		if builder.Len() >= gbMaxSourceChars {
			skippedDocs++
			continue
		}
		chunks, err := h.chunkRepo.ListChunksByKnowledgeID(ctx, grant.EffectiveTenantID, docID)
		if err != nil {
			_ = c.Error(apperrors.NewInternalServerError(fmt.Sprintf("load chunks of document %s: %v", docID, err)))
			return
		}
		sort.Slice(chunks, func(i, j int) bool { return chunks[i].ChunkIndex < chunks[j].ChunkIndex })
		var texts []string
		for _, ch := range chunks {
			// Only chunks that really belong to this KB (defence in depth:
			// the repo query is already tenant-scoped).
			if ch.KnowledgeBaseID != "" && kbId != "" && ch.KnowledgeBaseID != kbId {
				continue
			}
			if strings.TrimSpace(ch.Content) == "" {
				continue
			}
			texts = append(texts, ch.Content)
		}
		if len(texts) == 0 {
			continue
		}
		totalDocs++
		builder.WriteString(fmt.Sprintf("## 文档 %s\n\n", docID))
		builder.WriteString(strings.Join(texts, "\n\n"))
		builder.WriteString("\n\n")
	}
	sourceText := strings.TrimSpace(builder.String())
	if sourceText == "" || totalDocs == 0 {
		_ = c.Error(apperrors.NewBadRequestError("no text chunks found for the given documents"))
		return
	}
	var sourceTruncated bool
	sourceText, sourceTruncated = gbTruncateUTF8(sourceText, gbMaxSourceChars)
	if sourceTruncated || skippedDocs > 0 {
		logger.Warnf(ctx,
			"[graph-builder orchestration] source truncated kb_id=%s skipped_documents=%d chars=%d",
			kbId, skippedDocs, len(sourceText))
	}

	// 2. Assemble a minimal OOXML docx and hand it to parse-document (the
	// base64 channel that graph-builder is verified against).
	docxBytes, err := buildMinimalDocx(sourceText)
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError(fmt.Sprintf("assemble docx: %v", err)))
		return
	}
	var parsed struct {
		Text       string `json:"text"`
		Format     string `json:"format"`
		TotalChars int    `json:"totalLength"`
		Truncated  bool   `json:"truncated"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/parse-document", gin.H{
		"fileName": asset + ".docx",
		"base64":   base64.StdEncoding.EncodeToString(docxBytes),
	}, &parsed); err != nil {
		_ = c.Error(gbReadError(err, "parse document failed"))
		return
	}
	if strings.TrimSpace(parsed.Text) == "" {
		_ = c.Error(apperrors.NewInternalServerError("graph-builder parse-document returned empty text"))
		return
	}

	// 3. Real LLM extraction.
	var extracted struct {
		Entities  []gbExtractedEntity   `json:"entities"`
		Relations []gbExtractedRelation `json:"relations"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/extract", gin.H{
		"asset":    asset,
		"fileName": asset + ".md",
		"content":  parsed.Text,
	}, &extracted); err != nil {
		_ = c.Error(gbReadError(err, "extract graph failed"))
		return
	}

	// 4. Compose the graph document and store it as the asset draft.
	document := gbNormalizeDocument(gbBuildDocument(extracted.Entities, extracted.Relations, kbId, schema), schema)
	var saved struct {
		Saved   bool   `json:"saved"`
		AssetID string `json:"assetId"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/save", gin.H{
		"asset":    asset,
		"document": document,
	}, &saved); err != nil {
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, "save draft failed"))
		return
	}

	// 5. Draft display version: v0.{n}.0, n = archived drafts + 1.
	versionHint := gbDraftVersionHint(ctx, h, asset)

	// Counts reported to the frontend must be the saved graph document's real
	// node/edge numbers (after gbBuildDocument's orphan-edge drop and
	// gbNormalizeDocument's root/reachability repair), not the raw extract
	// report: the draft version row (registerRealBuild) and the canvas are
	// both fed from this response and must stay consistent with /versions.
	savedNodes := len(gbAsAnySlice(document["nodes"]))
	savedEdges := len(gbAsAnySlice(document["edges"]))

	logger.Info(ctx, fmt.Sprintf(
		"[graph-builder orchestration] build done kb_id=%s asset=%s documents=%d nodes=%d edges=%d",
		kbId, asset, totalDocs, savedNodes, savedEdges))
	c.JSON(http.StatusOK, gin.H{
		"success": true,
		"data": gin.H{
			"entity_count":      savedNodes,
			"relation_count":    savedEdges,
			"version_hint":      versionHint,
			"asset":             asset,
			"documents":         totalDocs,
			"chars":             len(parsed.Text),
			"truncated":         parsed.Truncated || sourceTruncated,
			"skipped_documents": skippedDocs,
		},
	})
}

// runBuildTask executes the real build pipeline off the request goroutine and
// publishes coarse stage progress into the task store. It mirrors BuildKBGraph
// step-for-step; on any failure the task is marked failed with the error text.
func (h *GraphBuilderProxyHandler) runBuildTask(
	base context.Context,
	task *gbBuildTask,
	grant *access.KBAccess,
	docIDs []string,
	requestedTemplate string,
) {
	ctx, cancel := context.WithTimeout(base, 10*time.Minute)
	defer cancel()
	kbId := task.KBID
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()

	finishFail := func(msg string) {
		task.mu.Lock()
		task.Status, task.Error, task.Message = "failed", msg, msg
		task.UpdatedAt = time.Now()
		task.mu.Unlock()
		logger.Errorf(ctx, "[graph-builder async build] failed kb_id=%s task=%s: %s", kbId, task.ID, msg)
	}

	task.update("loading", 10, "loading documents")
	asset := gbAssetKey(kbId)
	templateKey, err := h.resolveKBTemplateBinding(ctx, grant.KnowledgeBase, requestedTemplate, asset)
	if err != nil {
		finishFail(err.Error())
		return
	}
	if err := h.ensureGraphBuilderAsset(ctx, asset, kbId, templateKey); err != nil {
		finishFail(err.Error())
		return
	}
	// Freeze the template profile snapshot onto the KB row. This runs after
	// ensureGraphBuilderAsset - not inside resolveKBTemplateBinding - because
	// the template endpoint resolves by asset, and on a first build the asset
	// only exists from registration onwards. Every build re-freezes, so a
	// template switched in resolveKBTemplateBinding swaps the snapshot in the
	// same request (otherwise family routing would keep answering for the old
	// template), and legacy rows without a snapshot self-heal on their next
	// build. Persistence failure only warns: a missing snapshot degrades the
	// family to its fallback, it is not a build-stopping fault.
	if profile := h.gbLoadAssetTemplateProfile(ctx, asset); profile != nil {
		if err := h.kbHandler.service.SetGraphTemplateProfile(ctx, kbId, profile); err != nil {
			logger.Warn(ctx, fmt.Sprintf(
				"[graph-builder orchestration] persist template profile snapshot for KB %s failed: %v", kbId, err))
		} else {
			// Keep the in-memory KB consistent so anything later in this
			// request reads the new family without a reload.
			grant.KnowledgeBase.GraphTemplateProfile = profile
		}
	}
	schema, err := h.gbLoadAssetSchema(ctx, asset)
	if err != nil {
		finishFail("template schema unavailable: " + err.Error())
		return
	}

	var builder strings.Builder
	totalDocs, skippedDocs := 0, 0
	for _, docID := range docIDs {
		if builder.Len() >= gbMaxSourceChars {
			skippedDocs++
			continue
		}
		chunks, err := h.chunkRepo.ListChunksByKnowledgeID(ctx, grant.EffectiveTenantID, docID)
		if err != nil {
			finishFail(fmt.Sprintf("load chunks of document %s: %v", docID, err))
			return
		}
		sort.Slice(chunks, func(i, j int) bool { return chunks[i].ChunkIndex < chunks[j].ChunkIndex })
		var texts []string
		for _, ch := range chunks {
			if ch.KnowledgeBaseID != "" && kbId != "" && ch.KnowledgeBaseID != kbId {
				continue
			}
			if strings.TrimSpace(ch.Content) == "" {
				continue
			}
			texts = append(texts, ch.Content)
		}
		if len(texts) == 0 {
			continue
		}
		totalDocs++
		builder.WriteString(fmt.Sprintf("## 文档 %s\n\n", docID))
		builder.WriteString(strings.Join(texts, "\n\n"))
		builder.WriteString("\n\n")
	}
	sourceText := strings.TrimSpace(builder.String())
	if sourceText == "" || totalDocs == 0 {
		finishFail("no text chunks found for the given documents")
		return
	}
	var sourceTruncated bool
	sourceText, sourceTruncated = gbTruncateUTF8(sourceText, gbMaxSourceChars)

	task.update("parsing", 30, "parsing documents")
	docxBytes, err := buildMinimalDocx(sourceText)
	if err != nil {
		finishFail(fmt.Sprintf("assemble docx: %v", err))
		return
	}
	var parsed struct {
		Text       string `json:"text"`
		Format     string `json:"format"`
		TotalChars int    `json:"totalLength"`
		Truncated  bool   `json:"truncated"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/parse-document", gin.H{
		"fileName": asset + ".docx",
		"base64":   base64.StdEncoding.EncodeToString(docxBytes),
	}, &parsed); err != nil {
		finishFail(err.Error())
		return
	}
	if strings.TrimSpace(parsed.Text) == "" {
		finishFail("graph-builder parse-document returned empty text")
		return
	}

	// LLM extraction dominates wall time; there is no upstream progress feed.
	task.update("extracting", 55, "LLM extraction (may take several minutes for large documents)")
	var extracted struct {
		Entities  []gbExtractedEntity   `json:"entities"`
		Relations []gbExtractedRelation `json:"relations"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/extract", gin.H{
		"asset":    asset,
		"fileName": asset + ".md",
		"content":  parsed.Text,
	}, &extracted); err != nil {
		finishFail(err.Error())
		return
	}

	task.update("saving", 85, "saving graph draft")
	document := gbNormalizeDocument(gbBuildDocument(extracted.Entities, extracted.Relations, kbId, schema), schema)
	var saved struct {
		Saved   bool   `json:"saved"`
		AssetID string `json:"assetId"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/save", gin.H{
		"asset": asset, "document": document,
	}, &saved); err != nil {
		finishFail(err.Error())
		return
	}

	versionHint := gbDraftVersionHint(ctx, h, asset)
	savedNodes := len(gbAsAnySlice(document["nodes"]))
	savedEdges := len(gbAsAnySlice(document["edges"]))
	result := gin.H{
		"entity_count": savedNodes, "relation_count": savedEdges,
		"version_hint": versionHint, "asset": asset, "documents": totalDocs,
		"chars":     len(parsed.Text),
		"truncated": parsed.Truncated || sourceTruncated, "skipped_documents": skippedDocs,
	}
	task.mu.Lock()
	task.Status, task.Stage, task.Progress = "done", "done", 100
	task.Message, task.Result, task.UpdatedAt = "done", result, time.Now()
	task.mu.Unlock()
	logger.Infof(ctx, "[graph-builder async build] done kb_id=%s task=%s nodes=%d edges=%d",
		kbId, task.ID, savedNodes, savedEdges)
}

// GetBuildTask reports the real stage of an async build task. Access is
// checked at submit time; here we only require viewer + a well-formed id.
func (h *GraphBuilderProxyHandler) GetBuildTask(c *gin.Context, kbId, taskID string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	if !gbTaskIDPattern.MatchString(taskID) {
		_ = c.Error(apperrors.NewBadRequestError("invalid build task id"))
		return
	}
	value, ok := h.buildTasks.Load(taskID)
	if !ok {
		_ = c.Error(apperrors.NewNotFoundError("build task not found or expired"))
		return
	}
	t, ok := value.(*gbBuildTask)
	if !ok || t.KBID != kbId {
		_ = c.Error(apperrors.NewNotFoundError("build task not found or expired"))
		return
	}
	snap := t.snapshot()
	c.JSON(http.StatusOK, gin.H{"success": true, "data": snap})
}

// GetDeployStatus proxies graph-builder deploy-progress so the frontend can
// continue polling after publish returned 202 with a still-running deploy.
func (h *GraphBuilderProxyHandler) GetDeployStatus(c *gin.Context, kbId string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	asset := gbAssetKey(kbId)
	deployID := c.Query("deploy_id")
	if deployID == "" || !gbTaskIDPattern.MatchString(deployID) {
		_ = c.Error(apperrors.NewBadRequestError("invalid deploy_id"))
		return
	}
	var progress map[string]any
	if err := h.gbCall(c.Request.Context(), http.MethodGet,
		fmt.Sprintf("/api/org-graph/deploy-progress?asset=%s&deployId=%s",
			url.QueryEscape(asset), url.QueryEscape(deployID)), nil, &progress); err != nil {
		_ = c.Error(gbReadError(err, "deploy progress unavailable"))
		return
	}
	if progress == nil {
		progress = map[string]any{}
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": progress})
}

// gbNormalizeEntityName strips full-width/half-width commas and surrounding
// whitespace from extracted entity names. gbBuildDocument must apply it
// identically to node ids and edge endpoints: the edge loop validates
// source/target against nodeIDs, so any mismatch silently drops the edge.
func gbNormalizeEntityName(name string) string {
	return strings.TrimSpace(strings.ReplaceAll(strings.ReplaceAll(name, "，", ""), ",", ""))
}

// gbBuildDocument converts extractor output into the intent-graph-v4 document
// shape: nodes {id, type, properties{title, node_role, description, ...fields}},
// edges {id, type, source, target}. Orphan edges and self loops are dropped;
// unknown node/edge types are folded into the template enums derived from the
// asset's template snapshot.
func gbBuildDocument(entities []gbExtractedEntity, relations []gbExtractedRelation, kbId string, schema *gbTemplateSchema) gin.H {
	nodeIDs := make(map[string]bool, len(entities))
	nodes := make([]gin.H, 0, len(entities))
	for _, e := range entities {
		name := gbNormalizeEntityName(e.Name)
		if name == "" || nodeIDs[name] {
			continue
		}
		nodeIDs[name] = true
		nodeType := schema.canonNode(e.Type)
		allowed := schema.allowedProps(nodeType)
		props := gin.H{
			"title": name,
		}
		if allowed["node_role"] {
			props["node_role"] = strings.ToLower(nodeType)
		}
		if strings.TrimSpace(e.Description) != "" && allowed["description"] {
			props["description"] = strings.TrimSpace(e.Description)
		}
		for k, v := range e.Fields {
			if _, exists := props[k]; !exists && v != nil && allowed[k] {
				props[k] = v
			}
		}
		nodes = append(nodes, gin.H{"id": name, "type": nodeType, "properties": props})
	}

	edges := make([]gin.H, 0, len(relations))
	edgeCount := 0
	for _, r := range relations {
		source, target := gbNormalizeEntityName(r.Source), gbNormalizeEntityName(r.Target)
		if source == "" || target == "" || source == target || !nodeIDs[source] || !nodeIDs[target] {
			continue
		}
		edgeType := schema.canonEdge(r.Type)
		edges = append(edges, gin.H{
			"id":         fmt.Sprintf("edge-%d", edgeCount),
			"type":       edgeType,
			"source":     source,
			"target":     target,
			"properties": gin.H{},
		})
		edgeCount++
	}

	return gin.H{
		"template_ref": gin.H{"template_id": schema.TemplateID, "template_version": schema.TemplateVersion},
		"metadata": gin.H{
			"source":       "weknora",
			"kb_id":        kbId,
			"generated_at": time.Now().UTC().Format(time.RFC3339),
		},
		"nodes": nodes,
		"edges": edges,
	}
}

func gbNodeString(v any) string {
	s, _ := v.(string)
	return strings.TrimSpace(s)
}

// gbAsAnySlice normalises the node/edge collections regardless of their Go
// type ([]gin.H, []any, ...): builders emit []gin.H while loaded drafts decode
// into []any, and a failed type assertion would silently skip normalisation.
func gbAsAnySlice(v any) []any {
	switch t := v.(type) {
	case []any:
		return t
	case []gin.H:
		out := make([]any, len(t))
		for i, h := range t {
			// gin.H is a named map type: keep the dynamic type as
			// map[string]any or later assertions fail.
			out[i] = map[string]any(h)
		}
		return out
	default:
		b, err := json.Marshal(v)
		if err != nil {
			return nil
		}
		var out []any
		if json.Unmarshal(b, &out) != nil {
			return nil
		}
		return out
	}
}

func gbStringMap(v any) map[string]any {
	switch t := v.(type) {
	case map[string]any:
		return t
	case gin.H:
		return map[string]any(t)
	default:
		if v == nil {
			return nil
		}
		b, err := json.Marshal(v)
		if err != nil {
			return nil
		}
		var out map[string]any
		if json.Unmarshal(b, &out) != nil {
			return nil
		}
		return out
	}
}

func gbNextEdgeID(edges []map[string]any) int {
	next := 0
	for _, e := range edges {
		if suffix, ok := strings.CutPrefix(gbNodeString(e["id"]), "edge-"); ok {
			if v, err := strconv.Atoi(suffix); err == nil && v >= next {
				next = v + 1
			}
		}
	}
	return next
}

// gbRetypeNode enforces one node's type onto the template declaration:
// properties not declared for the new type are dropped (e.g. the ROOT tier of
// the intent template has no description/scenes/scope_in), title falls back to
// the node id, node_role is set from the type when declared, and required
// fields receive their template defaults (scope_in -> [] for the intent
// template). Used for type folding, ROOT promotion and extra-root demotion.
func gbRetypeNode(n map[string]any, nodeType string, schema *gbTemplateSchema) {
	n["type"] = nodeType
	allowed := schema.allowedProps(nodeType)
	props := gbStringMap(n["properties"])
	if props == nil {
		props = map[string]any{}
	}
	cleaned := make(map[string]any, len(props))
	for k, v := range props {
		if allowed[k] {
			cleaned[k] = v
		}
	}
	if allowed["title"] {
		if gbNodeString(cleaned["title"]) == "" {
			cleaned["title"] = gbNodeString(n["id"])
		}
	}
	if allowed["node_role"] {
		cleaned["node_role"] = strings.ToLower(nodeType)
	}
	for _, f := range schema.fields(nodeType) {
		if !f.Required {
			continue
		}
		if _, exists := cleaned[f.Key]; exists {
			continue
		}
		if f.Type == "tags" {
			cleaned[f.Key] = []any{}
			continue
		}
		if f.Default != nil {
			cleaned[f.Key] = f.Default
		}
	}
	n["properties"] = cleaned
}

// gbNormalizeDocument aligns a graph document with the asset's template
// snapshot and its release gate: commas are stripped from node ids/titles and
// edge endpoints (the same cleaning gbBuildDocument applies to extractor
// output — canvas edits and restored drafts may still carry raw names like
// "余额,查询"), unknown properties are dropped (ROOT must not carry a
// description), required fields receive template defaults (scope_in -> []),
// self-loop and orphan edges are removed (template rules allow_self_loop=
// false / no_orphan_edges), exactly one root-tier node exists, and every node
// becomes reachable from it by attaching the top of each component
// unreachable via the tree edge with a tree edge (the gate's G02 walk follows
// tree edges only, so a node connected merely by related_to/same_as would
// still be reported as 未挂树 — only component tops are re-parented to keep
// the hierarchy shallow). Scene synthesis only applies when the template's
// leaf tier declares a scenes field.
func gbNormalizeDocument(document gin.H, schema *gbTemplateSchema) gin.H {
	rawNodes := gbAsAnySlice(document["nodes"])
	rawEdges := gbAsAnySlice(document["edges"])
	nodes := make([]map[string]any, 0, len(rawNodes))
	for _, n := range rawNodes {
		if m, ok := n.(map[string]any); ok {
			nodes = append(nodes, m)
		}
	}
	edges := make([]map[string]any, 0, len(rawEdges))
	for _, e := range rawEdges {
		if m, ok := e.(map[string]any); ok {
			edges = append(edges, m)
		}
	}
	if len(nodes) == 0 {
		return document
	}

	// Strip commas from node ids/titles and edge endpoints. The rename map
	// keeps node ids and edge source/target consistent; when two ids collapse
	// onto the same cleaned name the later node keeps its raw id so node ids
	// stay unique.
	rename := map[string]string{}
	taken := map[string]bool{}
	for _, n := range nodes {
		id := gbNodeString(n["id"])
		clean := gbNormalizeEntityName(id)
		if clean == "" || taken[clean] {
			clean = id
		}
		taken[clean] = true
		if clean != id {
			rename[id] = clean
			n["id"] = clean
		}
		props := gbStringMap(n["properties"])
		if props != nil {
			if title := gbNodeString(props["title"]); title != "" {
				props["title"] = gbNormalizeEntityName(title)
			}
		}
	}
	for _, e := range edges {
		for _, k := range []string{"source", "target"} {
			if mapped := rename[gbNodeString(e[k])]; mapped != "" {
				e[k] = mapped
			}
		}
	}
	// Drop self-loop and orphan edges: the template rejects both
	// (allow_self_loop=false, no_orphan_edges) and a self-loop is also a G02
	// structural defect. Endpoint ids not present in the node set can only be
	// orphans after the rename pass.
	nodeIDs := make(map[string]bool, len(nodes))
	for _, n := range nodes {
		nodeIDs[gbNodeString(n["id"])] = true
	}
	keptEdges := edges[:0]
	for _, e := range edges {
		source, target := gbNodeString(e["source"]), gbNodeString(e["target"])
		if source == "" || target == "" || source == target || !nodeIDs[source] || !nodeIDs[target] {
			continue
		}
		keptEdges = append(keptEdges, e)
	}
	edges = keptEdges

	for _, n := range nodes {
		nodeType := schema.canonNode(gbNodeString(n["type"]))
		gbRetypeNode(n, nodeType, schema)
	}

	// Exactly one root-tier node: promote the highest out-degree node when
	// absent, demote the rest to the tier below the root (a root description
	// is not in the schema).
	var roots []map[string]any
	for _, n := range nodes {
		if strings.EqualFold(gbNodeString(n["type"]), schema.rootType) {
			roots = append(roots, n)
		}
	}
	if len(roots) == 0 {
		outDegree := map[string]int{}
		for _, e := range edges {
			outDegree[gbNodeString(e["source"])]++
		}
		best := nodes[0]
		for _, n := range nodes[1:] {
			if outDegree[gbNodeString(n["id"])] > outDegree[gbNodeString(best["id"])] {
				best = n
			}
		}
		gbRetypeNode(best, schema.rootType, schema)
		roots = []map[string]any{best}
	}
	rootID := gbNodeString(roots[0]["id"])
	for _, extra := range roots[1:] {
		gbRetypeNode(extra, schema.demoteType, schema)
	}

	// Attach the top of every component unreachable from the root to the root.
	// The adjacency follows tree edges only, mirroring the release gate's
	// G02 reachability walk: a node connected merely by related_to/same_as is
	// reported as 未挂树 by the gate and must be re-parented here too.
	reachable := map[string]bool{rootID: true}
	stack := []string{rootID}
	adj := map[string][]string{}
	for _, e := range edges {
		if gbNodeString(e["type"]) != schema.treeEdgeType {
			continue
		}
		adj[gbNodeString(e["source"])] = append(adj[gbNodeString(e["source"])], gbNodeString(e["target"]))
	}
	for len(stack) > 0 {
		cur := stack[len(stack)-1]
		stack = stack[:len(stack)-1]
		for _, t := range adj[cur] {
			if !reachable[t] {
				reachable[t] = true
				stack = append(stack, t)
			}
		}
	}
	unreachable := map[string]bool{}
	for _, n := range nodes {
		if id := gbNodeString(n["id"]); !reachable[id] {
			unreachable[id] = true
		}
	}
	if len(unreachable) > 0 {
		hasIncoming := map[string]bool{}
		for _, e := range edges {
			if gbNodeString(e["type"]) != schema.treeEdgeType {
				continue
			}
			if unreachable[gbNodeString(e["source"])] {
				hasIncoming[gbNodeString(e["target"])] = true
			}
		}
		next := gbNextEdgeID(edges)
		for _, n := range nodes {
			if id := gbNodeString(n["id"]); unreachable[id] && !hasIncoming[id] {
				edges = append(edges, map[string]any{
					"id":         fmt.Sprintf("edge-%d", next),
					"type":       schema.treeEdgeType,
					"source":     rootID,
					"target":     id,
					"properties": map[string]any{},
				})
				next++
			}
		}
	}

	// The release pipeline vectorizes scene materials and aborts without any
	// ("该文档没有可向量化的场景素材（无 LEAF.scenes）"). scenes is a multiline
	// string holding a JSON array of scene objects; the root must not carry
	// scenes. Synthesize one QUERY scene per leaf-tier node from the node's
	// own extracted title/description so deploy has real material. Templates
	// whose leaf tier does not declare a scenes field skip this entirely.
	if schema.synthScenes {
		for _, n := range nodes {
			if !strings.EqualFold(gbNodeString(n["type"]), schema.leafType) {
				continue
			}
			props := gbStringMap(n["properties"])
			if props == nil {
				props = map[string]any{}
			}
			if gbNodeString(props["scenes"]) != "" {
				continue
			}
			title := gbNodeString(props["title"])
			if title == "" {
				title = gbNodeString(n["id"])
			}
			desc := gbNodeString(props["description"])
			if desc == "" {
				desc = title
			}
			scene := []any{map[string]any{
				"scene_type": "QUERY",
				"semantic_definition": map[string]any{
					"intentType":  "QUERY",
					"userGoal":    title,
					"description": desc,
				},
				"retrieval_profile": map[string]any{
					"aliases": []any{title},
				},
			}}
			if b, err := json.Marshal(scene); err == nil {
				props["scenes"] = string(b)
			}
			n["properties"] = props
		}
	}

	outNodes := make([]any, len(nodes))
	for i, n := range nodes {
		outNodes[i] = n
	}
	outEdges := make([]any, len(edges))
	for i, e := range edges {
		outEdges[i] = e
	}
	document["nodes"] = outNodes
	document["edges"] = outEdges
	return document
}

// ensureGraphBuilderAsset registers the KB asset when it does not exist yet,
// binding it to the KB's resolved template key so the registration snapshots
// the chosen schema template.
func (h *GraphBuilderProxyHandler) ensureGraphBuilderAsset(ctx context.Context, asset, kbId, templateKey string) error {
	var status struct {
		AssetID string `json:"assetId"`
	}
	err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/status?asset="+asset, nil, &status)
	if err == nil {
		return nil // asset already registered: its template snapshot is authoritative
	}
	if key := strings.TrimSpace(templateKey); key == "" {
		templateKey = types.DefaultGraphTemplateKey
	}
	var registered struct {
		AssetID string `json:"assetId"`
		Created bool   `json:"created"`
	}
	if regErr := h.gbCall(ctx, http.MethodPost, "/api/org-graph/assets", gin.H{
		"assetId":     asset,
		"name":        "WeKnora KB " + kbId,
		"description": "WeKnora knowledge base graph asset",
		"templateKey": templateKey,
	}, &registered); regErr != nil {
		return fmt.Errorf("ensure asset %s failed: status check: %v; register: %v", asset, err, regErr)
	}
	return nil
}

// gbDraftVersionHint returns the display version of the current draft,
// numbered after the archived draft history.
func gbDraftVersionHint(ctx context.Context, h *GraphBuilderProxyHandler, asset string) string {
	_, n := gbDraftHistoryLen(ctx, h, asset)
	return fmt.Sprintf("v0.%d.0", n+1)
}

// gbDraftHistoryLen fetches the archived draft history; the second return is
// the number of archived drafts (0 when graph-builder is unreachable).
func gbDraftHistoryLen(ctx context.Context, h *GraphBuilderProxyHandler, asset string) ([]gbDraftHistoryItem, int) {
	var history struct {
		Items []gbDraftHistoryItem `json:"items"`
	}
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/draft-history?asset="+asset, nil, &history); err != nil {
		return nil, 0
	}
	return history.Items, len(history.Items)
}

type gbDraftHistoryItem struct {
	File    string `json:"file"`
	SavedAt string `json:"savedAt"`
	Nodes   int    `json:"nodes"`
	Edges   int    `json:"edges"`
}

// ---------------------------------------------------------------------------
// GET /kbs/{kbId}/graph — serve the graph-builder graph in the canvas
// loadGraph protocol shape
// ---------------------------------------------------------------------------

func (h *GraphBuilderProxyHandler) GetKBGraphData(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	data, err := h.gbLoadCanvasGraph(ctx, kbId, gbAssetKey(kbId))
	if err != nil {
		_ = c.Error(gbReadError(err, "graph data unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": data})
}

// QualityScanKBGraph proxies POST /quality/scan for the KB's asset. The
// document is taken from the request body (canvas state) or left empty so
// graph-builder scans its draft. The response passes through verbatim: the
// frontend renders the score card, layers and findings from it.
func (h *GraphBuilderProxyHandler) QualityScanKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid quality scan request body"))
		return
	}
	asset := gbAssetKey(kbId)
	// Drop caller-controlled asset scoping; the orchestration always scans
	// the KB's own asset.
	body := gin.H{"asset": asset}
	for k, v := range payload {
		if k == "asset" {
			continue
		}
		body[k] = v
	}
	var report json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/quality/scan", body, &report); err != nil {
		_ = c.Error(gbReadError(err, "quality scan unavailable"))
		return
	}
	// Record one history row so the quality tab can render score trends.
	// graph-builder only keeps latest.json (prune=1); WeKnora owns history.
	// Failures are logged and never fail the scan itself — history is an
	// observability add-on, not a gate.
	h.gbRecordScanHistory(c, kbId, report)
	// graph-builder returns the bare report; wrap it into the WeKnora
	// {success, data} envelope so the frontend parses one shape everywhere.
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(report)})
}

// gbScanHistoryRow is the persistent shape of one recorded quality scan.
type gbScanHistoryRow struct {
	ID              int64  `json:"id"`
	TenantID        int64  `json:"-"`
	KBID            string `json:"kbId"`
	ScanID          string `json:"scanId"`
	GeneratedAt     string `json:"generatedAt"`
	Overall         int    `json:"overall"`
	Grade           string `json:"grade"`
	DimensionScores string `json:"-"` // JSON array text from the report
	FindingCount    int    `json:"findingCount"`
	ModelSource     string `json:"modelSource"`
	Operator        string `json:"operator"`
	CreatedAt       string `json:"createdAt"`
}

// gbRecordScanHistory extracts the score summary fields the history list
// needs from the raw scan report and inserts one graph_quality_scans row.
// Everything is best-effort: a malformed or partial report still records
// what it can, and a DB failure only logs.
func (h *GraphBuilderProxyHandler) gbRecordScanHistory(c *gin.Context, kbId string, report json.RawMessage) {
	if h.qualityDB == nil {
		return
	}
	var r struct {
		ScanID      string `json:"scanId"`
		GeneratedAt string `json:"generatedAt"`
		ModelSource string `json:"modelSource"`
		Score       struct {
			Overall    int    `json:"overall"`
			Grade      string `json:"grade"`
			Dimensions []struct {
				Key     string `json:"key"`
				Score   int    `json:"score"`
				Skipped bool   `json:"skipped"`
			} `json:"dimensions"`
		} `json:"score"`
		Findings []json.RawMessage `json:"findings"`
	}
	if err := json.Unmarshal(report, &r); err != nil {
		logger.Warnf(c.Request.Context(),
			"[GraphBuilderProxy] scan history: unparseable report, skipped (%v)", err)
		return
	}
	tenantID := int64(0)
	if caller, ok := c.Request.Context().Value(types.UserContextKey).(*types.User); ok && caller != nil {
		tenantID = int64(caller.TenantID)
	} else {
		return
	}
	dims, err := json.Marshal(r.Score.Dimensions)
	if err != nil {
		dims = []byte("[]")
	}
	if err = h.qualityDB.Exec(
		`INSERT INTO graph_quality_scans
		   (tenant_id, kb_id, scan_id, generated_at, overall, grade,
		    dimension_scores, finding_count, model_source, operator, created_at)
		 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())`,
		tenantID, kbId, r.ScanID, r.GeneratedAt, r.Score.Overall, r.Score.Grade,
		string(dims), len(r.Findings), r.ModelSource,
		callerEmail(c)).Error; err != nil {
		logger.Warnf(c.Request.Context(),
			"[GraphBuilderProxy] scan history insert failed (scan continues): %v", err)
	}
}

// callerEmail extracts the operator email for the history row.
func callerEmail(c *gin.Context) string {
	if caller, ok := c.Request.Context().Value(types.UserContextKey).(*types.User); ok && caller != nil {
		return caller.Email
	}
	return ""
}

// GetQualityScanHistory lists the recorded scans for the KB, newest first.
// Viewer role: history is read-only telemetry about quality, not graph data.
func (h *GraphBuilderProxyHandler) GetQualityScanHistory(c *gin.Context, kbId string) {
	grant, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer)
	if !ok {
		return
	}
	if h.qualityDB == nil {
		c.JSON(http.StatusOK, gin.H{"success": true, "data": gin.H{"items": []any{}}})
		return
	}
	tenantID := int64(0)
	if caller, ok := c.Request.Context().Value(types.UserContextKey).(*types.User); ok && caller != nil {
		tenantID = int64(caller.TenantID)
	}
	rows, err := h.qualityDB.Raw(
		`SELECT id, scan_id, generated_at, overall, grade, dimension_scores,
		        finding_count, model_source, operator, created_at
		   FROM graph_quality_scans
		  WHERE tenant_id = ? AND kb_id = ?
		  ORDER BY created_at DESC
		  LIMIT 100`, tenantID, kbId).Rows()
	if err != nil {
		_ = c.Error(gbReadError(err, "quality history unavailable"))
		return
	}
	defer rows.Close()
	items := []map[string]any{}
	for rows.Next() {
		var id int64
		var scanID, generatedAt, grade, dims, modelSource, operator string
		var overall, findingCount int
		var createdAt time.Time
		if err := rows.Scan(&id, &scanID, &generatedAt, &overall, &grade, &dims,
			&findingCount, &modelSource, &operator, &createdAt); err != nil {
			continue
		}
		var dimList []map[string]any
		_ = json.Unmarshal([]byte(dims), &dimList)
		items = append(items, map[string]any{
			"id":          id,
			"scanId":      scanID,
			"generatedAt": generatedAt,
			"overall":     overall,
			"grade":       grade,
			"dimensions":  dimList,
			"findingCount": findingCount,
			"modelSource": modelSource,
			"operator":    operator,
			"createdAt":    createdAt,
		})
	}
	_ = grant // grant checked above; only used for access control
	c.JSON(http.StatusOK, gin.H{"success": true, "data": gin.H{"items": items}})
}

// ReleaseGateKBGraph proxies POST /release-gate for the KB's asset. The
// canvas document travels in the request body; asset scoping is forced to
// the KB's own asset. Used by the publish confirmation dialog to preview
// blockers/warnings before the actual publish.
func (h *GraphBuilderProxyHandler) ReleaseGateKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid release gate request body"))
		return
	}
	// The gate validates the caller's canvas document; when the request omits
	// it, fall back to the stored draft so a gate check works straight from
	// the quality tab without loading the canvas first.
	asset := gbAssetKey(kbId)
	body := gin.H{"asset": asset}
	for k, v := range payload {
		if k == "asset" {
			continue
		}
		body[k] = v
	}
	if _, hasDoc := payload["document"]; !hasDoc {
		// Load the stored draft: canvas shape first, then the same
		// canvas->document conversion save-draft uses, so the gate sees
		// exactly what the next publish would send.
		canvas, err := h.gbLoadCanvasGraph(ctx, kbId, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "release gate unavailable"))
			return
		}
		schema, err := h.gbLoadAssetSchema(ctx, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "release gate unavailable"))
			return
		}
		toMaps := func(v any) []map[string]any {
			out := []map[string]any{}
			for _, item := range gbAsAnySlice(v) {
				if m, ok := item.(map[string]any); ok {
					out = append(out, m)
				}
			}
			return out
		}
		body["document"] = gbNormalizeDocument(gbCanvasDocument(
			toMaps(canvas["nodes"]), toMaps(canvas["edges"]), kbId, schema), schema)
	}
	var gate json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/release-gate", body, &gate); err != nil {
		_ = c.Error(gbReadError(err, "release gate unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(gate)})
}

// GetQualityIgnores proxies GET /quality/ignores for the KB's asset.
func (h *GraphBuilderProxyHandler) GetQualityIgnores(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	asset := gbAssetKey(kbId)
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/quality/ignores?asset="+url.QueryEscape(asset), nil, &out); err != nil {
		_ = c.Error(gbReadError(err, "quality ignores unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// UpdateQualityIgnore proxies POST /quality/ignores (add/remove rule or
// finding exemptions) for the KB's asset. The operator field is filled with
// the authenticated user so the graph-builder audit trail tracks who waived.
func (h *GraphBuilderProxyHandler) UpdateQualityIgnore(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid quality ignore request body"))
		return
	}
	body := gin.H{"asset": gbAssetKey(kbId)}
	for k, v := range payload {
		if k == "asset" || k == "operator" {
			continue
		}
		body[k] = v
	}
	if caller, ok := ctx.Value(types.UserContextKey).(*types.User); ok && caller != nil {
		body["operator"] = caller.Email
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/quality/ignores", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "quality ignore update unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// gbQualityBody decodes a quality-pipeline request body into a map with the
// asset field stripped (the orchestration always targets the KB's own asset)
// and the operator forced to the authenticated user email.
func (h *GraphBuilderProxyHandler) gbQualityBody(c *gin.Context, kbId string, limit int64) (gin.H, bool) {
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, limit)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid request body"))
		return nil, false
	}
	body := gin.H{"asset": gbAssetKey(kbId)}
	for k, v := range payload {
		if k == "asset" || k == "operator" {
			continue
		}
		body[k] = v
	}
	if caller, ok := c.Request.Context().Value(types.UserContextKey).(*types.User); ok && caller != nil {
		body["operator"] = caller.Email
	}
	return body, true
}

// StartEnhanceProposals kicks off the async LLM enhancement-proposal task for
// the KB's asset and returns {taskId, status:"running"}.
func (h *GraphBuilderProxyHandler) StartEnhanceProposals(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	body, ok := h.gbQualityBody(c, kbId, 8<<20)
	if !ok {
		return
	}
	body["async"] = true
	var started struct {
		TaskID string `json:"taskId"`
		Status string `json:"status"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/enhance/proposals", body, &started); err != nil {
		_ = c.Error(gbReadError(err, "enhance proposals unavailable"))
		return
	}
	if started.TaskID != "" {
		h.enhanceTasks.Store(started.TaskID, kbId)
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": started})
}

// GetEnhanceTask polls the async proposal task and returns its progress or
// the finished proposals. Task ids are opaque graph-builder tokens; the KB
// grant was already checked when the task was started through this proxy.
func (h *GraphBuilderProxyHandler) GetEnhanceTask(c *gin.Context, kbId, taskID string) {
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	if !gbTaskIDPattern.MatchString(taskID) {
		_ = c.Error(apperrors.NewBadRequestError("invalid enhance task id"))
		return
	}
	// A task id is opaque, so the request path alone cannot prove the task
	// belongs to this KB. Check the local start record before touching upstream
	// so a mismatched KB never reaches another KB's task.
	if owner, ok := h.enhanceTasks.Load(taskID); ok && owner != kbId {
		_ = c.Error(apperrors.NewNotFoundError("enhance task not found"))
		return
	}
	var task json.RawMessage
	if err := h.gbCall(c.Request.Context(), http.MethodGet,
		"/api/org-graph/enhance/proposals/task?taskId="+url.QueryEscape(taskID), nil, &task); err != nil {
		_ = c.Error(gbReadError(err, "enhance task unavailable"))
		return
	}
	// Also verify the asset recorded on the upstream task itself (covers a
	// sidecar restart that lost the local start record).
	var meta struct {
		AssetID string `json:"assetId"`
		Asset   string `json:"asset"`
		Status  string `json:"status"`
	}
	if json.Unmarshal(task, &meta) == nil {
		asset := gbAssetKey(kbId)
		upstreamAsset := strings.TrimSpace(firstNonEmpty(meta.AssetID, meta.Asset))
		if upstreamAsset != "" && upstreamAsset != asset {
			_ = c.Error(apperrors.NewNotFoundError("enhance task not found"))
			return
		}
		switch strings.ToLower(meta.Status) {
		case "done", "completed", "failed", "error", "cancelled", "canceled":
			h.enhanceTasks.Delete(taskID)
		}
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(task)})
}

// DecideReview submits review decisions (accept/reject/edit/skip) for the
// proposals of one review session.
func (h *GraphBuilderProxyHandler) DecideReview(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	body, ok := h.gbQualityBody(c, kbId, 4<<20)
	if !ok {
		return
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/reviews/decide", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "review decide unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// ApplyReview lands the accepted decisions on the draft (save=true) and
// returns the per-proposal apply report plus the updated document.
func (h *GraphBuilderProxyHandler) ApplyReview(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	body, ok := h.gbQualityBody(c, kbId, 8<<20)
	if !ok {
		return
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/reviews/apply", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "review apply unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// NodeReview proxies the per-element AI field review (graph-builder tools
// endpoint). The element under review (node/edge JSON) travels in the body;
// assetId is forced to the KB's own asset. LLM-heavy: the upstream timeout
// is the governing one, the gbCall client allows 180s+.
func (h *GraphBuilderProxyHandler) NodeReview(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 2<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid node review request body"))
		return
	}
	body := gin.H{"assetId": gbAssetKey(kbId)}
	for k, v := range payload {
		if k == "assetId" {
			continue
		}
		body[k] = v
	}
	// The tools endpoint returns a bare payload (no {success,data} wrapper),
	// which gbCall rejects; issue the raw request here instead.
	addr := strings.TrimSuffix(strings.TrimSpace(h.addr), "/")
	if addr == "" {
		_ = c.Error(apperrors.NewServiceUnavailableError("GRAPH_BUILDER_ADDR is not configured"))
		return
	}
	buf, err := json.Marshal(body)
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("encode node review request"))
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, addr+"/api/graph-builder/tools/node-review", bytes.NewReader(buf))
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("build node review request"))
		return
	}
	req.Header.Set("Content-Type", "application/json")
	if h.serviceToken != "" {
		req.Header.Set(graphBuilderTokenHeader, h.serviceToken)
	}
	resp, err := h.gbClient().Do(req)
	if err != nil {
		_ = c.Error(apperrors.NewServiceUnavailableError(fmt.Sprintf("node review upstream: %v", err)))
		return
	}
	defer resp.Body.Close()
	raw2, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		_ = c.Error(apperrors.NewServiceUnavailableError("node review read body"))
		return
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		_ = c.Error(gbReadError(&gbUpstreamError{
			Method: http.MethodPost,
			Path:   "/api/graph-builder/tools/node-review",
			Status: resp.StatusCode,
			Body:   string(raw2),
		}, "node review failed"))
		return
	}
	c.Data(http.StatusOK, "application/json", []byte(`{"success":true,"data":`+string(raw2)+`}`))
}

// GetDraftHistory proxies GET /draft-history: the archived snapshots taken
// before every draft overwrite (graph-builder keeps the last 30).
func (h *GraphBuilderProxyHandler) GetDraftHistory(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	asset := gbAssetKey(kbId)
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/draft-history?asset="+url.QueryEscape(asset), nil, &out); err != nil {
		_ = c.Error(gbReadError(err, "draft history unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// RestoreDraftSnapshot proxies POST /draft-restore: the current draft is
// archived first, then the chosen snapshot becomes the working draft.
func (h *GraphBuilderProxyHandler) RestoreDraftSnapshot(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	var req struct {
		File string `json:"file"`
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil || strings.TrimSpace(req.File) == "" {
		_ = c.Error(apperrors.NewBadRequestError("file is required"))
		return
	}
	// Snapshots are upstream-managed filenames; reject anything that could
	// traverse or inject before forwarding.
	if !gbSnapshotFilePattern.MatchString(req.File) {
		_ = c.Error(apperrors.NewBadRequestError("invalid snapshot file name"))
		return
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/draft-restore", gin.H{
		"asset": gbAssetKey(kbId),
		"file":  req.File,
	}, &out); err != nil {
		_ = c.Error(gbReadError(err, "draft restore unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// gbVersionPattern constrains version tokens (org-graph-v3, v0.4.0, draft).
var gbVersionPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)

// GetVersionDiff proxies GET /assets/{asset}/diff?from=&to= for the KB's
// asset. Both version tokens are validated before forwarding.
func (h *GraphBuilderProxyHandler) GetVersionDiff(c *gin.Context, kbId, from string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	if !gbVersionPattern.MatchString(from) {
		_ = c.Error(apperrors.NewBadRequestError("invalid from version"))
		return
	}
	to := strings.TrimSpace(c.Query("to"))
	if to != "" && !gbVersionPattern.MatchString(to) {
		_ = c.Error(apperrors.NewBadRequestError("invalid to version"))
		return
	}
	// to empty = upstream resolves the asset's active published version;
	// from must be a published version token (org-graph-vN) — the drawer
	// only offers published rows.
	q := "/api/org-graph/assets/" + url.PathEscape(gbAssetKey(kbId)) + "/diff?from=" + url.QueryEscape(from)
	if to != "" {
		q += "&to=" + url.QueryEscape(to)
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, q, nil, &out); err != nil {
		_ = c.Error(gbReadError(err, "version diff unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// ValidateKBGraph proxies POST /validate (asset validator + template
// validator) against the request document, falling back to the stored
// draft. Runs before saving so schema errors surface pre-save.
func (h *GraphBuilderProxyHandler) ValidateKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid validate request body"))
		return
	}
	asset := gbAssetKey(kbId)
	body := gin.H{"asset": asset}
	for k, v := range payload {
		if k == "asset" {
			continue
		}
		body[k] = v
	}
	if _, hasDoc := payload["document"]; !hasDoc {
		canvas, err := h.gbLoadCanvasGraph(ctx, kbId, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "validate unavailable"))
			return
		}
		schema, err := h.gbLoadAssetSchema(ctx, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "validate unavailable"))
			return
		}
		toMaps := func(v any) []map[string]any {
			out := []map[string]any{}
			for _, item := range gbAsAnySlice(v) {
				if m, ok := item.(map[string]any); ok {
					out = append(out, m)
				}
			}
			return out
		}
		body["document"] = gbNormalizeDocument(gbCanvasDocument(
			toMaps(canvas["nodes"]), toMaps(canvas["edges"]), kbId, schema), schema)
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/validate", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "validate unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// ExportSourceModel proxies POST /source-model/export and streams the xlsx
// blob back with its Content-Disposition, so the browser download keeps the
// upstream-provided filename.
func (h *GraphBuilderProxyHandler) ExportSourceModel(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	var req struct {
		Scope    string `json:"scope"`
		Version  string `json:"version"`
		FileName string `json:"fileName"`
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil {
		req = struct {
			Scope    string `json:"scope"`
			Version  string `json:"version"`
			FileName string `json:"fileName"`
		}{}
	}
	if req.Version != "" && !gbVersionPattern.MatchString(req.Version) {
		_ = c.Error(apperrors.NewBadRequestError("invalid version"))
		return
	}
	if req.Scope == "" {
		req.Scope = "draft"
	}
	// Raw request: the response is a binary spreadsheet, not the JSON
	// envelope gbCall requires.
	addr := strings.TrimSuffix(strings.TrimSpace(h.addr), "/")
	if addr == "" {
		_ = c.Error(apperrors.NewServiceUnavailableError("GRAPH_BUILDER_ADDR is not configured"))
		return
	}
	body := gin.H{"asset": gbAssetKey(kbId), "scope": req.Scope}
	if req.Version != "" {
		body["version"] = req.Version
	}
	if req.FileName != "" {
		body["fileName"] = req.FileName
	}
	buf, err := json.Marshal(body)
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("encode export request"))
		return
	}
	upReq, err := http.NewRequestWithContext(ctx, http.MethodPost, addr+"/api/org-graph/source-model/export", bytes.NewReader(buf))
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("build export request"))
		return
	}
	upReq.Header.Set("Content-Type", "application/json")
	if h.serviceToken != "" {
		upReq.Header.Set(graphBuilderTokenHeader, h.serviceToken)
	}
	resp, err := h.gbClient().Do(upReq)
	if err != nil {
		_ = c.Error(apperrors.NewServiceUnavailableError(fmt.Sprintf("source export upstream: %v", err)))
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		_ = c.Error(gbReadError(&gbUpstreamError{
			Method: http.MethodPost,
			Path:   "/api/org-graph/source-model/export",
			Status: resp.StatusCode,
			Body:   string(raw),
		}, "source export failed"))
		return
	}
	for _, h2 := range []string{"Content-Disposition", "X-Source-Scope", "X-Source-Digest"} {
		if v := resp.Header.Get(h2); v != "" {
			// graph-builder 对两个 X-Source-* 头做了 URL 百分号编码（scope 含中文/
			// 空格时也会被编码），转给前端前解回原值；Content-Disposition 保持原样。
			if h2 == "X-Source-Scope" || h2 == "X-Source-Digest" {
				if decoded, uerr := url.QueryUnescape(v); uerr == nil {
					v = decoded
				}
			}
			c.Header(h2, v)
		}
	}
	c.Status(http.StatusOK)
	c.Header("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
	_, _ = io.Copy(c.Writer, resp.Body)
}

// AuditStreamKBGraph proxies POST /api/org-graph/audit-stream: an SSE stream
// of per-batch LLM audit findings. The response is text/event-stream with
// data: <json> frames; HTTP status is always 200 upstream, failures arrive
// as error events. Streamed through verbatim with flushing per read.
func (h *GraphBuilderProxyHandler) AuditStreamKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	var payload map[string]json.RawMessage
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid audit stream request body"))
		return
	}
	asset := gbAssetKey(kbId)
	body := gin.H{"asset": asset}
	for k, v := range payload {
		if k == "asset" {
			continue
		}
		body[k] = v
	}
	// document fallback: load the stored draft (same conversion the gate uses)
	if _, hasDoc := payload["document"]; !hasDoc {
		canvas, err := h.gbLoadCanvasGraph(ctx, kbId, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "audit stream unavailable"))
			return
		}
		schema, err := h.gbLoadAssetSchema(ctx, asset)
		if err != nil {
			_ = c.Error(gbReadError(err, "audit stream unavailable"))
			return
		}
		toMaps := func(v any) []map[string]any {
			out := []map[string]any{}
			for _, item := range gbAsAnySlice(v) {
				if m, ok := item.(map[string]any); ok {
					out = append(out, m)
				}
			}
			return out
		}
		body["document"] = gbNormalizeDocument(gbCanvasDocument(
			toMaps(canvas["nodes"]), toMaps(canvas["edges"]), kbId, schema), schema)
	}

	addr := strings.TrimSuffix(strings.TrimSpace(h.addr), "/")
	if addr == "" {
		_ = c.Error(apperrors.NewServiceUnavailableError("GRAPH_BUILDER_ADDR is not configured"))
		return
	}
	buf, err := json.Marshal(body)
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("encode audit stream request"))
		return
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, addr+"/api/org-graph/audit-stream", bytes.NewReader(buf))
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError("build audit stream request"))
		return
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "text/event-stream")
	if h.serviceToken != "" {
		req.Header.Set(graphBuilderTokenHeader, h.serviceToken)
	}
	// SSE upstream: a long-lived LLM stream; bypass the timeout client.
	client := &http.Client{}
	resp, err := client.Do(req)
	if err != nil {
		_ = c.Error(apperrors.NewServiceUnavailableError(fmt.Sprintf("audit stream upstream: %v", err)))
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		raw2, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
		_ = c.Error(gbReadError(&gbUpstreamError{
			Method: http.MethodPost,
			Path:   "/api/org-graph/audit-stream",
			Status: resp.StatusCode,
			Body:   string(raw2),
		}, "audit stream failed"))
		return
	}
	// SSE headers; the exact content type (with the "; charset=utf-8" spacing)
	// is part of the upstream contract - pass it through.
	if ct := resp.Header.Get("Content-Type"); ct != "" {
		c.Header("Content-Type", ct)
	} else {
		c.Header("Content-Type", "text/event-stream; charset=utf-8")
	}
	c.Header("Cache-Control", "no-cache")
	c.Header("X-Accel-Buffering", "no")
	c.Status(http.StatusOK)
	flusher, _ := c.Writer.(http.Flusher)
	buf2 := make([]byte, 8192)
	for {
		n, rerr := resp.Body.Read(buf2)
		if n > 0 {
			if _, werr := c.Writer.Write(buf2[:n]); werr != nil {
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
		}
		if rerr != nil {
			if !errors.Is(rerr, io.EOF) {
				logger.Warnf(ctx, "[graph-builder orchestration] audit stream read failed kb_id=%s: %v", kbId, rerr)
				frame, _ := json.Marshal(gin.H{
					"type":  "error",
					"error": gin.H{"message": "audit stream interrupted: " + rerr.Error()},
				})
				_, _ = c.Writer.Write([]byte("data: " + string(frame) + "\n\n"))
				if flusher != nil {
					flusher.Flush()
				}
			}
			return
		}
	}
}

// gbLoadCanvasGraph fetches the asset graph from graph-builder and renders it
// in the canvas loadGraph protocol shape {meta, nodes, edges}. The payload is
// shared by GET /graph and POST /rollback responses. Node properties pass
// through as "props" so canvas edits round-trip without data loss.
func (h *GraphBuilderProxyHandler) gbLoadCanvasGraph(ctx context.Context, kbId, asset string) (gin.H, error) {
	var loaded struct {
		Nodes       []json.RawMessage `json:"nodes"`
		Edges       []json.RawMessage `json:"edges"`
		Metadata    map[string]any    `json:"metadata"`
		TemplateRef map[string]any    `json:"template_ref"`
		IsStarter   bool              `json:"is_starter"`
		LoadedFrom  string            `json:"loaded_from"`
	}
	// Propagate upstream failures verbatim: gbReadError distinguishes a real
	// outage (503) from an asset that simply has no graph yet (404). The old
	// wrapper labelled every error "graph not built yet" and made the
	// frontend render demo data during an outage.
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/load?asset="+asset, nil, &loaded); err != nil {
		return nil, err
	}
	if loaded.IsStarter || (len(loaded.Nodes) == 0 && len(loaded.Edges) == 0) {
		return nil, errGraphNotBuilt
	}

	nodes := make([]gin.H, 0, len(loaded.Nodes))
	for _, raw := range loaded.Nodes {
		var n struct {
			ID         string         `json:"id"`
			Type       string         `json:"type"`
			Properties map[string]any `json:"properties"`
		}
		if json.Unmarshal(raw, &n) != nil {
			continue
		}
		name := n.ID
		description := ""
		if n.Properties != nil {
			if v, ok := n.Properties["title"].(string); ok && v != "" {
				name = v
			}
			if v, ok := n.Properties["description"].(string); ok {
				description = v
			}
		}
		props := map[string]any{}
		if n.Properties != nil {
			for k, v := range n.Properties {
				props[k] = v
			}
		}
		nodes = append(nodes, gin.H{
			"id":          n.ID,
			"type":        n.Type,
			"name":        name,
			"description": description,
			"props":       props,
		})
	}
	edges := make([]gin.H, 0, len(loaded.Edges))
	for _, raw := range loaded.Edges {
		var e struct {
			ID         string         `json:"id"`
			Type       string         `json:"type"`
			Source     string         `json:"source"`
			Target     string         `json:"target"`
			Properties map[string]any `json:"properties"`
		}
		if json.Unmarshal(raw, &e) != nil {
			continue
		}
		props := map[string]any{}
		if e.Properties != nil {
			for k, v := range e.Properties {
				props[k] = v
			}
		}
		edges = append(edges, gin.H{"id": e.ID, "type": e.Type, "source": e.Source, "target": e.Target, "props": props})
	}

	status := "published"
	version := ""
	switch loaded.LoadedFrom {
	case "draft":
		status = "draft"
		_, n := gbDraftHistoryLen(ctx, h, asset)
		version = fmt.Sprintf("v0.%d.0", n+1)
	case "version":
		var st struct {
			ActiveVersion string `json:"activeVersion"`
		}
		if h.gbCall(ctx, http.MethodGet, "/api/org-graph/status?asset="+asset, nil, &st) == nil {
			version = st.ActiveVersion
		}
	}

	templateID := gbTemplateID
	if loaded.TemplateRef != nil {
		if v, ok := loaded.TemplateRef["template_id"].(string); ok && v != "" {
			templateID = v
		}
	}
	generatedAt := ""
	if loaded.Metadata != nil {
		if v, ok := loaded.Metadata["updated_at"].(string); ok {
			generatedAt = v
		}
	}

	return gin.H{
		"meta": gin.H{
			"version":      version,
			"status":       status,
			"kb_id":        kbId,
			"asset":        asset,
			"generated_at": generatedAt,
			"template_id":  templateID,
			"loaded_from":  loaded.LoadedFrom,
		},
		"nodes": nodes,
		"edges": edges,
	}, nil
}

// LoadGraph implements interfaces.GraphBuilderGraphLoader for schema/template
// KBs. It converts the canvas payload into the same bounded GraphData shape
// used by native graph queries; an unbuilt asset is an empty graph, while an
// upstream outage stays an error so callers can return 503.
func (h *GraphBuilderProxyHandler) LoadGraph(ctx context.Context, kbID string) (*types.GraphData, error) {
	payload, err := h.gbLoadCanvasGraph(ctx, kbID, gbAssetKey(kbID))
	if err != nil {
		if errors.Is(err, errGraphNotBuilt) {
			return &types.GraphData{}, nil
		}
		return nil, err
	}

	graph := &types.GraphData{}
	nodeNames := map[string]string{}
	rawNodes, _ := payload["nodes"].([]gin.H)
	for _, item := range rawNodes {
		id, _ := item["id"].(string)
		name, _ := item["name"].(string)
		if strings.TrimSpace(name) == "" {
			name = id
		}
		if id == "" && name == "" {
			continue
		}
		nodeNames[id] = name
		attributes := []string{}
		if props, ok := item["props"].(map[string]any); ok {
			keys := make([]string, 0, len(props))
			for key := range props {
				keys = append(keys, key)
			}
			sort.Strings(keys)
			for _, key := range keys {
				if len(attributes) >= 20 {
					break
				}
				value := strings.TrimSpace(fmt.Sprint(props[key]))
				if value != "" && value != "<nil>" {
					attributes = append(attributes, key+": "+value)
				}
			}
		}
		graph.Node = append(graph.Node, &types.GraphNode{
			ID: id, Name: name, Attributes: attributes,
		})
	}
	rawEdges, _ := payload["edges"].([]gin.H)
	for _, item := range rawEdges {
		id, _ := item["id"].(string)
		edgeType, _ := item["type"].(string)
		source, _ := item["source"].(string)
		target, _ := item["target"].(string)
		if source == "" || target == "" || edgeType == "" {
			continue
		}
		graph.Relation = append(graph.Relation, &types.GraphRelation{
			ID: id, Type: edgeType,
			Node1: nodeNames[source], Node2: nodeNames[target],
			SourceID: source, TargetID: target,
		})
	}
	return graph, nil
}

// ---------------------------------------------------------------------------
// GET /kbs/{kbId}/versions — draft-history (+ published versions)
// ---------------------------------------------------------------------------

type gbVersionEntry struct {
	Version     string `json:"version"`
	PublishedAt string `json:"published_at"`
	Note        string `json:"note"`
	Stats       struct {
		Nodes int `json:"nodes"`
		Edges int `json:"edges"`
	} `json:"stats"`
}

func (h *GraphBuilderProxyHandler) ListKBGraphVersions(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	var status struct {
		AssetID       string           `json:"assetId"`
		ActiveVersion string           `json:"activeVersion"`
		Versions      []gbVersionEntry `json:"versions"`
		Draft         struct {
			Nodes     int    `json:"nodes"`
			Edges     int    `json:"edges"`
			UpdatedAt string `json:"updated_at"`
		} `json:"draft"`
	}
	err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/status?asset="+asset, nil, &status)
	if err != nil {
		// Only an unknown asset is 404 ("no versions yet"); an unreachable
		// graph-builder is 503 and the UI shows an error, not demo rows.
		_ = c.Error(gbReadError(err, "graph versions unavailable"))
		return
	}

	rows := make([]gin.H, 0, len(status.Versions)+1)
	// Published versions, newest first.
	for i := len(status.Versions) - 1; i >= 0; i-- {
		v := status.Versions[i]
		remark := strings.TrimSpace(v.Note)
		if remark == "" {
			remark = "graph-builder 发布"
		}
		rows = append(rows, gin.H{
			"version":    v.Version,
			"status":     "published",
			"node_count": v.Stats.Nodes,
			"edge_count": v.Stats.Edges,
			"created_at": v.PublishedAt,
			"remark":     remark,
		})
	}
	// Draft rows: archived drafts (oldest first -> v0.1.0 ...), then the
	// current draft as the next sequence number.
	items, n := gbDraftHistoryLen(ctx, h, asset)
	for i := len(items) - 1; i >= 0; i-- {
		rows = append(rows, gin.H{
			"version":    fmt.Sprintf("v0.%d.0", len(items)-i),
			"status":     "draft",
			"node_count": items[i].Nodes,
			"edge_count": items[i].Edges,
			"created_at": items[i].SavedAt,
			"remark":     "graph-builder 历史草稿",
			"file":       items[i].File,
		})
	}
	if status.Draft.Nodes+status.Draft.Edges > 0 {
		rows = append(rows, gin.H{
			"version":    fmt.Sprintf("v0.%d.0", n+1),
			"status":     "draft",
			"node_count": status.Draft.Nodes,
			"edge_count": status.Draft.Edges,
			"created_at": status.Draft.UpdatedAt,
			"remark":     "graph-builder 当前草稿",
		})
	}
	if len(rows) == 0 {
		_ = c.Error(apperrors.NewNotFoundError("no versions recorded for asset " + asset))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": rows})
}

// ---------------------------------------------------------------------------
// POST /kbs/{kbId}/save-draft — persist canvas edits as the asset draft
// ---------------------------------------------------------------------------

// gbCanvasDocument converts the canvas round-trip payload ({nodes, edges} in
// the GraphDocument wire shape; node properties ride along as node.props) into
// the graph document envelope. Unreachable/orphan edges are dropped, unknown
// node/edge types fold onto the template snapshot's declarations, and the rest
// is normalized by gbNormalizeDocument afterwards.
func gbCanvasDocument(reqNodes, reqEdges []map[string]any, kbId string, schema *gbTemplateSchema) gin.H {
	nodeIDs := map[string]bool{}
	nodes := make([]gin.H, 0, len(reqNodes))
	for _, n := range reqNodes {
		id := gbNodeString(n["id"])
		if id == "" || nodeIDs[id] {
			continue
		}
		nodeIDs[id] = true
		nodeType := schema.canonNode(gbNodeString(n["type"]))
		allowed := schema.allowedProps(nodeType)
		props := gbStringMap(n["props"])
		if props == nil {
			props = gin.H{}
		}
		if allowed["title"] {
			props["title"] = firstNonEmpty(gbNodeString(n["name"]), id)
		}
		if desc := gbNodeString(n["description"]); desc != "" && allowed["description"] {
			props["description"] = desc
		}
		nodes = append(nodes, gin.H{"id": id, "type": nodeType, "properties": props})
	}

	edges := make([]gin.H, 0, len(reqEdges))
	edgeCount := 0
	for _, e := range reqEdges {
		source, target := gbNodeString(e["source"]), gbNodeString(e["target"])
		if source == "" || target == "" || source == target || !nodeIDs[source] || !nodeIDs[target] {
			continue
		}
		edgeType := gbNodeString(e["type"])
		if edgeType == "" {
			edgeType = gbNodeString(e["label"])
		}
		edgeType = schema.canonEdge(edgeType)
		edgeID := gbNodeString(e["id"])
		if edgeID == "" {
			edgeID = fmt.Sprintf("edge-%d", edgeCount)
		}
		// Edge schema fields (evidence/owner/status/...): pass through the
		// canvas-provided props, whitelisted per edge type like nodes.
		edgeProps := gbStringMap(e["props"])
		if edgeProps == nil {
			edgeProps = gin.H{}
		} else {
			allowedEdge := schema.allowedEdgeProps(edgeType)
			cleanedEdge := gin.H{}
			for k, v := range edgeProps {
				if allowedEdge[k] {
					cleanedEdge[k] = v
				}
			}
			edgeProps = cleanedEdge
		}
		edges = append(edges, gin.H{
			"id": edgeID, "type": edgeType, "source": source, "target": target,
			"properties": edgeProps,
		})
		edgeCount++
	}

	return gin.H{
		"template_ref": gin.H{"template_id": schema.TemplateID, "template_version": schema.TemplateVersion},
		"metadata": gin.H{
			"source":       "weknora-canvas-edit",
			"kb_id":        kbId,
			"generated_at": time.Now().UTC().Format(time.RFC3339),
		},
		"nodes": nodes,
		"edges": edges,
	}
}

// firstNonEmpty returns the first non-blank string, or "".
func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

// gbIsJSONObject 报告一段原始 JSON 是否为对象（不含 null）。
func gbIsJSONObject(raw json.RawMessage) bool {
	var probe any
	if err := json.Unmarshal(raw, &probe); err != nil {
		return false
	}
	_, ok := probe.(map[string]any)
	return ok
}

func (h *GraphBuilderProxyHandler) SaveKBGraphDraft(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	// All four write endpoints share one asset on disk; serialise per KB so
	// build/save/publish/rollback cannot interleave (see gbLockFor).
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	var req struct {
		Nodes       []map[string]any `json:"nodes"`
		Edges       []map[string]any `json:"edges"`
		SourceModel json.RawMessage  `json:"sourceModel"`
		Force       bool             `json:"force"`
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid save-draft request body"))
		return
	}
	// 空图防护：节点与关系全空的草稿会破坏知识库（GET /graph 将 404），
	// 与前端空保存防护形成双保险，一律 400 拒绝。
	if len(req.Nodes) == 0 && len(req.Edges) == 0 {
		logger.Warn(ctx, fmt.Sprintf(
			"[graph-builder orchestration] save-draft rejected: empty graph kb_id=%s", kbId))
		_ = c.Error(apperrors.NewBadRequestError("Empty graph draft is not allowed: refusing to wipe the current draft"))
		return
	}

	schema, err := h.gbLoadAssetSchema(ctx, asset)
	if err != nil {
		_ = c.Error(gbReadError(err, "template schema unavailable"))
		return
	}
	document := gbNormalizeDocument(gbCanvasDocument(req.Nodes, req.Edges, kbId, schema), schema)
	// sourceModel 是可选的评分素材（源表模型）：上游 save 端点把它存为
	// 草稿 .source.json，quality-scan 的 resolveContext 优先级 request >
	// staged > draft 会拾取它，从而解锁 recall/semantic 两维计分。只透传
	// 合法 JSON 对象；非对象（数字/字符串/数组）会破坏 SourceModel.normalize，
	// 一律 400 拒绝而不是静默丢弃。
	saveBody := gin.H{
		"asset":    asset,
		"document": document,
	}
	if req.Force {
		saveBody["force"] = true
	}
	if len(req.SourceModel) > 0 && string(req.SourceModel) != "null" {
		if !gbIsJSONObject(req.SourceModel) {
			_ = c.Error(apperrors.NewBadRequestError("sourceModel must be a JSON object"))
			return
		}
		saveBody["sourceModel"] = json.RawMessage(req.SourceModel)
	}
	var saved struct {
		Saved bool `json:"saved"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/save", saveBody, &saved); err != nil {
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, "save draft failed"))
		return
	}

	nodeCount := len(gbAsAnySlice(document["nodes"]))
	edgeCount := len(gbAsAnySlice(document["edges"]))
	logger.Info(ctx, fmt.Sprintf(
		"[graph-builder orchestration] save-draft kb_id=%s asset=%s nodes=%d edges=%d",
		kbId, asset, nodeCount, edgeCount))
	c.JSON(http.StatusOK, gin.H{
		"success": true,
		"data": gin.H{
			"saved": true,
			"nodes": nodeCount,
			"edges": edgeCount,
		},
	})
}

// ---------------------------------------------------------------------------
// POST /kbs/{kbId}/rollback — restore a published version or an archived
// draft as the current draft and return the post-rollback draft graph
// ---------------------------------------------------------------------------

// gbDraftSeqPattern parses the draft display version "v0.{k}.0".
var gbDraftSeqPattern = regexp.MustCompile(`^v0\.(\d+)\.0$`)

func gbParseDraftSeq(version string) (int, bool) {
	m := gbDraftSeqPattern.FindStringSubmatch(version)
	if m == nil {
		return 0, false
	}
	k, err := strconv.Atoi(m[1])
	if err != nil || k < 1 {
		return 0, false
	}
	return k, true
}

func (h *GraphBuilderProxyHandler) RollbackKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	// All four write endpoints share one asset on disk; serialise per KB so
	// build/save/publish/rollback cannot interleave (see gbLockFor).
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 4<<20)
	var req struct {
		Version string `json:"version"`
		File    string `json:"file"`
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid rollback request body"))
		return
	}
	version := strings.TrimSpace(req.Version)
	if version == "" {
		_ = c.Error(apperrors.NewBadRequestError("version is required"))
		return
	}

	// Resolve the version kind first: published versions come from the asset
	// status, draft rows (v0.{k}.0) map into the archived draft history.
	isPublished := false
	var status struct {
		Versions []gbVersionEntry `json:"versions"`
	}
	statusErr := h.gbCall(ctx, http.MethodGet, "/api/org-graph/status?asset="+asset, nil, &status)
	if statusErr == nil {
		for _, v := range status.Versions {
			if v.Version == version {
				isPublished = true
				break
			}
		}
	}

	switch {
	case isPublished:
		// Published version -> rollbackVersionToDraft restores it as the draft.
		var res struct {
			Saved bool `json:"saved"`
		}
			if err := h.gbCall(ctx, http.MethodPost,
				fmt.Sprintf("/api/org-graph/assets/%s/versions/%s/to-draft",
					asset, url.PathEscape(version)), gin.H{}, &res); err != nil {
				if conflict := gbUpstreamConflict(err); conflict != nil {
					_ = c.Error(conflict)
					return
				}
				_ = c.Error(gbReadError(err, "rollback failed"))
				return
			}
	default:
		k, ok := gbParseDraftSeq(version)
		if !ok {
			if statusErr != nil {
				_ = c.Error(apperrors.NewServiceUnavailableError(
					fmt.Sprintf("graph-builder status: %v", statusErr)))
				return
			}
			_ = c.Error(apperrors.NewNotFoundError(
				fmt.Sprintf("version %s not found for asset %s", version, asset)))
			return
		}
		// Resolve the archived draft file to restore. The caller may pass the
		// stable per-row "file" name from the versions listing — preferred,
		// because positional labels (v0.{k}.0 <-> items[n-k]) drift once a
		// restore or publish appends a new archive. Fall back to the label
		// mapping when no file is given.
		items, n := gbDraftHistoryLen(ctx, h, asset)
		targetFile := strings.TrimSpace(req.File)
		if targetFile != "" {
			known := false
			for _, item := range items {
				if item.File == targetFile {
					known = true
					break
				}
			}
			if !known {
				_ = c.Error(apperrors.NewNotFoundError(
					fmt.Sprintf("draft file %s not found for asset %s", targetFile, asset)))
				return
			}
		} else {
			// Draft history items are newest first: v0.{k}.0 -> items[n-k] for
			// 1 <= k <= n; k == n+1 is the current draft itself (a no-op).
			switch {
			case k == n+1 && items != nil:
				// Rolling back to the current draft: nothing to restore.
			case k >= 1 && k <= n && len(items) == n:
				targetFile = items[n-k].File
			default:
				_ = c.Error(apperrors.NewNotFoundError(
					fmt.Sprintf("draft version %s not found for asset %s", version, asset)))
				return
			}
		}
		if targetFile != "" {
			var res struct {
				Restored bool `json:"restored"`
			}
			if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/draft-restore", gin.H{
				"asset": asset,
				"file":  targetFile,
			}, &res); err != nil {
				if conflict := gbUpstreamConflict(err); conflict != nil {
					_ = c.Error(conflict)
					return
				}
				_ = c.Error(gbReadError(err, "draft restore failed"))
				return
			}
		}
	}

	data, err := h.gbLoadCanvasGraph(ctx, kbId, asset)
	if err != nil {
		_ = c.Error(gbReadError(err, "rollback result unavailable"))
		return
	}
	logger.Info(ctx, fmt.Sprintf(
		"[graph-builder orchestration] rollback kb_id=%s asset=%s version=%s",
		kbId, asset, version))
	c.JSON(http.StatusOK, gin.H{"success": true, "data": data})
}

// ---------------------------------------------------------------------------
// POST /kbs/{kbId}/publish — publish draft + deploy to Neo4j
// ---------------------------------------------------------------------------

func (h *GraphBuilderProxyHandler) PublishKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	// All four write endpoints share one asset on disk; serialise per KB so
	// build/save/publish/rollback cannot interleave (see gbLockFor).
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	// Caller-supplied release note (publish dialog); empty falls back to the
	// timestamped default so the version list always shows something useful.
	var req struct {
		Note string `json:"note"`
	}
	if c.Request.Body != nil {
		c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
		if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			_ = c.Error(apperrors.NewBadRequestError("Invalid publish request body"))
			return
		}
	}
	note := strings.TrimSpace(req.Note)
	if note == "" {
		note = "WeKnora publish " + time.Now().UTC().Format(time.RFC3339)
	} else if truncated, cut := gbTruncateUTF8(note, 500); cut {
		note = truncated
	}

	// The published document is the current draft.
	var loaded struct {
		Nodes       []json.RawMessage `json:"nodes"`
		Edges       []json.RawMessage `json:"edges"`
		Document    json.RawMessage   `json:"document"`
		Metadata    map[string]any    `json:"metadata"`
		TemplateRef map[string]any    `json:"template_ref"`
		IsStarter   bool              `json:"is_starter"`
		LoadedFrom  string            `json:"loaded_from"`
	}
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/load?asset="+asset, nil, &loaded); err != nil {
		_ = c.Error(gbReadError(err, "no draft to publish"))
		return
	}
	if loaded.IsStarter || loaded.LoadedFrom != "draft" || (len(loaded.Nodes) == 0 && len(loaded.Edges) == 0) {
		_ = c.Error(apperrors.NewConflictError("no draft available to publish for asset " + asset))
		return
	}
	schema, err := h.gbLoadAssetSchema(ctx, asset)
	if err != nil {
		_ = c.Error(gbReadError(err, "no draft to publish"))
		return
	}
	document := gbNormalizeDocument(decodeLoadedDocument(loaded.Document, loaded.Metadata, loaded.TemplateRef, loaded.Nodes, loaded.Edges, schema), schema)

	// Sync the normalized draft back to graph-builder before publishing: the
	// release gate quality-scans the stored draft, and the digest alignment
	// note on the upstream save requires the caller to sync, otherwise the
	// scan runs against a stale source model and reports a false G02 drift.
	// Saving first also makes the canvas show exactly what gets published.
	var saved struct {
		Saved bool `json:"saved"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/save", gin.H{
		"asset":    asset,
		"document": document,
	}, &saved); err != nil {
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, "publish draft sync failed"))
		return
	}

	var pubRes struct {
		PendingApproval bool `json:"pendingApproval"`
		Request         struct {
			ID string `json:"id"`
		} `json:"request"`
		Published *struct {
			Version string `json:"version"`
		} `json:"published"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/publish", gin.H{
		"asset":    asset,
		"document": document,
		"note":     note,
	}, &pubRes); err != nil {
		// A release-gate rejection arrives as HTTP 409 ORG_GRAPH_RELEASE_GATE_
		// BLOCKED with the blockers detail (code/message/topRules): surface it
		// as 409 instead of a generic 500 so the frontend can render it.
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, "publish failed"))
		return
	}

	// graph-builder's REQUIRE_PUBLISH_APPROVAL is a governance gate. WeKnora
	// used to approve the pending request itself, which made the human
	// approval step a no-op. Report the pending request so an operator can
	// approve it in graph-builder, unless this deployment explicitly opted
	// into auto-approval via GRAPH_BUILDER_AUTO_APPROVE.
	version := ""
	if pubRes.Published != nil {
		version = pubRes.Published.Version
	}
	approval := "not-required"
	if pubRes.PendingApproval && pubRes.Request.ID != "" {
		if !h.autoApprove {
			_ = c.Error(apperrors.NewConflictError(
				"publish request is pending approval in graph-builder").WithDetails(gin.H{
				"pending_approval": true,
				"request_id":       pubRes.Request.ID,
				"asset":            asset,
			}))
			return
		}
		logger.Warnf(ctx,
			"[graph-builder orchestration] auto-approving publish kb_id=%s asset=%s request_id=%s",
			kbId, asset, pubRes.Request.ID)
		approval = "auto-approved"
		var approveRes struct {
			Published *struct {
				Version string `json:"version"`
			} `json:"published"`
		}
		if err := h.gbCall(ctx, http.MethodPost,
			fmt.Sprintf("/api/org-graph/assets/%s/publish-requests/%s/approve", asset, pubRes.Request.ID),
			gin.H{}, &approveRes); err != nil {
			if conflict := gbUpstreamConflict(err); conflict != nil {
				_ = c.Error(conflict)
				return
			}
			_ = c.Error(gbReadError(err, "publish approval failed"))
			return
		}
		if approveRes.Published != nil {
			version = approveRes.Published.Version
		}
	}
	if version == "" {
		_ = c.Error(apperrors.NewInternalServerError("publish did not return a version"))
		return
	}

	// Deploy the published version to the remote Neo4j target.
	outcome := h.gbDeployVersion(ctx, asset, version)
	if outcome.CallErr != nil {
		// The version is already published upstream. A 500 makes the caller
		// retry publish and create a duplicate version; report the partial
		// success as 202 with the deploy failure instead.
		logger.Errorf(ctx,
			"[graph-builder orchestration] publish %s ok, deploy failed kb_id=%s asset=%s: %v",
			version, kbId, asset, outcome.CallErr)
		c.JSON(http.StatusAccepted, gin.H{
			"success": true,
			"data": gin.H{
				"version":       version,
				"asset":         asset,
				"deploy_status": "failed",
				"deploy_error":  outcome.CallErr.Error(),
				"neo4j_target":  gbDeployTargetID,
				"approval":      approval,
			},
		})
		return
	}

	deployStatus := outcome.Status
	deployPending := outcome.Pending
	logger.Info(ctx, fmt.Sprintf(
		"[graph-builder orchestration] publish done kb_id=%s asset=%s version=%s deploy_id=%s deploy_status=%s pending=%t",
		kbId, asset, version, outcome.DeployID, deployStatus, deployPending))
	// A still-running (or timed-out) deploy is not a completed publish: 202
	// tells the caller to poll instead of showing a green "deployed" toast.
	data := gin.H{
		"version":        version,
		"asset":          asset,
		"deploy_id":      outcome.DeployID,
		"deploy_status":  deployStatus,
		"deploy_pending": deployPending,
		"neo4j_target":   gbDeployTargetID,
		"approval":       approval,
	}
	if outcome.Error != nil {
		data["deploy_error"] = outcome.Error
	}
	if outcome.Targets != nil {
		data["deploy_targets"] = outcome.Targets
	}
	if len(outcome.Steps) > 0 {
		data["deploy_steps"] = outcome.Steps
	}
	c.JSON(gbDeployHTTPStatus(outcome), gin.H{"success": true, "data": data})
}

// gbDeployOutcome is the terminal state of one deploy-graph run.
//
// CallErr is set only when the deploy-graph POST itself failed — that is the
// case where the version is published but nothing was sent to Neo4j, which
// publish has to report as a partial success instead of retrying the whole
// publish and duplicating the version. A run that reached Neo4j and then
// failed shows up as Status == "failed" with CallErr == nil.
type gbDeployOutcome struct {
	DeployID string
	Status   string
	Pending  bool
	CallErr  error
	Error    any
	Targets  any
	Steps    map[string]any
}

// gbDeployHTTPStatus maps a deploy outcome to the HTTP status the caller must
// see. 200 only on a confirmed terminal success; anything still running (or we
// stopped waiting on) is 202 so the client polls instead of showing a green
// "deployed" toast, and a deploy that reached Neo4j and failed is also 202 (the
// version is published, only the deploy leg failed). A CallErr means the
// deploy-graph POST itself never landed, which publish reports as its own 202
// partial-success branch before reaching here, but redeploy funnels it through
// the same status so the two cannot drift.
//
// Shared by publish and redeploy: the retry path exists precisely because a
// publish can leave a version deployed-but-failed, and answering the two calls
// with different status codes is how that state becomes invisible to the UI.
func gbDeployHTTPStatus(outcome gbDeployOutcome) int {
	if outcome.Pending || outcome.CallErr != nil || outcome.Status == "failed" {
		return http.StatusAccepted
	}
	return http.StatusOK
}

// gbDeployVersion deploys a published version to the remote Neo4j target and
// waits for the terminal state within gbDeployPollBudget.
//
// Shared by publish and the retry endpoint so the two cannot drift: the retry
// path exists precisely because a publish left a version deployed-but-failed,
// and doing something different on the second attempt is how that state
// becomes unrecoverable.
func (h *GraphBuilderProxyHandler) gbDeployVersion(ctx context.Context, asset, version string) gbDeployOutcome {
	var deployRes struct {
		DeployID string `json:"deployId"`
		Status   string `json:"status"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/deploy-graph", gin.H{
		"asset":   asset,
		"version": version,
		"mode":    "full",
		"targets": []string{gbDeployTargetID},
	}, &deployRes); err != nil {
		return gbDeployOutcome{CallErr: err}
	}

	status := deployRes.Status
	if status == "" {
		status = "started"
	}
	var lastError any
	var lastTargets any
	var lastSteps map[string]any
	deadline := time.Now().Add(gbDeployPollBudget)
	for status != "done" && status != "failed" && time.Now().Before(deadline) {
		// time.Sleep ignored request cancellation; a client disconnect kept
		// the orchestration goroutine alive for the whole poll budget.
		select {
		case <-ctx.Done():
			status = "cancelled: " + ctx.Err().Error()
		case <-time.After(gbDeployPollEvery):
		}
		if strings.HasPrefix(status, "cancelled:") {
			break
		}
		var progress struct {
			Status  string         `json:"status"`
			Steps   map[string]any `json:"steps"`
			Error   any            `json:"error"`
			Targets any            `json:"targets"`
		}
		if err := h.gbCall(ctx, http.MethodGet,
			fmt.Sprintf("/api/org-graph/deploy-progress?asset=%s&deployId=%s",
				url.QueryEscape(asset), url.QueryEscape(deployRes.DeployID)), nil, &progress); err != nil {
			status = "unknown: " + err.Error()
			break
		}
		status = progress.Status
		if status == "done" || status == "failed" {
			return gbDeployOutcome{
				DeployID: deployRes.DeployID,
				Status:   status,
				Error:    progress.Error,
				Targets:  progress.Targets,
				Steps:    progress.Steps,
			}
		}
		lastError, lastTargets, lastSteps = progress.Error, progress.Targets, progress.Steps
	}

	return gbDeployOutcome{
		DeployID: deployRes.DeployID,
		Status:   status,
		// Neither terminal state means the run is still going (or we stopped
		// waiting); callers must not report it as finished.
		Pending: status != "done" && status != "failed",
		Error:   lastError,
		Targets: lastTargets,
		Steps:   lastSteps,
	}
}

// gbDeployMetaPayload is the subset of the DeployMeta payload this reads.
// graph-builder writes it on a successful deploy; the node is the only record
// that survives a reload, which is why the version page reads it instead of
// polling deploy-progress.
type gbDeployMetaPayload struct {
	GraphID    string `json:"graphId"`
	TargetID   string `json:"targetId"`
	Mode       string `json:"mode"`
	DeployedAt string `json:"deployedAt"`
	Counts     struct {
		Nodes      int `json:"nodes"`
		Edges      int `json:"edges"`
		Scenes     int `json:"scenes"`
		SceneTexts int `json:"sceneTexts"`
	} `json:"counts"`
	Embedding struct {
		Provider string `json:"provider"`
		Model    string `json:"model"`
		Dim      int    `json:"dim"`
	} `json:"embedding"`
}

// gbDeployMetaKey builds the DeployMeta lookup key. graph-builder writes the
// node as meta_key = "<asset>::<targetId>"; a wrong separator or target reads
// nothing and would report every deployed graph as "not deployed", which is the
// one mistake that silently turns a live graph into a redeploy loop. Named so a
// test can assert the exact shape instead of re-deriving it.
func gbDeployMetaKey(asset string) string {
	return asset + "::" + gbDeployTargetID
}

// gbReadDeployMeta returns the deployment record for an asset, or nil when
// nothing has been deployed to the remote target. A nil driver (NEO4J_ENABLE
// is off) is reported as an error by the caller rather than silently as
// "not deployed", because the two mean different things to an operator.
func (h *GraphBuilderProxyHandler) gbReadDeployMeta(ctx context.Context, asset string) (*gbDeployMetaPayload, error) {
	if h.neo4jDriver == nil {
		return nil, nil
	}
	session := h.neo4jDriver.NewSession(ctx, neo4j.SessionConfig{AccessMode: neo4j.AccessModeRead})
	defer func() { _ = session.Close(ctx) }()

	raw, err := session.ExecuteRead(ctx, func(tx neo4j.ManagedTransaction) (any, error) {
		res, err := tx.Run(ctx,
			"MATCH (m:DeployMeta {meta_key: $key}) RETURN m.payload AS payload LIMIT 1",
			map[string]any{"key": gbDeployMetaKey(asset)})
		if err != nil {
			return nil, err
		}
		// Next instead of Single: a missing record is a normal "never
		// deployed" answer, not an error to surface to the user.
		if !res.Next(ctx) {
			return "", res.Err()
		}
		rec := res.Record()
		value, ok := rec.Get("payload")
		if !ok || value == nil {
			return "", nil
		}
		payload, ok := value.(string)
		if !ok {
			return nil, fmt.Errorf("DeployMeta.payload is %T, expected string", value)
		}
		return payload, nil
	})
	if err != nil {
		return nil, err
	}
	payload, _ := raw.(string)
	if strings.TrimSpace(payload) == "" {
		return nil, nil
	}
	var meta gbDeployMetaPayload
	if err := json.Unmarshal([]byte(payload), &meta); err != nil {
		return nil, fmt.Errorf("decode DeployMeta payload: %w", err)
	}
	return &meta, nil
}

// GetKBDeployState reports whether the KB's graph is actually in Neo4j.
//
// The version page used to have no way to tell a published-and-deployed graph
// from a published-but-deploy-failed one, so the "部署失败，请到版本页重试"
// guidance pointed at a page with nothing to retry from. This is the read half
// of that fix; DeployKBGraph is the write half.
func (h *GraphBuilderProxyHandler) GetKBDeployState(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	if h.neo4jDriver == nil {
		c.JSON(http.StatusOK, gin.H{"success": true, "data": gin.H{
			"deployed": false,
			"state":    "unknown",
			"reason":   "NEO4J_ENABLE is not true, deployment state cannot be read",
			"target":   gbDeployTargetID,
		}})
		return
	}

	meta, err := h.gbReadDeployMeta(ctx, asset)
	if err != nil {
		// A Neo4j outage must not look like "not deployed": that would invite
		// a redundant redeploy of a graph that is in fact live.
		_ = c.Error(apperrors.NewServiceUnavailableError(
			"deployment state unavailable: " + err.Error()))
		return
	}
	if meta == nil {
		c.JSON(http.StatusOK, gin.H{"success": true, "data": gin.H{
			"deployed": false,
			"state":    "not-deployed",
			"target":   gbDeployTargetID,
		}})
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": gin.H{
		"deployed":        true,
		"state":           "deployed",
		"target":          firstNonEmpty(meta.TargetID, gbDeployTargetID),
		"mode":            meta.Mode,
		"deployed_at":     meta.DeployedAt,
		"embedding_model": meta.Embedding.Model,
		"counts": gin.H{
			"nodes":       meta.Counts.Nodes,
			"edges":       meta.Counts.Edges,
			"scenes":      meta.Counts.Scenes,
			"scene_texts": meta.Counts.SceneTexts,
		},
	}})
}

// DeployKBGraph redeploys an already-published version. This is the retry the
// publish failure message refers to: publish leaves the version published when
// only the deploy leg failed, so re-publishing would create a duplicate
// version while redeploying the same one is idempotent upstream (mode=full).
//
// version defaults to the asset's active (latest published) version.
func (h *GraphBuilderProxyHandler) DeployKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	// Serialise against build/save/publish/rollback: they all mutate the same
	// on-disk asset, and a redeploy racing a publish would deploy a half-written
	// version.
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	asset := gbAssetKey(kbId)

	var req struct {
		Version string `json:"version"`
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 1<<20)
	// An empty body is a valid "redeploy the active version" request, so a
	// decode failure on EOF is not an error.
	if err := json.NewDecoder(c.Request.Body).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
		_ = c.Error(apperrors.NewBadRequestError("Invalid deploy request body"))
		return
	}
	version := strings.TrimSpace(req.Version)
	if version == "" {
		var status struct {
			ActiveVersion string `json:"activeVersion"`
		}
		if err := h.gbCall(ctx, http.MethodGet,
			"/api/org-graph/status?asset="+url.QueryEscape(asset), nil, &status); err != nil {
			_ = c.Error(gbReadError(err, "deploy unavailable"))
			return
		}
		version = strings.TrimSpace(status.ActiveVersion)
	}
	if version == "" {
		// Nothing is published, so there is nothing to deploy. 409 rather than
		// 404: the asset exists, it just has no releasable version yet.
		_ = c.Error(apperrors.NewConflictError(
			"no published version to deploy for asset " + asset))
		return
	}

	logger.Info(ctx, fmt.Sprintf(
		"[graph-builder orchestration] redeploy kb_id=%s asset=%s version=%s", kbId, asset, version))
	outcome := h.gbDeployVersion(ctx, asset, version)

	data := gin.H{
		"version":        version,
		"asset":          asset,
		"deploy_id":      outcome.DeployID,
		"deploy_status":  outcome.Status,
		"deploy_pending": outcome.Pending,
		"neo4j_target":   gbDeployTargetID,
	}
	if outcome.CallErr != nil {
		data["deploy_status"] = "failed"
		data["deploy_error"] = outcome.CallErr.Error()
	} else {
		if outcome.Error != nil {
			data["deploy_error"] = outcome.Error
		}
		if outcome.Targets != nil {
			data["deploy_targets"] = outcome.Targets
		}
		if len(outcome.Steps) > 0 {
			data["deploy_steps"] = outcome.Steps
		}
	}

	c.JSON(gbDeployHTTPStatus(outcome), gin.H{"success": true, "data": data})
}

// decodeLoadedDocument rebuilds the graph document for the publish call. The
// /load response returns nodes/edges/metadata/template_ref as separate fields,
// while publish expects the full document envelope.
func decodeLoadedDocument(raw json.RawMessage, metadata map[string]any, templateRef map[string]any, nodes, edges []json.RawMessage, schema *gbTemplateSchema) gin.H {
	if len(raw) > 0 {
		var doc gin.H
		if err := json.Unmarshal(raw, &doc); err == nil && doc["nodes"] != nil {
			return doc
		}
	}
	if metadata == nil {
		metadata = map[string]any{}
	}
	if templateRef == nil {
		templateRef = map[string]any{"template_id": schema.TemplateID, "template_version": schema.TemplateVersion}
	}
	return gin.H{
		"template_ref": templateRef,
		"metadata":     metadata,
		"nodes":        nodes,
		"edges":        edges,
	}
}

// ---------------------------------------------------------------------------
// minimal OOXML docx assembly (zip + [Content_Types] + rels + document.xml)
// ---------------------------------------------------------------------------

func buildMinimalDocx(text string) ([]byte, error) {
	buf := &bytes.Buffer{}
	zw := zip.NewWriter(buf)

	contentTypes := `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>`
	rels := `<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>`

	var doc bytes.Buffer
	doc.WriteString(`<?xml version="1.0" encoding="UTF-8" standalone="yes"?>`)
	doc.WriteString(`<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>`)
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimRight(line, "\r")
		doc.WriteString(`<w:p><w:r><w:t xml:space="preserve">`)
		doc.WriteString(html.EscapeString(line))
		doc.WriteString(`</w:t></w:r></w:p>`)
	}
	doc.WriteString(`</w:body></w:document>`)

	files := []struct{ name, content string }{
		{"[Content_Types].xml", contentTypes},
		{"_rels/.rels", rels},
		{"word/document.xml", doc.String()},
	}
	for _, f := range files {
		w, err := zw.Create(f.name)
		if err != nil {
			return nil, err
		}
		if _, err := w.Write([]byte(f.content)); err != nil {
			return nil, err
		}
	}
	if err := zw.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// uniqueStrings preserves order while dropping duplicates and blanks.
func uniqueStrings(in []string) []string {
	seen := make(map[string]bool, len(in))
	out := make([]string, 0, len(in))
	for _, v := range in {
		v = strings.TrimSpace(v)
		if v == "" || seen[v] {
			continue
		}
		seen[v] = true
		out = append(out, v)
	}
	return out
}

// ---------------------------------------------------------------------------
// graph-builder capability upgrade wiring (2026-12-11): document triage,
// quality fix tools, content browsing, async deploy preview. Each handler
// follows the established orchestration pattern: resolve the KB grant first,
// force the asset to the KB's own asset, wrap the upstream response in the
// WeKnora {success, data} envelope.
// ---------------------------------------------------------------------------

// DocumentTriageKB proxies POST /api/org-graph/document-triage: the
// pre-extraction health check that rejects junk documents (too short, garbled,
// off-topic) at zero LLM cost before BuildKBGraph burns a full extraction run.
// The relevance half is fail-open upstream (LLM unavailable → relevant:null),
// so a graph-builder outage must not turn into a fake "irrelevant" verdict.
func (h *GraphBuilderProxyHandler) DocumentTriageKB(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	// An empty body is allowed through so upstream answers with its own precise
	// reason (ORG_GRAPH_TRIAGE_EMPTY: "缺少 text 字段") instead of our generic
	// 400 — that message is the one an operator can act on.
	payload, ok := gbDecodeWholeGraphPayload(c, "document triage")
	if !ok {
		return
	}
	asset := gbAssetKey(kbId)
	body := gin.H{"asset": asset}
	for k, v := range payload {
		if k == "asset" {
			continue
		}
		body[k] = v
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/document-triage", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "document triage unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// gbDecodeWholeGraphPayload reads the optional JSON body of a whole-graph
// pass. An empty body is valid and means "run it against the current draft",
// which is what the UI sends; a malformed body is still a 400 because that is
// the caller's mistake, not an outage.
func gbDecodeWholeGraphPayload(c *gin.Context, what string) (map[string]json.RawMessage, bool) {
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<20)
	payload := map[string]json.RawMessage{}
	if c.Request.Body == nil {
		return payload, true
	}
	if err := json.NewDecoder(c.Request.Body).Decode(&payload); err != nil && !errors.Is(err, io.EOF) {
		_ = c.Error(apperrors.NewBadRequestError("Invalid " + what + " request body"))
		return nil, false
	}
	if payload == nil {
		payload = map[string]json.RawMessage{}
	}
	return payload, true
}

// gbLoadDraftDocument loads the asset's current draft and returns it in the
// upstream document shape these whole-graph passes expect: {metadata, nodes,
// edges} with nodes as {id, type, properties}.
//
// This exists because the canvas document the frontend holds is the *mapped*
// shape gbLoadCanvasGraph returns ({id, name, type, description, props}) — the
// frontend cannot rebuild the upstream shape without reimplementing that
// mapping, and a caller that guesses it wrong gets ORG_GRAPH_DOCUMENT_REQUIRED
// back. publish already loads the draft itself for the same reason; fill-gaps
// and resolve-entities are the same kind of whole-graph-in/whole-graph-out
// call, so they load it here too.
func (h *GraphBuilderProxyHandler) gbLoadDraftDocument(ctx context.Context, asset string) (gin.H, error) {
	var loaded struct {
		Nodes       []json.RawMessage `json:"nodes"`
		Edges       []json.RawMessage `json:"edges"`
		Document    json.RawMessage   `json:"document"`
		Metadata    map[string]any    `json:"metadata"`
		TemplateRef map[string]any    `json:"template_ref"`
		LoadedFrom  string            `json:"loaded_from"`
	}
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/load?asset="+url.QueryEscape(asset), nil, &loaded); err != nil {
		return nil, err
	}
	// Upstream already returns a whole document for assets saved as one;
	// otherwise assemble it from the loaded parts (same as publish does).
	if len(loaded.Document) > 0 {
		var doc gin.H
		if err := json.Unmarshal(loaded.Document, &doc); err == nil && doc["nodes"] != nil {
			return doc, nil
		}
	}
	if len(loaded.Nodes) == 0 && len(loaded.Edges) == 0 {
		return nil, errGraphNotBuilt
	}
	metadata := loaded.Metadata
	if metadata == nil {
		metadata = map[string]any{}
	}
	return gin.H{
		"metadata": metadata,
		"nodes":    loaded.Nodes,
		"edges":    loaded.Edges,
	}, nil
}

// gbWholeGraphBody builds the upstream request body for a whole-graph pass.
// An explicit document from the caller wins (curl-level callers and tests rely
// on it); otherwise the current draft is loaded. Extra caller keys are passed
// through untouched so upstream options keep working, and a caller-supplied
// "asset" is ignored — the KB id in the path is authoritative.
func (h *GraphBuilderProxyHandler) gbWholeGraphBody(
	ctx context.Context, asset string, payload map[string]json.RawMessage,
) (gin.H, error) {
	body := gin.H{"asset": asset}
	for k, v := range payload {
		// asset/document are ours to fill in and save is ours to honour; none
		// of the three mean anything to the upstream pass.
		if k == "asset" || k == "document" || k == "save" {
			continue
		}
		body[k] = v
	}
	if raw, ok := payload["document"]; ok && len(raw) > 0 && string(raw) != "null" {
		body["document"] = raw
		return body, nil
	}
	doc, err := h.gbLoadDraftDocument(ctx, asset)
	if err != nil {
		return nil, err
	}
	body["document"] = doc
	return body, nil
}

// gbSaveRequested reports whether the caller explicitly asked for a whole-graph
// pass to be persisted. It is false unless the body carries a JSON true: a
// missing key, a false, a string "true" or anything malformed all mean "no".
// Guessing yes here would turn every probe into a write.
func gbSaveRequested(payload map[string]json.RawMessage) bool {
	raw, ok := payload["save"]
	if !ok {
		return false
	}
	var save bool
	if err := json.Unmarshal(raw, &save); err != nil {
		return false
	}
	return save
}

// gbSaveWholeGraphResult writes the document a whole-graph pass returned back
// to the upstream draft, and reports what landed. Upstream only auto-saves for
// /reviews/apply, so fill-gaps and resolve-entities have to be saved by us.
//
// The empty-graph guard matches SaveKBGraphDraft: a draft with neither nodes
// nor edges breaks the KB (GET /graph then 404s), so it is refused instead of
// written — a repair pass that somehow emptied the graph must not be the thing
// that wipes it.
func (h *GraphBuilderProxyHandler) gbSaveWholeGraphResult(
	ctx context.Context, asset string, out json.RawMessage,
) (gin.H, error) {
	var result struct {
		Document map[string]any `json:"document"`
	}
	if err := json.Unmarshal(out, &result); err != nil {
		return nil, fmt.Errorf("decode pass result: %w", err)
	}
	if len(result.Document) == 0 {
		return gin.H{"saved": false, "reason": "the pass returned no document to save"}, nil
	}
	nodes := gbAsAnySlice(result.Document["nodes"])
	edges := gbAsAnySlice(result.Document["edges"])
	if len(nodes) == 0 && len(edges) == 0 {
		return nil, apperrors.NewBadRequestError(
			"refusing to save an empty graph draft: the pass returned no nodes and no edges")
	}
	var saved struct {
		Saved bool `json:"saved"`
	}
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/save", gin.H{
		"asset":    asset,
		"document": result.Document,
	}, &saved); err != nil {
		return nil, err
	}
	return gin.H{"saved": saved.Saved, "nodes": len(nodes), "edges": len(edges)}, nil
}

// gbMergeSavedIntoData folds the save outcome into the pass result so the
// client reads it from the same envelope as fills/merges/stats. Anything that
// is not an object the outcome cannot be folded into is returned untouched —
// losing the "saved" field is better than corrupting the payload.
func gbMergeSavedIntoData(out json.RawMessage, saved gin.H) json.RawMessage {
	var data map[string]json.RawMessage
	if err := json.Unmarshal(out, &data); err != nil || data == nil {
		return out
	}
	raw, err := json.Marshal(saved)
	if err != nil {
		return out
	}
	data["saved"] = raw
	merged, err := json.Marshal(data)
	if err != nil {
		return out
	}
	return merged
}

// gbAnswerWholeGraphPass finishes a whole-graph pass: it answers with the pass
// result and, only when the caller asked for save:true, persists the rewritten
// document first. The caller holds gbLockFor(kbId), so the save cannot
// interleave with build/save/publish/redeploy on the same asset.
func (h *GraphBuilderProxyHandler) gbAnswerWholeGraphPass(
	c *gin.Context, ctx context.Context, asset string,
	payload map[string]json.RawMessage, out json.RawMessage, what string,
) {
	if !gbSaveRequested(payload) {
		c.JSON(http.StatusOK, gin.H{"success": true, "data": out})
		return
	}
	saved, err := h.gbSaveWholeGraphResult(ctx, asset, out)
	if err != nil {
		// An already-typed AppError (the empty-graph 400) must keep its own
		// status: gbReadError would flatten it into a 503 outage and send the
		// operator looking for a graph-builder failure that never happened.
		var appErr *apperrors.AppError
		if errors.As(err, &appErr) {
			_ = c.Error(appErr)
			return
		}
		if conflict := gbUpstreamConflict(err); conflict != nil {
			_ = c.Error(conflict)
			return
		}
		_ = c.Error(gbReadError(err, what+" result could not be saved"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": gbMergeSavedIntoData(out, saved)})
}

// FillGapsKBGraph proxies POST /api/org-graph/fill-gaps: quality-scan
// placeholders / missing attributes proposed for LLM repair. Upstream refuses
// to call the model when there are no gaps, so this stays cheap to poll.
//
// Read-only unless the body carries save:true, which persists the repaired
// document to the draft before answering (see gbAnswerWholeGraphPass).
func (h *GraphBuilderProxyHandler) FillGapsKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	payload, ok := gbDecodeWholeGraphPayload(c, "fill-gaps")
	if !ok {
		return
	}
	asset := gbAssetKey(kbId)
	// Serialise against build/save/publish/redeploy: this rewrites the whole
	// draft, and two writers would leave whichever finished last half-applied.
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	body, err := h.gbWholeGraphBody(ctx, asset, payload)
	if err != nil {
		_ = c.Error(gbReadError(err, "fill-gaps has no draft to work on"))
		return
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/fill-gaps", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "fill-gaps unavailable"))
		return
	}
	h.gbAnswerWholeGraphPass(c, ctx, asset, payload, out, "fill-gaps")
}

// ResolveEntitiesKBGraph proxies POST /api/org-graph/resolve-entities: the
// deterministic entity-disambiguation pass (name normalisation + whitelist
// merging) behind the quality tab's fix flow.
//
// Read-only unless the body carries save:true, which persists the merged
// document to the draft before answering (see gbAnswerWholeGraphPass).
func (h *GraphBuilderProxyHandler) ResolveEntitiesKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	payload, ok := gbDecodeWholeGraphPayload(c, "resolve-entities")
	if !ok {
		return
	}
	asset := gbAssetKey(kbId)
	// Deterministic (no model call) but still a whole-draft rewrite, so it
	// takes the same lock as the other draft writers.
	mu := h.gbLockFor(kbId)
	mu.Lock()
	defer mu.Unlock()
	body, err := h.gbWholeGraphBody(ctx, asset, payload)
	if err != nil {
		_ = c.Error(gbReadError(err, "resolve-entities has no draft to work on"))
		return
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodPost, "/api/org-graph/resolve-entities", body, &out); err != nil {
		_ = c.Error(gbReadError(err, "resolve-entities unavailable"))
		return
	}
	h.gbAnswerWholeGraphPass(c, ctx, asset, payload, out, "resolve-entities")
}

// GetKBGraphContent proxies GET /assets/{asset}/content: chunked content
// browsing behind graph nodes (search term + pagination live in the query
// string and pass through untouched).
func (h *GraphBuilderProxyHandler) GetKBGraphContent(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	q := "/api/org-graph/assets/" + gbAssetKey(kbId) + "/content"
	if raw := c.Request.URL.RawQuery; raw != "" {
		q += "?" + raw
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, q, nil, &out); err != nil {
		_ = c.Error(gbReadError(err, "graph content unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// gbEntityDetailPath validates an entity id and builds the upstream detail
// path for it. It is the whole of what the handler does before the upstream
// call, kept as one function so a test can assert the validation that is
// actually applied: testing the predicate alone left the call site free to go
// back to gbTaskIDPattern, which rejected every real node id in this
// deployment.
func gbEntityDetailPath(kbId, rawNodeID string) (string, string) {
	nodeId, reason := gbValidateEntityID(rawNodeID)
	if reason != "" {
		return "", reason
	}
	return "/api/org-graph/assets/" + gbAssetKey(kbId) + "/entities/" + url.PathEscape(nodeId), ""
}

// gbValidateEntityID checks an entity id that is about to be carried in an
// upstream URL path segment. It returns the trimmed id and an empty reason when
// the id is usable, or an operator-actionable reason when it is not.
//
// Entity ids in this deployment are human labels ("储蓄账户账户余额查询"), not
// the opaque hex/uuid tokens gbTaskIDPattern was written for; validating them
// with that pattern rejected every node of every real graph and left
// node-detail dead on arrival. What actually matters here is narrower and
// stricter at the same time: the id has to survive one percent-escaped path
// segment, and it must not be able to forge a request.
func gbValidateEntityID(raw string) (string, string) {
	nodeId := strings.TrimSpace(raw)
	if nodeId == "" {
		return "", "missing node_id"
	}
	if strings.ContainsAny(nodeId, "/\\%") {
		// A "/" cannot be carried at all: PathEscape turns it into %2F and
		// upstream Tomcat answers 400 for encoded separators. Name the actual
		// limitation, because "invalid node_id" would send the operator
		// hunting for a typo in an id that is spelled correctly.
		return "", "node_id cannot contain '/', '\\' or '%': the upstream cannot address such an entity id"
	}
	if strings.Contains(nodeId, "..") {
		return "", "invalid node_id: path traversal is not allowed"
	}
	if gbHasControlOrSpace(nodeId) {
		return "", "invalid node_id: control characters and spaces are not allowed"
	}
	// Bound it so a hostile id cannot become an absurd request line. Real ids
	// in the deployed graphs are under 40 bytes; 512 leaves wide headroom.
	if len(nodeId) > 512 {
		return "", "invalid node_id: longer than 512 bytes"
	}
	return nodeId, ""
}

// gbHasControlOrSpace reports whether s holds an ASCII control character or a
// space. Entity ids are free-form labels, so only these are rejected: they are
// what would let an id forge a header or break the upstream's path parsing.
func gbHasControlOrSpace(s string) bool {
	for _, r := range s {
		if r <= ' ' || r == 0x7f {
			return true
		}
	}
	return false
}

// GetKBGraphNodeDetail proxies GET /assets/{asset}/entities/{nodeId}: the
// per-node provenance view (node fields + anchored content). nodeId is the
// upstream entity id token and is validated before use.
func (h *GraphBuilderProxyHandler) GetKBGraphNodeDetail(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	out, err := h.gbFetchEntityDetail(ctx, kbId, c.Query("node_id"))
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}

// gbFetchEntityDetail validates an entity id and fetches its upstream detail
// record. Everything GetKBGraphNodeDetail does besides resolving KB access
// lives here so a test can drive it against a fake upstream and observe both
// the validation and the request that reaches graph-builder.
//
// Testing gbValidateEntityID on its own was not enough: the call site stayed
// free to validate with gbTaskIDPattern instead, which is exactly the bug this
// fixes — that pattern rejected all 94 node ids of the deployed graph.
func (h *GraphBuilderProxyHandler) gbFetchEntityDetail(
	ctx context.Context, kbId, rawNodeID string,
) (json.RawMessage, error) {
	q, reason := gbEntityDetailPath(kbId, rawNodeID)
	if reason != "" {
		return nil, apperrors.NewBadRequestError(reason)
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, q, nil, &out); err != nil {
		return nil, gbReadError(err, "node detail unavailable")
	}
	return out, nil
}

// DeployPreviewKBGraph proxies /api/org-graph/deploy-preview (GET upstream):
// the dry-run diff against the deploy target without touching it (unknown
// target ids are reported, not rejected). The upstream route is registered
// with @GetMapping, so the proxy forwards as GET and passes options through
// the query string. Kept synchronous like the reference deployment — the
// async /deploy-preview-jobs upgrade can follow once the frontend learns
// to poll it.
func (h *GraphBuilderProxyHandler) DeployPreviewKBGraph(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleEditor); !ok {
		return
	}
	// Options are optional: a preview with no options previews the active
	// version, which is what the UI's "预览部署" button sends.
	payload, ok := gbDecodeWholeGraphPayload(c, "deploy preview")
	if !ok {
		return
	}
	asset := gbAssetKey(kbId)
	query := url.Values{}
	query.Set("asset", asset)
	for k, rv := range payload {
		if k == "asset" {
			continue
		}
		var sv string
		if err := json.Unmarshal(rv, &sv); err != nil {
			_ = c.Error(apperrors.NewBadRequestError("deploy preview options must be string query values"))
			return
		}
		query.Set(k, sv)
	}
	var out json.RawMessage
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/deploy-preview?"+query.Encode(), nil, &out); err != nil {
		_ = c.Error(gbReadError(err, "deploy preview unavailable"))
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": json.RawMessage(out)})
}
