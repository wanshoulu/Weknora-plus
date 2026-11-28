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
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.graphbuilder.core.vectorqa.VectorQaGolden.FIXED_MILLIS;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.TTL_MS;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.args;
import static com.graphbuilder.core.vectorqa.VectorQaGolden.assertCase;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A4 段：{@code ttl} 13 例 —— 7 天保留期与过期清理。
 *
 * <p>四条口径：
 * <ul>
 *   <li><b>过期只看 {@code task.json} 的 {@code createdAt}，不看文件 mtime</b>：写质检结果会改
 *       mtime，按 mtime 判就等于「越用越不过期」。只有 {@code task.json} <b>缺失或损坏</b>时
 *       （上传中途崩溃留下的残留目录）才退回按目录 mtime，否则那些目录永不清理
 *       （{@code pruneFallsBackToDirMtimeWhenTaskJsonMissing} /
 *       {@code pruneKeepsCorruptTaskJsonByMtime}）；</li>
 *   <li><b>边界是 {@code >=}</b>：{@code now === createdAt + TTL} 那一刻就算过期
 *       （{@code isExpiredAtBoundary}），差 1ms 就不过期（{@code isExpiredBeforeBoundary}）；</li>
 *   <li><b>{@code createdAt} 解析不出来一律<b>不</b>过期</b>：{@code Date.parse} 给 NaN ⇒
 *       {@code Number.isFinite} 为假 ⇒ 返回 false。宁可留着脏数据也不要误删用户上传的文件
 *       （{@code isExpiredInvalidCreatedAt} / {@code …MissingCreatedAt} / {@code …NullCreatedAt} /
 *       {@code …NullTask}）；</li>
 *   <li><b>{@code isBusy} 命中的本轮跳过</b>：正在向量化或正在跑质检的任务不能删，
 *       否则子进程会在写明细时炸掉（{@code pruneRemovesExpiredKeepsFreshSkipsBusy}）。</li>
 * </ul>
 *
 * <p>{@code removed} 的顺序 = {@code listTaskIds} 的顺序 = readdir 序（文件系统相关），
 * 所以两侧都<b>排序后</b>再比 —— 与本生成器其余用例的口径一致。
 */
@DisplayName("vector-qa 存储层 A4：TTL 与过期清理（13 例）")
class VectorQaTtlTest {

    private static final String SECTION = "ttl";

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

    /** {@code now} 的算式与生成器一致：{@code FIXED_MILLIS + TTL + offset}。 */
    private static long nowOf(JsonNode args) {
        return FIXED_MILLIS + TTL_MS + args.path("offset").asLong();
    }

    /**
     * {@code args} → {@code isExpired} 的第一个入参。
     *
     * <p>三种「拿不到 createdAt」要分清：{@code task} 本身是 null（Node 的
     * {@code task && task.createdAt} 短路）、对象里<b>没有</b> {@code createdAt} 键
     * （{@code Date.parse(undefined)}）、以及 {@code createdAt} 是 JSON null
     * （{@code Date.parse(null)} = {@code Date.parse("null")}）——结论都是不过期，
     * 但走的是三条不同的分支。
     */
    private static JsonNode taskOf(JsonNode args) {
        if (args.has("task")) {
            JsonNode task = args.get("task");
            return task.isNull() ? null : task;
        }
        ObjectNode task = Json.obj();
        if (args.has("createdAt")) {
            task.set("createdAt", args.get("createdAt"));
        }
        return task;
    }

