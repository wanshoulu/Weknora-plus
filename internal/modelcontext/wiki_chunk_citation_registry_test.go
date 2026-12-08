package modelcontext

import (
	"strings"
	"testing"

	"github.com/Tencent/WeKnora/internal/types"
	"github.com/stretchr/testify/require"
)

// wikiReadPageOutput mirrors the shape wiki_read_page actually returns once a
// page carries chunk-level provenance: the <sources> block holds both the
// historical document ref and the canonical <kb> citation tag for each source
// chunk the page was distilled from.
const wikiReadPageOutput = `<wiki_page>
<metadata>
<knowledge_base_id>kb-1</knowledge_base_id>
<link>[[concept/cat|猫]]</link>
<type>concept</type>
<aliases></aliases>
</metadata>
<relationships>
<links_to>(none)</links_to>
<linked_from>(none)</linked_from>
</relationships>
<sources>
<source knowledge_id="doc-1">长尾巴的猫.docx</source>
<kb doc="长尾巴的猫.docx" chunk_id="6a851f76-227f-4cf6-9a88-c6422d1d6343" kb_id="kb-1" />
</sources>
<summary>
关于猫的页面
</summary>
<content>
猫有一条长尾巴。
</content>
</wiki_page>`

const wikiChunkID = "6a851f76-227f-4cf6-9a88-c6422d1d6343"

// The citation a wiki page offers must survive the registry's compaction as a
// citable chunk handle. wiki_read_page sets no display_type, so its result goes
// through the default branch: the pre-switch evidence pass is the only thing
// that can turn the <kb> tag into something the model is allowed to cite.
func TestWikiReadPageChunkTagBecomesCitableRef(t *testing.T) {
	registry := newSourceRegistry()

	modelView := registry.ModelOutput(&types.ToolResult{
		Success: true,
		Output:  wikiReadPageOutput,
		Data: map[string]interface{}{
			"found_kbs": map[string][]string{"concept/cat": {"kb-1"}},
		},
	})

	require.NotContains(t, modelView, wikiChunkID,
		"a real chunk UUID must never reach the model; it has to be folded into a handle")
	require.NotContains(t, modelView, "<kb ",
		"the public tag is output-only and must be compacted away before the model sees it")

	// Handle spaces start at 1, and this page offers one chunk, so the tag
	// must have become exactly chunk://1. Asserting the number rather than
	// scanning for any chunk handle is what makes the test fail loudly if the
	// tag were folded twice or into the wrong space.
	const handle = "chunk://1"
	require.Contains(t, modelView, `<ref id="`+handle+`"/>`,
		"the chunk tag must be compacted into a chunk handle: %s", modelView)

	// citable is what separates a chunk the model may cite from one it may only
	// navigate to. Without the evidence flag this renders "" and the answer gets
	// no reference card even though the model cited the handle.
	require.NotEmpty(t, registry.citationTag(handle),
		"the handle must be backed by current evidence so the citation renders")
	require.Contains(t, registry.citationTag(handle), `chunk_id="`+wikiChunkID+`"`)
	require.Contains(t, registry.citationTag(handle), `doc="长尾巴的猫.docx"`)
	require.Contains(t, registry.citationTag(handle), `kb_id="kb-1"`)
}

// The document ref on the same page is navigation, not evidence: the citation
// protocol forbids citing doc handles, and that must stay true now that the page
// also offers a citable chunk.
func TestWikiReadPageDocumentRefStaysNonCitable(t *testing.T) {
	registry := newSourceRegistry()

	modelView := registry.ModelOutput(&types.ToolResult{Success: true, Output: wikiReadPageOutput})

	require.Contains(t, modelView, `<source knowledge_id="doc://1">`,
		"the document ref still renders, as a handle")

	docHandle := "doc://1"
	require.Empty(t, registry.citationTag(docHandle),
		"a document handle must never become citable")
}

// The canonical ToolResult.Output is what the UI and the stored message keep, so
// it must still carry the literal ids and the public tag: compacting it would
// break the frontend's ability to rebuild the reference drawer.
func TestWikiReadPageCanonicalOutputIsNotCompacted(t *testing.T) {
	registry := newSourceRegistry()

	result := &types.ToolResult{Success: true, Output: wikiReadPageOutput}
	_ = registry.ModelOutput(result)

	require.Contains(t, result.Output, `chunk_id="`+wikiChunkID+`"`,
		"the canonical output keeps the real chunk id for the UI")
	require.Contains(t, result.Output, `knowledge_id="doc-1"`)
}

// A page whose chunks were already registered by an earlier search must reuse
// the same handle, so the model citing either mention resolves to one citation
// rather than two competing cards for the same chunk.
func TestWikiReadPageReusesExistingChunkHandle(t *testing.T) {
	registry := newSourceRegistry()

	first := registry.ModelOutput(&types.ToolResult{Success: true, Output: wikiReadPageOutput})
	second := registry.ModelOutput(&types.ToolResult{Success: true, Output: wikiReadPageOutput})

	require.Equal(t, first, second, "re-reading the same page must not allocate a new handle")
	require.Equal(t, 1, strings.Count(second, `<ref id="chunk://`))
}
