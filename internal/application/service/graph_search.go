package service

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/Tencent/WeKnora/internal/application/access"
	"github.com/Tencent/WeKnora/internal/application/repository"
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
)

type graphSearchService struct {
	graph    interfaces.GraphSearchRepository
	evidence interfaces.GraphSearchEvidenceRepository
	// knowledgeRepo and spanRepo are read-only enrichment sources for the
	// native entity-graph browse view: they let an empty canvas say *why* it is
	// empty (never extracted / still running / terminally failed) instead of
	// silently looking the same as success. Both may be nil (tests, or a
	// deployment without span tracing), in which case the enrichment no-ops and
	// the frontend falls back to its generic empty state.
	knowledgeRepo interfaces.KnowledgeRepository
	spanRepo      repository.KnowledgeSpanRepository
	// schemaGraph loads graph-builder assets for schema/template KBs. Native
	// KBs keep using graph (ListGraph); nil keeps the old behavior for tests
	// and deployments without graph-builder.
	schemaGraph interfaces.GraphBuilderGraphLoader
}

// NewGraphSearchService constructs the public-query provenance boundary.
func NewGraphSearchService(graph interfaces.GraphSearchRepository,
	evidence interfaces.GraphSearchEvidenceRepository,
	knowledgeRepo interfaces.KnowledgeRepository,
	spanRepo repository.KnowledgeSpanRepository,
) interfaces.GraphSearchService {
	return NewGraphSearchServiceWithSchemaGraph(graph, evidence, knowledgeRepo, spanRepo, nil)
}

// NewGraphSearchServiceWithSchemaGraph additionally wires schema/template
// graph-builder loading so Neighbors/ShortestPath/Analytics and EntityGraph
// work for both graph build modes.
func NewGraphSearchServiceWithSchemaGraph(graph interfaces.GraphSearchRepository,
	evidence interfaces.GraphSearchEvidenceRepository,
	knowledgeRepo interfaces.KnowledgeRepository,
	spanRepo repository.KnowledgeSpanRepository,
	schemaGraph interfaces.GraphBuilderGraphLoader,
) interfaces.GraphSearchService {
	return &graphSearchService{
		graph: graph, evidence: evidence,
		knowledgeRepo: knowledgeRepo, spanRepo: spanRepo, schemaGraph: schemaGraph,
	}
}

// loadQueryGraph selects the graph source for the KB build mode and bounds the
// result to limit nodes. A schema asset can exceed the snapshot bound just like
// a native graph, so it is truncated here rather than in the loader.
func (s *graphSearchService) loadQueryGraph(
	ctx context.Context, kb *types.KnowledgeBase, limit int,
) (*types.GraphData, error) {
	var graph *types.GraphData
	var err error
	if s.schemaGraph != nil && !kb.IsNativeGraphBuild() {
		graph, err = s.schemaGraph.LoadGraph(ctx, kb.ID)
	} else {
		graph, err = s.graph.ListGraph(ctx, types.NameSpace{KnowledgeBase: kb.ID}, limit)
	}
	if err != nil {
		logger.ErrorWithFields(ctx, err, nil)
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph query is temporarily unavailable")
	}
	return boundGraphData(graph, limit), nil
}

// graphQueryReadable reports whether the KB exposes a readable graph. Graph
// KBs built by graph-builder (schema/template mode) do not set the native
// extraction flags, so IsGraphEnabled alone would reject every schema asset.
func graphQueryReadable(kb *types.KnowledgeBase) bool {
	return kb != nil && (kb.IsGraphEnabled() || kb.Type == types.KnowledgeBaseTypeGraph)
}

func boundGraphData(graph *types.GraphData, limit int) *types.GraphData {
	if graph == nil || limit <= 0 || len(graph.Node) <= limit {
		return graph
	}
	bounded := *graph
	bounded.Node = graph.Node[:limit]
	bounded.NodeTruncated = true
	bounded.RelationTruncated = true
	return &bounded
}

