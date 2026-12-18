package handler

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/gin-gonic/gin"
)

// graph ontology export formats.
const (
	gbOntFormatTTL    = "ttl"
	gbOntFormatJSONLD = "jsonld"
	gbOntFormatSHACL  = "shacl"

	gbOntPrefixOnt  = "https://weknora.local/ontology/"
	gbOntPrefixWk   = "https://weknora.local/ontology/common#"
	gbOntPrefixData = "https://weknora.local/graph/"
)

var (
	gbOntLocalNamePattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_.-]*$`)
	gbOntNumberPattern    = regexp.MustCompile(`^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?$`)
	gbOntFormatMediaTypes = map[string]string{
		gbOntFormatTTL:    "text/turtle; charset=utf-8",
		gbOntFormatJSONLD: "application/ld+json; charset=utf-8",
		gbOntFormatSHACL:  "text/turtle; charset=utf-8",
	}
)

// ExportKBGraphOntology renders the KB's graph template and current canvas graph
// as a standards-based ontology export: Turtle (OWL/RDFS + instance data),
// JSON-LD (context + instance data) or SHACL shapes derived from template field
// constraints. It is a read-only derivation: nothing is persisted upstream.
func (h *GraphBuilderProxyHandler) ExportKBGraphOntology(c *gin.Context, kbId string) {
	ctx := c.Request.Context()
	if _, ok := h.resolveOrchestratedKB(c, kbId, types.OrgRoleViewer); !ok {
		return
	}
	format := strings.ToLower(strings.TrimSpace(c.DefaultQuery("format", gbOntFormatTTL)))
	if _, ok := gbOntFormatMediaTypes[format]; !ok {
		_ = c.Error(apperrors.NewBadRequestError("format must be one of ttl, jsonld, shacl"))
		return
	}
	asset := gbAssetKey(kbId)
	var tpl gbTemplateJSON
	if err := h.gbCall(ctx, http.MethodGet, "/api/org-graph/template?asset="+asset, nil, &tpl); err != nil {
		_ = c.Error(gbReadError(err, "graph template unavailable"))
		return
	}
	if len(tpl.NodeTypes) == 0 {
		_ = c.Error(apperrors.NewBadRequestError("graph template declares no node types"))
		return
	}
	graph := &gbCanvasGraph{}
	data, err := h.gbLoadCanvasGraph(ctx, kbId, asset)
	if err != nil && !errors.Is(err, errGraphNotBuilt) {
		_ = c.Error(gbReadError(err, "graph unavailable"))
		return
	}
	if err == nil {
		raw, jerr := json.Marshal(data)
		if jerr != nil {
			_ = c.Error(apperrors.NewInternalServerError("encode graph snapshot: " + jerr.Error()))
			return
		}
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if derr := dec.Decode(graph); derr != nil {
			_ = c.Error(apperrors.NewInternalServerError("decode graph snapshot: " + derr.Error()))
			return
		}
	}
	body, err := gbBuildGraphOntology(&tpl, graph, format)
	if err != nil {
		_ = c.Error(apperrors.NewInternalServerError(err.Error()))
		return
	}
	ext := "ttl"
	if format == gbOntFormatJSONLD {
		ext = "jsonld"
	}
	filename := fmt.Sprintf("ontology-%s-%s.%s", asset, format, ext)
	c.Header("Content-Disposition", fmt.Sprintf(`attachment; filename="%s"`, filename))
	c.Header("Cache-Control", "no-store")
	c.Data(http.StatusOK, gbOntFormatMediaTypes[format], []byte(body))
}

// gbCanvasGraph is the on-canvas graph shape produced by gbLoadCanvasGraph.
type gbCanvasGraph struct {
	Meta  json.RawMessage `json:"meta"`
	Nodes []gbCanvasNode  `json:"nodes"`
	Edges []gbCanvasEdge  `json:"edges"`
}

type gbCanvasNode struct {
	ID          string                     `json:"id"`
	Type        string                     `json:"type"`
	Name        string                     `json:"name"`
	Description string                     `json:"description"`
	Props       map[string]json.RawMessage `json:"props"`
}

type gbCanvasEdge struct {
	ID     string                     `json:"id"`
	Type   string                     `json:"type"`
	Source string                     `json:"source"`
	Target string                     `json:"target"`
	Props  map[string]json.RawMessage `json:"props"`
}

type gbOntField struct {
	Key      string
	Type     string
	Label    string
	Required bool
	Options  []string
	Pattern  string
	Min      *float64
	Max      *float64
	Unique   bool
}

type gbOntNodeType struct {
	Type   string
	Fields []gbOntField
}

type gbOntEdgeType struct {
	Type        string
	SourceTypes []string
	TargetTypes []string
	Fields      []gbOntField
}

type gbOntModel struct {
	TemplateID  string
	Version     string
	Name        string
	Description string
	Base        string
	OntNS       string
	NodeNS      string
	EdgeNS      string
	DataNS      string

	NodeTypes      []gbOntNodeType
	EdgeTypes      []gbOntEdgeType
	ExtraNodeTypes []string
	ExtraEdgeTypes []string
	PropTypes      map[string]string // field key -> template field type
	UniqueNotes    []string
}

func gbOntTerm(prefix, base, name string) string {
	if gbOntLocalNamePattern.MatchString(name) {
		return prefix + ":" + name
	}
	return "<" + base + url.PathEscape(name) + ">"
}

func gbOntJSONLDTerm(prefix, base, name string) string {
	if gbOntLocalNamePattern.MatchString(name) {
		return prefix + ":" + name
	}
	return base + url.PathEscape(name)
}

func gbOntTurtleFieldTerm(base, key string) string {
	switch key {
	case "title":
		return "rdfs:label"
	case "description":
		return "rdfs:comment"
	}
	return gbOntTerm("ont", base, "field_"+key)
}

func gbOntJSONLDFieldTerm(base, key string) string {
	switch key {
	case "title":
		return "rdfs:label"
	case "description":
		return "rdfs:comment"
	}
	return gbOntJSONLDTerm("ont", base, "field_"+key)
}

func gbOntDecodeOptions(raw json.RawMessage) []string {
	if len(bytes.TrimSpace(raw)) == 0 {
		return nil
	}
	var rawList []json.RawMessage
	if err := json.Unmarshal(raw, &rawList); err != nil {
		return nil
	}
	out := make([]string, 0, len(rawList))
	for _, item := range rawList {
		var s string
		if err := json.Unmarshal(item, &s); err == nil {
			out = append(out, s)
			continue
		}
		var v any
		dec := json.NewDecoder(bytes.NewReader(item))
		dec.UseNumber()
		if err := dec.Decode(&v); err != nil {
			continue
		}
		switch x := v.(type) {
		case json.Number:
			out = append(out, x.String())
		case bool:
			out = append(out, strconv.FormatBool(x))
		}
	}
	return out
}

func gbOntConstraintNumber(v any) (float64, bool) {
	switch x := v.(type) {
	case float64:
		return x, true
	case float32:
		return float64(x), true
	case int:
		return float64(x), true
	case int64:
		return float64(x), true
	case json.Number:
		f, err := x.Float64()
		return f, err == nil
	}
	return 0, false
}

func gbOntParseField(f gbTemplateFieldJSON) gbOntField {
	out := gbOntField{
		Key:      strings.TrimSpace(f.Key),
		Type:     strings.TrimSpace(f.Type),
		Label:    strings.TrimSpace(f.Label),
		Required: f.Required,
		Options:  gbOntDecodeOptions(f.Options),
	}
	if out.Type == "" {
		out.Type = "string"
	}
	if c := f.Constraints; c != nil {
		if b, ok := c["unique"].(bool); ok {
			out.Unique = b
		}
		if s, ok := c["pattern"].(string); ok {
			out.Pattern = s
		}
		if v, ok := gbOntConstraintNumber(c["min"]); ok {
			vv := v
			out.Min = &vv
		}
		if v, ok := gbOntConstraintNumber(c["max"]); ok {
			vv := v
			out.Max = &vv
		}
	}
	return out
}

func gbOntBuildModel(tpl *gbTemplateJSON, graph *gbCanvasGraph) *gbOntModel {
	tplID := strings.TrimSpace(tpl.TemplateID)
	if tplID == "" {
		tplID = gbTemplateID
	}
	version := strings.TrimSpace(tpl.TemplateVersion)
	if version == "" {
		version = gbTemplateVersion
	}
	base := gbOntPrefixOnt + url.PathEscape(tplID)
	m := &gbOntModel{
		TemplateID:  tplID,
		Version:     version,
		Name:        strings.TrimSpace(tpl.Name),
		Description: strings.TrimSpace(tpl.Description),
		Base:        base,
		OntNS:       base + "#",
		NodeNS:      gbOntPrefixData + "node/",
		EdgeNS:      gbOntPrefixData + "edge/",
		DataNS:      gbOntPrefixData,
		PropTypes:   map[string]string{},
	}
	if m.Name == "" {
		m.Name = tplID
	}
	seenNode := map[string]bool{}
	for _, nt := range tpl.NodeTypes {
		typ := strings.TrimSpace(nt.Type)
		if typ == "" || seenNode[typ] {
			continue
		}
		seenNode[typ] = true
		fields := make([]gbOntField, 0, len(nt.Fields))
		for _, f := range nt.Fields {
			pf := gbOntParseField(f)
			if pf.Key == "" {
				continue
			}
			fields = append(fields, pf)
			if _, ok := m.PropTypes[pf.Key]; !ok {
				m.PropTypes[pf.Key] = pf.Type
			}
			if pf.Unique {
				m.UniqueNotes = append(m.UniqueNotes, fmt.Sprintf("%s.%s", typ, pf.Key))
			}
		}
		m.NodeTypes = append(m.NodeTypes, gbOntNodeType{Type: typ, Fields: fields})
	}
	seenEdge := map[string]bool{}
	for _, et := range tpl.EdgeTypes {
		typ := strings.TrimSpace(et.Type)
		if typ == "" || seenEdge[typ] {
			continue
		}
		seenEdge[typ] = true
		fields := make([]gbOntField, 0, len(et.Fields))
		for _, f := range et.Fields {
			pf := gbOntParseField(f)
			if pf.Key == "" {
				continue
			}
			fields = append(fields, pf)
			if _, ok := m.PropTypes[pf.Key]; !ok {
				m.PropTypes[pf.Key] = pf.Type
			}
			if pf.Unique {
				m.UniqueNotes = append(m.UniqueNotes, fmt.Sprintf("%s.%s", typ, pf.Key))
			}
		}
		m.EdgeTypes = append(m.EdgeTypes, gbOntEdgeType{
			Type:        typ,
			SourceTypes: gbOntCleanTypes(et.SourceTypes),
			TargetTypes: gbOntCleanTypes(et.TargetTypes),
			Fields:      fields,
		})
	}
	extraNodes := map[string]bool{}
	extraEdges := map[string]bool{}
	for _, n := range graph.Nodes {
		typ := strings.TrimSpace(n.Type)
		if typ == "" || seenNode[typ] {
			continue
		}
		extraNodes[typ] = true
	}
	for _, e := range graph.Edges {
		typ := strings.TrimSpace(e.Type)
		if typ == "" || seenEdge[typ] {
			continue
		}
		extraEdges[typ] = true
	}
	m.ExtraNodeTypes = gbSortedKeys(extraNodes)
	m.ExtraEdgeTypes = gbSortedKeys(extraEdges)
	sort.Strings(m.UniqueNotes)
	return m
}

func gbOntCleanTypes(in []string) []string {
	out := make([]string, 0, len(in))
	seen := map[string]bool{}
	for _, t := range in {
		t = strings.TrimSpace(t)
		if t == "" || seen[t] {
			continue
		}
		seen[t] = true
		out = append(out, t)
	}
	return out
}

func gbSortedKeys(m map[string]bool) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

func gbOntBuildGraphOntology(tpl *gbTemplateJSON, graph *gbCanvasGraph, format string) (string, error) {
	if tpl == nil {
		return "", errors.New("template is nil")
	}
	if graph == nil {
		graph = &gbCanvasGraph{}
	}
	m := gbOntBuildModel(tpl, graph)
	switch format {
	case gbOntFormatTTL:
		return gbOntRenderTTL(m, graph), nil
	case gbOntFormatJSONLD:
		return gbOntRenderJSONLD(m, graph)
	case gbOntFormatSHACL:
		return gbOntRenderSHACL(m), nil
	default:
		return "", fmt.Errorf("unsupported ontology format %q", format)
	}
}

// Keep the existing internal name referenced by tests and handlers.
func gbBuildGraphOntology(tpl *gbTemplateJSON, graph *gbCanvasGraph, format string) (string, error) {
	return gbOntBuildGraphOntology(tpl, graph, format)
}

func gbOntEscapeTTL(s string) string {
	var b strings.Builder
	for _, r := range s {
		switch r {
		case '\\':
			b.WriteString(`\\`)
		case '"':
			b.WriteString(`\"`)
		case '\n':
			b.WriteString(`\n`)
		case '\r':
			b.WriteString(`\r`)
		case '\t':
			b.WriteString(`\t`)
		default:
			if r < 0x20 {
				b.WriteString(fmt.Sprintf(`\u%04X`, r))
			} else {
				b.WriteRune(r)
			}
		}
	}
	return b.String()
}

