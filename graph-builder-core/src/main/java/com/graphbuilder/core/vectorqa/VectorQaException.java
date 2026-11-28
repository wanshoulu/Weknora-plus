package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * vector-qa 域的**唯一**业务异常。移植自 {@code tools/vector-qa/embed.js} 的
 * {@code class VectorQaError extends Error}（批次 V5）。
 *
 * <p>Node 侧的 {@code VectorQaError} 只在 {@code embed.js} 里定义，但被整个域复用：
 * {@code routes/vector-qa.js:70} 的兜底把「有 {@code code} 的异常」翻成
 * {@code {code, message}} 的响应体、按 {@code statusCode} 定 HTTP 状态码，其余异常一律
 * {@code VECTOR_QA_INTERNAL_ERROR} + 500。所以这三个字段就是**对外契约**，不是内部实现细节：
 * <ul>
 *   <li>{@link #code()} —— 前端按它分支（{@code VECTOR_QA_CANCELLED} 要显示「已取消」、
 *       {@code VECTOR_QA_CACHE_INCONSISTENT} 要显示抽检详情），改一个字母就是破坏契约；</li>
 *   <li>{@link #statusCode()} —— 默认 <b>400</b>（JS 的默认参数），取消是 <b>409</b>、
 *       服务端问题（取回失败 / 抽检不一致）是 <b>500</b>；</li>
 *   <li>{@link #consistency()} —— 只有抽检不一致那一条会挂，路由把它塞进 500 响应的
 *       {@code data}，前端据此告诉用户「哪条文本余弦多少」。</li>
 * </ul>
 *
 * <p><b>与 JS 的两处形状差异（都是刻意的）</b>：
 * <ol>
 *   <li>JS 的 {@code error.name} 恒是 {@code 'Error'}（子类没设 {@code name}），
 *       {@code String(err)} 因此是 {@code "Error: <message>"}。Java 侧不伪造这个名字，
 *       对拍时由测试夹具把 {@code name} / {@code string} 两个字段按 JS 口径现算；</li>
 *   <li>{@code Object.keys(err)} 在 JS 里只给 <b>own-enumerable</b> 的键——{@code message}
 *       与 {@code stack} 在 {@code Error} 上是不可枚举的，所以键集恒为
 *       {@code [code, statusCode]}（挂了抽检详情时多一个 {@code consistency}）。
 *       {@link #ownKeys()} 就是这份键集，供对拍钉住「Java 没多挂字段」。</li>
 * </ol>
 *
 * <p>JS 的默认参数只对 {@code undefined} 生效（{@code new VectorQaError('C','m',0)} 的
 * {@code statusCode} 就是 {@code 0}），Java 用**两个构造器**表达同一件事。
 */
public final class VectorQaException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** {@code embeddingStatus().enabled} 为假。 */
    public static final String CODE_EMBEDDING_DISABLED = "VECTOR_QA_EMBEDDING_DISABLED";

    /** 宿主配置的向量模型未启用时的文案（{@code embed.js} 里写了两遍，不共用常量）。 */
    public static final String MSG_EMBEDDING_DISABLED =
            "graph-builder 的 embedding 未启用，请按 graph-builder 的方式配置向量模型 Key";

    /** 用户点了取消。 */
    public static final String CODE_CANCELLED = "VECTOR_QA_CANCELLED";

    /** 取消的文案（恒为这两个字，前端只认 code）。 */
    public static final String MSG_CANCELLED = "已取消";

    /** 某一段有文本没拿回向量。 */
    public static final String CODE_EMBED_FAILED = "VECTOR_QA_EMBED_FAILED";

    /** 向量维度不一致（{@code embedAll} 的行间/与配置、{@code embedQueries} 的两道守卫都用它）。 */
    public static final String CODE_DIM_MISMATCH = "VECTOR_QA_DIM_MISMATCH";

    /** 缓存里的向量与当前模型对不上。 */
    public static final String CODE_CACHE_INCONSISTENT = "VECTOR_QA_CACHE_INCONSISTENT";

    /** JS 默认参数 {@code statusCode = 400}。 */
    public static final int STATUS_DEFAULT = 400;

    /** 取消 ⇒ 409。 */
    public static final int STATUS_CONFLICT = 409;

    /** 服务端问题（取回失败 / 抽检不一致）⇒ 500。 */
    public static final int STATUS_SERVER = 500;

    private final String code;
    private final int statusCode;
    private ObjectNode consistency;

    public VectorQaException(String code, String message) {
        this(code, message, STATUS_DEFAULT);
    }

    public VectorQaException(String code, String message, int statusCode) {
        super(message);
        this.code = code;
        this.statusCode = statusCode;
    }

    public String code() {
        return code;
    }

    public int statusCode() {
        return statusCode;
    }

    /**
     * 抽检详情（{@code {text, ok, similarity, rounded, reason}}），只有
     * {@link #CODE_CACHE_INCONSISTENT} 那一条会挂；其余恒为 {@code null}。
     */
    public ObjectNode consistency() {
        return consistency;
    }

    /** 对应 JS 的 {@code err.consistency = consistency}（抛出前挂上去）。 */
    public VectorQaException withConsistency(ObjectNode value) {
        this.consistency = value;
        return this;
    }

    /**
     * JS 的 {@code Object.keys(err)}：own-enumerable 键集。
     *
     * <p>{@code message} / {@code stack} 不在里面（Error 上是不可枚举的 own property）⇒
     * 「多挂一个字段」这种漂移只有靠这份键集才看得见。
     */
    public java.util.List<String> ownKeys() {
        return consistency == null
                ? java.util.List.of("code", "statusCode")
                : java.util.List.of("code", "statusCode", "consistency");
    }

    /**
     * JS 的 {@code String(err)}（{@code name} 恒 {@code 'Error'}）。
     *
     * <p>⚠ {@code Error.prototype.toString()} 是
     * {@code message ? name + ': ' + message : name}——**空 message 不带冒号**
     * （{@code new VectorQaError('C', '')} 的 {@code String(err)} 是 {@code "Error"}）。
     */
    public String jsString() {
        String message = getMessage();
        return message == null || message.isEmpty() ? jsName() : jsName() + ": " + message;
    }

    /** JS 的 {@code err.name}：子类没设 ⇒ 继承 {@code Error.prototype.name}。 */
    public String jsName() {
        return "Error";
    }
}
