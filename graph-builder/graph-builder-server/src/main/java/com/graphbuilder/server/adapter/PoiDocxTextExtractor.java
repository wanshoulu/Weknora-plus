package com.graphbuilder.server.adapter;

import com.graphbuilder.server.spi.DocumentTextExtractor;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * docx 的默认解码适配器：复刻 {@code mammoth.extractRawText} 的<b>全部</b>取值规则。
 *
 * <p>对应 {@code routes/org-graph.js:666-669}：{@code mammoth.extractRawText({buffer}).value}，
 * {@code format='docx'}，{@code sheets=null}；{@code result.messages}（未识别元素、未定义样式等
 * warning）路由完全忽略，Java 侧同样不产出。
 *
 * <p>mammoth 的 raw text 规则只有三行（{@code lib/raw-text.js}）：
 * <pre>
 *   text 元素   → element.value
 *   tab 元素    → "\t"
 *   其它元素    → children.map(...).join("") + (type === "paragraph" ? "\n\n" : "")
 * </pre>
 * 于是**只有段落贡献分隔符**：document / table / row / cell / hyperlink / run 一律直接拼接，
 * 表格的每个单元格各成一段，{@code <w:br/>}（换行/分页/分栏）出<b>空串</b>而不是换行，
 * 空 {@code <w:p/>} 也照样出 {@code "\n\n"}（因此会出现连续四个换行）。
 *
 * <h2>为什么直接遍历 {@code word/document.xml} 而不用 POI 的 XWPF</h2>
 * mammoth 的取值口径挂在它自己的 WordML 元素表上（{@code lib/docx/body-reader.js}），
 * 与 POI {@code XWPFDocument} 的段落模型并不是一一对应：超链接里的 run、内容控件、
 * {@code mc:Fallback} 分支、VML 文本框在 XWPF 里各有不同的访问方式，逐个补齐反而更容易漏。
 * 直接按 mammoth 的元素表遍历 DOM，规则可以逐条对齐、逐条测。
 *
 * <p>DOM 刻意用 {@code namespaceAware(false)}：mammoth 匹配的是<b>带前缀的字面名</b>
 * （{@code "w:t"}、{@code "mc:Fallback"}），换成命名空间感知解析反而会在「文档用了别的
 * 前缀」时与 mammoth 分叉。
 *
 * <h2>两条容易漏的 mammoth 语义</h2>
 * <ul>
 *   <li><b>段落标记被删除</b>（{@code w:p/w:pPr/w:rPr/w:del}）：该段不产出任何东西，
 *       但它的<b>孩子会被并入下一个正常段落</b>（拼在它前面，且没有自己的 {@code "\n\n"}）。
 *       累积是阅读器级别的，跨表格跨层级都算；如果它一直到文档结束都没等到下一个段落，内容就丢了。</li>
 *   <li><b>VML 文本框</b>（{@code w:pict}）的结果走 {@code toExtra()} 而不是就地内联：
 *       冒泡到<b>外层段落</b>，在外层段落自己的内容之后、{@code "\n\n"} 之后作为兄弟节点补上。
 *       所以「文本框 + 外层文字」同处一段时，出来是外层文字在前、文本框段落在后。</li>
 * </ul>
 *
 * <h2>已知简化</h2>
 * <ul>
 *   <li>{@code w:sym}（Symbol/Wingdings 字形）不产出字符：mammoth 靠 {@code dingbat-to-unicode}
 *       的整张字体映射表，为一个装饰性字形移植整表不划算。mammoth 对映射不到的字符同样只出一条
 *       warning 然后丢弃。</li>
 *   <li>{@code w:sdt} 带 {@code wordml:checkbox} 时，mammoth 会把内容里第一个非空文本替换成
 *       checkbox 元素（raw text 下即抹掉）。这里不特判。</li>
 *   <li>脚注 / 尾注 / 批注正文不展开：raw text 模式下 mammoth 也只产出引用元素（渲染为空串）。</li>
 * </ul>
 */
public final class PoiDocxTextExtractor implements DocumentTextExtractor {