func (s *graphSearchService) Search(
	ctx context.Context, kb *types.KnowledgeBase, req types.GraphSearchRequest,
) (*types.GraphSearchResult, error) {
	if kb == nil || !access.HasKBGrant(ctx, kb.ID, kb.TenantID, types.OrgRoleViewer) {
		return nil, apperrors.NewForbiddenError("An explicit read grant for this knowledge base is required")
	}
	if scope, ok := types.TenantAPIKeyScopeFromContext(ctx); ok && !scope.FullAccess &&
		!scope.HasCapability(types.APIKeyCapabilityRetrieve) {
		return nil, apperrors.NewForbiddenError("The API key requires retrieve capability")
	}
	if err := req.Normalize(); err != nil {
		return nil, apperrors.NewBadRequestError(err.Error())
	}
	if !kb.IsGraphEnabled() {
		return nil, apperrors.NewConflictError("Knowledge graph is not enabled for this knowledge base")
	}
	ctx, cancel := context.WithTimeout(ctx, types.GraphSearchTimeout)
	defer cancel()
	candidates, err := s.graph.SearchGraph(ctx, types.NameSpace{KnowledgeBase: kb.ID}, req.Query)
	if err != nil {
		logger.ErrorWithFields(ctx, err, nil)
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph query is temporarily unavailable")
	}
	if candidates == nil || candidates.Graph == nil {
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph backend is not configured")
	}
	result := &types.GraphSearchResult{
		KnowledgeBaseID: kb.ID, Query: req.Query,
		Entities: []types.GraphSearchEntity{}, Relationships: []types.GraphSearchRelation{},
		SourceChunks: []types.GraphSearchSourceChunk{},
		Meta: types.GraphSearchMeta{
			TruncationReasons: []string{}, MaxNodes: req.MaxNodes,
			MaxRelations: req.MaxRelations, MaxSourceChunks: req.MaxSourceChunks,
		},
	}
	mark := func(reason string) {
		result.Meta.Truncated = true
		if !slices.Contains(result.Meta.TruncationReasons, reason) {
			result.Meta.TruncationReasons = append(result.Meta.TruncationReasons, reason)
		}
	}
	for _, reason := range candidates.TruncationReasons {
		mark(reason)
	}
	ids := []string{}
	wanted := map[string]bool{}
	eligible := map[string][]string{}
	for _, node := range candidates.Graph.Node {
		if node == nil || node.ID == "" || node.Name == "" || node.KnowledgeID == "" || len(node.Chunks) == 0 {
			continue
		}
		if utf8.RuneCountInString(node.Name) > types.GraphSearchMaxNameRunes ||
			len(node.KnowledgeID) > 128 || len(node.Chunks) > types.GraphSearchMaxEvidence {
			mark("entity_fields")
			continue
		}
		chunkIDs := []string{}
		additional := []string{}
		valid := true
		for _, id := range node.Chunks {
			if id == "" || len(id) > 128 {
				valid = false
				mark("entity_fields")
				break
			}
			if !slices.Contains(chunkIDs, id) {
				chunkIDs = append(chunkIDs, id)
				if !wanted[id] {
					additional = append(additional, id)
				}
			}
		}
		if !valid {
			continue
		}
		if len(ids)+len(additional) > types.GraphSearchMaxEvidence {
			mark("candidate_source_chunks")
			continue
		}
		for _, id := range additional {
			wanted[id] = true
			ids = append(ids, id)
		}
		slices.Sort(chunkIDs)
		eligible[node.ID] = chunkIDs
	}
	sources := map[string]types.GraphSearchSourceChunk{}
	if len(ids) != 0 {
		rows, err := s.evidence.GetGraphSourceChunks(ctx, kb.TenantID, kb.ID, ids)
		if err != nil {
			logger.ErrorWithFields(ctx, err, nil)
			return nil, apperrors.NewInternalServerError("Failed to validate graph source chunks")
		}
		for _, row := range rows {
			if wanted[row.ID] && row.TenantID == kb.TenantID && row.KnowledgeBaseID == kb.ID {
				sources[row.ID] = row
			}
		}
	}
	// Conservative provenance: every cited chunk must still be enabled, live
	// and in this exact document/KB. Attributes are document-level aggregates;
	// validating just one surviving chunk could expose disabled-source facts.
	nodes := map[string]types.GraphSearchEntity{}
	publicIDs := map[string]bool{}
	returnedSources := map[string]bool{}
	for _, node := range candidates.Graph.Node {
		if node == nil {
			continue
		}
		chunkIDs, ok := eligible[node.ID]
		if !ok {
			continue
		}
		valid, extra := true, 0
		for _, id := range chunkIDs {
			if row, ok := sources[id]; !ok || row.KnowledgeID != node.KnowledgeID {
				valid = false
				break
			}
			if !returnedSources[id] {
				extra++
			}
		}
		if !valid {
			continue
		}
		id := graphSearchPublicID("entity", kb.ID, node.KnowledgeID, node.Name)
		if publicIDs[id] {
			continue
		}
		if len(result.Entities) >= req.MaxNodes {
			mark("max_nodes")
			continue
		}
		if len(result.SourceChunks)+extra > req.MaxSourceChunks {
			mark("max_source_chunks")
			continue
		}
		attributes := []string{}
		for i, attribute := range node.Attributes {
			if i == types.GraphSearchMaxAttributes {
				mark("entity_fields")
				break
			}
			text := []rune(attribute)
			if len(text) > types.GraphSearchMaxAttributeRunes {
				attribute = string(text[:types.GraphSearchMaxAttributeRunes])
				mark("entity_fields")
			}
			attributes = append(attributes, attribute)
		}
		entity := types.GraphSearchEntity{
			ID: id, Name: node.Name, KnowledgeID: node.KnowledgeID,
			Attributes: attributes, SourceChunkIDs: chunkIDs,
		}
		nodes[node.ID] = entity
		publicIDs[id] = true
		result.Entities = append(result.Entities, entity)
		for _, id := range chunkIDs {
			if !returnedSources[id] {
				row := sources[id]
				result.SourceChunks = append(result.SourceChunks, row)
				returnedSources[id] = true
				if row.ContentTruncated || row.TitleTruncated {
					mark("source_fields")
				}
			}
		}
	}
	seenRelations := map[string]bool{}
	for _, relation := range candidates.Graph.Relation {
		if relation == nil {
			continue
		}
		source, sourceOK := nodes[relation.SourceID]
		target, targetOK := nodes[relation.TargetID]
		if !sourceOK || !targetOK || source.KnowledgeID != target.KnowledgeID || relation.Type == "" {
			continue
		}
		if utf8.RuneCountInString(relation.Type) > 128 {
			mark("relation_fields")
			continue
		}
		id := graphSearchPublicID("relation", source.ID, target.ID, relation.Type)
		if seenRelations[id] {
			continue
		}
		seenRelations[id] = true
		if len(result.Relationships) >= req.MaxRelations {
			mark("max_relations")
			continue
		}
		chunkIDs := append([]string{}, source.SourceChunkIDs...)
		for _, id := range target.SourceChunkIDs {
			if !slices.Contains(chunkIDs, id) {
				chunkIDs = append(chunkIDs, id)
			}
		}
		slices.Sort(chunkIDs)
		result.Relationships = append(result.Relationships, types.GraphSearchRelation{
			ID: id, SourceID: source.ID, TargetID: target.ID, Type: relation.Type, SourceChunkIDs: chunkIDs,
		})
	}
	return result, nil
}

