package com.graphbuilder.core.vectorqa;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.regex.Pattern;

/**
 * 向量质检的 ID 与摘要，对应 Node {@code tools/vector-qa/store.js} 的
 * {@code newId} / {@code validTaskId} / {@code validSubId} / {@code sha256}。
 *
 * <p>两个正则不只是格式校验，而是<b>防路径穿越的唯一防线</b>：{@link VectorQaStore#taskDir}
 * 直接把 ID 拼进数据根目录，放过 {@code ../../} 就等于让调用方读写任意路径。
 * JS 的 {@code \d} 与 Java 的 {@code \d} 都只认 ASCII {@code [0-9]}（JS 即使加 {@code u}
 * 标志也不扩展 {@code \d}），两侧都没有多行标志、锚点都是整串 ⇒ 同宽。
 *
 * <p>⚠ 收尾锚点写 {@code \z} 而不是照抄 Node 的 {@code $}：Java 的 {@code $} 在<b>非</b>
 * {@code MULTILINE} 下仍匹配「串尾换行之前」，JS 无 {@code m} 标志的 {@code $} 只匹配串尾。
 * {@link #validTaskId} 用的是 {@code matches()}（要求吃满整串），两种写法<b>当前等价</b>——
 * 实测 {@code Pattern.compile("^a$").matcher("a\n").matches()} 也是 {@code false}；
 * 但 {@code find()} 就分家了（{@code $} 版返回 {@code true}）。这两个正则是
 * {@link VectorQaStore#taskDir} 防路径穿越的<b>唯一</b>防线，日后谁把它用在
 * {@code find()} / {@code lookingAt()} 上（例如从一段文本里抠 ID），{@code $} 立刻变成
 * {@code "vq-…-89f23f\n"} 也能过的口子，所以这里一律写死 {@code \z}
 * （与台账 #174 同一类「JS/Java 正则语义差」）。
 * golden 的 {@code ids.validTaskIdRejectsTrailingNewline} 等四例钉住 {@code matches()} 口径，
 * {@code VectorQaIdsTest.trailingNewlineIsRejected} 另外钉住 {@code find()} 口径。
 *
 * <p>⚠ {@code runId} <b>没有前缀</b>（{@code newId('')}），却与 {@code ts-} 前缀的测试集 ID
 * 共用 {@link #SUB_ID}，这个不对称是 Node 的既有口径，照抄。
 *
 * <p>{@code newId} 的时间戳与随机字节在 Node 侧不可注入（直接 {@code Date.now()} 与
 * {@code crypto.randomBytes(3)}），因此对拍走「机械抽取源码表达式 + 形状断言」，
 * 与批次 3D-2b 的 {@code concurrencyExpr} 同法（{@code parity/dump-vectorqa.js} A 段）。
 */
public final class VectorQaIds {

    /** 任务 ID：{@code vq-} + 13 位毫秒时间戳 + {@code -} + 6 位小写十六进制。 */
    public static final Pattern TASK_ID = Pattern.compile("^vq-\\d{13}-[0-9a-f]{6}\\z");

    /** 子资源 ID：可选 {@code ts-} 前缀（测试集）+ 13 位时间戳 + {@code -} + 6 位十六进制。 */
    public static final Pattern SUB_ID = Pattern.compile("^(ts-)?\\d{13}-[0-9a-f]{6}\\z");

    /** {@code crypto.randomBytes(3).toString('hex')} 的字节数。 */
    public static final int RANDOM_BYTES = 3;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private VectorQaIds() {
    }

    /** {@code typeof id === 'string' && TASK_ID_RE.test(id)}。 */
    public static boolean validTaskId(String id) {
        return id != null && TASK_ID.matcher(id).matches();
    }

    /** {@code typeof id === 'string' && SUB_ID_RE.test(id)}。 */
    public static boolean validSubId(String id) {
        return id != null && SUB_ID.matcher(id).matches();
    }

    /**
     * 纯函数形式：{@code prefix + nowMillis + '-' + hex(random3)}。
     *
     * <p>对拍用这一支（Node 侧的时钟与随机源都不可注入，只能钉住格式与源码表达式）。
     *
     * @param randomThreeBytes 恰好 3 字节，多退少补都不允许——Node 的 {@code toString('hex')}
     *                         恒产 6 个字符，长度变了 ID 正则就不匹配
     */
    public static String newId(String prefix, long nowMillis, byte[] randomThreeBytes) {
        if (randomThreeBytes == null || randomThreeBytes.length != RANDOM_BYTES) {
            throw new IllegalArgumentException("随机字节必须是 " + RANDOM_BYTES + " 个");
        }
        StringBuilder out = new StringBuilder((prefix == null ? "" : prefix).length() + 24);
        if (prefix != null) {
            out.append(prefix);
        }
        out.append(nowMillis).append('-');
        for (byte value : randomThreeBytes) {
            int unsigned = value & 0xFF;
            out.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0F]);
        }
        return out.toString();
    }

    /** 生产用：等价于 Node 的 {@code newId(prefix)}。 */
    public static String newId(String prefix) {
        byte[] bytes = new byte[RANDOM_BYTES];
        RANDOM.nextBytes(bytes);
        return newId(prefix, System.currentTimeMillis(), bytes);
    }

    /** {@code crypto.createHash('sha256').update(buffer).digest('hex')}：小写十六进制。 */
    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(data == null ? new byte[0] : data);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                int unsigned = value & 0xFF;
                out.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0F]);
            }
            return out.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JDK 必须支持 SHA-256", error);
        }
    }

    /** 文本的 sha256（UTF-8 编码后），给对拍语料与断点段的哈希用。 */
    public static String sha256Hex(String text) {
        return sha256Hex(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
    }
}
