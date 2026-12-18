package handler

import (
	"encoding/json"
	"strings"
	"testing"
)

func gbOntologyTestFixture() (*gbTemplateJSON, *gbCanvasGraph) {
	tpl := &gbTemplateJSON{
		TemplateID:      "intent-graph-v4",
		TemplateVersion: "1.0.0",
		Name:            "意图图谱模板",
		Description:     "测试模板",
		NodeTypes: []gbTemplateNodeTypeJSON{
			{
				Type: "ROOT",
				Fields: []gbTemplateFieldJSON{
					{Key: "title", Label: "名称", Type: "string", Required: true},
					{Key: "description", Label: "描述", Type: "multiline"},
					{Key: "node_role", Label: "角色", Type: "enum", Required: true, Options: json.RawMessage(`["root"]`)},
					{Key: "score", Label: "分数", Type: "number", Constraints: map[string]any{"min": 0.0, "max": 100.0, "unique": true}},
					{Key: "code", Label: "编码", Type: "string", Constraints: map[string]any{"pattern": "^[a-z]+$"}},
				},
			},
			{
				Type: "LEAF",
				Fields: []gbTemplateFieldJSON{
					{Key: "title", Type: "string", Required: true},
				},
			},
		},
		EdgeTypes: []gbTemplateEdgeTypeJSON{
			{
				Type:        "has_child",
				SourceTypes: []string{"ROOT"},
				TargetTypes: []string{"ROOT", "LEAF"},
				Fields: []gbTemplateFieldJSON{
					{Key: "weight", Type: "number", Constraints: map[string]any{"min": 1.0, "max": 5.0}},
				},
			},
		},
	}
	graph := &gbCanvasGraph{
		Nodes: []gbCanvasNode{
			{
				ID:   "ccb",
				Type: "ROOT",
				Name: "手机银行",
				Props: map[string]json.RawMessage{
					"title":       json.RawMessage(`"手机银行"`),
					"description": json.RawMessage(`"含\"引号\"和\n换行"`),
					"node_role":   json.RawMessage(`"root"`),
					"score":       json.RawMessage(`10`),
					"tags":        json.RawMessage(`["a","b"]`),
				},
			},
			{
				ID:   "ccb.wealth",
				Type: "LEAF",
				Props: map[string]json.RawMessage{
					"title": json.RawMessage(`"财富管理"`),
				},
			},
		},
		Edges: []gbCanvasEdge{
			{
				ID:     "e1",
				Type:   "has_child",
				Source: "ccb",
				Target: "ccb.wealth",
				Props: map[string]json.RawMessage{
					"weight": json.RawMessage(`1`),
					"note":   json.RawMessage(`"边备注"`),
				},
			},
		},
	}
	return tpl, graph
}

func TestGbBuildGraphOntologyTTL(t *testing.T) {
	tpl, graph := gbOntologyTestFixture()
	out, err := gbBuildGraphOntology(tpl, graph, gbOntFormatTTL)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	for _, want := range []string{
		"@prefix owl: <http://www.w3.org/2002/07/owl#>",
		"<https://weknora.local/ontology/intent-graph-v4> a owl:Ontology",
		`owl:versionInfo "1.0.0"`,
		"ont:ROOT a owl:Class .",
		"ont:LEAF a owl:Class .",
		"ont:has_child a owl:ObjectProperty",
		"rdfs:domain ont:ROOT",
		"owl:unionOf ( ont:ROOT ont:LEAF )",
		"ont:has_child__Edge a owl:Class",
		"ont:field_score a owl:DatatypeProperty ; rdfs:range xsd:decimal",
		"ont:field_node_role a owl:DatatypeProperty",
		"<https://weknora.local/graph/node/ccb> a ont:ROOT",
		`rdfs:label "手机银行"`,
		`rdfs:comment "含\"引号\"和\n换行"`,
		"ont:field_score 10",
		`ont:field_tags "a"`,
		`ont:field_tags "b"`,
		"<https://weknora.local/graph/edge/e1> a ont:has_child__Edge",
		"wk:source <https://weknora.local/graph/node/ccb>",
		"wk:target <https://weknora.local/graph/node/ccb.wealth>",
		`ont:field_note "边备注"`,
		"<https://weknora.local/graph/node/ccb> ont:has_child <https://weknora.local/graph/node/ccb.wealth> .",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("TTL output missing %q\n--- output ---\n%s", want, out)
		}
	}
	again, err := gbBuildGraphOntology(tpl, graph, gbOntFormatTTL)
	if err != nil || again != out {
		t.Fatalf("TTL output should be deterministic; err=%v", err)
	}
}

