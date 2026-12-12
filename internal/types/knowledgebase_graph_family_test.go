package types

import "testing"

// TestKnowledgeBase_GraphTemplateFamily covers the family resolution order:
// native mode wins, then the frozen template profile's declared family, then
// the key→family table as the fallback for rows with no usable profile.
//
// The regression this guards is template.hr.v1 / template.risk.v1: both declare
// profile.domain=entity but appear nowhere in graphTemplateFamilies, so reading
// the table alone resolved them to general and the intent gate refused them.
func TestKnowledgeBase_GraphTemplateFamily(t *testing.T) {
	graph := func(key string, profile *GraphTemplateProfile, mode string) *KnowledgeBase {
		return &KnowledgeBase{
			Type:                 KnowledgeBaseTypeGraph,
			GraphTemplateKey:     key,
			GraphTemplateProfile: profile,
			GraphBuildMode:       mode,
		}
	}

	tests := []struct {
		name string
		kb   *KnowledgeBase
		want string
	}{
		{
			name: "nil KB is general",
			kb:   nil,
			want: GraphTemplateFamilyGeneral,
		},
		{
			name: "non-graph KB is general",
			kb:   &KnowledgeBase{Type: KnowledgeBaseTypeDocument},
			want: GraphTemplateFamilyGeneral,
		},
		{
			// The bug: entity-declaring template absent from the table.
			name: "profile entity wins over table miss (template.hr.v1)",
			kb:   graph("template.hr.v1", &GraphTemplateProfile{Domain: "entity"}, GraphBuildModeSchema),
			want: GraphTemplateFamilyEntity,
		},
		{
			name: "profile entity wins over table miss (template.risk.v1)",
			kb:   graph("template.risk.v1", &GraphTemplateProfile{Domain: "entity"}, GraphBuildModeSchema),
			want: GraphTemplateFamilyEntity,
		},
		{
			name: "profile intent wins",
			kb:   graph("template.intent.v4", &GraphTemplateProfile{Domain: "intent"}, GraphBuildModeSchema),
			want: GraphTemplateFamilyIntent,
		},
		{
			// A profile that disagrees with the table still wins: the profile is
			// snapshotted from the template that actually built the graph.
			name: "profile entity overrides table intent",
			kb:   graph("template.intent.v4", &GraphTemplateProfile{Domain: "entity"}, GraphBuildModeSchema),
			want: GraphTemplateFamilyEntity,
		},
		{
			// Critical invariant: an empty domain must NOT downgrade a row the
			// table can still route. Family() reports general for "", which is
			// the "no usable declaration" signal, so the table decides.
			name: "empty profile domain falls back to table (intent)",
			kb:   graph("template.intent.v4", &GraphTemplateProfile{Domain: ""}, GraphBuildModeSchema),
			want: GraphTemplateFamilyIntent,
		},
		{
			name: "unrecognised profile domain falls back to table (entity)",
			kb:   graph("template.org-people.v1", &GraphTemplateProfile{Domain: "bogus"}, GraphBuildModeSchema),
			want: GraphTemplateFamilyEntity,
		},
		{
			name: "domain with surrounding whitespace is honoured",
			kb:   graph("template.hr.v1", &GraphTemplateProfile{Domain: "  entity  "}, GraphBuildModeSchema),
			want: GraphTemplateFamilyEntity,
		},
		{
			// No profile snapshot at all: the 36 legacy rows in the field.
			name: "nil profile falls back to table (intent)",
			kb:   graph("template.intent.v4", nil, GraphBuildModeSchema),
			want: GraphTemplateFamilyIntent,
		},
		{
			name: "nil profile, table miss, empty key defaults to intent template",
			kb:   graph("", nil, GraphBuildModeSchema),
			want: GraphTemplateFamilyIntent,
		},
		{
			name: "nil profile, unrecognised key is general",
			kb:   graph("template.never-registered.v9", nil, GraphBuildModeSchema),
			want: GraphTemplateFamilyGeneral,
		},
		{
			// Native mode is decided before the profile is even read.
			name: "native mode wins over profile intent",
			kb:   graph("template.intent.v4", &GraphTemplateProfile{Domain: "intent"}, GraphBuildModeNative),
			want: GraphTemplateFamilyEntity,
		},
		{
			name: "native mode wins with no profile",
			kb:   graph("", nil, GraphBuildModeNative),
			want: GraphTemplateFamilyEntity,
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := tt.kb.GraphTemplateFamily(); got != tt.want {
				t.Errorf("GraphTemplateFamily() = %q, want %q", got, tt.want)
			}
		})
	}
}

// TestKnowledgeBase_IsIntentFamilyGraph_ProfileRouted pins the gate predicate
// the pipeline and the agent tool both use: a graph answers intents only when
// its family is intent AND its strategy is not off. An entity-family graph is
// answerable through traversal but is not an intent graph, and a general-family
// graph is refused outright by the agent tool's family gate.
func TestKnowledgeBase_IsIntentFamilyGraph_ProfileRouted(t *testing.T) {
	tests := []struct {
		name     string
		kb       *KnowledgeBase
		want     bool
	}{
		{
			name: "intent profile with hybrid strategy answers",
			kb: &KnowledgeBase{
				Type: KnowledgeBaseTypeGraph, GraphTemplateKey: "template.intent.v4",
				GraphTemplateProfile: &GraphTemplateProfile{Domain: "intent"},
				GraphIntentStrategy:  GraphIntentStrategyHybrid,
			},
			want: true,
		},
		{
			name: "intent profile with strategy off does not answer",
			kb: &KnowledgeBase{
				Type: KnowledgeBaseTypeGraph, GraphTemplateKey: "template.intent.v4",
				GraphTemplateProfile: &GraphTemplateProfile{Domain: "intent"},
				GraphIntentStrategy:  GraphIntentStrategyOff,
			},
			want: false,
		},
		{
			// template.hr.v1 declares entity, so it is not an intent graph even
			// though it is now correctly routed instead of refused as general.
			name: "entity profile is not an intent graph",
			kb: &KnowledgeBase{
				Type: KnowledgeBaseTypeGraph, GraphTemplateKey: "template.hr.v1",
				GraphTemplateProfile: &GraphTemplateProfile{Domain: "entity"},
				GraphIntentStrategy:  GraphIntentStrategyHybrid,
			},
			want: false,
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := tt.kb.IsIntentFamilyGraph(); got != tt.want {
				t.Errorf("IsIntentFamilyGraph() = %v, want %v", got, tt.want)
			}
		})
	}
}
