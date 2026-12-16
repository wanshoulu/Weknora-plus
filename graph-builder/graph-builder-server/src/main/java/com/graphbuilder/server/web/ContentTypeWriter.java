package com.graphbuilder.server.web;

import jakarta.servlet.ServletResponse;
import jakarta.servlet.ServletResponseWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 把 {@code Content-Type} 的<b>字面量</b>原样送上 wire 的那一层（批次 V8e）。
 *
 * <p><b>为什么不能直接 {@code response.setHeader("Content-Type", …)}</b>：Tomcat 对这个头有
 * <b>特例</b>——它不当普通头存，而是先<b>解析</b>成 {@code contentInfo}（媒体类型 + charset 两段），
 * 提交响应时再<b>重新序列化</b>写回头表。于是 Node 侧 {@code res.writeHead} 逐字上 wire 的
 * {@code text/csv; charset=utf-8}，在 Java 侧变成 {@code text/csv;charset=utf-8}：
 * <b>分号后那个空格被吃掉了</b>。探针实测（tomcat-embed-core 10.1.31）四条标准 API
 * <b>全部</b>归一化：{@code setContentType} / {@code setHeader} / {@code addHeader} /
 * 小写 {@code content-type} ⇒ {@code getContentType()} 一律是 {@code text/csv;charset=utf-8}，
 * 而且此刻 {@code MimeHeaders} 里<b>根本没有</b>这个头（提交时才补写）、
 * {@code getHeader("Content-Type")} 返回 {@code null}。输入侧各种变体
 * （{@code charset =utf-8} / {@code charset= utf-8} / {@code CharSet} / 加引号 / 尾空格 /
 * {@code text/csv ;} / 重复 charset）也<b>一个都救不回来</b>；唯一原样保留的情况是 charset 参数
 * <b>不被识别</b>（如 {@code text/csv; x= charset=utf-8}）⇒ <b>纯 Servlet API 表达不出
 * 带空格的字面量</b>。
 *
 * <p><b>修法</b>（三步，实测 wire 逐字 {@code text/csv; charset=utf-8}）：
 * <ol>
 *   <li>先走标准路径 {@code setHeader}：把 charset 一并登记进 {@code contentInfo}，
 *       {@code getCharacterEncoding()} 之类不失真；</li>
 *   <li>{@code setContentType(null)} 把 connector 与 coyote <b>两侧</b>的 {@code contentInfo}
 *       双双清空。⚠ 这一步<b>不能省</b>：{@code Http11Processor.prepareResponse}（字节码偏移
 *       223–243）的规则是「{@code coyote.getContentType() != null} 就
 *       {@code mimeHeaders.setValue("Content-Type").setString(它)}」，而 {@code setValue} 是
 *       <b>覆盖</b> ⇒ 只补写头表、不清 {@code contentInfo}，提交时会被原样盖回
 *       {@code text/csv;charset=utf-8}（探针第 ④ 组实证）；</li>
 *   <li>直接往 {@code coyoteResponse.getMimeHeaders()} 里塞字面量。</li>
 * </ol>
 *
 * <p>⚠ <b>全程反射，一个 {@code org.apache.catalina.*} 都不 import</b>：本模块可以打成 starter
 * 挂进宿主平台，宿主换 Jetty / Undertow、或单测跑 {@code MockHttpServletResponse} 时那些类
 * <b>不存在</b>。任何一步反射失败都<b>静默降级</b>成「保留容器归一化后的值」——
 * 绝不让响应少一个 {@code Content-Type} 头（少一个空格 vs 少一个头，后者才是事故）。
 * 换容器的代价就是 wire 退回 {@code text/csv;charset=utf-8}，排查见 {@code V9-host-runbook.md} §10。
 *
 * <p><b>短路</b>：字面量与容器归一化结果相同时（{@code application/json;charset=utf-8}、
 * 以及全部 Mock 场景）第一步之后就返回，<b>零行为变化</b>。
 *
 * <p><b>头的相对次序不变</b>：现状下 {@code Content-Type} 也是 {@code prepareResponse} 在
 * <b>最后</b>追加的，这里只是提前塞进头表 ⇒ 仍是「业务头在前、{@code Content-Type} 在后」；
 * {@code Content-Length} 与其它头一概不碰。
 *
 * <p>⚠ <b>升级 Tomcat 若改了 {@code ResponseFacade#response} 字段名或
 * {@code getCoyoteResponse()} 签名</b>：反射失败 ⇒ 静默降级 ⇒
 * {@code ContentTypeWriterTest} 里那颗「真 connector Response」的用例会<b>红</b>，那就是钉子。
 */
public final class ContentTypeWriter {

    private static final String HEADER = "Content-Type";
    private static final String FACADE_FIELD = "response";
    private static final String COYOTE_ACCESSOR = "getCoyoteResponse";
    private static final String MIME_HEADERS_ACCESSOR = "getMimeHeaders";

    private ContentTypeWriter() {
    }

    /**
     * 把 {@code literal} 写成这个响应的 {@code Content-Type}，并保证<b>上 wire 的就是它本身</b>
     * （容器不认这个字面量时退回容器归一化的值，绝不丢头）。
     */
    public static void write(HttpServletResponse response, String literal) {
        response.setHeader(HEADER, literal);
        if (literal.equals(response.getContentType())) {
            return;
        }
        Object mimeHeaders = mimeHeadersOf(response);
        if (mimeHeaders == null) {
            return;
        }
        response.setContentType(null);
        try {
            Object bytes = invoke(mimeHeaders, "setValue", new Class<?>[] { String.class }, HEADER);
            invoke(bytes, "setString", new Class<?>[] { String.class }, literal);
        } catch (ReflectiveOperationException | RuntimeException broken) {
            response.setHeader(HEADER, literal);
        }
    }

    /** {@code coyoteResponse.getMimeHeaders()}；拿不到（非 Tomcat / 字段改名）就是 {@code null}。 */
    private static Object mimeHeadersOf(HttpServletResponse response) {
        Object coyote = coyoteResponseOf(unwrap(response));
        return coyote == null ? null : invokeQuietly(coyote, MIME_HEADERS_ACCESSOR);
    }

    /** 剥掉 Spring / 容器套的那层 {@link ServletResponseWrapper} 皮，找到真身。 */
    private static ServletResponse unwrap(ServletResponse response) {
        ServletResponse current = response;
        while (current instanceof ServletResponseWrapper wrapper) {
            ServletResponse inner = wrapper.getResponse();
            if (inner == null || inner == current) {
                return current;
            }
            current = inner;
        }
        return current;
    }

    /**
     * {@code org.apache.catalina.connector.Response#getCoyoteResponse()}。真身是
     * {@code ResponseFacade} 时得先反射它那个 {@code protected} 的同名实例字段拿到 connector
     * {@code Response}（门面本身没有这个访问器）。
     */
    private static Object coyoteResponseOf(ServletResponse response) {
        Object direct = invokeQuietly(response, COYOTE_ACCESSOR);
        if (direct != null) {
            return direct;
        }
        Object connectorResponse = fieldQuietly(response, FACADE_FIELD);
        return connectorResponse == null ? null : invokeQuietly(connectorResponse, COYOTE_ACCESSOR);
    }

    private static Object invokeQuietly(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException absent) {
            return null;
        }
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... arguments)
            throws ReflectiveOperationException {
        Method method = target.getClass().getMethod(name, types);
        method.setAccessible(true);
        return method.invoke(target, arguments);
    }

    /** 沿继承链找第一个非 null 的同名字段（{@code ResponseFacade#response} 是 {@code protected}）。 */
    private static Object fieldQuietly(Object target, String name) {
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                Object value = field.get(target);
                if (value != null) {
                    return value;
                }
            } catch (ReflectiveOperationException | RuntimeException absent) {
                // 这一层没有就换上一层继续找
            }
        }
        return null;
    }
}