func gbOntNodeIRI(m *gbOntModel, id string) string {
	return m.NodeNS + url.PathEscape(id)
}

func gbOntEdgeIRI(m *gbOntModel, id string) string {
	return m.EdgeNS + url.PathEscape(id)
}

func gbOntDecodeProp(raw json.RawMessage) (any, bool) {
	if len(bytes.TrimSpace(raw)) == 0 {
		return nil, false
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var v any
	if err := dec.Decode(&v); err != nil {
		return nil, false
	}
	return v, true
}

func gbOntValueTerms(v any) []string {
	switch x := v.(type) {
	case nil:
		return nil
	case string:
		if x == "" {
			return nil
		}
		return []string{gbtllString(x)}
	case bool:
		return []string{strconv.FormatBool(x)}
	case json.Number:
		s := x.String()
		if gbOntNumberPattern.MatchString(s) {
			return []string{s}
		}
		return []string{gbtllString(s)}
	case float64:
		return []string{strconv.FormatFloat(x, 'g', -1, 64)}
	case []any:
		out := make([]string, 0, len(x))
		for _, item := range x {
			out = append(out, gbOntValueTerms(item)...)
		}
		return out
	default:
		b, err := json.Marshal(x)
		if err != nil {
			return nil
		}
		return []string{gbtllString(string(b))}
	}
}

func gbtllString(s string) string {
	return `"` + gbOntEscapeTTL(s) + `"`
}

func gbOntJSONValue(v any) any {
	switch x := v.(type) {
	case nil:
		return nil
	case string, bool, json.Number:
		return x
	case float64:
		return x
	case []any:
		out := make([]any, 0, len(x))
		for _, item := range x {
			jv := gbOntJSONValue(item)
			if jv == nil {
				continue
			}
			if s, ok := jv.(string); ok && s == "" {
				continue
			}
			out = append(out, jv)
		}
		if len(out) == 0 {
			return nil
		}
		return out
	default:
		b, err := json.Marshal(x)
		if err != nil {
			return nil
		}
		return string(b)
	}
}

func gbOntPropPairs(props map[string]json.RawMessage) (label string, description string, extras map[string]any) {
	extras = map[string]any{}
	for _, k := range gbSortedKeysRaw(props) {
		v, ok := gbOntDecodeProp(props[k])
		if !ok {
			continue
		}
		switch k {
		case "title":
			if s, ok := v.(string); ok {
				label = s
			}
		case "description":
			if s, ok := v.(string); ok {
				description = s
			}
		default:
			extras[k] = v
		}
	}
	return label, description, extras
}

func gbSortedKeysRaw[V any](m map[string]V) []string {
	out := make([]string, 0, len(m))
	for k := range m {
		out = append(out, k)
	}
	sort.Strings(out)
	return out
}

func gbOntDatatypeXSD(fieldType string) string {
	switch strings.ToLower(strings.TrimSpace(fieldType)) {
	case "number":
		return "xsd:decimal"
	case "boolean":
		return "xsd:boolean"
	case "date":
		return "xsd:date"
	case "url":
		return "xsd:anyURI"
	default:
		return "xsd:string"
	}
}

func gbOntRenderTTL(m *gbOntModel, graph *gbCanvasGraph) string {
	var b strings.Builder
	line := func(format string, args ...any) {
		b.WriteString(fmt.Sprintf(format, args...))
		b.WriteByte('\n')
	}
	line("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .")
	line("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .")
	line("@prefix owl: <http://www.w3.org/2002/07/owl#> .")
	line("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .")
	line("@prefix sh: <http://www.w3.org/ns/shacl#> .")
	line("@prefix ont: <%s> .", m.OntNS)
	line("@prefix wk: <%s> .", gbOntPrefixWk)
	line("")
	line("# WeKnora graph ontology export")
	line("# template: %s (%s)", m.TemplateID, m.Version)
	line("# nodes: %d, edges: %d", len(graph.Nodes), len(graph.Edges))
	line("")
	line("<%s> a owl:Ontology ;", m.Base)
	line("    rdfs:label %s ;", gbtllString(m.Name))
	if m.Description != "" {
		line("    rdfs:comment %s ;", gbtllString(m.Description))
	}
	line("    owl:versionInfo %s .", gbtllString(m.Version))
	line("")
	for _, nt := range m.NodeTypes {
		line("%s a owl:Class .", gbOntTerm("ont", m.OntNS, nt.Type))
	}
	for _, t := range m.ExtraNodeTypes {
		line("%s a owl:Class .", gbOntTerm("ont", m.OntNS, t))
	}
	line("")
	line("wk:source a owl:ObjectProperty ; rdfs:label \"source\" .")
	line("wk:target a owl:ObjectProperty ; rdfs:label \"target\" .")
	line("")
	for _, et := range m.EdgeTypes {
		prop := gbOntTerm("ont", m.OntNS, et.Type)
		parts := []string{
			"a owl:ObjectProperty",
			"rdfs:label " + gbtllString(et.Type),
		}
		if len(et.SourceTypes) == 1 {
			parts = append(parts, "rdfs:domain "+gbOntTerm("ont", m.OntNS, et.SourceTypes[0]))
		} else if len(et.SourceTypes) > 1 {
			parts = append(parts, "rdfs:domain [ a owl:Class ; owl:unionOf ( "+gbOntTypeList(m, et.SourceTypes)+" ) ]")
		}
		if len(et.TargetTypes) == 1 {
			parts = append(parts, "rdfs:range "+gbOntTerm("ont", m.OntNS, et.TargetTypes[0]))
		} else if len(et.TargetTypes) > 1 {
			parts = append(parts, "rdfs:range [ a owl:Class ; owl:unionOf ( "+gbOntTypeList(m, et.TargetTypes)+" ) ]")
		}
		parts = append(parts, "rdfs:isDefinedBy <"+m.Base+">")
		gbWriteTTLSubject(&b, prop, parts)
		line("%s a owl:Class ; rdfs:label %s .", gbOntTerm("ont", m.OntNS, et.Type+"__Edge"), gbtllString(et.Type+" edge"))
	}
	for _, t := range m.ExtraEdgeTypes {
		prop := gbOntTerm("ont", m.OntNS, t)
		gbWriteTTLSubject(&b, prop, []string{"a owl:ObjectProperty", "rdfs:label " + gbtllString(t)})
		line("%s a owl:Class ; rdfs:label %s .", gbOntTerm("ont", m.OntNS, t+"__Edge"), gbtllString(t+" edge"))
	}
	line("")
	// Datatype properties, declared once per unique field key.
	keys := make([]string, 0, len(m.PropTypes))
	for k := range m.PropTypes {
		if k == "title" || k == "description" {
			continue
		}
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		line("%s a owl:DatatypeProperty ; rdfs:range %s .",
			gbOntTurtleFieldTerm(m.OntNS, k), gbOntDatatypeXSD(m.PropTypes[k]))
	}
	line("")
	for _, n := range graph.Nodes {
		id := strings.TrimSpace(n.ID)
		if id == "" {
			continue
		}
		typ := strings.TrimSpace(n.Type)
		if typ == "" {
			typ = "Thing"
		}
		label, description, extras := gbOntPropPairs(n.Props)
		if label == "" {
			label = strings.TrimSpace(n.Name)
		}
		if description == "" {
			description = strings.TrimSpace(n.Description)
		}
		parts := make([]string, 0, len(extras)+2)
		parts = append(parts, "a "+gbOntTerm("ont", m.OntNS, typ))
		if label != "" {
			parts = append(parts, "rdfs:label "+gbtllString(label))
		}
		if description != "" {
			parts = append(parts, "rdfs:comment "+gbtllString(description))
		}
		for _, k := range gbSortedKeysRaw(extras) {
			for _, term := range gbOntValueTerms(extras[k]) {
				parts = append(parts, gbOntTurtleFieldTerm(m.OntNS, k)+" "+term)
			}
		}
		gbWriteTTLSubject(&b, "<"+gbOntNodeIRI(m, id)+">", parts)
	}
	for i, e := range graph.Edges {
		src := strings.TrimSpace(e.Source)
		dst := strings.TrimSpace(e.Target)
		if src == "" || dst == "" {
			continue
		}
		typ := strings.TrimSpace(e.Type)
		if typ == "" {
			typ = "related_to"
		}
		edgeID := strings.TrimSpace(e.ID)
		if edgeID == "" {
			edgeID = fmt.Sprintf("%s--%s--%s--%d", src, typ, dst, i)
		}
		_, _, extras := gbOntPropPairs(e.Props)
		parts := []string{
			"a " + gbOntTerm("ont", m.OntNS, typ+"__Edge"),
			"wk:source <" + gbOntNodeIRI(m, src) + ">",
			"wk:target <" + gbOntNodeIRI(m, dst) + ">",
		}
		for _, k := range gbSortedKeysRaw(extras) {
			for _, term := range gbOntValueTerms(extras[k]) {
				parts = append(parts, gbOntTurtleFieldTerm(m.OntNS, k)+" "+term)
			}
		}
		gbWriteTTLSubject(&b, "<"+gbOntEdgeIRI(m, edgeID)+">", parts)
		line("<%s> %s <%s> .", gbOntNodeIRI(m, src), gbOntTerm("ont", m.OntNS, typ), gbOntNodeIRI(m, dst))
	}
	return b.String()
}

func gbOntTypeList(m *gbOntModel, types []string) string {
	parts := make([]string, 0, len(types))
	for _, t := range types {
		parts = append(parts, gbOntTerm("ont", m.OntNS, t))
	}
	return strings.Join(parts, " ")
}

func gbWriteTTLSubject(b *strings.Builder, subject string, parts []string) {
	if len(parts) == 0 {
		b.WriteString(subject + " .\n")
		return
	}
	b.WriteString(subject + " ")
	for i, p := range parts {
		if i > 0 {
			b.WriteString(" ;\n    ")
		}
		b.WriteString(p)
	}
	b.WriteString(" .\n")
}

type gbOntOrderedKV struct {
	Key   string
	Value any
}

type gbOntOrderedObject []gbOntOrderedKV

func (o gbOntOrderedObject) MarshalJSON() ([]byte, error) {
	var buf bytes.Buffer
	buf.WriteByte('{')
	for i, kv := range o {
		if i > 0 {
			buf.WriteByte(',')
		}
		k, err := json.Marshal(kv.Key)
		if err != nil {
			return nil, err
		}
		buf.Write(k)
		buf.WriteByte(':')
		v, err := json.Marshal(kv.Value)
		if err != nil {
			return nil, err
		}
		buf.Write(v)
	}
	buf.WriteByte('}')
	return buf.Bytes(), nil
}

func gbOntJSONLDTypeRef(m *gbOntModel, types []string) any {
	clean := gbOntCleanTypes(types)
	if len(clean) == 0 {
		return nil
	}
	ref := func(t string) gbOntOrderedObject {
		return gbOntOrderedObject{{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, t)}}
	}
	if len(clean) == 1 {
		return ref(clean[0])
	}
	list := make([]any, 0, len(clean))
	for _, t := range clean {
		list = append(list, ref(t))
	}
	return gbOntOrderedObject{
		{Key: "@type", Value: "owl:Class"},
		{Key: "owl:unionOf", Value: gbOntOrderedObject{{Key: "@list", Value: list}}},
	}
}