// EntityGraph returns a bounded read-only view of every extracted entity and
// relation in one KB, for the native graph browsing tab. Unlike Search it
// performs no seed query and no chunk provenance validation: the browse view
// is a snapshot of what extraction actually produced.
func (s *graphSearchService) EntityGraph(ctx context.Context, kb *types.KnowledgeBase, limit int) (*types.EntityGraphResult, error) {
	if kb == nil || !access.HasKBGrant(ctx, kb.ID, kb.TenantID, types.OrgRoleViewer) {
		return nil, apperrors.NewForbiddenError("An explicit read grant for this knowledge base is required")
	}
	if scope, ok := types.TenantAPIKeyScopeFromContext(ctx); ok && !scope.FullAccess &&
		!scope.HasCapability(types.APIKeyCapabilityRetrieve) {
		return nil, apperrors.NewForbiddenError("The API key requires retrieve capability")
	}
	if !graphQueryReadable(kb) {
		return nil, apperrors.NewConflictError("Knowledge graph is not enabled for this knowledge base")
	}
	if limit <= 0 || limit > types.EntityGraphMaxNodes {
		limit = types.EntityGraphMaxNodes
	}

	ctx, cancel := context.WithTimeout(ctx, types.GraphSearchTimeout)
	defer cancel()

	graph, err := s.loadQueryGraph(ctx, kb, limit)
	if err != nil {
		return nil, err
	}

	result := &types.EntityGraphResult{
		KnowledgeBaseID: kb.ID,
		Nodes:           []types.EntityGraphNode{},
		Relations:       []types.EntityGraphRelation{},
	}
	if graph == nil {
		s.enrichBuildStatus(ctx, kb, result)
		return result, nil
	}
	if graph.BackendUnavailable {
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph query is temporarily unavailable")
	}
	result.Truncated = graph.NodeTruncated || graph.RelationTruncated

	idByElement := map[string]string{}
	indexByPublic := map[string]int{}
	for _, node := range graph.Node {
		if node == nil || node.Name == "" {
			continue
		}
		elementKey := node.ID
		if elementKey == "" {
			// Test/legacy stores may omit the backend identity; fall back to
			// the historical name-based identity for those stores only.
			elementKey = "name:" + node.Name
		}
		publicID := graphQueryNodePublicID(kb.ID, node)
		idByElement[elementKey] = publicID
		if idx, exists := indexByPublic[publicID]; exists {
			// Backend rows that resolve to the same public identity are one
			// entity; merge their evidence instead of emitting duplicate node
			// IDs that the browser cannot distinguish.
			existing := &result.Nodes[idx]
			seenAttributes := make(map[string]bool, len(existing.Attributes))
			for _, attribute := range existing.Attributes {
				seenAttributes[attribute] = true
			}
			for _, attribute := range node.Attributes {
				if !seenAttributes[attribute] {
					existing.Attributes = append(existing.Attributes, attribute)
					seenAttributes[attribute] = true
				}
			}
			if len(node.Chunks) > existing.SourceChunkCount {
				existing.SourceChunkCount = len(node.Chunks)
			}
			continue
		}
		indexByPublic[publicID] = len(result.Nodes)
		result.Nodes = append(result.Nodes, types.EntityGraphNode{
			ID:               publicID,
			KnowledgeID:      node.KnowledgeID,
			Name:             node.Name,
			Attributes:       append([]string{}, node.Attributes...),
			SourceChunkCount: len(node.Chunks),
		})
	}

	degree := map[string]int{}
	seenRelations := map[string]bool{}
	for _, relation := range graph.Relation {
		if relation == nil || relation.Node1 == "" || relation.Node2 == "" || relation.Type == "" {
			continue
		}
		sourceKey := relation.SourceID
		targetKey := relation.TargetID
		if sourceKey == "" {
			sourceKey = "name:" + relation.Node1
		}
		if targetKey == "" {
			targetKey = "name:" + relation.Node2
		}
		sourceID, sourceOK := idByElement[sourceKey]
		targetID, targetOK := idByElement[targetKey]
		if !sourceOK || !targetOK {
			continue
		}
		relationKey := sourceID + "\x00" + targetID + "\x00" + relation.Type
		if seenRelations[relationKey] {
			continue
		}
		seenRelations[relationKey] = true
		degree[sourceID]++
		degree[targetID]++
		result.Relations = append(result.Relations, types.EntityGraphRelation{
			SourceID: sourceID,
			TargetID: targetID,
			Source:   relation.Node1,
			Target:   relation.Node2,
			Type:     relation.Type,
		})
	}
	for i := range result.Nodes {
		result.Nodes[i].Degree = degree[result.Nodes[i].ID]
	}
	// Even a non-empty graph is enriched: a KB where one document extracted
	// cleanly and another terminally failed silently looks complete, so the
	// partial-failure signal has to ride along on the success path too.
	s.enrichBuildStatus(ctx, kb, result)
	return result, nil
}