    private static void writeTaskJson(Path dir, String id, String name, String createdAt) {
        ObjectNode task = Json.obj();
        task.put("taskId", id);
        if (name != null) {
            task.put("name", name);
        }
        task.put("createdAt", createdAt);
        try {
            Files.writeString(VectorQaStore.taskFile(dir), Json.write(task), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    @Test
    @DisplayName("TTL 恒为 7 天（604800000 ms），与 Node 的 7 * 24 * 60 * 60 * 1000 同值")
    void ttlIsSevenDays() {
        ObjectNode out = Json.obj();
        out.put("ttlMs", VectorQaStore.TTL_MS);
        out.put("days", VectorQaStore.TTL_MS / 86400000L);
        assertCase(SECTION, "ttlMsIsSevenDays", out);
        assertThat(VectorQaStore.TTL_MS).isEqualTo(TTL_MS);
    }

    @Test
    @DisplayName("isExpired：边界是 >=（差 1ms 不过期、正好到期就过期）")
    void isExpiredBoundaries() {
        for (String name : List.of("isExpiredBeforeBoundary", "isExpiredAtBoundary",
                "isExpiredAfterBoundary", "isExpiredWayAfter")) {
            JsonNode args = args(SECTION, name);
            boolean expired = VectorQaGolden.store(tempDir).isExpired(taskOf(args), nowOf(args));
            ObjectNode out = Json.obj();
            out.put("expired", expired);
            assertCase(SECTION, name, out);
        }
        JsonNode at = args(SECTION, "isExpiredAtBoundary");
        assertThat(VectorQaGolden.store(tempDir).isExpired(taskOf(at), nowOf(at)))
                .as("now === createdAt + TTL ⇒ 已过期").isTrue();
        JsonNode before = args(SECTION, "isExpiredBeforeBoundary");
        assertThat(VectorQaGolden.store(tempDir).isExpired(taskOf(before), nowOf(before)))
                .as("差 1ms ⇒ 还没过期").isFalse();
    }

    @Test
    @DisplayName("isExpired：createdAt 解析不出来（含 task 为 null）一律不过期——宁可留脏数据也不误删")
    void isExpiredUnparseable() {
        for (String name : List.of("isExpiredInvalidCreatedAt", "isExpiredMissingCreatedAt",
                "isExpiredNullTask", "isExpiredNullCreatedAt")) {
            JsonNode args = args(SECTION, name);
            boolean expired = VectorQaGolden.store(tempDir).isExpired(taskOf(args), nowOf(args));
            ObjectNode out = Json.obj();
            out.put("expired", expired);
            assertCase(SECTION, name, out);
            assertThat(expired).as("%s ⇒ false", name).isFalse();
        }
        // null 与「没有 createdAt」是两条不同的路径，但结论相同（Date.parse(undefined/'null') 都是 NaN）
        assertThat(taskOf(args(SECTION, "isExpiredNullTask"))).isNull();
        assertThat(taskOf(args(SECTION, "isExpiredMissingCreatedAt")).has("createdAt")).isFalse();
        assertThat(taskOf(args(SECTION, "isExpiredNullCreatedAt")).get("createdAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("pruneExpiredTasks：删过期的、留新的、isBusy 命中的本轮跳过")
    void pruneSkipsBusy() throws IOException {
        JsonNode args = args(SECTION, "pruneRemovesExpiredKeepsFreshSkipsBusy");
        Path dir = sandbox("prune");
        Map<String, String> nameById = new LinkedHashMap<>();
        Set<String> busyNames = new HashSet<>();
        args.path("busy").forEach(item -> busyNames.add(item.asText()));
        int index = 0;
        for (JsonNode entry : args.path("tasks")) {
            String name = entry.get(0).asText();
            long createdAt = FIXED_MILLIS + entry.get(1).asLong();
            String id = "vq-" + createdAt + "-" + String.format("%05d", index) + "f";
            index += 1;
            Path taskDir = dir.resolve(id);
            Files.createDirectories(taskDir);
            writeTaskJson(taskDir, id, name, Timestamps.iso(Instant.ofEpochMilli(createdAt)));
            nameById.put(id, name);
        }
        Set<String> busyIds = new HashSet<>();
        nameById.forEach((id, name) -> {
            if (busyNames.contains(name)) {
                busyIds.add(id);
            }
        });

        List<String> removed = VectorQaGolden.store(dir).pruneExpiredTasks(FIXED_MILLIS, busyIds::contains);
        List<String> removedNames = new ArrayList<>();
        removed.forEach(id -> removedNames.add(nameById.get(id)));
        Collections.sort(removedNames);
        List<String> remaining = new ArrayList<>();
        try (Stream<Path> entries = Files.list(dir)) {
            entries.forEach(entry -> remaining.add(nameById.get(entry.getFileName().toString())));
        }
        Collections.sort(remaining);

        ObjectNode out = Json.obj();
        out.set("removedNames", strings(removedNames));
        out.set("remaining", strings(remaining));
        assertCase(SECTION, "pruneRemovesExpiredKeepsFreshSkipsBusy", out);
        assertThat(removedNames).as("过期但正在跑的那个被 isBusy 拦下").containsExactly("expired");
    }

    @Test
    @DisplayName("pruneExpiredTasks：task.json 缺失时退回目录 mtime；损坏时同样按 mtime（这里没到期就不删）")
    void pruneFallsBackToMtime() throws IOException {
        JsonNode args = args(SECTION, "pruneFallsBackToDirMtimeWhenTaskJsonMissing");
        Path dir = sandbox("prune-mtime");
        String staleId = args.path("stale").asText();
        String freshId = args.path("fresh").asText();
        Path stale = dir.resolve(staleId);
        Path fresh = dir.resolve(freshId);
        Files.createDirectories(stale);
        Files.createDirectories(fresh);
        Files.setLastModifiedTime(stale, FileTime.fromMillis(FIXED_MILLIS + args.path("mtimeOffset").asLong()));
        Files.setLastModifiedTime(fresh, FileTime.fromMillis(FIXED_MILLIS));

        List<String> removed = VectorQaGolden.store(dir).pruneExpiredTasks(FIXED_MILLIS, id -> false);
        ObjectNode out = Json.obj();
        out.set("removed", strings(label(removed, staleId, freshId)));
        List<String> remaining = new ArrayList<>();
        try (Stream<Path> entries = Files.list(dir)) {
            entries.forEach(entry ->
                    remaining.add(entry.getFileName().toString().equals(staleId) ? "stale" : "fresh"));
        }
        out.set("remaining", strings(remaining));
        assertCase(SECTION, "pruneFallsBackToDirMtimeWhenTaskJsonMissing", out);

        JsonNode corruptArgs = args(SECTION, "pruneKeepsCorruptTaskJsonByMtime");
        Path corruptDir = sandbox("prune-corrupt");
        Path corrupt = corruptDir.resolve(corruptArgs.path("id").asText());
        Files.createDirectories(corrupt);
        Files.writeString(VectorQaStore.taskFile(corrupt), corruptArgs.path("content").asText(),
                StandardCharsets.UTF_8);
        Files.setLastModifiedTime(corrupt,
                FileTime.fromMillis(FIXED_MILLIS + corruptArgs.path("mtimeOffset").asLong()));
        ObjectNode corruptOut = Json.obj();
        corruptOut.set("removed", strings(VectorQaGolden.store(corruptDir)
                .pruneExpiredTasks(FIXED_MILLIS, id -> false)));
        assertCase(SECTION, "pruneKeepsCorruptTaskJsonByMtime", corruptOut);
    }

    @Test
    @DisplayName("pruneExpiredTasks：根目录不存在 ⇒ 空表，不抛（服务启动时 data/ 还没建）")
    void pruneOnMissingRoot() {
        JsonNode args = args(SECTION, "pruneOnMissingRootIsEmpty");
        Path missing = tempDir.resolve(args.path("root").asText());
        assertThat(Files.exists(missing)).isFalse();
        List<String> removed = VectorQaGolden.store(missing).pruneExpiredTasks(FIXED_MILLIS, id -> false);
        ObjectNode out = Json.obj();
        out.set("removed", strings(removed));
        assertCase(SECTION, "pruneOnMissingRootIsEmpty", out);
    }

    private static List<String> label(List<String> ids, String staleId, String freshId) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            out.add(id.equals(staleId) ? "stale" : id.equals(freshId) ? "fresh" : id);
        }
        return out;
    }
}
