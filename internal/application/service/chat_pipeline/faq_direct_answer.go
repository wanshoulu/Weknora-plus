package chatpipeline

import (
	"context"
	"encoding/json"
	"fmt"
	"html"
	"math/rand"
	"strings"

	"github.com/Tencent/WeKnora/internal/event"
	"github.com/Tencent/WeKnora/internal/types"
)

// PluginFAQDirectAnswer answers a turn from the FAQ entry that cleared the
// agent's direct-answer threshold, verbatim and without a model call.
//
// Why this plugin exists: FAQDirectAnswerThreshold used to be advisory only.
// INTO_CHAT_MESSAGE marked the winning context with match="exact" inside the
// prompt, and nothing consumed that marker — no runtime instruction and no
// system prompt mentions it, and the default_kb prompt instead says "if the
// materials do not answer the question, say what is missing and give a useful
// next step". So a stored answer reading "please follow the steps below" was
// reported by the model as a truncated source, and it asked the user for
// details the entry never claimed to contain. The threshold promised a direct
// answer the pipeline never produced.
//
// Contract, and the reasons each part is shaped this way:
//   - Activates on both completion events and must be registered AHEAD of
//     PluginChatCompletion / PluginChatCompletionStream: EventManager.buildHandler
//     wraps plugins in reverse registration order, so the first registered
//     plugin for an event runs outermost and can skip the rest by not calling
//     next(). Covering CHAT_COMPLETION as well as the streaming variant keeps
//     the evaluation path (types.Pipeline["rag"]) consistent with production
//     instead of measuring a pipeline that no longer runs.
//   - Returns nil, NOT ErrSearchNothing. ErrSearchNothing routes the turn into
//     handleFallbackResponse, which would report "nothing was retrieved" for a
//     turn that retrieved an exact FAQ hit, and would overwrite the answer with
//     the fixed fallback text.
//   - References need no extra work: the pipeline loop emits
//     emitKnowledgeReferencesEvent before triggering CHAT_COMPLETION_STREAM
//     (session_knowledge_qa.go), so citations already reached the client by the
//     time this runs.
//   - IsFallback stays false. The answer comes from the knowledge base, so the
//     "no relevant content found, above is a direct model response" hint would
//     be wrong, and message_suggestion suppresses follow-ups on fallback answers.
//     PluginGraphIntentDirect sets it true only because an intent verdict has no
//     knowledge references to cite; this path does.
//   - Done: true on the emitted event is what completes the turn:
//     registerQuickAnswerCompletionHandler keys on it to persist the assistant
//     message and emit the complete event.
//
// Cost, deliberately accepted: the answer is no longer adapted to the
// conversation — no multi-turn phrasing, no translation to the reply language,
// no merging with document hits. That is what "direct answer" means, and the
// threshold (0.9 by default) is what limits it to near-exact question matches.
// Turns below the threshold fall through untouched and keep the previous
// LLM-generated behaviour.
type PluginFAQDirectAnswer struct{}

// NewPluginFAQDirectAnswer constructs and registers the plugin. The dig
// container only Invokes the constructor, so registration happens here — the
// returned value is never wired back into the graph.
func NewPluginFAQDirectAnswer(eventManager *EventManager) *PluginFAQDirectAnswer {
	res := &PluginFAQDirectAnswer{}
	eventManager.Register(res)
	return res
}

// ActivationEvents returns the completion events this plugin may short-circuit.
func (p *PluginFAQDirectAnswer) ActivationEvents() []types.EventType {
	return []types.EventType{types.CHAT_COMPLETION_STREAM, types.CHAT_COMPLETION}
}

// OnEvent emits the stored FAQ answer when this turn has an exact hit, and
// otherwise leaves the pipeline exactly as it was.
func (p *PluginFAQDirectAnswer) OnEvent(ctx context.Context,
	eventType types.EventType, chatManage *types.ChatManage, next func() *PluginError,
) *PluginError {
	hit := chatManage.ExactFAQHit
	if hit == nil {
		return next()
	}

	answer := renderFAQDirectAnswer(hit, chatManage.CitationsEnabled())
	if strings.TrimSpace(answer) == "" {
		// The hit cleared the threshold but carries no usable answer text.
		// Falling through to the model beats streaming an empty bubble.
		pipelineWarn(ctx, "FAQDirect", "empty_answer_fallthrough", map[string]interface{}{
			"session_id": chatManage.SessionID,
			"chunk_id":   hit.ID,
		})
		return next()
	}

	// ChatResponse serves the non-streaming consumers (evaluation, anything
	// reading the turn result after the pipeline returns); the event serves the
	// SSE client. Both are set so the two completion paths agree.
	chatManage.ChatResponse = &types.ChatResponse{Content: answer}
	p.emitAnswer(ctx, chatManage, answer)

	pipelineInfo(ctx, "FAQDirect", "answered_verbatim", map[string]interface{}{
		"session_id":    chatManage.SessionID,
		"chunk_id":      hit.ID,
		"score":         fmt.Sprintf("%.4f", hit.Score),
		"answer_len":    len(answer),
		"citations":     chatManage.CitationsEnabled(),
		"model_skipped": true,
	})
	return nil
}

