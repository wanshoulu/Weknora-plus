package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.Timestamps;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.createIn;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A3 段：{@code task} 22 例 —— 任务的生命周期（建 / 读 / 写 / 列 / 克隆 / 删）。
 *
 * <p>五条必须钉住的口径：
 * <ul>
 *   <li><b>{@code task.json} 是紧凑 JSON、无尾换行、18 个键的顺序固定</b>
 *       （{@code createTaskWritesCompactJson} 逐字比整份文本）。这与 org-graph 那套
 *       <b>两空格缩进</b>的文档不同——两边共用一个 {@code data/} 卷，但格式各自独立，
 *       谁把缩进「统一」了，前端拿到的字节就变了；</li>
 *   <li><b>{@code input.name || input.fileName}</b> 是 JS 的 falsy 判断：{@code null} 与
 *       <b>空串</b>都回落成文件名，而 {@code '   '}（三个空格）是 truthy ⇒ 原样当任务名
 *       （{@code createTaskKeepsWhitespaceName}）。「trim 后为空就当没传」那条在<b>路由层</b>，
 *       不在这里；</li>
 *   <li><b>{@code input.now || Date.now()}</b>：JS 的 {@code 0} 是 falsy ⇒ 传 0 等于没传
 *       （{@code createTaskZeroNowFallsBackToClock}），Java 侧必须写成
 *       {@code now == null || now == 0}；</li>
 *   <li><b>{@code listTaskIds} 不排序、只按正则过滤</b>；{@code listTasks} 按 {@code createdAt}
 *       <b>字符串倒序</b>（新的在前）且排序<b>稳定</b>；损坏的 {@code task.json} 被
 *       {@code filter(Boolean)} 静默丢掉而不是让整张列表 500；</li>
 *   <li><b>{@code cloneTask} 只带四样</b>（{@code fileName / sheets / suggestedConfig / config}）：
 *       克隆体的 {@code status} 回到 {@code uploaded}、{@code validation / preview} 是
 *       {@code null}、<b>没有</b> {@code texts.json} 与向量，7 天 TTL 重新计时，名字加中文后缀
 *       「（副本）」。前端必须让用户重新走一遍「修改配置」才能再向量化。</li>
 * </ul>
 */
@DisplayName("vector-qa 存储层 A3：任务生命周期（22 例）")
class VectorQaTaskTest {

    private static final String SECTION = "task";

    @TempDir
    Path tempDir;

    private final AtomicInteger counter = new AtomicInteger();

    @AfterAll
    static void guard() {
        VectorQaGolden.assertSectionSize(SECTION);
        VectorQaGolden.assertSectionCovered(SECTION);
    }

