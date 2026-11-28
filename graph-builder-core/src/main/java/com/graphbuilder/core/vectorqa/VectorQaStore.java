package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.Timestamps;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 向量质检的任务目录读写，对应 Node {@code tools/vector-qa/store.js}（方案 v0.3 §7）。
 *
 * <p>目录布局（{@code <data>/vector-qa/tasks/<taskId>/}，可用 {@code VECTOR_QA_DATA_DIR} 覆盖）：
 * <pre>
 *   task.json                    任务元数据（18 个键，顺序固定）
 *   source.xlsx                  上传的原始文件（**非**原子写，与 Node 一致）
 *   texts.json                   抽取结果
 *   vectors.f32 / vectors.index.json   向量与索引（见 VectorQaVectors）
 *   embed-partial/seg-NNNN.json  向量化断点（按段）
 *   equivalence.json             等价组
 *   similarity-matrix.csv        任务级相似度矩阵（只由「未排除任何 ID」的运行生成）
 *   testsets/&lt;tsId&gt;.json  库外测试集（含 rows 与 vectors）
 *   runs/run-&lt;runId&gt;.json 运行记录
 *   runs/run-&lt;runId&gt;/&lt;检查项&gt;.jsonl  明细
 * </pre>
 *
 * <p>几条照抄 Node 的口径，改了就会与既有数据分叉：
 * <ul>
 *   <li><b>过期按 {@code task.json} 的 {@code createdAt} + 7 天</b>，<b>不</b>看文件 mtime
 *       （写质检结果会改 mtime）；只有 {@code task.json} 缺失或损坏时（上传中途崩溃）
 *       才退回按目录 mtime 判断，避免残留目录永不清理；</li>
 *   <li>JSON 一律<b>紧凑</b>序列化（{@code JSON.stringify(payload)}，无缩进、无尾换行），
 *       与 org-graph 那套两空格缩进<b>不同</b>——两边共用一个 {@code data/} 卷，
 *       但文件格式各自独立；</li>
 *   <li>{@code listTaskIds} <b>不排序</b>（Node 是 {@code readdirSync} 的自然序）⇒
 *       {@code pruneExpiredTasks} 返回的 {@code removed} 顺序也是文件系统相关的。
 *       这个不确定性 Node 侧本来就存在（只用于日志），对拍时两侧都排序后比；</li>
 *   <li>{@code listTasks} 按 {@code createdAt} <b>倒序</b>（新的在前）。ISO-8601 同格式串的
 *       首个差异位必是数字，{@code localeCompare} 与 {@code compareTo} 同序
 *       （与 {@code JsCollations} 表里 {@code review-store.js} 那一行同理），
 *       所以这里直接用 {@code compareTo}，省掉 {@code Collator} 的开销；</li>
 *   <li>{@code createTask} 的 {@code input.now || Date.now()} 把 <b>0 也当缺省</b>
 *       （JS 的 {@code 0} 是 falsy）⇒ Java 侧 {@code now == null || now == 0} 才取时钟。</li>
 * </ul>
 *
 * <p>{@code renameWithRetry} 的 5 次重试是给 Windows 上「杀软/索引器短暂占用目标文件」准备的
 * （Node 判 {@code EPERM/EBUSY/EACCES}）；Java 侧这三种在 Windows 上都表现为
 * {@link AccessDeniedException}，Linux 上的 {@code EBUSY} 表现为一般的
 * {@link java.nio.file.FileSystemException}。等待用 {@code Thread.sleep(10 * i)}
 * 而不是 Node 的忙等自旋——可观察结果相同，但不占满一个核。
 *
 * <p><b>并发</b>：本类不加锁。Node 侧的串行性由「向量化与质检各自单并发队列」保证，
 * Java 侧同样由 {@code VectorQaJobRegistry}（批次 V7b）保证；多副本部署会让两边都失效，
 * 因此 Phase 4 明确按<b>单副本</b>交付（{@code 05-vector-qa-migration-plan.md} §0 OQ-2）。
 */
public final class VectorQaStore {

    /** 任务保留期：7 天。 */
    public static final long TTL_MS = 7L * 24 * 60 * 60 * 1000;

