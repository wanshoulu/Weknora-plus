package handler

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestGraphBuilderLoadGraphMapsCanvasPayload(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		require.Equal(t, "/api/org-graph/load", r.URL.Path)
		require.Equal(t, "kb-kb-1", r.URL.Query().Get("asset"))
		_ = json.NewEncoder(w).Encode(map[string]any{
			"success": true,
			"data": map[string]any{
				"loaded_from": "published",
				"nodes": []map[string]any{
					{"id": "n1", "type": "Entity", "properties": map[string]any{
						"title": "Same", "role": "owner",
					}},
					{"id": "n2", "type": "Entity", "properties": map[string]any{"title": "Same"}},
					{"id": "n3", "type": "Entity", "properties": map[string]any{"title": "Other"}},
				},
				"edges": []map[string]any{
					{"id": "e1", "type": "REL", "source": "n1", "target": "n3"},
					{"id": "e2", "type": "REL", "source": "n2", "target": "n3"},
				},
			},
		})
	}))
	defer upstream.Close()

	h := &GraphBuilderProxyHandler{addr: upstream.URL, client: upstream.Client()}
	graph, err := h.LoadGraph(context.Background(), "kb-1")
	require.NoError(t, err)
	require.Len(t, graph.Node, 3)
	require.Len(t, graph.Relation, 2)
	require.Equal(t, "n1", graph.Node[0].ID)
	require.Equal(t, "Same", graph.Node[0].Name)
	require.Contains(t, graph.Node[0].Attributes, "role: owner")
	require.Equal(t, "n1", graph.Relation[0].SourceID)
	require.Equal(t, "n3", graph.Relation[0].TargetID)
	require.Equal(t, "Same", graph.Relation[0].Node1)
	require.Equal(t, "Other", graph.Relation[0].Node2)
}

func TestGraphBuilderLoadGraphTreatsUnbuiltAssetAsEmpty(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"success": true,
			"data":    map[string]any{"is_starter": true},
		})
	}))
	defer upstream.Close()

	h := &GraphBuilderProxyHandler{addr: upstream.URL, client: upstream.Client()}
	graph, err := h.LoadGraph(context.Background(), "kb-1")
	require.NoError(t, err)
	require.NotNil(t, graph)
	require.Empty(t, graph.Node)
	require.Empty(t, graph.Relation)
}

func TestGraphBuilderLoadGraphPropagatesUpstreamFailure(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Error(w, "upstream down", http.StatusInternalServerError)
	}))
	defer upstream.Close()

	h := &GraphBuilderProxyHandler{addr: upstream.URL, client: upstream.Client()}
	graph, err := h.LoadGraph(context.Background(), "kb-1")
	require.Error(t, err)
	require.Nil(t, graph)
}
