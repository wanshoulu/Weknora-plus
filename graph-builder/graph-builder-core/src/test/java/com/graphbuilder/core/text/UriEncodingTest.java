package com.graphbuilder.core.text;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code encodeURIComponent} 等价实现的对拍。
 *
 * <p>期望值全部取自 Node 的 {@code encodeURIComponent}（不是 {@code URLEncoder.encode}）：
 * 源表导出把中文文件名与作用域标签放进响应头，前端按 JS 那套规则解码，
 * 空格编成 {@code +} 或 {@code ~} 编成 {@code %7E} 都会让下载文件名对不上。
 */
@DisplayName("URI 组件编码：与 JS encodeURIComponent 逐字符一致")
class UriEncodingTest {

    @Test
    @DisplayName("非保留字符原样：字母数字与 - _ . ! ~ * ' ( )")
    void unreserved() {
        assertThat(UriEncoding.encodeComponent("azAZ09-_.!~*'()")).isEqualTo("azAZ09-_.!~*'()");
        assertThat(UriEncoding.encodeComponent("")).isEmpty();
        assertThat(UriEncoding.encodeComponent(null)).isEmpty();
    }

    @Test
    @DisplayName("保留字符与空格百分号编码，空格不是加号")
    void reserved() {
        assertThat(UriEncoding.encodeComponent(" ")).isEqualTo("%20");
        assertThat(UriEncoding.encodeComponent("a b")).isEqualTo("a%20b");
        assertThat(UriEncoding.encodeComponent("a+b")).isEqualTo("a%2Bb");
        assertThat(UriEncoding.encodeComponent(":/?#[]@&=;$,")).isEqualTo(
                "%3A%2F%3F%23%5B%5D%40%26%3D%3B%24%2C");
    }

    @Test
    @DisplayName("非 ASCII 按 UTF-8 逐字节编码，十六进制大写")
    void multibyte() {
        assertThat(UriEncoding.encodeComponent("导出名.xlsx")).isEqualTo("%E5%AF%BC%E5%87%BA%E5%90%8D.xlsx");
        assertThat(UriEncoding.encodeComponent("显式模型")).isEqualTo("%E6%98%BE%E5%BC%8F%E6%A8%A1%E5%9E%8B");
        // 摘要头：冒号要编码，sha256 前缀与十六进制本身不动
        assertThat(UriEncoding.encodeComponent("sha256:abc123")).isEqualTo("sha256%3Aabc123");
        assertThat(UriEncoding.encodeComponent("graph-backfill")).isEqualTo("graph-backfill");
        // 补充平面字符按 4 字节 UTF-8 编码
        assertThat(UriEncoding.encodeComponent("\uD83D\uDCB0")).isEqualTo("%F0%9F%92%B0");
    }
}