// entityGraphBuildReasonRunes caps the derived failure detail carried to the
// frontend so a long model/stack error cannot bloat the browse response.
const entityGraphBuildReasonRunes = 200

// enrichBuildStatus derives EntityGraphResult.BuildStatus and the failed-doc
// list from document parse states plus graph-extraction spans. It is strictly
// best-effort: every failure path logs and leaves the result untouched so the
// browse view still renders the graph it already has. A nil knowledgeRepo or
// spanRepo (tests, or a deployment without span tracing) means the generic
// empty state stays, which is the pre-#129 behaviour.
func (s *graphSearchService) enrichBuildStatus(ctx context.Context, kb *types.KnowledgeBase, result *types.EntityGraphResult) {
	status := s.deriveGraphBuildStatus(ctx, kb, len(result.Nodes) > 0)
	result.BuildStatus = status.Status
	result.BuildReason = status.Reason
	result.BuildFailedDocs = status.FailedDocs
	result.BuildFailures = status.Failures
}

type graphBuildStatus struct {
	Status     string
	Reason     string
	FailedDocs int
	Failures   []types.EntityGraphBuildFailure
}

func (s *graphSearchService) deriveGraphBuildStatus(
	ctx context.Context, kb *types.KnowledgeBase, hasNodes bool,
) graphBuildStatus {
	if s.knowledgeRepo == nil || s.spanRepo == nil || kb == nil {
		return graphBuildStatus{}
	}
	knowledges, err := s.knowledgeRepo.ListKnowledgeByKnowledgeBaseID(ctx, kb.TenantID, kb.ID)
	if err != nil {
		logger.Warnf(ctx, "entity-graph build status: list knowledge failed for kb %s: %v", kb.ID, err)
		if hasNodes {
			return graphBuildStatus{Status: types.EntityGraphBuildReady}
		}
		return graphBuildStatus{Status: types.EntityGraphBuildNone}
	}
	if len(knowledges) == 0 {
		return graphBuildStatus{Status: types.EntityGraphBuildNone}
	}

	// A document still parsing (or finalizing) means extraction may not have
	// run yet, so an empty canvas is "running", not "none". Track the latest
	// in-flight state to decide between running and a settled verdict.
	ids := make([]string, 0, len(knowledges))
	byID := make(map[string]*types.Knowledge, len(knowledges))
	parseInFlight := 0
	for _, k := range knowledges {
		if k == nil {
			continue
		}
		ids = append(ids, k.ID)
		byID[k.ID] = k
		switch k.ParseStatus {
		case types.ParseStatusPending, types.ParseStatusProcessing, types.ParseStatusFinalizing:
			parseInFlight++
		}
	}
	aggregates, err := s.spanRepo.GraphExtractStatus(ctx, ids)
	if err != nil {
		logger.Warnf(ctx, "entity-graph build status: span query failed for kb %s: %v", kb.ID, err)
		if hasNodes {
			return graphBuildStatus{Status: types.EntityGraphBuildReady}
		} else if parseInFlight > 0 {
			return graphBuildStatus{Status: types.EntityGraphBuildRunning}
		}
		return graphBuildStatus{Status: types.EntityGraphBuildNone}
	}

	// Classify each document and collect the terminally-failed ones.
	failedDocs := make([]types.EntityGraphBuildFailure, 0)
	anyInFlight := parseInFlight > 0
	anyExtracted := false
	var repCode, repMsg string
	for _, k := range knowledges {
		if k == nil {
			continue
		}
		agg, ok := aggregates[k.ID]
		if !ok {
			// No graph-extraction span at all for this document.
			continue
		}
		if agg.InFlight > 0 {
			anyInFlight = true
		}
		if agg.Done > 0 || agg.InFlight > 0 {
			anyExtracted = true
		}
		// Terminally failed = has failures and nothing left running for it.
		if agg.Failed > 0 && agg.InFlight == 0 {
			if repCode == "" && agg.ErrorCode != "" {
				repCode, repMsg = agg.ErrorCode, agg.ErrorMessage
			}
			title := strings.TrimSpace(k.Title)
			if title == "" {
				title = strings.TrimSpace(k.FileName)
			}
			failedDocs = append(failedDocs, types.EntityGraphBuildFailure{
				KnowledgeID:  k.ID,
				Title:        boundRunes(title, 120),
				ErrorCode:    agg.ErrorCode,
				Reason:       boundRunes(strings.TrimSpace(agg.ErrorMessage), entityGraphBuildReasonRunes),
				FailedChunks: agg.Failed,
			})
		}
	}

	// BuildStatus precedence: an in-flight extraction outranks everything (the
	// canvas is about to change); otherwise a non-empty graph is "ready" but may
	// still carry partial failures; then any terminal failure on an empty graph
	// is "failed"; then a clean-but-empty run is "empty"; else "none".
	//
	// Note the failed case is NOT gated on "nothing extracted": if the graph is
	// empty, no document actually produced entities, so another document having
	// a done-span (e.g. a chunk the model declined, contributing zero entities)
	// must not downgrade a real terminal failure to the benign "empty" state.
	// Surfacing the actionable failure wins.
	status := graphBuildStatus{}
	switch {
	case anyInFlight:
		status.Status = types.EntityGraphBuildRunning
	case hasNodes:
		status.Status = types.EntityGraphBuildReady
	case len(failedDocs) > 0:
		status.Status = types.EntityGraphBuildFailed
	case anyExtracted:
		status.Status = types.EntityGraphBuildEmpty
	default:
		status.Status = types.EntityGraphBuildNone
	}

	if len(failedDocs) > 0 {
		status.FailedDocs = len(failedDocs)
		if repCode != "" || repMsg != "" {
			status.Reason = boundRunes(strings.TrimSpace(repCode+" "+repMsg), entityGraphBuildReasonRunes)
		}
		shown := failedDocs
		if len(shown) > types.EntityGraphBuildFailureLimit {
			shown = shown[:types.EntityGraphBuildFailureLimit]
		}
		status.Failures = shown
	}
	return status
}

// boundRunes truncates s to at most n runes, appending an ellipsis when it
// clips, so derived diagnostics cannot bloat the browse response.
func boundRunes(s string, n int) string {
	if n <= 0 {
		return s
	}
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n]) + "…"
}

// JSON tuple encoding avoids delimiter collisions; IDs survive graph reindexing
// and never expose Neo4j element IDs or conflate same-named document instances.
func graphSearchPublicID(parts ...string) string {
	data, _ := json.Marshal(parts)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}