func gbOntRenderJSONLD(m *gbOntModel, graph *gbCanvasGraph) (string, error) {
	ctx := gbOntOrderedObject{
		{Key: "rdf", Value: "http://www.w3.org/1999/02/22-rdf-syntax-ns#"},
		{Key: "rdfs", Value: "http://www.w3.org/2000/01/rdf-schema#"},
		{Key: "owl", Value: "http://www.w3.org/2002/07/owl#"},
		{Key: "xsd", Value: "http://www.w3.org/2001/XMLSchema#"},
		{Key: "sh", Value: "http://www.w3.org/ns/shacl#"},
		{Key: "ont", Value: m.OntNS},
		{Key: "wk", Value: gbOntPrefixWk},
	}
	graphArr := make([]any, 0, len(graph.Nodes)+len(graph.Edges)*2+1)
	ontNode := gbOntOrderedObject{
		{Key: "@id", Value: m.Base},
		{Key: "@type", Value: "owl:Ontology"},
		{Key: "rdfs:label", Value: m.Name},
		{Key: "owl:versionInfo", Value: m.Version},
	}
	if m.Description != "" {
		ontNode = append(ontNode, gbOntOrderedKV{Key: "rdfs:comment", Value: m.Description})
	}
	graphArr = append(graphArr, ontNode)
	for _, nt := range m.NodeTypes {
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, nt.Type)},
			{Key: "@type", Value: "owl:Class"},
		})
	}
	for _, t := range m.ExtraNodeTypes {
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, t)},
			{Key: "@type", Value: "owl:Class"},
		})
	}
	for _, et := range m.EdgeTypes {
		obj := gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, et.Type)},
			{Key: "@type", Value: "owl:ObjectProperty"},
			{Key: "rdfs:label", Value: et.Type},
		}
		if len(et.SourceTypes) > 0 {
			obj = append(obj, gbOntOrderedKV{Key: "rdfs:domain", Value: gbOntJSONLDTypeRef(m, et.SourceTypes)})
		}
		if len(et.TargetTypes) > 0 {
			obj = append(obj, gbOntOrderedKV{Key: "rdfs:range", Value: gbOntJSONLDTypeRef(m, et.TargetTypes)})
		}
		graphArr = append(graphArr, obj)
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, et.Type+"__Edge")},
			{Key: "@type", Value: "owl:Class"},
		})
	}
	for _, t := range m.ExtraEdgeTypes {
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, t)},
			{Key: "@type", Value: "owl:ObjectProperty"},
		})
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDTerm("ont", m.OntNS, t+"__Edge")},
			{Key: "@type", Value: "owl:Class"},
		})
	}
	propKeys := make([]string, 0, len(m.PropTypes))
	for k := range m.PropTypes {
		if k == "title" || k == "description" {
			continue
		}
		propKeys = append(propKeys, k)
	}
	sort.Strings(propKeys)
	for _, k := range propKeys {
		graphArr = append(graphArr, gbOntOrderedObject{
			{Key: "@id", Value: gbOntJSONLDFieldTerm(m.OntNS, k)},
			{Key: "@type", Value: "owl:DatatypeProperty"},
		})
	}
	for _, n := range graph.Nodes {
		id := strings.TrimSpace(n.ID)
		if id == "" {
			continue
		}
		typ := strings.TrimSpace(n.Type)
		if typ == "" {
			typ = "Thing"
		}
		label, description, extras := gbOntPropPairs(n.Props)
		if label == "" {
			label = strings.TrimSpace(n.Name)
		}
		if description == "" {
			description = strings.TrimSpace(n.Description)
		}
		obj := gbOntOrderedObject{
			{Key: "@id", Value: gbOntNodeIRI(m, id)},
			{Key: "@type", Value: gbOntJSONLDTerm("ont", m.OntNS, typ)},
		}
		if label != "" {
			obj = append(obj, gbOntOrderedKV{Key: "rdfs:label", Value: label})
		}
		if description != "" {
			obj = append(obj, gbOntOrderedKV{Key: "rdfs:comment", Value: description})
		}
		for _, k := range gbSortedKeysRaw(extras) {
			jv := gbOntJSONValue(extras[k])
			if jv == nil {
				continue
			}
			if s, ok := jv.(string); ok && s == "" {
				continue
			}
			obj = append(obj, gbOntOrderedKV{Key: gbOntJSONLDFieldTerm(m.OntNS, k), Value: jv})
		}
		graphArr = append(graphArr, obj)
	}
	for i, e := range graph.Edges {
		src := strings.TrimSpace(e.Source)
		dst := strings.TrimSpace(e.Target)
		if src == "" || dst == "" {
			continue
		}
		typ := strings.TrimSpace(e.Type)
		if typ == "" {
			typ = "related_to"
		}
		edgeID := strings.TrimSpace(e.ID)
		if edgeID == "" {
			edgeID = fmt.Sprintf("%s--%s--%s--%d", src, typ, dst, i)
		}
		_, _, extras := gbOntPropPairs(e.Props)
		obj := gbOntOrderedObject{
			{Key: "@id", Value: gbOntEdgeIRI(m, edgeID)},
			{Key: "@type", Value: gbOntJSONLDTerm("ont", m.OntNS, typ+"__Edge")},
			{Key: "wk:source", Value: gbOntOrderedObject{{Key: "@id", Value: gbOntNodeIRI(m, src)}}},
			{Key: "wk:target", Value: gbOntOrderedObject{{Key: "@id", Value: gbOntNodeIRI(m, dst)}}},
		}
		for _, k := range gbSortedKeysRaw(extras) {
			jv := gbOntJSONValue(extras[k])
			if jv == nil {
				continue
			}
			if s, ok := jv.(string); ok && s == "" {
				continue
			}
			obj = append(obj, gbOntOrderedKV{Key: gbOntJSONLDFieldTerm(m.OntNS, k), Value: jv})
		}
		graphArr = append(graphArr, obj)
		direct := gbOntOrderedObject{
			{Key: "@id", Value: gbOntNodeIRI(m, src)},
			{Key: gbOntJSONLDTerm("ont", m.OntNS, typ), Value: gbOntOrderedObject{{Key: "@id", Value: gbOntNodeIRI(m, dst)}}},
		}
		graphArr = append(graphArr, direct)
	}
	doc := gbOntOrderedObject{
		{Key: "@context", Value: ctx},
		{Key: "@graph", Value: graphArr},
	}
	raw, err := json.Marshal(doc)
	if err != nil {
		return "", err
	}
	var pretty bytes.Buffer
	if err := json.Indent(&pretty, raw, "", "  "); err != nil {
		return string(raw), nil
	}
	return pretty.String(), nil
}

