package service

import (
	"context"
	"math"
	"slices"
	"sort"
	"strings"

	"github.com/Tencent/WeKnora/internal/application/access"
	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/logger"
	"github.com/Tencent/WeKnora/internal/types"
)

// graphQuerySnapshot is a bounded, in-memory read model of one native entity
// graph. All public query/analytics operations are computed from this snapshot
// so they share one deterministic, testable code path independent of the
// backing graph database.
type graphQuerySnapshot struct {
	kbID       string
	nodes      map[string]*types.GraphNode
	order      []string
	relations  []*types.GraphRelation
	adjacency  map[string][]string
	degree     map[string]int
	truncated  bool
}

func (s *graphSearchService) authorizeGraphQueryRead(ctx context.Context, kb *types.KnowledgeBase) error {
	if kb == nil || !access.HasKBGrant(ctx, kb.ID, kb.TenantID, types.OrgRoleViewer) {
		return apperrors.NewForbiddenError("An explicit read grant for this knowledge base is required")
	}
	if scope, ok := types.TenantAPIKeyScopeFromContext(ctx); ok && !scope.FullAccess &&
		!scope.HasCapability(types.APIKeyCapabilityRetrieve) {
		return apperrors.NewForbiddenError("The API key requires retrieve capability")
	}
	if !kb.IsGraphEnabled() {
		return apperrors.NewConflictError("Knowledge graph is not enabled for this knowledge base")
	}
	return nil
}

func (s *graphSearchService) loadGraphQuerySnapshot(
	ctx context.Context, kb *types.KnowledgeBase,
) (*graphQuerySnapshot, error) {
	ctx, cancel := context.WithTimeout(ctx, types.GraphSearchTimeout)
	defer cancel()

	graph, err := s.graph.ListGraph(ctx, types.NameSpace{KnowledgeBase: kb.ID}, types.GraphQuerySnapshotMaxNodes)
	if err != nil {
		logger.ErrorWithFields(ctx, err, nil)
		return nil, apperrors.NewServiceUnavailableError("Knowledge graph query is temporarily unavailable")
	}

	snapshot := &graphQuerySnapshot{
		kbID:      kb.ID,
		nodes:     map[string]*types.GraphNode{},
		adjacency: map[string][]string{},
		degree:    map[string]int{},
	}
	if graph == nil {
		return snapshot, nil
	}
	snapshot.truncated = len(graph.Node) >= types.GraphQuerySnapshotMaxNodes
	for _, node := range graph.Node {
		if node == nil || strings.TrimSpace(node.Name) == "" {
			continue
		}
		if _, exists := snapshot.nodes[node.Name]; exists {
			continue
		}
		snapshot.nodes[node.Name] = node
		snapshot.order = append(snapshot.order, node.Name)
	}
	slices.Sort(snapshot.order)

	seenRelations := map[string]bool{}
	neighborSets := make(map[string]map[string]bool, len(snapshot.order))
	for _, name := range snapshot.order {
		neighborSets[name] = map[string]bool{}
	}
	for _, relation := range graph.Relation {
		if relation == nil {
			continue
		}
		source, target, relationType := relation.Node1, relation.Node2, relation.Type
		if source == "" || target == "" || relationType == "" {
			continue
		}
		if _, ok := snapshot.nodes[source]; !ok {
			continue
		}
		if _, ok := snapshot.nodes[target]; !ok {
			continue
		}
		key := source + "\x00" + target + "\x00" + relationType
		if seenRelations[key] {
			continue
		}
		seenRelations[key] = true
		snapshot.relations = append(snapshot.relations, relation)
		snapshot.degree[source]++
		snapshot.degree[target]++
		if source != target {
			neighborSets[source][target] = true
			neighborSets[target][source] = true
		}
	}
	for name, set := range neighborSets {
		if len(set) == 0 {
			continue
		}
		neighbors := make([]string, 0, len(set))
		for neighbor := range set {
			neighbors = append(neighbors, neighbor)
		}
		slices.Sort(neighbors)
		snapshot.adjacency[name] = neighbors
	}
	return snapshot, nil
}

// findNode resolves an entity name exactly first, then by a unique
// case-insensitive match.
func (s *graphQuerySnapshot) findNode(name string) (string, bool) {
	if _, ok := s.nodes[name]; ok {
		return name, true
	}
	lowered := strings.ToLower(strings.TrimSpace(name))
	match := ""
	for _, candidate := range s.order {
		if strings.ToLower(candidate) != lowered {
			continue
		}
		if match != "" {
			return "", false
		}
		match = candidate
	}
	if match == "" {
		return "", false
	}
	return match, true
}

