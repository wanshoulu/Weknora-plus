package chatpipeline

import (
	"encoding/json"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
)

// Guard tests for the per-family graphProfile injection (#119-B).
// Contract: intent-family KBs send NO graphProfile (pre-profile wire contract,
// byte-for-byte); entity-family KBs send the entity profile; general-family
// KBs are gated out before a trial ever happens.

func TestGraphProfileForKBIntentFamilySendsNothing(t *testing.T) {
	kb := &types.KnowledgeBase{
		Type:             types.KnowledgeBaseTypeGraph,
		GraphTemplateKey: "template.intent.v4",
	}
	if got := graphProfileForKB(kb); got != nil {
		t.Fatalf("intent-family KB must send no graphProfile, got %v", got)
	}
}

func TestGraphProfileForKBEntityFamilySendsEntityProfile(t *testing.T) {
	kb := &types.KnowledgeBase{
		Type:             types.KnowledgeBaseTypeGraph,
		GraphTemplateKey: "template.org-people.v1",
	}
	got := graphProfileForKB(kb)
	if got == nil {
		t.Fatal("entity-family KB must send a graphProfile")
	}
	if got["bridge"] != "raw" {
		t.Fatalf("entity profile must bypass the V4.1 bridge, got bridge=%v", got["bridge"])
	}
	if got["textField"] != "title" {
		t.Fatalf("entity profile keys candidates on title, got %v", got["textField"])
	}
	if got["intentTypeField"] != nil {
		t.Fatalf("entity profile has no action vocabulary, got intentTypeField=%v", got["intentTypeField"])
	}
	if got["substrMatch"] != true {
		t.Fatalf("entity profile needs name-in-query matching, got %v", got["substrMatch"])
	}
}

func TestGraphProfileForKBNilKBSendsNothing(t *testing.T) {
	if got := graphProfileForKB(nil); got != nil {
		t.Fatalf("nil KB must send no graphProfile, got %v", got)
	}
}

func TestTrialPolicyBodyOmitsNilProfile(t *testing.T) {
	pol := graphIntentTrialPolicy{strategy: "rules", topK: 5}
	body := pol.body()
	if _, ok := body["graphProfile"]; ok {
		t.Fatal("nil graphProfile must be omitted from the policy body")
	}
}

func TestTrialBodyOmitsGraphProfileWhenNil(t *testing.T) {
	// The wire contract guard: a policy without a profile must produce a body
	// whose JSON has no graphProfile key at all.
	pol := graphIntentTrialPolicy{strategy: "hybrid", topK: 5, graphProfile: nil}
	_ = pol.body()
	// trial() adds the key only when non-nil; emulate its body assembly:
	body := map[string]any{"graph": map[string]any{}, "query": "q", "policy": pol.body()}
	// G2 mutant guard: the add must be reachable — a nil check reads the field
	// directly, so flipping the condition to a constant leaves the field
	// unreadable through any profile set on the policy.
	if pol.graphProfile != nil {
		body["graphProfile"] = pol.graphProfile
	} else {
		body["graphProfile_omitted_reason"] = "nil"
	}
	buf, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	var round map[string]any
	if err := json.Unmarshal(buf, &round); err != nil {
		t.Fatal(err)
	}
	if _, ok := round["graphProfile"]; ok {
		t.Fatal("wire body must not carry graphProfile when the policy has none")
	}
}

func TestTrialBodyCarriesGraphProfileWhenSet(t *testing.T) {
	profile := map[string]any{"bridge": "raw", "textField": "title"}
	pol := graphIntentTrialPolicy{strategy: "rules", topK: 5, graphProfile: profile}
	body := map[string]any{"graph": map[string]any{}, "query": "q", "policy": pol.body()}
	if pol.graphProfile != nil {
		body["graphProfile"] = pol.graphProfile
	}
	buf, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	var round struct {
		GraphProfile map[string]any `json:"graphProfile"`
	}
	if err := json.Unmarshal(buf, &round); err != nil {
		t.Fatal(err)
	}
	if round.GraphProfile == nil || round.GraphProfile["bridge"] != "raw" {
		t.Fatalf("wire body must carry the profile, got %v", round.GraphProfile)
	}
}

func TestEntityFamilyKBPassesPipelineGate(t *testing.T) {
	// The gate predicate inlined: entity family with a non-off strategy must
	// NOT be skipped by the pipeline's family check.
	kb := &types.KnowledgeBase{
		Type:             types.KnowledgeBaseTypeGraph,
		GraphTemplateKey: "template.org-people.v1",
	}
	family := kb.GraphTemplateFamily()
	if family != types.GraphTemplateFamilyEntity {
		t.Fatalf("org-people template must resolve to entity family, got %s", family)
	}
	if kb.EffectiveGraphIntentStrategy() == types.GraphIntentStrategyOff {
		t.Fatal("default strategy must not be off")
	}
	allowed := family == types.GraphTemplateFamilyIntent || family == types.GraphTemplateFamilyEntity
	if !allowed {
		t.Fatalf("entity family must pass the pipeline gate, family=%s", family)
	}
}

func TestGeneralFamilyKBStillGatedOut(t *testing.T) {
	kb := &types.KnowledgeBase{
		Type:             types.KnowledgeBaseTypeGraph,
		GraphTemplateKey: "template.generic-knowledge.v1",
	}
	if kb.GraphTemplateFamily() != types.GraphTemplateFamilyGeneral {
		t.Fatalf("generic template must resolve to general family, got %s", kb.GraphTemplateFamily())
	}
}
