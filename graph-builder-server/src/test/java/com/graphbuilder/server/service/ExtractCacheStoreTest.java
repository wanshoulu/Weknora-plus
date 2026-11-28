package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.service.ExtractRoutes.Harness;
import com.graphbuilder.server.store.DataPaths;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * C 段：抽取断点缓存 {@code extract-cache/<sha1>.json}（36 步<b>有序脚本</b>）。
 *
 * <p>这 36 步是一条链：后一步依赖前一步留在盘上的东西（{@code upsertSecondDoc} 要读
 * {@code upsertFirstDoc} 写下的那份 checkpoint），所以整个 C 段在<b>一个 {@code @TempDir}、
 * 一个测试方法</b>里按 golden 的 {@code cacheSteps} 顺序跑完，末尾再对拍一次顺序本身。
 *
 * <p>Java 侧不重写任何夹具：每一步「往盘上摆什么、调哪个函数、参数是什么」全部来自 golden 的
 * {@code prepare} + {@code script} 两个字段，由 {@link ExtractRoutes#prepareCacheDir} 与
 * {@link ExtractRoutes#runCacheOp} 解释执行。每步比四件事：
 * <ul>
 *   <li>{@code before} / {@code after}：目录存在性 + 排序后的文件名 + 每个文件擦除后的内容与两个计数；</li>
 *   <li>{@code result}：目标函数的返回值（{@code JSON.stringify} 后的紧凑串，
 *       {@code updatedAt} 已擦成 {@code <iso>}）；</li>
 *   <li>{@code updatedAtSeen} / {@code updatedAtIso}：出现次数与「真的长成 ISO 毫秒」的次数分别对拍
 *       ——只擦不数的话，把时间戳写成 {@code Instant.toString()}（6/9 位小数）也会是绿的。</li>
 * </ul>
 *
 * <p>末尾 9 步是<b>反向验证补出来的</b>：文件名带换行（JS 的 {@code /\.json$/} 不认「末尾换行之前」，
 * Java 的 {@code $} 认）、prune 的 TTL 恰好相等与超一毫秒（mtime 与 now 都钉成绝对值才踩得到）、
 * {@code entry} 里缺 {@code entities} / 缺 {@code total}（{@code JSON.stringify} 把值为
 * undefined 的键整个丢掉——与批次 3C-2 两处 {@code putUnlessUndefined} 的教训一模一样）、
 * 大写扩展名 {@code upper.JSON}（{@code /\.json$/} 大小写敏感，超期也<b>不</b>删）、
 * 以及 {@code docId} 缺失 / 是对象时的 {@code String()} 口径
 * （{@code "undefined"} / {@code "[object Object]"}，不是空串）。
 *
 * <p>必须钉住的语义（详见 {@link ExtractCacheStore} 类注释）：{@code read} 的三重守卫一律回
 * {@code null} 而不抛；{@code upsert} 遇到没有 {@code docs} 的旧文件<b>整份丢弃</b>、
 * 遇到有 {@code docs} 的旧文件则<b>自定义键与既有键位全保</b>（{@code total} 覆盖保位、
 * {@code updatedAt} 缺失时追加在末尾）；{@code prune} 的 {@code /\.json$/} 大小写敏感、
 * 7 天 TTL 两侧、单文件失败不影响其余。
 */
@DisplayName("抽取断点缓存：read/upsert/prune 的 36 步有序脚本")
class ExtractCacheStoreTest {

    @AfterAll
    static void guard() {
        ExtractRoutes.assertSectionSize("cache");
        ExtractRoutes.assertSectionCovered("cache");
    }

    @TempDir
    static Path workDir;

    @Test
    @DisplayName("36 步逐步对拍：before / result / updatedAt 计数 / after")
    void cacheScriptReplay() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        ExtractCacheStore store = harness.cacheStore();
        List<String> executed = new ArrayList<>();
        for (String name : ExtractRoutes.names("cache")) {
            executed.add(name);
            JsonNode spec = ExtractRoutes.record("cache", name);
            ExtractRoutes.prepareCacheDir(spec.path("prepare"), store);
            assertFileState(spec.path("before"), store, name + ".before");
            if (spec.path("throws").isNull()) {
                assertResult(spec, name, store);
            } else {
                assertThrows(spec, name, store);
            }
            assertFileState(spec.path("after"), store, name + ".after");
            ExtractRoutes.markCovered("cache", name);
        }
        // 顺序本身就是契约：@Order 写乱或漏跑一步，盘上状态就会与 golden 错位
        ExtractRoutes.assertStepOrder("cache", executed);
    }

    private void assertResult(JsonNode spec, String name, ExtractCacheStore store) {
        int[] stamps = new int[2];
        JsonNode value = NullNode.getInstance();
        boolean produced = false;
        for (JsonNode op : Json.read(spec.path("script").asText())) {
            JsonNode out = ExtractRoutes.runCacheOp(op, store);
            if (ExtractRoutes.isCacheCallOp(op)) {
                value = out == null ? NullNode.getInstance() : out;
                produced = true;
            }
        }
        // read 查不到时 Node 返回的是 null（不是 undefined），prune 返回数字，upsert 返回对象
        String result = produced ? Json.write(ExtractRoutes.scrubIso(value, stamps)) : ExtractRoutes.UNDEF;
        assertThat(result).as("cache.%s：返回值（updatedAt 已擦成 <iso>）", name)
                .isEqualTo(spec.path("result").asText());
        assertThat(stamps[0]).as("cache.%s：updatedAtSeen", name)
                .isEqualTo(spec.path("updatedAtSeen").asInt());
        assertThat(stamps[1]).as("cache.%s：updatedAtIso（写错时间戳格式会让这一项对不上）", name)
                .isEqualTo(spec.path("updatedAtIso").asInt());
    }

    /**
     * golden 记了 {@code throws} 的那一步：目标函数（或它前面的准备算子）必须抛。
     *
     * <p>Node 侧记的是 {@code error.name}，Java 侧的异常类型不同（{@code ENOENT} 的
     * {@code Error} vs {@code NoSuchFileException}），但两边都是「未处理异常 → 500
     * {@code ORG_GRAPH_ERROR}」，错误文案不是契约（与台账 #166 同一口径），因此只钉
     * 「抛了 / 返回值是 undefined / 盘上状态与 golden 一致」这三件事。
     */
    private void assertThrows(JsonNode spec, String name, ExtractCacheStore store) {
        assertThat(spec.path("throws").path("message").asText())
                .as("cache.%s：生成器已把内部文案折成哨兵", name).isEqualTo("<internal>");
        assertThatThrownBy(() -> {
            for (JsonNode op : Json.read(spec.path("script").asText())) {
                ExtractRoutes.runCacheOp(op, store);
            }
        }).as("cache.%s：应抛异常", name).isInstanceOf(Exception.class);
        assertThat(spec.path("result").asText()).as("cache.%s：抛异常时结果记 undefined", name)
                .isEqualTo(ExtractRoutes.UNDEF);
    }

    private void assertFileState(JsonNode expected, ExtractCacheStore store, String label) {
        assertThat(Json.write(ExtractRoutes.cacheFileState(store.cacheDir(ExtractRoutes.ASSET))))
                .as("cache.%s：目录存在性 + 文件名 + 每个文件的内容与两个计数", label)
                .isEqualTo(Json.write(expected));
    }

    @Test
    @DisplayName("缓存目录布局与 golden 的 cacheDirRel 一致：<asset>/drafts/extract-cache")
    void cacheDirLayoutMatchesGolden() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        DataPaths paths = harness.paths();
        // golden 的 cacheDirRel 是相对 Node 沙箱的 workDir 算的，而 workDir 是 data/ 的**上一级**
        // （STORAGE_DIR = path.join(__dirname, '..', 'data', 'graphs', 'org')）；
        // Java 的 DataPaths.dataDir() 本身就已经是那个 data/，所以补回这一段前缀再比
        assertThat("data/" + ExtractRoutes.cacheDirRelOf(harness))
                .as("缓存目录布局应与 golden 的 cacheDirRel 一致")
                .isEqualTo(ExtractRoutes.cacheDirRel());
        // Node 是 path.join(path.dirname(a.draftPath), 'extract-cache')：与草稿同层，不是全局临时目录
        assertThat(paths.extractCacheDir(ExtractRoutes.ASSET))
                .isEqualTo(paths.draft(ExtractRoutes.ASSET).getParent().resolve("extract-cache"));
    }

    @Test
    @DisplayName("落盘是 JSON.stringify 的紧凑形态：单行、无末尾换行、无缩进")
    void checkpointFileIsCompactJson() throws IOException {
        Harness harness = ExtractRoutes.harness(workDir);
        ExtractCacheStore store = harness.cacheStore();
        ExtractRoutes.prepareCacheDir(TextNode.valueOf("reset"), store);
        ObjectNode entry = Json.obj();
        entry.put("total", 2);
        entry.put("docId", "compact#chunk1");
        entry.set("entities", Json.arr());
        entry.set("relations", Json.arr());
        store.upsert(ExtractRoutes.ASSET, ExtractRoutes.digest("a"), entry);
        String raw = Files.readString(store.cacheFileOf(ExtractRoutes.ASSET, ExtractRoutes.digest("a")),
                StandardCharsets.UTF_8);
        // golden 的 after.files[].raw 是「重新解析再序列化」的结果，钉不住盘上的字节形态；
        // 而 Node 写的是 JSON.stringify(checkpoint)（紧凑、无末尾换行），两边共用同一个数据目录，
        // 所以这条单独钉：改成 writePretty 必须红
        assertThat(raw).doesNotContain("\n").doesNotContain("  ");
        assertThat(Json.write(Json.parseStrict(raw))).isEqualTo(raw);
    }

    @Test
    @DisplayName("7 天 TTL 与骨架键序取自 Node 常量，改动会红")
    void constantsMatchGolden() {
        assertThat(ExtractCacheStore.TTL_MILLIS).isEqualTo(ExtractRoutes.extractCacheTtlMs());
        assertThat(ExtractCacheStore.TTL_MILLIS).isEqualTo(7L * 24 * 3600 * 1000);
        assertThat(ExtractCacheStore.SKELETON_KEYS)
                .containsExactly("digest", "total", "docs", "gleaned", "updatedAt");
        // 摘要与 core 侧算出来的一致（server 面自足的守卫，不跨模块共用夹具）
        assertThat(ExtractRoutes.digest("a"))
                .isEqualTo(com.graphbuilder.core.extract.ExtractDigests
                        .build(ExtractRoutes.ASSET, "C 段内容", 10, "sent"));
        assertThat(ExtractRoutes.digest("b"))
                .isEqualTo(com.graphbuilder.core.extract.ExtractDigests
                        .build(ExtractRoutes.ASSET, "另一份内容", 10, "sent"));
    }
}
