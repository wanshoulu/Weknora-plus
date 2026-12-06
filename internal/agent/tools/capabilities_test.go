package tools

import (
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/require"
)

// TestUsesIntentDirectMode pins the mode switch to configuration so that a
// second intent agent (e.g. a copy of the builtin) behaves like the builtin
// instead of silently degrading to plain RAG.
func TestUsesIntentDirectMode(t *testing.T) {
	intentTools := []string{ToolSearchGraphIntent, ToolSearchKnowledge, ToolReadDocument}

	t.Run("quick-answer carrying the tool uses it", func(t *testing.T) {
		require.True(t, UsesIntentDirectMode(types.AgentModeQuickAnswer, intentTools))
	})

	// A ReAct agent may hold search_graph_intent as one of many tools and call
	// it inside its loop. Answering with the verdict alone would discard the
	// agent's reasoning and its other tools, so the mode must not switch.
	t.Run("smart-reasoning is never intent-direct", func(t *testing.T) {
		require.False(t, UsesIntentDirectMode(types.AgentModeSmartReasoning, intentTools),
			"the ReAct loop owns its own answer; the verdict must not replace it")
	})

	t.Run("quick-answer without the tool is plain RAG", func(t *testing.T) {
		require.False(t, UsesIntentDirectMode(types.AgentModeQuickAnswer, DefaultAllowedTools()))
	})

	t.Run("unset tools fall back to the defaults, which exclude the tool", func(t *testing.T) {
		// EffectiveAllowedTools(nil) yields DefaultAllowedTools(); this is what a
		// row seeded before allowed_tools existed reads back.
		require.False(t,
			UsesIntentDirectMode(types.AgentModeQuickAnswer, EffectiveAllowedTools(nil)),
			"a null allowlist must not turn an ordinary agent into an intent endpoint")
	})

	t.Run("empty allowlist means no builtin tools", func(t *testing.T) {
		require.False(t,
			UsesIntentDirectMode(types.AgentModeQuickAnswer, EffectiveAllowedTools([]string{})))
	})

	t.Run("an unknown agent mode is not intent-direct", func(t *testing.T) {
		require.False(t, UsesIntentDirectMode("", intentTools))
		require.False(t, UsesIntentDirectMode("something-else", intentTools))
	})
}

// TestDefaultAllowedToolsExcludeIntentDirect guards the assumption the
// unset-tools case above relies on. If search_graph_intent were ever added to
// the defaults, every quick-answer agent would silently become an intent
// endpoint, so this has to fail loudly rather than quietly.
func TestDefaultAllowedToolsExcludeIntentDirect(t *testing.T) {
	require.NotContains(t, DefaultAllowedTools(), ToolSearchGraphIntent)
}

// TestIntentDirectKBFilterRequiresIntentGraph ties the mode switch to the
// capability the tool already declares: an agent that gets the verdict as its
// answer must be able to select an intent-family graph KB.
func TestIntentDirectKBFilterRequiresIntentGraph(t *testing.T) {
	f := DeriveKBFilterForAgent(types.AgentModeQuickAnswer, []string{ToolSearchGraphIntent})
	require.Contains(t, f.AnyOf, CapGraphIntent)
}
