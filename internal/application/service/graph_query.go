package service

import (
	"context"
	"fmt"
	"math"
	"slices"
	"sort"
	"strings"

	"github.com/Tencent/WeKnora/internal/application/access"
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
)

// graphQuerySnapshot is a bounded, in-memory read model of one native entity
// graph. All public query/analytics operations are computed from this snapshot
// so they share one deterministic, testable code path independent of the
// backing graph database.
type graphQuerySnapshot struct {
	kbID      string
	nodes     map[string]*types.GraphNode
	order     []string
	relations []*types.GraphRelation
	adjacency map[string][]string
	degree    map[string]int
	aliases   map[string]string
	truncated bool
}

func (s *graphSearchService) authorizeGraphQueryRead(ctx context.Context, kb *types.KnowledgeBase) error {
	if kb == nil || !access.HasKBGrant(ctx, kb.ID, kb.TenantID, types.OrgRoleViewer) {
		return apperrors.NewForbiddenError("An explicit read grant for this knowledge base is required")
	}
	if scope, ok := types.TenantAPIKeyScopeFromContext(ctx); ok && !scope.FullAccess &&
		!scope.HasCapability(types.APIKeyCapabilityRetrieve) {
		return apperrors.NewForbiddenError("The API key requires retrieve capability")
	}
	if !graphQueryReadable(kb) {
		return apperrors.NewConflictError("Knowledge graph is not enabled for this knowledge base")
	}
	return nil
}

func (s *graphSearchService) loadGraphQuerySnapshot(
	ctx context.Context, kb *types.KnowledgeBase,
) (*graphQuerySnapshot, error) {
	ctx, cancel := context.WithTimeout(ctx, types.GraphSearchTimeout)
	defer cancel()

	graph, err := s.loadQueryGraph(ctx, kb, types.GraphQuerySnapshotMaxNodes)
	if err != nil {
		return nil, err
	}

	snapshot := &graphQuerySnapshot{
		kbID:      kb.ID,
		nodes:     map[string]*types.GraphNode{},
		adjacency: map[string][]string{},
		degree:    map[string]int{},
		aliases:   map[string]string{},
	}
	if graph == nil {
		return snapshot, nil
	}
	if graph.BackendUnavailable {
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph query is temporarily unavailable")
	}
	snapshot.truncated = graph.NodeTruncated || graph.RelationTruncated
	for _, node := range graph.Node {
		if node == nil || strings.TrimSpace(node.Name) == "" {
			continue
		}
		key := graphQueryNodeKey(node)
		if node.ID != "" {
			// Relations reference the backend element ID; keep an alias so
			// duplicate backend nodes that share the same public identity are
			// merged without dropping their edges.
			snapshot.aliases[node.ID] = key
		}
		if _, exists := snapshot.nodes[key]; exists {
			continue
		}
		snapshot.nodes[key] = node
		snapshot.order = append(snapshot.order, key)
	}
	sort.Slice(snapshot.order, func(i, j int) bool {
		a, b := snapshot.nodes[snapshot.order[i]], snapshot.nodes[snapshot.order[j]]
		if a.Name != b.Name {
			return a.Name < b.Name
		}
		if a.KnowledgeID != b.KnowledgeID {
			return a.KnowledgeID < b.KnowledgeID
		}
		return snapshot.order[i] < snapshot.order[j]
	})

	seenRelations := map[string]bool{}
	neighborSets := make(map[string]map[string]bool, len(snapshot.order))
	nameToKeys := make(map[string][]string, len(snapshot.order))
	for _, key := range snapshot.order {
		neighborSets[key] = map[string]bool{}
		name := snapshot.nodes[key].Name
		nameToKeys[name] = append(nameToKeys[name], key)
	}
	resolveEndpoint := func(preferredID, name string) (string, bool) {
		if preferredID != "" {
			if key, ok := snapshot.aliases[preferredID]; ok {
				return key, true
			}
			if _, ok := snapshot.nodes[preferredID]; ok {
				return preferredID, true
			}
		}
		keys := nameToKeys[name]
		if len(keys) != 1 {
			return "", false
		}
		return keys[0], true
	}
	for _, relation := range graph.Relation {
		if relation == nil {
			continue
		}
		relationType := relation.Type
		if relation.Node1 == "" || relation.Node2 == "" || relationType == "" {
			continue
		}
		source, sourceOK := resolveEndpoint(relation.SourceID, relation.Node1)
		target, targetOK := resolveEndpoint(relation.TargetID, relation.Node2)
		if !sourceOK || !targetOK {
			continue
		}
		key := source + "\x00" + target + "\x00" + relationType
		if seenRelations[key] {
			continue
		}
		seenRelations[key] = true
		copied := *relation
		copied.SourceID = source
		copied.TargetID = target
		copied.Node1 = snapshot.nodes[source].Name
		copied.Node2 = snapshot.nodes[target].Name
		snapshot.relations = append(snapshot.relations, &copied)
		snapshot.degree[source]++
		snapshot.degree[target]++
		if source != target {
			neighborSets[source][target] = true
			neighborSets[target][source] = true
		}
	}
	for key, set := range neighborSets {
		if len(set) == 0 {
			continue
		}
		neighbors := make([]string, 0, len(set))
		for neighbor := range set {
			neighbors = append(neighbors, neighbor)
		}
		sort.Slice(neighbors, func(i, j int) bool {
			a, b := snapshot.nodes[neighbors[i]], snapshot.nodes[neighbors[j]]
			if a.Name != b.Name {
				return a.Name < b.Name
			}
			return neighbors[i] < neighbors[j]
		})
		snapshot.adjacency[key] = neighbors
	}
	return snapshot, nil
}