func gbOntSHACLClassConstraint(m *gbOntModel, types []string) []string {
	clean := gbOntCleanTypes(types)
	if len(clean) == 0 {
		return nil
	}
	if len(clean) == 1 {
		return []string{"sh:class " + gbOntTerm("ont", m.OntNS, clean[0])}
	}
	parts := make([]string, 0, len(clean))
	for _, t := range clean {
		parts = append(parts, "[ sh:class "+gbOntTerm("ont", m.OntNS, t)+" ]")
	}
	return []string{"sh:or ( " + strings.Join(parts, " ") + " )"}
}

func gbOntSHACLPropertyBlock(m *gbOntModel, owner string, f gbOntField) string {
	var lines []string
	lines = append(lines, "sh:path "+gbOntTurtleFieldTerm(m.OntNS, f.Key))
	if f.Required {
		lines = append(lines, "sh:minCount 1")
		lines = append(lines, fmt.Sprintf("sh:message %s", gbtllString(owner+"."+f.Key+" is required")))
	}
	lines = append(lines, "sh:datatype "+gbOntDatatypeXSD(f.Type))
	if len(f.Options) > 0 {
		opts := make([]string, 0, len(f.Options))
		for _, o := range f.Options {
			opts = append(opts, gbtllString(o))
		}
		lines = append(lines, "sh:in ( "+strings.Join(opts, " ")+" )")
		lines = append(lines, fmt.Sprintf("sh:message %s", gbtllString(owner+"."+f.Key+" must be one of the allowed values")))
	}
	if f.Pattern != "" {
		lines = append(lines, "sh:pattern "+gbtllString(f.Pattern))
		lines = append(lines, fmt.Sprintf("sh:message %s", gbtllString(owner+"."+f.Key+" does not match the required pattern")))
	}
	if f.Type == "number" {
		if f.Min != nil {
			lines = append(lines, "sh:minInclusive "+strconv.FormatFloat(*f.Min, 'g', -1, 64))
		}
		if f.Max != nil {
			lines = append(lines, "sh:maxInclusive "+strconv.FormatFloat(*f.Max, 'g', -1, 64))
		}
	}
	var b strings.Builder
	b.WriteString("    sh:property [\n")
	for i, l := range lines {
		b.WriteString("        " + l)
		if i < len(lines)-1 {
			b.WriteString(" ;")
		}
		b.WriteString("\n")
	}
	b.WriteString("    ]")
	return b.String()
}

