package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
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
import java.util.concurrent.atomic.AtomicInteger;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertThrows;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.rel;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A2 段（{@code paths} 4 例）与 A7 段（{@code atomic} 5 例）：目录布局与原子写。
 *
 * <p><b>路径表是契约</b>：{@code files.*} 的 14 个路径一旦改了名，磁盘上已有的任务就读不回来了
 * （前端也按这些名字下载导出物）。所以这里逐个比<b>相对根目录的 posix 串</b>，
 * 与机器、与临时目录的具体位置都无关。
 *
 * <p>{@code taskDir} 的两条 {@code throws} 是防路径穿越的正面用例：{@code ../escape} 与
 * 「runId 形状」都必须被挡下，文案 {@code 非法任务 ID} 逐字相同（Node 抛 {@code Error}，
 * Java 抛 {@link IllegalArgumentException}）。
 *
 * <p><b>原子写</b>要钉的四件事：
 * <ul>
 *   <li>临时文件名恒为 {@code <file>.tmp}（{@code tmpNameIsFilePlusDotTmp}）——Java 若换成
 *       {@code Files.createTempFile} 的随机名，与 Node 版并存时两边就互相踩不到对方的 tmp，
 *       「同一份数据卷只能由一边写」这条约束会静默失效；</li>
 *   <li>父目录自动创建、写完<b>不留</b> tmp（{@code writeJsonAtomicLeavesNoTmpFile}）；</li>
 *   <li>覆盖写是<b>截断</b>而不是追加（{@code writeFileAtomicOverwritesExisting} /
 *       {@code writeJsonlOverwritesLongerFile}）——质检重跑时明细文件必须整份换掉；</li>
 *   <li>rename 失败时 tmp <b>留在原地</b>（{@code writeJsonAtomicOntoDirectoryThrows}）：
 *       Node 与 Java 都是「先写 tmp 再 rename、失败不回滚」，残留的 {@code .tmp} 是既有的运维事实，
 *       清理靠 TTL 整目录删除，不要在这里加回滚（会与 Node 分叉）。</li>
 * </ul>
 *
 * <p>{@code renameWithRetry} 在 Node 侧<b>没有导出</b>，所以它的重试口径改由顶层机械抽取的
 * {@code renameRetrySource}（transient 集合 = EPERM/EBUSY/EACCES）与
 * {@code renameAttemptsSource}（{@code attempts = 5}）钉住，Java 侧的对应量在
 * {@link VectorQaGolden#assertSources} 里比。
 */
@DisplayName("vector-qa 存储层 A2/A7：路径表与原子写（4 + 5 例）")
class VectorQaPathsTest {

    private static final String SECTION_PATHS = "paths";
    private static final String SECTION_ATOMIC = "atomic";

    @TempDir
    Path tempDir;

    private final AtomicInteger counter = new AtomicInteger();

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION_PATHS);
        VectorQaGolden.assertSectionSize(SECTION_ATOMIC);
        VectorQaGolden.assertSectionCovered(SECTION_PATHS, SECTION_ATOMIC);
    }

    private Path sandbox(String label) throws IOException {
        Path dir = tempDir.resolve(String.format("%03d-%s", counter.incrementAndGet(), label));
        Files.createDirectories(dir);
        return dir;
    }

    // ── A2 paths ──

    @Test
    @DisplayName("files.* 的 14 个路径：任务目录、task/source/texts、向量与索引、断点、等价组、矩阵、测试集、运行与明细")
    void filesMap() {
        JsonNode args = args(SECTION_PATHS, "filesMap");
        String taskId = args.path("taskId").asText();
        String testsetId = args.path("testsetId").asText();
        String runId = args.path("runId").asText();
        String check = args.path("check").asText();
        VectorQaStore store = VectorQaGolden.store(tempDir);
        Path dir = store.taskDir(taskId);

        ObjectNode out = Json.obj();
        out.put("dir", rel(tempDir, dir));
        out.put("task", rel(tempDir, VectorQaStore.taskFile(dir)));
        out.put("source", rel(tempDir, VectorQaStore.sourceFile(dir)));
        out.put("texts", rel(tempDir, VectorQaStore.textsFile(dir)));
        out.put("vectors", rel(tempDir, VectorQaStore.vectorsFile(dir)));
        out.put("vectorsIndex", rel(tempDir, VectorQaStore.vectorsIndexFile(dir)));
        out.put("partial", rel(tempDir, VectorQaStore.partialDir(dir)));
        out.put("equivalence", rel(tempDir, VectorQaStore.equivalenceFile(dir)));
        out.put("matrix", rel(tempDir, VectorQaStore.matrixFile(dir)));
        out.put("testsetsDir", rel(tempDir, VectorQaStore.testsetsDir(dir)));
        out.put("testset", rel(tempDir, VectorQaStore.testsetFile(dir, testsetId)));
        out.put("runsDir", rel(tempDir, VectorQaStore.runsDir(dir)));
        out.put("run", rel(tempDir, VectorQaStore.runFile(dir, runId)));
        out.put("runDetailDir", rel(tempDir, VectorQaStore.runDetailDir(dir, runId)));
        out.put("runDetail", rel(tempDir, VectorQaStore.runDetailFile(dir, runId, check)));
        assertCase(SECTION_PATHS, "filesMap", out);
        assertThat(out.size()).as("files 表一共 14 个路径 + dir").isEqualTo(15);
    }

    @Test
    @DisplayName("taskDir：../escape 与 runId 形状都被挡下（文案「非法任务 ID」），合法 ID 直接拼进根目录")
    void taskDirGuards() {
        VectorQaStore store = VectorQaGolden.store(tempDir);
        for (String name : List.of("taskDirRejectsIllegalId", "taskDirRejectsRunIdShape")) {
            String taskId = args(SECTION_PATHS, name).path("taskId").asText();
            assertThrows(SECTION_PATHS, name, () -> store.taskDir(taskId));
        }
        JsonNode ok = args(SECTION_PATHS, "taskDirAcceptsCanonical");
        ObjectNode out = Json.obj();
        out.put("dir", rel(tempDir, store.taskDir(ok.path("taskId").asText())));
        assertCase(SECTION_PATHS, "taskDirAcceptsCanonical", out);
        // 反面：非法 ID 一个字符都不能落进路径（否则 root.resolve 会走出数据根）
        assertThat(store.taskDir(ok.path("taskId").asText()).getParent()).isEqualTo(tempDir);
    }

    // ── A7 atomic ──

    @Test
    @DisplayName("writeJsonAtomic：建父目录、紧凑写、不留 tmp")
    void writeJsonAtomic() throws IOException {
        JsonNode args = args(SECTION_ATOMIC, "writeJsonAtomicLeavesNoTmpFile");
        Path dir = sandbox("atomic-json");
        Path nested = dir.resolve("nested");
        Path file = nested.resolve("task.json");
        VectorQaGolden.store(dir).writeJsonAtomic(file, args.get("payload"));

        ObjectNode out = Json.obj();
        out.put("text", Files.readString(file));
        out.put("parentCreated", Files.isDirectory(nested));
        out.set("listing", VectorQaGolden.sortedListing(nested));
        assertCase(SECTION_ATOMIC, "writeJsonAtomicLeavesNoTmpFile", out);
    }

    @Test
    @DisplayName("writeFileAtomic：覆盖写是整份替换（旧的更长内容不会拖尾巴）")
    void writeFileAtomic() throws IOException {
        JsonNode args = args(SECTION_ATOMIC, "writeFileAtomicOverwritesExisting");
        Path dir = sandbox("atomic-overwrite");
        Path file = dir.resolve("vectors.f32");
        VectorQaStore store = VectorQaGolden.store(dir);
        store.writeFileAtomic(file, args.path("first").asText().getBytes(StandardCharsets.UTF_8));
        store.writeFileAtomic(file, args.path("second").asText().getBytes(StandardCharsets.UTF_8));

        ObjectNode out = Json.obj();
        out.put("text", Files.readString(file));
        out.set("listing", VectorQaGolden.sortedListing(dir));
        assertCase(SECTION_ATOMIC, "writeFileAtomicOverwritesExisting", out);
    }

    @Test
    @DisplayName("writeJsonl：三行改一行 ⇒ 文件被截断，明细目录里只有那一个 .jsonl")
    void writeJsonlTruncates() throws IOException {
        JsonNode args = args(SECTION_ATOMIC, "writeJsonlOverwritesLongerFile");
        Path dir = sandbox("atomic-jsonl-overwrite");
        Path file = dir.resolve("runs").resolve("run-x").resolve("nearest.jsonl");
        VectorQaStore store = VectorQaGolden.store(dir);
        store.writeJsonl(file, rows(args, "first"));
        String first = Files.readString(file);
        store.writeJsonl(file, rows(args, "second"));

        ObjectNode out = Json.obj();
        out.put("first", first);
        out.put("second", Files.readString(file));
        out.put("truncated", Files.size(file) < first.getBytes(StandardCharsets.UTF_8).length);
        out.set("listing", VectorQaGolden.sortedListing(file.getParent()));
        assertCase(SECTION_ATOMIC, "writeJsonlOverwritesLongerFile", out);
    }

    @Test
    @DisplayName("rename 失败：目标已是个非空目录 ⇒ 抛错、目标与里面的文件都完好、tmp 留在原地")
    void writeJsonAtomicOntoDirectory() throws IOException {
        JsonNode args = args(SECTION_ATOMIC, "writeJsonAtomicOntoDirectoryThrows");
        Path dir = sandbox("atomic-onto-dir");
        Path file = dir.resolve(args.path("target").asText());
        Files.createDirectories(file);
        // ⚠ 目录必须非空：空目录时 JDK 的 Files.move(…, REPLACE_EXISTING) 会先把目标 rmdir 掉
        // 再 rename（Java「成功」、Node 抛 EISDIR）——这条差异记在台账 #220，靠「非空」绕开，
        // 因为真实数据卷上 task.json 变成非空目录只可能是被外部工具写坏了。
        Files.writeString(file.resolve("keep"), "x", StandardCharsets.UTF_8);
        boolean threw = false;
        try {
            VectorQaGolden.store(dir).writeJsonAtomic(file, args.get("payload"));
        } catch (RuntimeException error) {
            threw = true;
        }

        ObjectNode out = Json.obj();
        out.put("threw", threw);
        out.put("targetStillDirectory", Files.isDirectory(file));
        out.put("tmpLeftBehind", Files.exists(file.resolveSibling(file.getFileName() + ".tmp")));
        out.put("sentinelIntact", Files.readString(file.resolve("keep")));
        out.set("listing", VectorQaGolden.sortedListing(dir));
        assertCase(SECTION_ATOMIC, "writeJsonAtomicOntoDirectoryThrows", out);
    }

    @Test
    @DisplayName("临时文件名恒为 <file>.tmp：已存在的 sentinel tmp 被覆盖后 rename 走，不留残file")
    void tmpNameIsFilePlusDotTmp() throws IOException {
        JsonNode args = args(SECTION_ATOMIC, "tmpNameIsFilePlusDotTmp");
        Path dir = sandbox("tmpname");
        Path file = dir.resolve(args.path("file").asText());
        ObjectNode sentinel = Json.obj();
        sentinel.put("sentinel", true);
        Files.writeString(file.resolveSibling(file.getFileName() + ".tmp"), Json.write(sentinel),
                StandardCharsets.UTF_8);
        ObjectNode payload = Json.obj();
        payload.put("real", true);
        VectorQaGolden.store(dir).writeJsonAtomic(file, payload);

        ObjectNode out = Json.obj();
        out.put("text", Files.readString(file));
        out.put("tmpOverwritten", Files.exists(file.resolveSibling(file.getFileName() + ".tmp")));
        assertCase(SECTION_ATOMIC, "tmpNameIsFilePlusDotTmp", out);
    }

    @Test
    @DisplayName("renameWithRetry：默认尝试 5 次，源不存在（非 transient）立刻抛、不重试")
    void renameWithRetryGivesUp() throws IOException {
        Path dir = sandbox("rename-missing");
        Path from = dir.resolve("nope.tmp");
        Path to = dir.resolve("nope.json");
        long started = System.nanoTime();
        assertThat(VectorQaStore.RENAME_ATTEMPTS).as("Node 的 attempts 默认值也是 5").isEqualTo(5);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> VectorQaStore.renameWithRetry(from, to, VectorQaStore.RENAME_ATTEMPTS))
                .as("ENOENT 不在 transient 集合（EPERM/EBUSY/EACCES）里 ⇒ 一次就抛")
                .isInstanceOf(IOException.class);
        assertThat(System.nanoTime() - started)
                .as("没有走 10+20+30+40ms 的重试等待")
                .isLessThan(50_000_000L);
        // 正常路径：源在就搬过去，目标已存在也整份替换
        Files.writeString(from, "{}", StandardCharsets.UTF_8);
        Files.writeString(to, "{\"old\":true}", StandardCharsets.UTF_8);
        VectorQaStore.renameWithRetry(from, to, VectorQaStore.RENAME_ATTEMPTS);
        assertThat(Files.readString(to)).isEqualTo("{}");
        assertThat(Files.exists(from)).isFalse();
    }

    private static List<JsonNode> rows(JsonNode args, String field) {
        List<JsonNode> rows = new ArrayList<>();
        args.path(field).forEach(rows::add);
        return rows;
    }
}