func graphQueryNodeKey(node *types.GraphNode) string {
	// The public node ID is derived from (knowledge_id, name); key the
	// snapshot by the same identity so duplicate backend rows do not surface
	// as two nodes with the same public ID.
	if node == nil {
		return ""
	}
	if node.KnowledgeID != "" || node.Name == "" {
		return node.KnowledgeID + "\x00" + node.Name
	}
	if node.ID != "" {
		// Schema-mode nodes have no document identity; their graph-builder
		// node ID is the stable entity identity.
		return "id:" + node.ID
	}
	return node.Name
}

// graphQueryNodePublicID derives the public ID consistently for native
// (knowledge_id + name) and schema (node ID + name) entities.
func graphQueryNodePublicID(kbID string, node *types.GraphNode) string {
	if node == nil {
		return ""
	}
	if node.KnowledgeID != "" || node.ID == "" {
		return graphSearchPublicID("graph-node", kbID, node.KnowledgeID, node.Name)
	}
	return graphSearchPublicID("graph-node", kbID, node.ID, node.Name)
}

// findNode resolves an entity name exactly first, then by a unique
// case-insensitive match. Same-named entities from different documents stay
// distinct; callers can disambiguate with knowledgeID.
func (s *graphQuerySnapshot) findNode(name, knowledgeID string) (string, bool, error) {
	matches := s.findNodeMatches(name, knowledgeID, true)
	if len(matches) == 0 {
		matches = s.findNodeMatches(name, knowledgeID, false)
	}
	if len(matches) == 0 {
		return "", false, nil
	}
	if len(matches) > 1 {
		return "", false, apperrors.NewBadRequestError(
			fmt.Sprintf("entity %q matches multiple documents; specify knowledge_id", name))
	}
	return matches[0], true, nil
}

func (s *graphQuerySnapshot) findNodeMatches(name, knowledgeID string, exact bool) []string {
	name = strings.TrimSpace(name)
	lowered := strings.ToLower(name)
	matches := make([]string, 0, 1)
	for _, key := range s.order {
		node := s.nodes[key]
		if node == nil {
			continue
		}
		if knowledgeID != "" && node.KnowledgeID != knowledgeID {
			continue
		}
		if exact {
			if node.Name != name {
				continue
			}
		} else if strings.ToLower(node.Name) != lowered {
			continue
		}
		matches = append(matches, key)
	}
	return matches
}

func (s *graphQuerySnapshot) publicNodeID(key string) string {
	node := s.nodes[key]
	if node == nil {
		return ""
	}
	return graphQueryNodePublicID(s.kbID, node)
}

func (s *graphQuerySnapshot) publicNode(key string) types.GraphQueryNode {
	attributes := []string{}
	node := s.nodes[key]
	if node != nil {
		limit := len(node.Attributes)
		if limit > types.GraphSearchMaxAttributes {
			limit = types.GraphSearchMaxAttributes
		}
		for _, attribute := range node.Attributes[:limit] {
			attributes = append(attributes, boundRunes(attribute, types.GraphSearchMaxAttributeRunes))
		}
	}
	result := types.GraphQueryNode{
		ID:         s.publicNodeID(key),
		Attributes: attributes,
		Degree:     s.degree[key],
	}
	if node != nil {
		result.Name = node.Name
		result.KnowledgeID = node.KnowledgeID
	}
	return result
}