    /** mammoth 的 {@code readChildElements}：透传容器，孩子就地拼接、不加分隔符。 */
    private static final Set<String> PASS_THROUGH = Set.of(
            "w:body", "w:r", "w:hyperlink", "w:tbl", "w:tr", "w:tc",
            "w:ins", "w:object", "w:smartTag", "w:drawing",
            "v:roundrect", "v:shape", "v:textbox", "w:txbxContent", "v:group", "v:rect");

    private static final String FORMAT = "docx";

    @Override
    public boolean supports(String extension) {
        return FORMAT.equals(extension);
    }

    @Override
    public Extracted extract(byte[] content, String extension) {
        byte[] documentPart = readDocumentPart(content);
        if (documentPart == null) {
            throw new IllegalStateException("找不到 word/document.xml，确认这是 docx 文件");
        }
        Element body = firstChild(parse(documentPart).getDocumentElement(), "w:body");
        if (body == null) {
            // 与 mammoth 同措辞：路由把它渲染成 500 ORG_GRAPH_ERROR，message 两侧本就不逐字对齐
            throw new IllegalStateException("Could not find the body element: are you sure this is a docx file?");
        }
        // Document 元素的 raw text 就是它孩子的拼接；body 层没被段落吸收掉的 extra 直接丢弃
        return Extracted.text(new Walker().walkChildren(body).inline(), FORMAT);
    }

    /** {@code xmlElementReaders} 里没有处理器的元素只出一条 warning，内容与子树都不产出。 */
    private static Piece ignored() {
        return Piece.of("");
    }

    // ══════════════════════════ WordML 遍历 ══════════════════════════

    /**
     * 一段孩子的转换结果。
     *
     * @param inline 正常位置的内容
     * @param extra  {@code toExtra()} 冒泡上来的内容，由最近的祖先段落吸收（见类注释）
     */
    private record Piece(String inline, String extra) {

        static Piece of(String inline) {
            return new Piece(inline, "");
        }

        Piece append(Piece other) {
            return new Piece(inline + other.inline(), extra + other.extra());
        }
    }

    private static final class Walker {

        /** mammoth 的 {@code deletedParagraphContents}：阅读器级累积，遇到下一个正常段落才清空。 */
        private final List<Element> deletedParagraphContents = new ArrayList<>();

        Piece walkChildren(Element parent) {
            Piece piece = Piece.of("");
            if (parent == null) {
                return piece;
            }
            for (Element child : childElements(parent)) {
                piece = piece.append(walk(child));
            }
            return piece;
        }

        private Piece walkList(List<Element> elements) {
            Piece piece = Piece.of("");
            for (Element element : elements) {
                piece = piece.append(walk(element));
            }
            return piece;
        }

        private Piece walk(Element element) {
            String name = element.getNodeName();
            switch (name) {
                case "w:t":
                    return Piece.of(element.getTextContent());
                case "w:tab":
                    return Piece.of("\t");
                case "w:noBreakHyphen":
                    return Piece.of("\u2011");
                case "w:softHyphen":
                    return Piece.of("\u00AD");
                case "w:p":
                    return paragraph(element);
                case "w:pict":
                    // readChildElements(element).toExtra()：extra 在前、value 在后
                    Piece contents = walkChildren(element);
                    return new Piece("", contents.extra() + contents.inline());
                // firstOrEmpty：孩子缺失时等价于一个空元素，不产出任何内容
                case "w:sdt":
                    return walkChildren(firstChild(element, "w:sdtContent"));
                case "mc:AlternateContent":
                    return walkChildren(firstChild(element, "mc:Fallback"));
                default:
                    return PASS_THROUGH.contains(name) ? walkChildren(element) : ignored();
            }
        }

        /** {@code w:p}：段落标记被删除时并入下一段，否则孩子 + extra + {@code "\n\n"}。 */
        private Piece paragraph(Element element) {
            Element properties = firstChild(element, "w:pPr");
            Element runProperties = properties == null ? null : firstChild(properties, "w:rPr");
            List<Element> children = childElements(element);
            if (runProperties != null && firstChild(runProperties, "w:del") != null) {
                deletedParagraphContents.addAll(children);
                return Piece.of("");
            }
            List<Element> merged = new ArrayList<>(deletedParagraphContents);
            merged.addAll(children);
            deletedParagraphContents.clear();
            Piece piece = walkList(merged);
            // insertExtra()：段落自己的内容在前，冒泡上来的 extra 作为兄弟节点补在后面
            return Piece.of(piece.inline() + "\n\n" + piece.extra());
        }

    }