// emitAnswer streams the FAQ answer as the turn's final answer. Done marks the
// turn complete so the handler persists the message; IsFallback stays false
// because this answer came from the knowledge base.
func (p *PluginFAQDirectAnswer) emitAnswer(ctx context.Context,
	chatManage *types.ChatManage, content string,
) {
	if chatManage.EventBus == nil {
		return
	}
	if err := chatManage.EventBus.Emit(ctx, types.Event{
		ID:        fmt.Sprintf("faq-direct-%s", chatManage.MessageID),
		Type:      types.EventType(event.EventAgentFinalAnswer),
		SessionID: chatManage.SessionID,
		Data: event.AgentFinalAnswerData{
			Content: content,
			Done:    true,
		},
	}); err != nil {
		// The answer is already on ChatResponse, so the turn still persists;
		// only the live stream loses this event. Log rather than fail the turn.
		pipelineError(ctx, "FAQDirect", "emit_answer_failed", map[string]interface{}{
			"session_id": chatManage.SessionID,
			"error":      err.Error(),
		})
	}
}

// renderFAQDirectAnswer builds the reply body from the stored entry and appends
// its citation tag when citations are on. The tag uses the same <kb/> shape the
// model is instructed to emit (modelcontext.citationTag), so the frontend
// resolves it to a clickable reference identically.
func renderFAQDirectAnswer(hit *types.SearchResult, citationsEnabled bool) string {
	body := strings.TrimSpace(strings.Join(pickFAQAnswers(faqMetadataOf(hit)), "\n\n"))
	if body == "" {
		return ""
	}
	if !citationsEnabled {
		return body
	}
	tag := faqCitationTag(hit)
	if tag == "" {
		return body
	}
	return body + "\n\n" + tag
}

// pickFAQAnswers applies the entry's answer_strategy: "random" returns one
// answer, anything else (including empty, which NormalizeAnswerStrategy treats
// as "all") returns every non-blank answer in stored order.
func pickFAQAnswers(meta *types.FAQChunkMetadata) []string {
	if meta == nil {
		return nil
	}
	answers := make([]string, 0, len(meta.Answers))
	for _, ans := range meta.Answers {
		if trimmed := strings.TrimSpace(ans); trimmed != "" {
			answers = append(answers, trimmed)
		}
	}
	if len(answers) == 0 {
		return nil
	}
	if meta.AnswerStrategy == types.AnswerStrategyRandom && len(answers) > 1 {
		return []string{answers[rand.Intn(len(answers))]}
	}
	return answers
}

// faqMetadataOf reads the FAQ metadata carried on the search result. Merge
// populates ChunkMetadata for FAQ hits (merge_faq.go), so no extra lookup is
// needed; a missing or malformed payload yields nil and the turn falls through.
func faqMetadataOf(hit *types.SearchResult) *types.FAQChunkMetadata {
	if hit == nil || len(hit.ChunkMetadata) == 0 {
		return nil
	}
	var meta types.FAQChunkMetadata
	if err := json.Unmarshal(hit.ChunkMetadata, &meta); err != nil {
		return nil
	}
	return &meta
}

// faqCitationTag renders the inline citation for the answered entry. Title
// falls back to the filename the same way firstPipelineTitle does. Without a
// chunk ID there is nothing for the frontend to resolve, so no tag is emitted.
func faqCitationTag(hit *types.SearchResult) string {
	if hit == nil || hit.ID == "" {
		return ""
	}
	title := hit.KnowledgeTitle
	if title == "" {
		title = hit.KnowledgeFilename
	}
	attrs := fmt.Sprintf(`doc="%s" chunk_id="%s"`,
		html.EscapeString(title), html.EscapeString(hit.ID))
	if hit.KnowledgeBaseID != "" {
		attrs += fmt.Sprintf(` kb_id="%s"`, html.EscapeString(hit.KnowledgeBaseID))
	}
	return "<kb " + attrs + " />"
}