func (s *graphQuerySnapshot) publicRelation(relation *types.GraphRelation) types.GraphQueryRelation {
	source, target := s.nodes[relation.SourceID], s.nodes[relation.TargetID]
	if source == nil || target == nil {
		return types.GraphQueryRelation{}
	}
	return types.GraphQueryRelation{
		ID: graphSearchPublicID("graph-relation", s.kbID,
			source.KnowledgeID, source.Name, target.KnowledgeID, target.Name, relation.Type),
		SourceID: s.publicNodeID(relation.SourceID),
		TargetID: s.publicNodeID(relation.TargetID),
		Source:   source.Name,
		Target:   target.Name,
		Type:     relation.Type,
	}
}

func (s *graphQuerySnapshot) edgeBetween(source, target string) *types.GraphRelation {
	var reverse *types.GraphRelation
	for _, relation := range s.relations {
		if relation.SourceID == source && relation.TargetID == target {
			return relation
		}
		if relation.SourceID == target && relation.TargetID == source && reverse == nil {
			reverse = relation
		}
	}
	return reverse
}

// Neighbors returns the bounded neighborhood of one entity.
func (s *graphSearchService) Neighbors(
	ctx context.Context, kb *types.KnowledgeBase, req types.GraphNeighborsRequest,
) (*types.GraphNeighborsResult, error) {
	if err := s.authorizeGraphQueryRead(ctx, kb); err != nil {
		return nil, err
	}
	if err := req.Normalize(); err != nil {
		return nil, apperrors.NewBadRequestError(err.Error())
	}
	snapshot, err := s.loadGraphQuerySnapshot(ctx, kb)
	if err != nil {
		return nil, err
	}
	result := &types.GraphNeighborsResult{
		KnowledgeBaseID: kb.ID,
		Name:            req.Name,
		Depth:           req.Depth,
		Nodes:           []types.GraphQueryNode{},
		Relations:       []types.GraphQueryRelation{},
		Truncated:       snapshot.truncated,
	}
	center, ok, err := snapshot.findNode(req.Name, req.KnowledgeID)
	if err != nil {
		return nil, err
	}
	if !ok {
		return result, nil
	}
	result.Found = true
	result.Name = snapshot.nodes[center].Name

	distances := map[string]int{center: 0}
	order := []string{center}
	queue := []string{center}
	for head := 0; head < len(queue); head++ {
		current := queue[head]
		if distances[current] >= req.Depth {
			continue
		}
		for _, neighbor := range snapshot.adjacency[current] {
			if _, seen := distances[neighbor]; seen {
				continue
			}
			if len(order) >= req.Limit {
				result.Truncated = true
				break
			}
			distances[neighbor] = distances[current] + 1
			order = append(order, neighbor)
			queue = append(queue, neighbor)
		}
		if result.Truncated {
			break
		}
	}

	included := make(map[string]bool, len(order))
	for _, key := range order {
		included[key] = true
		result.Nodes = append(result.Nodes, snapshot.publicNode(key))
	}
	for _, relation := range snapshot.relations {
		if !included[relation.SourceID] || !included[relation.TargetID] {
			continue
		}
		if len(result.Relations) >= types.GraphQueryMaxResultRelations {
			result.Truncated = true
			break
		}
		result.Relations = append(result.Relations, snapshot.publicRelation(relation))
	}
	return result, nil
}

