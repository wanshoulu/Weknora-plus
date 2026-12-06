package service

import (
	"testing"

	"github.com/Tencent/WeKnora/internal/agent/tools"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/require"
)

// intentDirectAgent mirrors the builtin graph-intent QA agent's shape: the mode
// switch is keyed on configuration so a copy of this agent behaves the same.
func intentDirectAgent(id string) *types.CustomAgent {
	return &types.CustomAgent{
		ID: id,
		Config: types.CustomAgentConfig{
			AgentMode: types.AgentModeQuickAnswer,
			AllowedTools: []string{
				tools.ToolSearchGraphIntent,
				tools.ToolSearchKnowledge,
			},
		},
	}
}

// TestApplyAgentOverridesSetsIntentDirectModeFromConfig is the regression guard
// for the hardcoded-ID gate: a second intent agent (a copy of the builtin, which
// gets a fresh UUID) must still turn the pipeline into an intent endpoint. Under
// the old `ID == BuiltinGraphIntentQAID` test this agent silently degraded to
// plain RAG — no error, just a different answer shape.
func TestApplyAgentOverridesSetsIntentDirectModeFromConfig(t *testing.T) {
	svc := newTagTargetSessionService()

	t.Run("a copy of the builtin is intent-direct", func(t *testing.T) {
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(tagTargetContext(), intentDirectAgent("some-fresh-uuid"), cm)
		require.True(t, cm.IntentDirectMode,
			"intent-direct is a property of what the agent is configured to do, not of its ID")
	})

	t.Run("the shipped builtin stays intent-direct", func(t *testing.T) {
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(
			tagTargetContext(), intentDirectAgent(types.BuiltinGraphIntentQAID), cm)
		require.True(t, cm.IntentDirectMode)
	})

	// The ID backstop exists for a row seeded before builtin_agents.yaml carried
	// allowed_tools: that row reads back a null allowlist, EffectiveAllowedTools
	// yields the defaults, and the config test alone would flip the shipped
	// builtin off during an upgrade.
	t.Run("the builtin keeps the mode with a pre-tool-set row", func(t *testing.T) {
		legacy := &types.CustomAgent{
			ID:     types.BuiltinGraphIntentQAID,
			Config: types.CustomAgentConfig{AgentMode: types.AgentModeQuickAnswer},
		}
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(tagTargetContext(), legacy, cm)
		require.True(t, cm.IntentDirectMode,
			"an upgraded builtin row must not lose intent-direct mode")
	})

	t.Run("an ordinary quick-answer agent is not intent-direct", func(t *testing.T) {
		plain := &types.CustomAgent{
			ID: "plain-rag",
			Config: types.CustomAgentConfig{
				AgentMode:    types.AgentModeQuickAnswer,
				AllowedTools: tools.DefaultAllowedTools(),
			},
		}
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(tagTargetContext(), plain, cm)
		require.False(t, cm.IntentDirectMode)
	})

	// A ReAct agent may legitimately hold search_graph_intent as one of many
	// tools; the mode switch would replace its reasoning with the verdict.
	t.Run("a ReAct agent holding the tool is not intent-direct", func(t *testing.T) {
		react := &types.CustomAgent{
			ID: "react-with-intent-tool",
			Config: types.CustomAgentConfig{
				AgentMode:    types.AgentModeSmartReasoning,
				AllowedTools: []string{tools.ToolSearchGraphIntent, tools.ToolReadDocument},
			},
		}
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(tagTargetContext(), react, cm)
		require.False(t, cm.IntentDirectMode,
			"the ReAct loop owns its own answer")
	})

	t.Run("no agent leaves the mode off", func(t *testing.T) {
		cm := &types.ChatManage{}
		svc.applyAgentOverridesToChatManage(tagTargetContext(), nil, cm)
		require.False(t, cm.IntentDirectMode)
	})
}