    private static Element firstChild(Element parent, String name) {
        if (parent == null) {
            return null;
        }
        NodeList children = parent.getChildNodes();
        for (int index = 0; index < children.getLength(); index += 1) {
            Node child = children.item(index);
            if (child.getNodeType() == Node.ELEMENT_NODE && name.equals(child.getNodeName())) {
                return (Element) child;
            }
        }
        return null;
    }

    private static List<Element> childElements(Element parent) {
        List<Element> elements = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int index = 0; index < children.getLength(); index += 1) {
            Node child = children.item(index);
            if (child.getNodeType() == Node.ELEMENT_NODE) {
                elements.add((Element) child);
            }
        }
        return elements;
    }

    // ══════════════════════════ OPC 包读取 ══════════════════════════

    /**
     * 找主文档部件，对应 mammoth 的 {@code findPartPaths}：
     * 先看包级关系（{@code _rels/.rels} 里 Type 为 {@code officeDocument} 的那条），
     * 再看 {@code [Content_Types].xml} 的 Override，最后退回 {@code word/document.xml}。
     */
    private static byte[] readDocumentPart(byte[] content) {
        Map<String, byte[]> entries = unzip(content);
        byte[] documentPart = entries.get(resolvePackageRelationship(entries.get("_rels/.rels")));
        if (documentPart == null) {
            documentPart = entries.get(resolveContentTypeOverride(entries.get("[Content_Types].xml")));
        }
        return documentPart == null ? entries.get("word/document.xml") : documentPart;
    }

    private static String resolvePackageRelationship(byte[] relationships) {
        Element root = relationships == null ? null : parse(relationships).getDocumentElement();
        if (root == null) {
            return null;
        }
        for (Element relationship : childElements(root)) {
            if (!"Relationship".equals(relationship.getNodeName())) {
                continue;
            }
            String type = relationship.getAttribute("Type");
            if (type != null && type.endsWith("/officeDocument")) {
                return normalize(relationship.getAttribute("Target"));
            }
        }
        return null;
    }

    private static String resolveContentTypeOverride(byte[] contentTypes) {
        Element root = contentTypes == null ? null : parse(contentTypes).getDocumentElement();
        if (root == null) {
            return null;
        }
        for (Element override : childElements(root)) {
            if (!"Override".equals(override.getNodeName())) {
                continue;
            }
            if ("application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
                    .equals(override.getAttribute("ContentType"))) {
                return normalize(override.getAttribute("PartName"));
            }
        }
        return null;
    }

    /** 关系目标可能是 {@code /word/document.xml}（绝对部件名）或 {@code word/document.xml}。 */
    private static String normalize(String target) {
        if (target == null || target.isEmpty()) {
            return null;
        }
        return target.startsWith("/") ? target.substring(1) : target;
    }

    private static Map<String, byte[]> unzip(byte[] content) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry entry;
            byte[] chunk = new byte[8192];
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                ByteArrayOutputStream sink = new ByteArrayOutputStream();
                int read;
                while ((read = zip.read(chunk)) != -1) {
                    sink.write(chunk, 0, read);
                }
                entries.put(entry.getName(), sink.toByteArray());
            }
        } catch (IOException error) {
            throw new UncheckedIOException("docx 不是合法的 ZIP 容器", error);
        }
        return entries;
    }

    private static Document parse(byte[] content) {
        try (InputStream stream = new ByteArrayInputStream(content)) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 读的是外部上传的字节：关掉一切外部实体解析
            factory.setNamespaceAware(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            factory.setXIncludeAware(false);
            return factory.newDocumentBuilder().parse(stream);
        } catch (Exception error) {
            throw new IllegalStateException("docx 部件解析失败", error);
        }
    }
}