func TestGbBuildGraphOntologyJSONLD(t *testing.T) {
	tpl, graph := gbOntologyTestFixture()
	out, err := gbBuildGraphOntology(tpl, graph, gbOntFormatJSONLD)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	var doc map[string]any
	if err := json.Unmarshal([]byte(out), &doc); err != nil {
		t.Fatalf("JSON-LD is not valid JSON: %v\n%s", err, out)
	}
	if _, ok := doc["@context"]; !ok {
		t.Fatalf("JSON-LD missing @context")
	}
	if _, ok := doc["@graph"].([]any); !ok {
		t.Fatalf("JSON-LD missing @graph array")
	}
	for _, want := range []string{
		`"owl:Ontology"`,
		`"@id": "ont:has_child"`,
		`"owl:unionOf"`,
		`"@list"`,
		`"rdfs:label": "手机银行"`,
		`"ont:has_child"`,
		`"wk:source"`,
		`"wk:target"`,
		`"ont:has_child__Edge"`,
		`"ont:field_score"`,
	} {
		if !strings.Contains(out, want) {
			t.Errorf("JSON-LD output missing %q\n--- output ---\n%s", want, out)
		}
	}
	again, err := gbBuildGraphOntology(tpl, graph, gbOntFormatJSONLD)
	if err != nil || again != out {
		t.Fatalf("JSON-LD output should be deterministic; err=%v", err)
	}
	// Empty graph still produces a valid context/graph document.
	empty, err := gbBuildGraphOntology(tpl, &gbCanvasGraph{}, gbOntFormatJSONLD)
	if err != nil || !json.Valid([]byte(empty)) {
		t.Fatalf("empty graph JSON-LD invalid: err=%v\n%s", err, empty)
	}
}

func TestGbBuildGraphOntologySHACL(t *testing.T) {
	tpl, graph := gbOntologyTestFixture()
	out, err := gbBuildGraphOntology(tpl, graph, gbOntFormatSHACL)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	for _, want := range []string{
		"@prefix sh: <http://www.w3.org/ns/shacl#>",
		"ont:ROOTShape a sh:NodeShape ;",
		"    sh:targetClass ont:ROOT ;",
		"sh:path rdfs:label",
		"sh:minCount 1",
		`sh:message "ROOT.title is required"`,
		"sh:datatype xsd:string",
		`sh:in ( "root" )`,
		"sh:path ont:field_score",
		"sh:datatype xsd:decimal",
		"sh:minInclusive 0",
		"sh:maxInclusive 100",
		`sh:pattern "^[a-z]+$"`,
		"ont:has_child__EdgeShape a sh:NodeShape ;",
		"    sh:targetClass ont:has_child__Edge ;",
		"sh:path wk:source",
		"sh:or ( [ sh:class ont:ROOT ] [ sh:class ont:LEAF ] )",
		"sh:path ont:field_weight",
		"sh:minInclusive 1",
		"#   unique(ROOT.score)",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("SHACL output missing %q\n--- output ---\n%s", want, out)
		}
	}
	// SHACL shapes must still be emitted for a template without instances.
	empty, err := gbBuildGraphOntology(tpl, &gbCanvasGraph{}, gbOntFormatSHACL)
	if err != nil || empty != out {
		t.Fatalf("SHACL output should not depend on graph instances; err=%v", err)
	}
}

func TestGbBuildGraphOntologyRejectsUnknownFormat(t *testing.T) {
	tpl, graph := gbOntologyTestFixture()
	if _, err := gbBuildGraphOntology(tpl, graph, "rdfxml"); err == nil {
		t.Fatalf("expected error for unsupported format")
	}
}