// ShortestPath returns the shortest undirected path between two entities while
// preserving each relation's original direction in the response.
func (s *graphSearchService) ShortestPath(
	ctx context.Context, kb *types.KnowledgeBase, req types.GraphPathRequest,
) (*types.GraphPathResult, error) {
	if err := s.authorizeGraphQueryRead(ctx, kb); err != nil {
		return nil, err
	}
	if err := req.Normalize(); err != nil {
		return nil, apperrors.NewBadRequestError(err.Error())
	}
	snapshot, err := s.loadGraphQuerySnapshot(ctx, kb)
	if err != nil {
		return nil, err
	}
	result := &types.GraphPathResult{
		KnowledgeBaseID: kb.ID,
		Source:          req.Source,
		Target:          req.Target,
		Truncated:       snapshot.truncated,
		MaxDepth:        req.MaxDepth,
		Nodes:           []types.GraphQueryNode{},
		Relations:       []types.GraphQueryRelation{},
	}
	source, sourceOK, err := snapshot.findNode(req.Source, req.SourceKnowledgeID)
	if err != nil {
		return nil, err
	}
	if !sourceOK {
		result.Reason = "source_not_found"
		return result, nil
	}
	target, targetOK, err := snapshot.findNode(req.Target, req.TargetKnowledgeID)
	if err != nil {
		return nil, err
	}
	if !targetOK {
		result.Reason = "target_not_found"
		return result, nil
	}
	if source == target {
		result.Found = true
		result.Nodes = append(result.Nodes, snapshot.publicNode(source))
		return result, nil
	}

	parent := map[string]string{source: ""}
	depth := map[string]int{source: 0}
	queue := []string{source}
	found := false
	for head := 0; head < len(queue) && !found; head++ {
		current := queue[head]
		if depth[current] >= req.MaxDepth {
			continue
		}
		for _, neighbor := range snapshot.adjacency[current] {
			if _, seen := parent[neighbor]; seen {
				continue
			}
			parent[neighbor] = current
			depth[neighbor] = depth[current] + 1
			queue = append(queue, neighbor)
			if neighbor == target {
				found = true
				break
			}
		}
	}
	if !found {
		switch {
		case snapshot.truncated:
			result.Reason = "snapshot_truncated"
		case pathDepthExceeded(snapshot.adjacency, parent, depth, req.MaxDepth):
			result.Reason = "depth_exceeded"
		default:
			result.Reason = "disconnected"
		}
		return result, nil
	}

	path := []string{}
	for current := target; ; current = parent[current] {
		path = append(path, current)
		if current == source {
			break
		}
	}
	slices.Reverse(path)
	result.Found = true
	for _, key := range path {
		result.Nodes = append(result.Nodes, snapshot.publicNode(key))
	}
	for i := 0; i+1 < len(path); i++ {
		if edge := snapshot.edgeBetween(path[i], path[i+1]); edge != nil {
			result.Relations = append(result.Relations, snapshot.publicRelation(edge))
		}
	}
	return result, nil
}

// pathDepthExceeded reports whether the BFS stopped only because it reached the
// requested depth: a frontier node still has an unvisited neighbor. Without
// this, found=false would conflate "not connected" with "path is deeper than
// max_depth".
func pathDepthExceeded(adjacency map[string][]string, parent map[string]string, depth map[string]int, maxDepth int) bool {
	for current, currentDepth := range depth {
		if currentDepth < maxDepth {
			continue
		}
		for _, neighbor := range adjacency[current] {
			if _, seen := parent[neighbor]; !seen {
				return true
			}
		}
	}
	return false
}