func gbOntRenderSHACL(m *gbOntModel) string {
	var b strings.Builder
	line := func(format string, args ...any) {
		b.WriteString(fmt.Sprintf(format, args...))
		b.WriteByte('\n')
	}
	line("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .")
	line("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .")
	line("@prefix sh: <http://www.w3.org/ns/shacl#> .")
	line("@prefix ont: <%s> .", m.OntNS)
	line("@prefix wk: <%s> .", gbOntPrefixWk)
	line("")
	line("# WeKnora SHACL shapes derived from template %s (%s)", m.TemplateID, m.Version)
	line("")
	for _, nt := range m.NodeTypes {
		shape := gbOntTerm("ont", m.OntNS, nt.Type+"Shape")
		line("%s a sh:NodeShape ;", shape)
		if len(nt.Fields) == 0 {
			line("    sh:targetClass %s .", gbOntTerm("ont", m.OntNS, nt.Type))
		} else {
			line("    sh:targetClass %s ;", gbOntTerm("ont", m.OntNS, nt.Type))
			for i, f := range nt.Fields {
				line("%s%s", gbOntSHACLPropertyBlock(m, nt.Type, f), gbOntSHACLPunct(i == len(nt.Fields)-1))
			}
		}
		line("")
	}
	for _, et := range m.EdgeTypes {
		shape := gbOntTerm("ont", m.OntNS, et.Type+"__EdgeShape")
		edgeClass := gbOntTerm("ont", m.OntNS, et.Type+"__Edge")
		line("%s a sh:NodeShape ;", shape)
		line("    sh:targetClass %s ;", edgeClass)
		src := []string{"sh:path wk:source", "sh:minCount 1"}
		src = append(src, gbOntSHACLClassConstraint(m, et.SourceTypes)...)
		dst := []string{"sh:path wk:target", "sh:minCount 1"}
		dst = append(dst, gbOntSHACLClassConstraint(m, et.TargetTypes)...)
		line("    sh:property [ %s ] ;", strings.Join(src, " ; "))
		line("    sh:property [ %s ]%s", strings.Join(dst, " ; "), gbOntSHACLPunct(len(et.Fields) == 0))
		for i, f := range et.Fields {
			line("%s%s", gbOntSHACLPropertyBlock(m, et.Type, f), gbOntSHACLPunct(i == len(et.Fields)-1))
		}
		line("")
	}
	if len(m.UniqueNotes) > 0 {
		line("# Template uniqueness constraints (enforced by the graph-builder validation gate):")
		for _, n := range m.UniqueNotes {
			line("#   unique(%s)", n)
		}
		line("")
	}
	return b.String()
}

func gbOntSHACLPunct(last bool) string {
	if last {
		return " ."
	}
	return " ;"
}
