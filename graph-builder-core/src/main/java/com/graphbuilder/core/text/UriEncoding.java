package com.graphbuilder.core.text;

import java.nio.charset.StandardCharsets;

/**
 * JS {@code encodeURIComponent} 的等价实现。
 *
 * <p>不能用 {@link java.net.URLEncoder}：它编码的是 {@code application/x-www-form-urlencoded}，
 * 空格变 {@code +}、{@code ~} 变 {@code %7E}、{@code *} 不编码，三处都与 JS 不同。
 * 而 {@code POST /source-model/export} 的 {@code Content-Disposition} 与 {@code X-Source-*}
 * 响应头就是拿 {@code encodeURIComponent} 拼的，前端按同一套规则解码，差一个字符就取不到文件名。
 *
 * <p>JS 保留的字符集是 {@code A-Za-z0-9} 加 {@code - _ . ! ~ * ' ( )}，其余按 UTF-8 逐字节百分号编码。
 *
 * <p><b>为什么在 core 而不在 server</b>：批次 2C-2b 起 {@code core/backend/HugeGraphClient}
 * 要用它拼 REST 路径（{@code /schema/vertexlabels/${encodeURIComponent(name)}?action=append}），
 * 而 core 不能反向依赖 server。原先它在 {@code server/web} 下，只被
 * {@code /source-model/export} 的响应头用到，下移后 server 侧改成本包的 import，行为不变。
 */
public final class UriEncoding {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private UriEncoding() {
    }

    public static String encodeComponent(String value) {
        if (value == null) {
            return "";
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(bytes.length + 16);
        for (byte raw : bytes) {
            int character = raw & 0xFF;
            if (unreserved(character)) {
                out.append((char) character);
            } else {
                out.append('%').append(HEX[character >>> 4]).append(HEX[character & 0x0F]);
            }
        }
        return out.toString();
    }

    private static boolean unreserved(int character) {
        return (character >= 'A' && character <= 'Z')
                || (character >= 'a' && character <= 'z')
                || (character >= '0' && character <= '9')
                || character == '-' || character == '_' || character == '.'
                || character == '!' || character == '~' || character == '*'
                || character == '\'' || character == '(' || character == ')';
    }
}