// Analytics returns bounded graph statistics computed over the snapshot.
func (s *graphSearchService) Analytics(
	ctx context.Context, kb *types.KnowledgeBase, req types.GraphAnalyticsRequest,
) (*types.GraphAnalyticsResult, error) {
	if err := s.authorizeGraphQueryRead(ctx, kb); err != nil {
		return nil, err
	}
	if err := req.Normalize(); err != nil {
		return nil, apperrors.NewBadRequestError(err.Error())
	}
	snapshot, err := s.loadGraphQuerySnapshot(ctx, kb)
	if err != nil {
		return nil, err
	}
	result := &types.GraphAnalyticsResult{
		KnowledgeBaseID: kb.ID,
		NodeCount:       len(snapshot.order),
		RelationCount:   len(snapshot.relations),
		SnapshotLimit:   types.GraphQuerySnapshotMaxNodes,
		Truncated:       snapshot.truncated,
		CommunityLimit:  types.GraphQueryAnalyticsMaxCommunities,
		Communities:     []types.GraphCommunity{},
		TopDegree:       []types.GraphRankItem{},
		TopPageRank:     []types.GraphRankItem{},
		RelationTypes:   []types.GraphTypeCount{},
	}
	status := s.deriveGraphBuildStatus(ctx, kb, len(snapshot.order) > 0)
	result.BuildStatus = status.Status
	result.BuildReason = status.Reason
	result.BuildFailedDocs = status.FailedDocs
	result.BuildFailures = status.Failures
	if len(snapshot.order) == 0 {
		return result, nil
	}
	result.AverageDegree = math.Round(
		float64(result.RelationCount*2)/float64(result.NodeCount)*1e4,
	) / 1e4

	typeCounts := map[string]int{}
	for _, relation := range snapshot.relations {
		typeCounts[relation.Type]++
	}
	result.RelationTypes = sortedGraphTypeCounts(typeCounts)

	degreeItems := make([]types.GraphRankItem, 0, len(snapshot.order))
	for _, key := range snapshot.order {
		node := snapshot.nodes[key]
		degree := snapshot.degree[key]
		degreeItems = append(degreeItems, types.GraphRankItem{
			ID: snapshot.publicNodeID(key), Name: node.Name, KnowledgeID: node.KnowledgeID,
			Score: float64(degree), Degree: degree,
		})
	}
	sort.Slice(degreeItems, func(i, j int) bool {
		if degreeItems[i].Degree != degreeItems[j].Degree {
			return degreeItems[i].Degree > degreeItems[j].Degree
		}
		if degreeItems[i].Name != degreeItems[j].Name {
			return degreeItems[i].Name < degreeItems[j].Name
		}
		return degreeItems[i].ID < degreeItems[j].ID
	})
	if len(degreeItems) > req.TopN {
		degreeItems = degreeItems[:req.TopN]
	}
	result.TopDegree = degreeItems
	result.TopPageRank = snapshot.pageRank(req.TopN)

	communities := snapshot.communities()
	result.CommunityCount = len(communities)
	if len(communities) > types.GraphQueryAnalyticsMaxCommunities {
		communities = communities[:types.GraphQueryAnalyticsMaxCommunities]
	}
	result.Communities = communities
	return result, nil
}

func (s *graphQuerySnapshot) pageRank(topN int) []types.GraphRankItem {
	nodeCount := len(s.order)
	if nodeCount == 0 {
		return []types.GraphRankItem{}
	}
	index := make(map[string]int, nodeCount)
	for i, name := range s.order {
		index[name] = i
	}
	outgoing := make([][]int, nodeCount)
	outDegree := make([]int, nodeCount)
	for _, relation := range s.relations {
		from, fromOK := index[relation.SourceID]
		to, toOK := index[relation.TargetID]
		if !fromOK || !toOK {
			continue
		}
		outgoing[from] = append(outgoing[from], to)
		outDegree[from]++
	}

	const damping = 0.85
	rank := make([]float64, nodeCount)
	next := make([]float64, nodeCount)
	for i := range rank {
		rank[i] = 1 / float64(nodeCount)
	}
	for iteration := 0; iteration < 30; iteration++ {
		base := (1 - damping) / float64(nodeCount)
		for i := range next {
			next[i] = base
		}
		dangling := 0.0
		for i := range rank {
			if outDegree[i] == 0 {
				dangling += rank[i]
				continue
			}
			share := damping * rank[i] / float64(outDegree[i])
			for _, to := range outgoing[i] {
				next[to] += share
			}
		}
		danglingShare := damping * dangling / float64(nodeCount)
		for i := range next {
			next[i] += danglingShare
		}
		diff := 0.0
		for i := range rank {
			if delta := math.Abs(next[i] - rank[i]); delta > diff {
				diff = delta
			}
		}
		rank, next = next, rank
		if diff < 1e-9 {
			break
		}
	}

	items := make([]types.GraphRankItem, 0, nodeCount)
	for i, key := range s.order {
		node := s.nodes[key]
		items = append(items, types.GraphRankItem{
			ID:          s.publicNodeID(key),
			Name:        node.Name,
			KnowledgeID: node.KnowledgeID,
			Score:       math.Round(rank[i]*1e6) / 1e6,
			Degree:      s.degree[key],
		})
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].Score != items[j].Score {
			return items[i].Score > items[j].Score
		}
		if items[i].Name != items[j].Name {
			return items[i].Name < items[j].Name
		}
		return items[i].ID < items[j].ID
	})
	if len(items) > topN {
		items = items[:topN]
	}
	return items
}

