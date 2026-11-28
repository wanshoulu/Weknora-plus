package com.graphbuilder.core.http;

import java.net.URI;
import java.util.Locale;

/**
 * {@code new URL()} 的等价物，只覆盖 http/https/ftp 这三种会出现的形态。
 *
 * <p>与 WHATWG URL 的差异（都不影响本工程的输入域）：不做 punycode 转换、
 * 不接受 {@code javascript:} 这类非特殊协议、不解析 userinfo 里的凭据。
 * 解析失败一律返回 null，由调用方给出 Node 同款的 {@code Invalid URL} 文案。
 *
 * <p>来源：原 {@code core/llm/offline/OfflineModelConfig.JsUrl}。离线信封代码删除时把它
 * 留下来，因为公网自定义网关（{@code LLM_ENDPOINT} → {@code LlmRoutes.customGatewayRoute}）
 * 也依赖同一套归一化口径——端点写 {@code /v1} 或 {@code /v1///} 都必须得到同一个 path，
 * 否则路由表的键序对拍与真实请求地址会一起漂移。
 *
 * @param port 显式端口；URL 未写端口或写了协议默认端口时为协议默认值（http 80 / https 443）
 */
public record JsUrl(String protocol, String hostname, int port, String pathname, String origin) {

    public static JsUrl parse(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        URI uri;
        try {
            uri = new URI(text);
        } catch (java.net.URISyntaxException | RuntimeException failure) {
            return null;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || host.isEmpty()) {
            return null;
        }
        String protocol = scheme.toLowerCase(Locale.ROOT) + ":";
        String hostname = host.toLowerCase(Locale.ROOT);
        if (hostname.startsWith("[") && hostname.endsWith("]")) {
            hostname = hostname.substring(1, hostname.length() - 1);
        }
        int explicit = uri.getPort();
        int resolved = explicit > 0 ? explicit : ("https:".equals(protocol) ? 443 : 80);
        String path = uri.getRawPath();
        String pathname = path == null || path.isEmpty() ? "/" : path;
        boolean defaultPort = ("https:".equals(protocol) && resolved == 443)
                || ("http:".equals(protocol) && resolved == 80)
                || ("ftp:".equals(protocol) && resolved == 21);
        String origin = protocol + "//" + hostname + (explicit > 0 && !defaultPort ? ":" + resolved : "");
        return new JsUrl(protocol, hostname, resolved, pathname, origin);
    }
}