    /** {@code renameWithRetry} 的默认尝试次数。 */
    public static final int RENAME_ATTEMPTS = 5;

    private static final System.Logger LOG = System.getLogger(VectorQaStore.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path root;
    private final LongSupplier clock;
    private final Supplier<byte[]> randomThreeBytes;

    public VectorQaStore(Path root) {
        this(root, System::currentTimeMillis, () -> {
            byte[] bytes = new byte[VectorQaIds.RANDOM_BYTES];
            RANDOM.nextBytes(bytes);
            return bytes;
        });
    }

    /** 对拍用：钉住时钟与随机源（Node 侧这两者都不可注入，只能钉住格式与源码表达式）。 */
    public VectorQaStore(Path root, LongSupplier clock, Supplier<byte[]> randomThreeBytes) {
        this.root = root;
        this.clock = clock;
        this.randomThreeBytes = randomThreeBytes;
    }

    /** 新任务的入参，对应 Node {@code createTask(input)} 的那个对象字面量。 */
    public record NewTask(String fileName, byte[] buffer, JsonNode sheets, JsonNode suggestedConfig,
                          String name, JsonNode config, Long now) {

        public static NewTask of(String fileName, byte[] buffer, JsonNode sheets, JsonNode suggestedConfig) {
            return new NewTask(fileName, buffer, sheets, suggestedConfig, null, null, null);
        }
    }

    public Path root() {
        return root;
    }

    /** {@code Date.now()} 的接缝。 */
    public long now() {
        return clock.getAsLong();
    }

    /** {@code new Date().toISOString()}：UTC、恒 3 位毫秒。 */
    public String nowIso() {
        return Timestamps.iso(Instant.ofEpochMilli(now()));
    }

    /** {@code newId(prefix)}。 */
    public String newId(String prefix) {
        return VectorQaIds.newId(prefix, now(), randomThreeBytes.get());
    }

    // ── 路径（对应 Node 的 files 对象）──

    /**
     * 任务目录。
     *
     * @throws IllegalArgumentException ID 不合法（防路径穿越的唯一防线，文案与 Node 逐字相同）
     */
    public Path taskDir(String taskId) {
        if (!VectorQaIds.validTaskId(taskId)) {
            throw new IllegalArgumentException("非法任务 ID");
        }
        return root.resolve(taskId);
    }

    public static Path taskFile(Path dir) {
        return dir.resolve("task.json");
    }

    public static Path sourceFile(Path dir) {
        return dir.resolve("source.xlsx");
    }

    public static Path textsFile(Path dir) {
        return dir.resolve("texts.json");
    }

    public static Path vectorsFile(Path dir) {
        return dir.resolve("vectors.f32");
    }

    public static Path vectorsIndexFile(Path dir) {
        return dir.resolve("vectors.index.json");
    }

    public static Path partialDir(Path dir) {
        return dir.resolve("embed-partial");
    }

    public static Path equivalenceFile(Path dir) {
        return dir.resolve("equivalence.json");
    }

    public static Path matrixFile(Path dir) {
        return dir.resolve("similarity-matrix.csv");
    }

    public static Path testsetsDir(Path dir) {
        return dir.resolve("testsets");
    }

    public static Path testsetFile(Path dir, String testsetId) {
        return testsetsDir(dir).resolve(testsetId + ".json");
    }

    public static Path runsDir(Path dir) {
        return dir.resolve("runs");
    }

    public static Path runFile(Path dir, String runId) {
        return runsDir(dir).resolve("run-" + runId + ".json");
    }

    public static Path runDetailDir(Path dir, String runId) {
        return runsDir(dir).resolve("run-" + runId);
    }

    public static Path runDetailFile(Path dir, String runId, String check) {
        return runDetailDir(dir, runId).resolve(check + ".jsonl");
    }

    // ── 读写 ──

    /** {@code readJsonSafe}：任何失败（不存在 / 不可读 / 半截 JSON）都返回 {@code null}。 */
    public JsonNode readJsonSafe(Path file) {
        try {
            return Json.parseStrict(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    /** {@code writeJsonAtomic}：紧凑序列化 → {@code <file>.tmp} → rename。 */
    public void writeJsonAtomic(Path file, JsonNode payload) {
        writeFileAtomic(file, Json.write(payload).getBytes(StandardCharsets.UTF_8));
    }

    /** {@code writeFileAtomic}：建父目录 → 写 tmp → {@code renameWithRetry}。 */
    public void writeFileAtomic(Path file, byte[] data) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, data);
            renameWithRetry(tmp, file, RENAME_ATTEMPTS);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** {@code writeJsonl}：一次写完（tmp + rename）。 */
    public void writeJsonl(Path file, List<? extends JsonNode> rows) {
        writeFileAtomic(file, VectorQaJsonl.render(rows).getBytes(StandardCharsets.UTF_8));
    }

    /** {@code readJsonl}：文件不可读时返回 {@code null}（区别于「文件存在但为空」的空列表）。 */
    public List<JsonNode> readJsonl(Path file) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return null;
        }
        return VectorQaJsonl.parse(text);
    }

    // ── 向量文件（对应 Node 的 writeVectors / readVectors）──

    /**
     * {@code writeVectors(dir, {dim, texts, rows})}：先<b>整份编码并校验</b>，再落两个文件
     * （{@code vectors.f32} 走二进制原子写、{@code vectors.index.json} 走 JSON 原子写）。
     *
     * <p>校验在写盘<b>之前</b>，于是维度不符时目录里不会留下半截向量文件——这一点很要紧：
     * 断点续跑（{@code embed-partial/}）合出来的段数与配置维度不一致时，宁可整份失败也不能
     * 让 {@code vectors.f32} 与 {@code vectors.index.json} 对不上（对不上时
     * {@link #readVectors} 会抛，任务从此打不开）。
     *
     * @throws IllegalArgumentException 某一行的维度与 {@code dim} 不符（文案与 Node 逐字相同）
     */
    public void writeVectors(Path dir, int dim, List<String> texts, List<double[]> rows) {
        byte[] bytes = VectorQaVectors.encode(dim, texts, rows);
        writeFileAtomic(vectorsFile(dir), bytes);
        writeJsonAtomic(vectorsIndexFile(dir), VectorQaVectors.index(dim, texts));
    }

    /**
     * {@code readVectors(dir)}：索引缺失时返回 {@code null}（调用方据此判「尚未向量化」），
     * 索引在而 {@code vectors.f32} 读不到则抛（与 Node 的 {@code readFileSync} 同语义）。
     *
     * @throws IllegalStateException    字节数与 {@code count * dim * 4} 不符
     * @throws UncheckedIOException     向量文件不存在或不可读
     */
    public VectorQaVectors.Vectors readVectors(Path dir) {
        JsonNode index = readJsonSafe(vectorsIndexFile(dir));
        if (index == null) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(vectorsFile(dir));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return VectorQaVectors.decode(bytes, index);
    }

    /**
     * {@code renameWithRetry(from, to, attempts)}。
     *
     * <p>用 {@code REPLACE_EXISTING} 而不是 {@code ATOMIC_MOVE}：POSIX 上
     * {@code Files.move} 落到 {@code rename(2)}，本身就是原子的，与 Node 的
     * {@code fs.renameSync} 同语义；而 {@code ATOMIC_MOVE} 在少数文件系统上会直接抛
     * {@code AtomicMoveNotSupportedException}，那条路径没有重试的意义。
     */
    public static void renameWithRetry(Path from, Path to, int attempts) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException error) {
                if (!transientRenameFailure(error) || attempt >= attempts) {
                    throw error;
                }
                sleepQuietly(10L * attempt);
            }
        }
    }

    private static boolean transientRenameFailure(IOException error) {
        if (error instanceof AccessDeniedException) {
            return true;
        }
        return error instanceof java.nio.file.FileSystemException && !(error instanceof NoSuchFileException);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // ── 任务生命周期 ──

    /**
     * 新建任务：先落 {@code source.xlsx}（<b>非</b>原子写，与 Node 一致），再原子写
     * {@code task.json}。
     *
     * <p>{@code task.json} 的 18 个键与顺序都是契约的一部分（前端与 golden 都按这个序读）：
     * {@code taskId, name, fileName, fileSize, sha256, createdAt, expiresAt, status, sheets,
     * suggestedConfig, config, validation, preview, embedding, runs, testsets, equivalence, error}。
     */
    public ObjectNode createTask(NewTask input) {
        long now = input.now() == null || input.now() == 0L ? now() : input.now();
        String taskId = newId("vq-");
        Path dir = taskDir(taskId);
        byte[] buffer = input.buffer() == null ? new byte[0] : input.buffer();
        try {
            Files.createDirectories(dir);
            Files.write(sourceFile(dir), buffer);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        ObjectNode task = Json.obj();
        task.put("taskId", taskId);
        task.put("name", blankToNull(input.name()) == null ? input.fileName() : input.name());
        task.put("fileName", input.fileName());
        task.put("fileSize", buffer.length);
        task.put("sha256", VectorQaIds.sha256Hex(buffer));
        task.put("createdAt", Timestamps.iso(Instant.ofEpochMilli(now)));
        task.put("expiresAt", Timestamps.iso(Instant.ofEpochMilli(now + TTL_MS)));
        task.put("status", "uploaded");
        task.set("sheets", input.sheets());
        task.set("suggestedConfig", orNull(input.suggestedConfig()));
        task.set("config", orNull(input.config()));
        task.putNull("validation");
        task.putNull("preview");
        task.putNull("embedding");
        task.set("runs", Json.arr());
        task.set("testsets", Json.arr());
        task.putNull("equivalence");
        task.putNull("error");
        writeJsonAtomic(taskFile(dir), task);
        return task;
    }

    /** {@code readTask}：ID 不合法返回 {@code null}（<b>不</b>抛），读不到也返回 {@code null}。 */
    public ObjectNode readTask(String taskId) {
        if (!VectorQaIds.validTaskId(taskId)) {
            return null;
        }
        JsonNode task = readJsonSafe(taskFile(taskDir(taskId)));
        return task instanceof ObjectNode object ? object : null;
    }

    /** {@code writeTask}：按 {@code task.taskId} 定位目录。 */
    public void writeTask(JsonNode task) {
        writeJsonAtomic(taskFile(taskDir(task.path("taskId").asText())), task);
    }

    /** {@code listTaskIds}：目录名里只留合法的任务 ID，<b>不排序</b>。 */
    public List<String> listTaskIds() {
        List<String> ids = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return ids;
        }
        try (Stream<Path> entries = Files.list(root)) {
            entries.forEach(entry -> {
                String name = entry.getFileName().toString();
                if (VectorQaIds.validTaskId(name)) {
                    ids.add(name);
                }
            });
        } catch (IOException error) {
            return new ArrayList<>();
        }
        return ids;
    }

    /** {@code listTasks}：全部任务，新的在前（按 {@code createdAt} 字符串倒序）。 */
    public List<ObjectNode> listTasks() {
        List<ObjectNode> tasks = new ArrayList<>();
        for (String id : listTaskIds()) {
            ObjectNode task = readTask(id);
            if (task != null) {
                tasks.add(task);
            }
        }
        tasks.sort(Comparator.comparing(VectorQaStore::createdAtOf).reversed());
        return tasks;
    }

    /** {@code String(t.createdAt)}：缺失是 {@code "undefined"}、null 是 {@code "null"}（JS 口径）。 */
    private static String createdAtOf(ObjectNode task) {
        JsonNode value = task.get("createdAt");
        if (value == null || value.isMissingNode()) {
            return "undefined";
        }
        if (value.isNull()) {
            return "null";
        }
        return value.isTextual() ? value.asText() : Json.write(value);
    }

    /** {@code deleteTask}：{@code rmSync(dir, {recursive:true, force:true})}。 */
    public void deleteTask(String taskId) {
        deleteRecursively(taskDir(taskId));
    }

    /**
     * {@code cloneTask}：复制原文件与配置，<b>重新开始 7 天计时</b>（方案 §7.3）。
     *
     * <p>只带 {@code fileName / sheets / suggestedConfig / config} 四样 ⇒ 克隆体的
     * {@code status} 回到 {@code uploaded}、{@code validation / preview} 是 {@code null}，
     * 而且<b>没有</b> {@code texts.json} 与向量：前端必须重新走一遍「修改配置」才能再向量化。
     * 名字加中文后缀「（副本）」。
     */
    public ObjectNode cloneTask(JsonNode task) {
        Path source = sourceFile(taskDir(task.path("taskId").asText()));
        byte[] buffer;
        try {
            buffer = Files.readAllBytes(source);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return createTask(new NewTask(
                task.path("fileName").asText(),
                buffer,
                task.get("sheets"),
                orNull(task.get("suggestedConfig")),
                task.path("name").asText() + "（副本）",
                orNull(task.get("config")),
                null));
    }

    /** {@code isExpired}：{@code createdAt} 解析不出来（含 task 为 null）一律<b>不</b>过期。 */
    public boolean isExpired(JsonNode task, long now) {
        if (task == null) {
            return false;
        }
        JsonNode createdAt = task.get("createdAt");
        Instant created = createdAt == null ? null : Timestamps.parse(createdAt.asText(null));
        if (created == null) {
            return false;
        }
        return now >= created.toEpochMilli() + TTL_MS;
    }

    /**
     * {@code pruneExpiredTasks}：到期即删整个目录；{@code isBusy} 命中的本轮跳过。
     *
     * <p>{@code task.json} 缺失或损坏时退回按<b>目录 mtime</b> 判断（上传中途崩溃留下的残留目录），
     * mtime 也读不到就不删。
     *
     * @return 已删除的任务 ID（顺序 = {@link #listTaskIds()} 的顺序，即文件系统序）
     */
    public List<String> pruneExpiredTasks(long now, Predicate<String> isBusy) {
        List<String> removed = new ArrayList<>();
        for (String id : listTaskIds()) {
            if (isBusy != null && isBusy.test(id)) {
                continue;
            }
            Path dir = taskDir(id);
            JsonNode task = readJsonSafe(taskFile(dir));
            boolean expired;
            if (task != null) {
                expired = isExpired(task, now);
            } else {
                expired = mtimeExpired(dir, now);
            }
            if (!expired) {
                continue;
            }
            try {
                deleteRecursively(dir);
                removed.add(id);
            } catch (RuntimeException error) {
                LOG.log(System.Logger.Level.ERROR, "[vector-qa] 清理过期任务失败 " + id + ": " + error.getMessage(), error);
            }
        }
        return removed;
    }

    private static boolean mtimeExpired(Path dir, long now) {
        try {
            return now >= Files.getLastModifiedTime(dir).toMillis() + TTL_MS;
        } catch (IOException error) {
            return false;
        }
    }

    /** {@code fs.rmSync(path, {recursive:true, force:true})}：不存在不报错，逐层删空。 */
    public static void deleteRecursively(Path path) {
        if (path == null) {
            return;
        }
        try {
            if (!Files.exists(path)) {
                return;
            }
            try (Stream<Path> tree = Files.walk(path)) {
                List<Path> entries = tree.sorted(Comparator.reverseOrder()).toList();
                for (Path entry : entries) {
                    try {
                        Files.deleteIfExists(entry);
                    } catch (IOException error) {
                        throw new UncheckedIOException(error);
                    }
                }
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // ── 小工具 ──

    /** {@code value || null}：JS 的 falsy（null / undefined）落成 JSON null。 */
    private static JsonNode orNull(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode() ? NullNode.getInstance() : value;
    }

    /**
     * {@code input.name || input.fileName} 的 falsy 判断。
     *
     * <p>⚠ 只兜 {@code null} 与空串——JS 的 {@code ' '} 是 <b>truthy</b>，会原样当成任务名；
     * 「trim 后为空就当没传」那条逻辑在<b>路由层</b>（{@code routes/vector-qa.js} 的
     * {@code createTask} 里 {@code body.name.trim() ? ….slice(0,100) : undefined}），
     * 批次 V7b 移植，不要挪到这里。
     */
    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