func (s *graphQuerySnapshot) communities() []types.GraphCommunity {
	nodeCount := len(s.order)
	if nodeCount == 0 {
		return []types.GraphCommunity{}
	}
	index := make(map[string]int, nodeCount)
	for i, name := range s.order {
		index[name] = i
	}
	neighborSets := make([]map[int]bool, nodeCount)
	for i := range neighborSets {
		neighborSets[i] = map[int]bool{}
	}
	for _, relation := range s.relations {
		from, fromOK := index[relation.SourceID]
		to, toOK := index[relation.TargetID]
		if !fromOK || !toOK || from == to {
			continue
		}
		neighborSets[from][to] = true
		neighborSets[to][from] = true
	}

	labels := make([]int, nodeCount)
	for i := range labels {
		labels[i] = i
	}
	for iteration := 0; iteration < 20; iteration++ {
		changed := false
		for node := 0; node < nodeCount; node++ {
			if len(neighborSets[node]) == 0 {
				continue
			}
			counts := map[int]int{}
			for neighbor := range neighborSets[node] {
				counts[labels[neighbor]]++
			}
			bestLabel := labels[node]
			bestCount := -1
			for label, count := range counts {
				if count > bestCount || (count == bestCount && label < bestLabel) {
					bestLabel = label
					bestCount = count
				}
			}
			if bestLabel != labels[node] {
				labels[node] = bestLabel
				changed = true
			}
		}
		if !changed {
			break
		}
	}

	groups := map[int][]int{}
	for node, label := range labels {
		groups[label] = append(groups[label], node)
	}
	communities := make([]types.GraphCommunity, 0, len(groups))
	for _, members := range groups {
		names := make([]string, 0, len(members))
		nodeIDs := make([]string, 0, len(members))
		memberKeys := make([]string, 0, len(members))
		memberSet := make(map[int]bool, len(members))
		for _, member := range members {
			key := s.order[member]
			names = append(names, s.nodes[key].Name)
			memberKeys = append(memberKeys, key)
			memberSet[member] = true
		}
		sort.Slice(memberKeys, func(i, j int) bool {
			di, dj := s.degree[memberKeys[i]], s.degree[memberKeys[j]]
			if di != dj {
				return di > dj
			}
			ni, nj := s.nodes[memberKeys[i]].Name, s.nodes[memberKeys[j]].Name
			if ni != nj {
				return ni < nj
			}
			return memberKeys[i] < memberKeys[j]
		})
		names = names[:0]
		nodeIDs = nodeIDs[:0]
		for _, key := range memberKeys {
			names = append(names, s.nodes[key].Name)
			nodeIDs = append(nodeIDs, s.publicNodeID(key))
		}
		relationCount := 0
		typeCounts := map[string]int{}
		for _, relation := range s.relations {
			from, fromOK := index[relation.SourceID]
			to, toOK := index[relation.TargetID]
			if !fromOK || !toOK || !memberSet[from] || !memberSet[to] {
				continue
			}
			relationCount++
			typeCounts[relation.Type]++
		}
		limit := len(names)
		if limit > types.GraphQueryCommunityNodeLimit {
			limit = types.GraphQueryCommunityNodeLimit
		}
		communities = append(communities, types.GraphCommunity{
			Size:          len(members),
			Nodes:         append([]string(nil), names[:limit]...),
			NodeIDs:       append([]string(nil), nodeIDs[:limit]...),
			RelationCount: relationCount,
			RelationTypes: sortedGraphTypeCounts(typeCounts),
		})
	}
	sort.Slice(communities, func(i, j int) bool {
		if communities[i].Size != communities[j].Size {
			return communities[i].Size > communities[j].Size
		}
		if ni, nj := strings.Join(communities[i].Nodes, "\x00"), strings.Join(communities[j].Nodes, "\x00"); ni != nj {
			return ni < nj
		}
		return strings.Join(communities[i].NodeIDs, "\x00") < strings.Join(communities[j].NodeIDs, "\x00")
	})
	for i := range communities {
		communities[i].ID = i + 1
	}
	return communities
}

func sortedGraphTypeCounts(counts map[string]int) []types.GraphTypeCount {
	items := make([]types.GraphTypeCount, 0, len(counts))
	for relationType, count := range counts {
		items = append(items, types.GraphTypeCount{Type: relationType, Count: count})
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].Count != items[j].Count {
			return items[i].Count > items[j].Count
		}
		return items[i].Type < items[j].Type
	})
	return items
}