func (s *graphQuerySnapshot) publicNode(name string) types.GraphQueryNode {
	attributes := []string{}
	if node := s.nodes[name]; node != nil {
		limit := len(node.Attributes)
		if limit > types.GraphSearchMaxAttributes {
			limit = types.GraphSearchMaxAttributes
		}
		for _, attribute := range node.Attributes[:limit] {
			attributes = append(attributes, boundRunes(attribute, types.GraphSearchMaxAttributeRunes))
		}
	}
	return types.GraphQueryNode{
		ID:         graphSearchPublicID("graph-node", s.kbID, name),
		Name:       name,
		Attributes: attributes,
		Degree:     s.degree[name],
	}
}

func (s *graphQuerySnapshot) publicRelation(relation *types.GraphRelation) types.GraphQueryRelation {
	return types.GraphQueryRelation{
		ID:       graphSearchPublicID("graph-relation", s.kbID, relation.Node1, relation.Node2, relation.Type),
		SourceID: graphSearchPublicID("graph-node", s.kbID, relation.Node1),
		TargetID: graphSearchPublicID("graph-node", s.kbID, relation.Node2),
		Source:   relation.Node1,
		Target:   relation.Node2,
		Type:     relation.Type,
	}
}

func (s *graphQuerySnapshot) edgeBetween(source, target string) *types.GraphRelation {
	var reverse *types.GraphRelation
	for _, relation := range s.relations {
		if relation.Node1 == source && relation.Node2 == target {
			return relation
		}
		if relation.Node1 == target && relation.Node2 == source && reverse == nil {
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
	center, ok := snapshot.findNode(req.Name)
	if !ok {
		return result, nil
	}
	result.Found = true
	result.Name = center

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
	for _, name := range order {
		included[name] = true
		result.Nodes = append(result.Nodes, snapshot.publicNode(name))
	}
	for _, relation := range snapshot.relations {
		if !included[relation.Node1] || !included[relation.Node2] {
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
		Nodes:           []types.GraphQueryNode{},
		Relations:       []types.GraphQueryRelation{},
	}
	source, sourceOK := snapshot.findNode(req.Source)
	target, targetOK := snapshot.findNode(req.Target)
	if !sourceOK || !targetOK {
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
	for _, name := range path {
		result.Nodes = append(result.Nodes, snapshot.publicNode(name))
	}
	for i := 0; i+1 < len(path); i++ {
		if edge := snapshot.edgeBetween(path[i], path[i+1]); edge != nil {
			result.Relations = append(result.Relations, snapshot.publicRelation(edge))
		}
	}
	return result, nil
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
	if len(snapshot.order) == 0 {
		return result, nil
	}

	typeCounts := map[string]int{}
	for _, relation := range snapshot.relations {
		typeCounts[relation.Type]++
	}
	result.RelationTypes = sortedGraphTypeCounts(typeCounts)

	degreeItems := make([]types.GraphRankItem, 0, len(snapshot.order))
	for _, name := range snapshot.order {
		degree := snapshot.degree[name]
		degreeItems = append(degreeItems, types.GraphRankItem{Name: name, Score: float64(degree), Degree: degree})
	}
	sort.Slice(degreeItems, func(i, j int) bool {
		if degreeItems[i].Degree != degreeItems[j].Degree {
			return degreeItems[i].Degree > degreeItems[j].Degree
		}
		return degreeItems[i].Name < degreeItems[j].Name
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
		from, fromOK := index[relation.Node1]
		to, toOK := index[relation.Node2]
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
	for i, name := range s.order {
		items = append(items, types.GraphRankItem{
			Name:   name,
			Score:  math.Round(rank[i]*1e6) / 1e6,
			Degree: s.degree[name],
		})
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].Score != items[j].Score {
			return items[i].Score > items[j].Score
		}
		return items[i].Name < items[j].Name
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
		from, fromOK := index[relation.Node1]
		to, toOK := index[relation.Node2]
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
		memberSet := make(map[int]bool, len(members))
		for _, member := range members {
			names = append(names, s.order[member])
			memberSet[member] = true
		}
		sort.Slice(names, func(i, j int) bool {
			di, dj := s.degree[names[i]], s.degree[names[j]]
			if di != dj {
				return di > dj
			}
			return names[i] < names[j]
		})
		relationCount := 0
		typeCounts := map[string]int{}
		for _, relation := range s.relations {
			from, fromOK := index[relation.Node1]
			to, toOK := index[relation.Node2]
			if !fromOK || !toOK || !memberSet[from] || !memberSet[to] {
				continue
			}
			relationCount++
			typeCounts[relation.Type]++
		}
		topNodes := names
		if len(topNodes) > types.GraphQueryCommunityNodeLimit {
			topNodes = topNodes[:types.GraphQueryCommunityNodeLimit]
		}
		communities = append(communities, types.GraphCommunity{
			Size:          len(members),
			Nodes:         topNodes,
			RelationCount: relationCount,
			RelationTypes: sortedGraphTypeCounts(typeCounts),
		})
	}
	sort.Slice(communities, func(i, j int) bool {
		if communities[i].Size != communities[j].Size {
			return communities[i].Size > communities[j].Size
		}
		return strings.Join(communities[i].Nodes, "\x00") < strings.Join(communities[j].Nodes, "\x00")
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
