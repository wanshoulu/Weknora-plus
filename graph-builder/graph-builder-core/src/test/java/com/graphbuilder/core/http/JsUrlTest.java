package com.graphbuilder.core.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JsUrl}：{@code new URL()} 的等价物。
 *
 * <p>来历：原来内嵌在 {@code core/llm/offline/OfflineModelConfig} 里，随离线信封模块删除。
 * 留下来是因为公网<b>自定义网关</b>那条路由（{@code LLM_ENDPOINT} →
 * {@code LlmRoutes.customGatewayRoute}）也依赖同一套归一化口径：origin 里不写默认端口、
 * 未写端口时补协议默认值、裸域名 pathname 恒 "/"。这些细节决定最终请求 URL，
 * 所以单独钉住，而不是靠路由测试间接覆盖。断言逐条对齐迁移前的实现（含 IPv6 那个
 * 不加方括号的 origin 写法——它是原实现的行为，照抄不改）。
 */
class JsUrlTest {

    @Test
    @DisplayName("https 未写端口：port 补 443，origin 不写默认端口，主机名小写")
    void implicitDefaultPort() {
        JsUrl url = JsUrl.parse("https://Gateway.Example.INTERNAL/v1");
        assertThat(url).isNotNull();
        assertThat(url.protocol()).isEqualTo("https:");
        assertThat(url.hostname()).isEqualTo("gateway.example.internal");
        assertThat(url.port()).isEqualTo(443);
        assertThat(url.pathname()).isEqualTo("/v1");
        assertThat(url.origin()).isEqualTo("https://gateway.example.internal");
    }

    @Test
    @DisplayName("显式写了协议默认端口：origin 仍然省略（与 JS 的 url.origin 一致）")
    void explicitDefaultPortIsStillOmitted() {
        assertThat(JsUrl.parse("https://gw.example:443/v1").origin()).isEqualTo("https://gw.example");
        assertThat(JsUrl.parse("http://gw.example:80/v1").origin()).isEqualTo("http://gw.example");
    }

    @Test
    @DisplayName("非默认端口保留，pathname 缺省为 /")
    void nonDefaultPortAndRootPath() {
        JsUrl url = JsUrl.parse("https://gw.example:8443");
        assertThat(url.port()).isEqualTo(8443);
        assertThat(url.pathname()).isEqualTo("/");
        assertThat(url.origin()).isEqualTo("https://gw.example:8443");
    }

    @Test
    @DisplayName("http 协议默认端口是 80")
    void httpScheme() {
        JsUrl url = JsUrl.parse("http://gw.example/internal/v1");
        assertThat(url.protocol()).isEqualTo("http:");
        assertThat(url.port()).isEqualTo(80);
        assertThat(url.origin()).isEqualTo("http://gw.example");
        assertThat(url.pathname()).isEqualTo("/internal/v1");
    }

    @Test
    @DisplayName("IPv6 字面量去掉方括号；首尾空白 trim")
    void ipv6AndTrim() {
        assertThat(JsUrl.parse("  https://[::1]:9443/v1  ").hostname()).isEqualTo("::1");
        assertThat(JsUrl.parse("https://[::1]:9443/v1").port()).isEqualTo(9443);
        assertThat(JsUrl.parse("https://[::1]:9443/v1").pathname()).isEqualTo("/v1");
    }

    @Test
    @DisplayName("解析失败一律返回 null（null / 全空白 / 无协议 / 无主机 / 含空格）")
    void invalidInputReturnsNull() {
        assertThat(JsUrl.parse(null)).isNull();
        assertThat(JsUrl.parse("   ")).isNull();
        assertThat(JsUrl.parse("not a url")).isNull();
        assertThat(JsUrl.parse("/v1/chat/completions")).isNull();
        assertThat(JsUrl.parse("https://")).isNull();
    }
}