    private Path sandbox(String label) {
        Path dir = tempDir.resolve(String.format("%03d-%s", counter.incrementAndGet(), label));
        try {
            Files.createDirectories(dir);
            return dir;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static ArrayNode strings(List<String> values) {
        ArrayNode out = Json.arr();
        values.forEach(out::add);
        return out;
    }

    private static ObjectNode nullResult() {
        ObjectNode out = Json.obj();
        out.putNull("result");
        return out;
    }

    // ── createTask ──

    @Test
    @DisplayName("createTask：紧凑无尾换行的 task.json、18 键固定序、source.xlsx 非原子写")
    void createTaskWritesCompactJson() throws IOException {
        Path dir = sandbox("create");
        ObjectNode task = createIn(dir, args(SECTION, "createTaskWritesCompactJson"));
        String id = task.get("taskId").asText();
        Path taskDir = dir.resolve(id);
        String onDisk = Files.readString(VectorQaStore.taskFile(taskDir));

        ObjectNode out = Json.obj();
        out.put("taskId", id);
        out.put("taskJson", onDisk);
        out.put("hasTrailingNewline", onDisk.endsWith("\n"));
        out.set("keyOrder", VectorQaGolden.keyOrder(Json.read(onDisk)));
        out.put("sourceBytes", Files.size(VectorQaStore.sourceFile(taskDir)));
        out.set("dirListing", VectorQaGolden.sortedListing(taskDir));
        assertCase(SECTION, "createTaskWritesCompactJson", out);

        assertThat(onDisk).as("紧凑：与 Json.write(解析回来的) 逐字相同")
                .isEqualTo(Json.write(Json.read(onDisk)));
        assertThat(id).as("ID 由钉死的时钟与随机源拼出").isEqualTo("vq-1794358923456-ababab");
    }

    @Test
    @DisplayName("任务名的回落：null 与空串都取文件名，三个空格是 truthy 原样保留")
    void nameFallback() {
        JsonNode fallback = args(SECTION, "createTaskNameFallsBackToFileName");
        ObjectNode fallbackTask = createIn(sandbox("name-fallback"), fallback);
        ObjectNode out = Json.obj();
        out.put("name", fallbackTask.get("name").asText());
        out.put("fileName", fallbackTask.get("fileName").asText());
        out.put("status", fallbackTask.get("status").asText());
        assertCase(SECTION, "createTaskNameFallsBackToFileName", out);

        ObjectNode emptyTask = createIn(sandbox("name-empty"), args(SECTION, "createTaskEmptyNameFallsBack"));
        ObjectNode emptyOut = Json.obj();
        emptyOut.put("name", emptyTask.get("name").asText());
        assertCase(SECTION, "createTaskEmptyNameFallsBack", emptyOut);

        JsonNode blankArgs = args(SECTION, "createTaskKeepsWhitespaceName");
        ObjectNode blankTask = createIn(sandbox("name-blank"), blankArgs);
        String blank = blankTask.get("name").asText();
        ObjectNode blankOut = Json.obj();
        blankOut.put("name", blank);
        blankOut.put("isFalsyInJs", blank.isEmpty());
        assertCase(SECTION, "createTaskKeepsWhitespaceName", blankOut);
        assertThat(blank).as("JS 的 ' ' 是 truthy ⇒ 不回落成文件名").isEqualTo("   ");
    }

    @Test
    @DisplayName("createdAt / expiresAt：now=0 走时钟，显式 now 原样用；两者恒差 7 天")
    void timestamps() {
        ObjectNode zero = createIn(sandbox("now-zero"), args(SECTION, "createTaskZeroNowFallsBackToClock"));
        ObjectNode zeroOut = Json.obj();
        zeroOut.put("createdAt", zero.get("createdAt").asText());
        zeroOut.put("expiresAt", zero.get("expiresAt").asText());
        assertCase(SECTION, "createTaskZeroNowFallsBackToClock", zeroOut);
        assertThat(zero.get("createdAt").asText()).as("0 是 falsy ⇒ 取钉死的时钟")
                .isEqualTo(VectorQaGolden.FIXED_NOW);

        JsonNode explicitArgs = args(SECTION, "createTaskExplicitNow");
        ObjectNode explicit = createIn(sandbox("now-explicit"), explicitArgs);
        Instant created = Timestamps.parse(explicit.get("createdAt").asText());
        Instant expires = Timestamps.parse(explicit.get("expiresAt").asText());
        ObjectNode explicitOut = Json.obj();
        explicitOut.put("createdAt", explicit.get("createdAt").asText());
        explicitOut.put("expiresAt", explicit.get("expiresAt").asText());
        Json.putNumber(explicitOut, "ttlDays", (expires.toEpochMilli() - created.toEpochMilli()) / 86400000.0d);
        assertCase(SECTION, "createTaskExplicitNow", explicitOut);
        assertThat(created.toEpochMilli()).as("显式 now 原样用").isEqualTo(explicitArgs.path("now").asLong());
    }

    @Test
    @DisplayName("其余 8 个键的初值：validation/preview/embedding/equivalence/error 是 null，runs/testsets 是空数组")
    void initialFields() {
        ObjectNode task = createIn(sandbox("no-suggested"), args(SECTION, "createTaskWithoutSuggestedConfig"));
        ObjectNode out = Json.obj();
        for (String field : List.of("suggestedConfig", "config", "validation", "preview", "embedding",
                "equivalence", "error", "runs", "testsets")) {
            out.set(field, task.get(field));
        }
        assertCase(SECTION, "createTaskWithoutSuggestedConfig", out);
    }

    @Test
    @DisplayName("sha256 与 fileSize 都按上传的原始字节算（小写十六进制）")
    void sha256AndSize() {
        JsonNode args = args(SECTION, "createTaskSha256MatchesContent");
        ObjectNode task = createIn(sandbox("sha"), args);
        byte[] buffer = Base64.getDecoder().decode(args.path("contentBase64").asText());
        ObjectNode out = Json.obj();
        out.put("sha256", task.get("sha256").asText());
        out.put("fileSize", task.get("fileSize").asInt());
        out.put("expected", VectorQaIds.sha256Hex(buffer));
        assertCase(SECTION, "createTaskSha256MatchesContent", out);
        assertThat(buffer).hasSize(task.get("fileSize").asInt());
    }

    // ── readTask / readJsonSafe ──

    @Test
    @DisplayName("readTask 往返一致；ID 不合法与目录不存在都返回 null（不抛）")
    void readTask() throws IOException {
        Path dir = sandbox("read");
        ObjectNode task = createIn(dir, args(SECTION, "readTaskRoundtrip"));
        String id = task.get("taskId").asText();
        String before = Files.readString(VectorQaStore.taskFile(dir.resolve(id)));
        ObjectNode read = VectorQaGolden.store(dir).readTask(id);
        ObjectNode out = Json.obj();
        out.put("identical", Json.write(read).equals(Json.write(Json.read(before))));
        out.put("status", read.get("status").asText());
        assertCase(SECTION, "readTaskRoundtrip", out);

        VectorQaStore empty = VectorQaGolden.store(sandbox("read-empty"));
        JsonNode invalid = empty.readTask(args(SECTION, "readTaskInvalidIdIsNull").path("taskId").asText());
        assertThat(invalid).as("ID 不合法 ⇒ null，不抛（路由层据此给 404）").isNull();
        assertCase(SECTION, "readTaskInvalidIdIsNull", nullResult());
        JsonNode missing = empty.readTask(args(SECTION, "readTaskMissingDirIsNull").path("taskId").asText());
        assertThat(missing).as("目录不存在 ⇒ null").isNull();
        assertCase(SECTION, "readTaskMissingDirIsNull", nullResult());
    }

    @Test
    @DisplayName("readJsonSafe：半截 JSON / 文件不存在 / 空文件，一律 null")
    void readJsonSafe() throws IOException {
        VectorQaStore store = VectorQaGolden.store(tempDir);
        for (String name : List.of("readJsonSafeCorruptIsNull", "readJsonSafeEmptyIsNull")) {
            Path dir = sandbox("safe");
            Path file = dir.resolve("task.json");
            Files.writeString(file, args(SECTION, name).path("content").asText(), StandardCharsets.UTF_8);
            assertThat(store.readJsonSafe(file)).as("%s ⇒ null", name).isNull();
            assertCase(SECTION, name, nullResult());
        }
        Path missingDir = sandbox("safe-missing");
        Path missing = missingDir.resolve(args(SECTION, "readJsonSafeMissingIsNull").path("file").asText());
        assertThat(store.readJsonSafe(missing)).isNull();
        assertCase(SECTION, "readJsonSafeMissingIsNull", nullResult());
    }

    // ── writeTask / listTaskIds / listTasks ──

    @Test
    @DisplayName("writeTask 保持键序：新增的键排在 18 个既有键之后，产物仍是紧凑 JSON")
    void writeTaskKeepsKeyOrder() throws IOException {
        JsonNode args = args(SECTION, "writeTaskKeepsKeyOrder");
        Path dir = sandbox("write-order");
        ObjectNode task = createIn(dir, args);
        String id = task.get("taskId").asText();
        VectorQaStore store = VectorQaGolden.store(dir);
        ObjectNode loaded = store.readTask(id);
        loaded.put(args.path("extraKey").asText(), 1);
        store.writeTask(loaded);
        String text = Files.readString(VectorQaStore.taskFile(dir.resolve(id)));

        ObjectNode out = Json.obj();
        out.set("keyOrder", VectorQaGolden.keyOrder(Json.read(text)));
        out.put("compact", text.equals(Json.write(Json.read(text))));
        assertCase(SECTION, "writeTaskKeepsKeyOrder", out);
    }

    @Test
    @DisplayName("listTaskIds：只留过正则的目录名（外来文件与畸形名一律忽略），根目录不存在是空表")
    void listTaskIds() throws IOException {
        JsonNode args = args(SECTION, "listTaskIdsFiltersForeignNames");
        Path dir = sandbox("list-filter");
        for (JsonNode entry : args.path("entries")) {
            String name = entry.asText();
            if (name.endsWith(".txt")) {
                Files.writeString(dir.resolve(name), "x", StandardCharsets.UTF_8);
            } else {
                Files.createDirectories(dir.resolve(name));
            }
        }
        List<String> ids = new ArrayList<>(VectorQaGolden.store(dir).listTaskIds());
        Collections.sort(ids);
        ObjectNode out = Json.obj();
        out.set("ids", strings(ids));
        assertCase(SECTION, "listTaskIdsFiltersForeignNames", out);

        Path missing = tempDir.resolve(args(SECTION, "listTaskIdsMissingRootIsEmpty").path("root").asText());
        assertThat(VectorQaGolden.store(missing).listTaskIds())
                .as("根目录不存在 ⇒ 空表（启动时 data/ 还没建）").isEmpty();
        ObjectNode emptyOut = Json.obj();
        emptyOut.set("ids", Json.arr());
        assertCase(SECTION, "listTaskIdsMissingRootIsEmpty", emptyOut);
    }

    @Test
    @DisplayName("listTasks：createdAt 字符串倒序（新的在前）、排序稳定、损坏条目被静默跳过")
    void listTasks() throws IOException {
        JsonNode args = args(SECTION, "listTasksSortsByCreatedAtDesc");
        Path dir = sandbox("list-sort");
        List<String> ids = new ArrayList<>();
        List<String> stamps = new ArrayList<>();
        args.path("ids").forEach(item -> ids.add(item.asText()));
        args.path("createdAts").forEach(item -> stamps.add(item.asText()));
        for (int index = 0; index < ids.size(); index++) {
            Path taskDir = dir.resolve(ids.get(index));
            Files.createDirectories(taskDir);
            ObjectNode task = Json.obj();
            task.put("taskId", ids.get(index));
            task.put("name", "t" + index);
            task.put("createdAt", stamps.get(index));
            Files.writeString(VectorQaStore.taskFile(taskDir), Json.write(task), StandardCharsets.UTF_8);
        }

        VectorQaStore store = VectorQaGolden.store(dir);
        List<ObjectNode> tasks = store.listTasks();
        // readdir 序是文件系统相关的 ⇒ 这里在**自己的** readdir 序上反算一次稳定排序，
        // 只把「listTasks 确实是 listTaskIds 的稳定排序」这个布尔放进逐字对拍
        Map<String, String> createdAtById = new HashMap<>();
        for (int index = 0; index < ids.size(); index++) {
            createdAtById.put(ids.get(index), stamps.get(index));
        }
        List<String> listed = new ArrayList<>(store.listTaskIds());
        List<String> expected = new ArrayList<>(listed);
        expected.sort((left, right) -> createdAtById.get(right).compareTo(createdAtById.get(left)));
        List<String> actual = new ArrayList<>();
        tasks.forEach(task -> actual.add(task.get("taskId").asText()));

        List<String> names = new ArrayList<>();
        List<String> createdAtOrder = new ArrayList<>();
        tasks.forEach(task -> {
            names.add(task.get("name").asText());
            createdAtOrder.add(task.get("createdAt").asText());
        });
        List<String> namesSorted = new ArrayList<>(names);
        Collections.sort(namesSorted);

        ObjectNode out = Json.obj();
        out.set("ids", strings(ids));
        out.set("createdAtOrder", strings(createdAtOrder));
        out.set("namesSorted", strings(namesSorted));
        out.put("stableOk", expected.equals(actual));
        assertCase(SECTION, "listTasksSortsByCreatedAtDesc", out);
        assertThat(createdAtOrder).as("倒序：新的在前").isSortedAccordingTo(
                (left, right) -> right.compareTo(left));

        JsonNode corruptArgs = args(SECTION, "listTasksSkipsCorruptEntries");
        Path corruptDir = sandbox("list-corrupt");
        JsonNode good = corruptArgs.get("good");
        Path goodDir = corruptDir.resolve(good.path("id").asText());
        Files.createDirectories(goodDir);
        ObjectNode goodTask = Json.obj();
        goodTask.put("taskId", good.path("id").asText());
        goodTask.put("name", good.path("name").asText());
        goodTask.put("createdAt", good.path("createdAt").asText());
        Files.writeString(VectorQaStore.taskFile(goodDir), Json.write(goodTask), StandardCharsets.UTF_8);
        JsonNode bad = corruptArgs.get("bad");
        Path badDir = corruptDir.resolve(bad.path("id").asText());
        Files.createDirectories(badDir);
        Files.writeString(VectorQaStore.taskFile(badDir), bad.path("content").asText(), StandardCharsets.UTF_8);

        List<ObjectNode> survivors = VectorQaGolden.store(corruptDir).listTasks();
        List<String> survivorNames = new ArrayList<>();
        survivors.forEach(task -> survivorNames.add(task.get("name").asText()));
        ObjectNode corruptOut = Json.obj();
        corruptOut.put("count", survivors.size());
        corruptOut.set("names", strings(survivorNames));
        assertCase(SECTION, "listTasksSkipsCorruptEntries", corruptOut);
    }

    // ── cloneTask / deleteTask ──

    @Test
    @DisplayName("cloneTask：只带四样、名字加「（副本）」、TTL 重新计时、原任务分毫不动")
    void cloneTask() throws IOException {
        JsonNode args = args(SECTION, "cloneTaskCopiesConfigAndResetsTtl");
        Path dir = sandbox("clone");
        ObjectNode createArgs = Json.obj();
        createArgs.put("now", args.path("createdNow").asLong());
        createArgs.set("config", args.get("config"));
        ObjectNode task = createIn(dir, createArgs);
        String taskId = task.get("taskId").asText();
        VectorQaStore cloner = new VectorQaStore(dir, () -> args.path("cloneNow").asLong(),
                args.path("tickingRandom").asBoolean()
                        ? VectorQaGolden.tickingRandom() : VectorQaGolden.fixedRandom());
        ObjectNode clone = cloner.cloneTask(VectorQaGolden.store(dir).readTask(taskId));
        Path cloneDir = dir.resolve(clone.get("taskId").asText());

        ObjectNode out = Json.obj();
        out.put("name", clone.get("name").asText());
        out.put("fileName", clone.get("fileName").asText());
        out.put("status", clone.get("status").asText());
        out.set("config", clone.get("config"));
        out.set("sheets", clone.get("sheets"));
        out.set("suggestedConfig", clone.get("suggestedConfig"));
        out.set("validation", clone.get("validation"));
        out.set("preview", clone.get("preview"));
        out.put("createdAt", clone.get("createdAt").asText());
        out.put("expiresAt", clone.get("expiresAt").asText());
        out.put("sha256Same", clone.get("sha256").asText().equals(task.get("sha256").asText()));
        out.put("taskIdDiffers", !clone.get("taskId").asText().equals(taskId));
        out.put("originalTaskId", taskId);
        out.put("cloneTaskId", clone.get("taskId").asText());
        out.put("originalCreatedAt", VectorQaGolden.store(dir).readTask(taskId).get("createdAt").asText());
        out.put("sourceCopied", Files.size(VectorQaStore.sourceFile(cloneDir)));
        out.set("cloneListing", VectorQaGolden.sortedListing(cloneDir));
        out.set("originalListing", VectorQaGolden.sortedListing(dir.resolve(taskId)));
        assertCase(SECTION, "cloneTaskCopiesConfigAndResetsTtl", out);

        assertThat(clone.get("createdAt").asText())
                .as("TTL 重新计时 ⇒ 克隆体的 createdAt 是 cloneNow，不是原任务的")
                .isEqualTo(VectorQaGolden.FIXED_NOW);
        assertThat(clone.has("runs") && clone.get("runs").isArray() && clone.get("runs").isEmpty())
                .as("运行记录不带过去").isTrue();
    }

    @Test
    @DisplayName("deleteTask：整棵目录树删干净（含 runs/run-x/*.jsonl）；目录不存在是 no-op")
    void deleteTask() throws IOException {
        Path dir = sandbox("delete");
        ObjectNode task = createIn(dir, args(SECTION, "deleteTaskRemovesWholeTree"));
        String id = task.get("taskId").asText();
        Path taskDir = dir.resolve(id);
        Path detail = VectorQaStore.runDetailFile(taskDir, "x", "nearest");
        Files.createDirectories(detail.getParent());
        Files.writeString(detail, "{}\n", StandardCharsets.UTF_8);
        VectorQaGolden.store(dir).deleteTask(id);

        ObjectNode out = Json.obj();
        out.put("exists", Files.exists(taskDir));
        out.set("siblings", VectorQaGolden.sortedListing(dir));
        assertCase(SECTION, "deleteTaskRemovesWholeTree", out);

        Path empty = sandbox("delete-missing");
        VectorQaGolden.store(empty)
                .deleteTask(args(SECTION, "deleteTaskMissingDirIsNoop").path("taskId").asText());
        ObjectNode noopOut = Json.obj();
        noopOut.set("listing", VectorQaGolden.sortedListing(empty));
        assertCase(SECTION, "deleteTaskMissingDirIsNoop", noopOut);
    }
}
