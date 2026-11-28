package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.backend.DeployProgress;
import com.graphbuilder.core.backend.DeployRequest;
import com.graphbuilder.core.backend.GraphBackend;
import com.graphbuilder.core.backend.GraphBackends;
import com.graphbuilder.core.backend.VectorProgress;
import com.graphbuilder.core.backend.VectorStore;
import com.graphbuilder.core.deploy.GraphDeployer;
import com.graphbuilder.core.http.HttpTransport;
import com.graphbuilder.core.http.RemoteServiceException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;
import com.graphbuilder.core.json.Timestamps;
import com.graphbuilder.core.vector.VectorStores;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.spi.SshTunnelSpec;
import com.graphbuilder.server.spi.SshTunnelTransport;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.store.DataPaths;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import com.graphbuilder.server.web.OrgGraphController;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批次 2C-2c 路由面对拍的夹具：装载 {@code parity/dump-deployer.js} 的 A/D/E/F 四段 golden
 * （{@code tunnels} / {@code steps} / {@code routes} / {@code baseline}），并提供在<b>无 socket
 * 沙箱</b>里跑通这四段所需的全部假实现。
 *
 * <p>四个假实现的取舍各不相同，都是被 Node 侧的实现细节逼出来的：
 * <ul>
 *   <li>{@link FakeTunnelTransport}：{@code SshTunnelTransport} 的三个方法恰好对应 Node 的三次
 *       socket 操作（{@code net.connect} 探端口 / {@code net.createServer().listen()} 起监听 /
 *       {@code server.close()+client.end()} 收摊），因此假实现直接把这三步记成 golden 里的
 *       {@code net} / {@code ssh} 两条日志，状态机本身仍由 {@link SshTunnels} 真跑。</li>
 *   <li>{@link ScriptedBaseline}：{@code ServerBaselineReader} 的注入点，替掉 HugeGraph 客户端。</li>
 *   <li>{@link ScriptedBackend}：E 段要跑<b>真的</b> {@link GraphDeployer}（审计里的 summary 就是
 *       它的产物），只把最外层「写库」换成假实现。</li>
 *   <li>{@link ScriptedOrchestrator}：D 段反过来——要跑<b>真的</b> {@code runDeployJob} 状态机，
 *       把整个编排换成脚本化的事件流。</li>
 * </ul>
 *
 * <p>时钟、随机数、线程池全部注入：{@code deployId}、{@code startedAt / updatedAt / durationMs}
 * 与审计时间戳都要可复算，后台作业则改成<b>同步执行</b>（{@code Runnable::run}），
 * 这样「POST 返回时作业已收敛」，不必像 Node 侧那样 {@code settle(12)} 轮空转。
 */
final class DeployerRoutes {

    static final String ASSET_ID = "asset-a";
    static final String GRAPH_ID = "org/custom/asset-a/org-graph-v3";
    static final long FIXED_NOW = 1_794_129_011_123L;

    static final int TUNNEL_CASES = 3;
    static final int STEP_CASES = 8;
    static final int ROUTE_CASES = 43;
    static final int BASELINE_CASES = 4;

    private static final String RESOURCE = "/parity/deployer-routes-golden.json";
    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();
    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();
    private static final Map<String, Set<String>> DEFERRED = new LinkedHashMap<>();

    private static JsonNode golden;

    private DeployerRoutes() {
    }

    // ── golden 装载与守卫 ──

    static JsonNode golden() {
        if (golden == null) {
            try (InputStream stream = DeployerRoutes.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-deployer.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    static JsonNode section(String name) {
        JsonNode node = golden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    static void assertSectionSize(String section, int expected) {
        assertThat(section(section).size()).as("golden.%s 的用例数", section).isEqualTo(expected);
    }

    /** A 段的隧道 golden 是<b>对象</b>（{@code {exports, directUrl, ensure, singleton}}）。 */
    static ObjectNode tunnel(String name) {
        JsonNode node = section("tunnels").path(name);
        assertThat(node.isObject()).as("golden.tunnels.%s 应存在", name).isTrue();
        return (ObjectNode) node;
    }

    /** D/E/F 段的用例都是 {@code JSON.stringify} 出来的紧凑串。 */
    static ObjectNode stepCase(String name) {
        return parsed(section("steps"), "steps", name);
    }

    static ObjectNode routeCase(String name) {
        return parsed(section("routes"), "routes", name);
    }

    static ObjectNode baselineCase(String name) {
        return parsed(section("baseline"), "baseline", name);
    }

    private static ObjectNode parsed(JsonNode section, String sectionName, String name) {
        JsonNode node = section.path(name);
        assertThat(node.isTextual()).as("golden.%s.%s 应是紧凑串", sectionName, name).isTrue();
        return (ObjectNode) Json.read(node.asText());
    }

    static List<String> caseNames(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /** 显式登记「本轮不移植」的用例：清单与理由钉在测试里，漏项可见、有归期。 */
    static void defer(String section, String reason, String... names) {
        Set<String> deferred = DEFERRED.computeIfAbsent(section, key -> new LinkedHashSet<>());
        for (String name : names) {
            assertThat(section(section).has(name))
                    .as("golden.%s.%s 应存在（延期理由：%s）", section, name, reason)
                    .isTrue();
            deferred.add(name);
        }
    }

    static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = COVERED.getOrDefault(section, Set.of());
            Set<String> deferred = DEFERRED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name) && !deferred.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
        }
    }

    // ── 一次性数据目录（与 dump 脚本的 seedData / seedExtraData 逐字对应）──

    static ObjectNode template() {
        try (InputStream stream = DeployerRoutes.class.getResourceAsStream("/fixtures/template.intent.v4.json")) {
            assertThat(stream).as("fixtures/template.intent.v4.json 应存在于 server test resources").isNotNull();
            return (ObjectNode) Json.mapper().readTree(stream);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static ObjectNode sceneFixture(int index) {
        return (ObjectNode) Json.read("""
                {
                  "scene_id": "S%d",
                  "scene_type": "LEAF",
                  "semantic_definition": { "userGoal": "目标%d", "description": "描述%d" },
                  "retrieval_profile": { "aliases": ["别名%d"], "recallTermSets": ["召回%d", "召回%db"] }
                }
                """.formatted(index, index, index, index, index, index));
    }

    static ObjectNode treeDoc(String tag) {
        ArrayNode leaf1 = Json.arr();
        leaf1.add(sceneFixture(0));
        ArrayNode leaf2 = Json.arr();
        leaf2.add(sceneFixture(1));
        return (ObjectNode) Json.read("""
                {
                  "graphId": "%s",
                  "tag": "%s",
                  "nodes": [
                    { "id": "root", "type": "DOMAIN", "properties": { "func_id": "1", "title": "域" } },
                    { "id": "cat", "type": "CATEGORY", "properties": { "func_id": "1.1", "title": "类" } },
                    { "id": "leaf1", "type": "LEAF", "properties": { "func_id": "1.1.1", "title": "叶子一", "menu": "菜单A", "scenes": %s } },
                    { "id": "leaf2", "type": "LEAF", "properties": { "func_id": "1.1.2", "title": "叶子二", "menu": "菜单A", "scenes": %s } }
                  ],
                  "edges": [
                    { "source": "root", "target": "cat", "type": "has_child" },
                    { "source": "cat", "target": "leaf1", "type": "has_child" },
                    { "source": "cat", "target": "leaf2", "type": "has_child" },
                    { "source": "leaf1", "target": "leaf2", "type": "confusable_with", "properties": { "confusable_note": "口径不同" } }
                  ]
                }
                """.formatted(GRAPH_ID, tag, Json.quote(Json.write(leaf1)), Json.quote(Json.write(leaf2))));
    }

    static void seed(Path workDir) {
        Path dataDir = workDir.resolve("data");
        write(dataDir.resolve("graph-assets-registry.json"), """
                {"assets":[
                  {"assetId":"asset-a","name":"黄金资产","description":"golden fixture","createdAt":"2026-01-02T03:04:05.000Z"},
                  {"assetId":"asset-empty","name":"空资产","description":"no published version","createdAt":"2026-01-02T03:04:06.000Z"},
                  {"assetId":"asset-wrapped","name":"包裹式资产","description":"payload.document","createdAt":"2026-01-02T03:04:07.000Z"},
                  {"assetId":"asset-dangling","name":"悬空资产","description":"no template","createdAt":"2026-01-02T03:04:08.000Z"},
                  {"assetId":"asset-broken","name":"损坏资产","description":"corrupt manifest","createdAt":"2026-01-02T03:04:09.000Z"}
                ],"builtinMeta":{}}""");

        Path base = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve(ASSET_ID);
        write(base.resolve("template.json"), Json.write(template()));
        write(base.resolve("org-graph-v1.json"), Json.write(treeDoc("v1")));
        write(base.resolve("org-graph-v2.json"), Json.write(treeDoc("v2")));
        write(base.resolve("org-graph-manifest.json"), """
                {"asset_id":"asset-a","active_version":"org-graph-v2","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json","published_at":"2026-02-01T00:00:00.000Z"},
                  {"version":"org-graph-v2","file":"org-graph-v2.json","published_at":"2026-02-02T00:00:00.000Z"},
                  {"version":"org-graph-v9","file":"org-graph-v9.json","published_at":"2026-02-09T00:00:00.000Z"}
                ],"deployedVersions":{"hg-remote":{"version":"org-graph-v1","deployId":"deploy-prev-1",
                  "graphId":"%s","mode":"full","at":"2026-03-01T00:00:00.000Z"}},"auditLog":[]}"""
                .formatted(GRAPH_ID));
        write(base.resolve("drafts").resolve("org-graph-draft.json"), Json.write(treeDoc("draft")));

        Path empty = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-empty");
        write(empty.resolve("template.json"), Json.write(template()));
        write(empty.resolve("org-graph-manifest.json"),
                "{\"asset_id\":\"asset-empty\",\"active_version\":null,\"versions\":[]}");

        Path dangling = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-dangling");
        write(dangling.resolve("org-graph-manifest.json"), """
                {"asset_id":"asset-dangling","active_version":"org-graph-v77","versions":[
                  {"version":"org-graph-v1","file":"org-graph-v1.json"}]}""");
        write(dangling.resolve("org-graph-v1.json"), Json.write(treeDoc("dangling")));
        write(dangling.resolve("drafts").resolve("org-graph-draft.json"), Json.write(treeDoc("dangling-draft")));

        Path broken = dataDir.resolve("graphs").resolve("org").resolve("custom").resolve("asset-broken");
        write(broken.resolve("org-graph-manifest.json"), "{ 这不是 JSON");

        write(workDir.resolve("fake_id_rsa"), "FAKE-PRIVATE-KEY\n");
    }

    private static void write(Path file, String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * 复现「校准之后版本文件才消失」的竞态：{@code reconcileManifests()} 在模块加载时就会把
     * 缺文件的版本剔掉，所以 {@code ORG_GRAPH_VERSION_FILE_MISSING} 正常路径不可达，
     * 必须手工把 v9 塞回 manifest（dump 脚本的 {@code raceCase}）。
     */
    static void reAddVersion(Path workDir, String version, String file) {
        Path manifestFile = workDir.resolve("data").resolve("graphs").resolve("org").resolve("custom")
                .resolve(ASSET_ID).resolve("org-graph-manifest.json");
        ObjectNode manifest = (ObjectNode) Json.read(manifestFile);
        ObjectNode entry = Json.obj();
        entry.put("version", version);
        entry.put("file", file);
        entry.put("published_at", "2026-02-09T00:00:00.000Z");
        ((ArrayNode) manifest.get("versions")).add(entry);
        write(manifestFile, Json.write(manifest));
    }

    // ── env ──

    /** golden 里记的 env（值可能带 {@code <work>} 占位）→ 真环境变量映射。 */
    static Map<String, String> envOf(JsonNode envNode, Path workDir) {
        Map<String, String> env = new LinkedHashMap<>();
        envNode.fields().forEachRemaining(entry ->
                env.put(entry.getKey(), entry.getValue().asText().replace("<work>", workDir.toString())));
        return env;
    }

    /** dump 脚本的 {@code DEPLOY_ENV_OK}：三通道全配直连 URL，因此一个隧道都不用建。 */
    static Map<String, String> deployEnvOk() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("NEO4J_DEPLOY_URL", "bolt://golden-neo4j:7687");
        env.put("NEO4J_DEPLOY_USER", "golden-user");
        env.put("NEO4J_DEPLOY_PASSWORD", "golden-password");
        env.put("HUGEGRAPH_DEPLOY_URL", "http://golden-hg:8080");
        env.put("HUGEGRAPH_DEPLOY_USER", "hg-user");
        env.put("HUGEGRAPH_DEPLOY_PASSWORD", "hg-password");
        env.put("MILVUS_URL", "http://golden-mv:19530");
        env.put("MILVUS_TOKEN", "mv-token");
        env.put("MILVUS_USER", "mv-user");
        env.put("MILVUS_PASSWORD", "mv-password");
        return env;
    }

    // ── 假实现 ──

    /**
     * 假 SSH 传输层。日志形状与 dump 脚本的 {@code installNetFake} / {@code installSsh2Fake} 一致：
     * {@code net} 记 {@code connect / listen / server.close}，{@code ssh} 记 connectCfg 与
     * {@code client.end}。
     *
     * <p>{@code hasDebug} 恒为 false 是<b>照抄 Node 假实现的口径</b>：Node 把 debug 钩子挂在
     * {@code new Client({debug})} 上，而假 ssh2 只记录 {@code connect(cfg)} 的入参，
     * 因此 golden 里这一项结构性地永远是 false。Java 侧真正的 debug 判定由
     * {@link SshTunnelsTest#debugFlagIsStrictStringEquality} 单独钉住。
     */
    static final class FakeTunnelTransport implements SshTunnelTransport {

        final ArrayNode net = Json.arr();
        final ArrayNode ssh = Json.arr();
        String listenMode = "fail";
        boolean connectFails;

        @Override
        public boolean isPortOpen(int port) {
            ObjectNode entry = Json.obj();
            entry.put("op", "connect");
            entry.put("port", port);
            entry.put("host", "127.0.0.1");
            net.add(entry);
            // Node 的假 socket 恒 emit('error') → isPortOpen 恒 false
            return false;
        }

        @Override
        public Session connect(SshTunnelSpec spec) throws IOException {
            if (connectFails) {
                throw new IOException("connect EPERM");
            }
            ObjectNode entry = Json.obj();
            entry.put("host", spec.host());
            entry.put("port", spec.port());
            entry.put("username", spec.username());
            entry.put("readyTimeout", spec.readyTimeoutMillis());
            entry.put("keepaliveInterval", spec.keepaliveIntervalMillis());
            boolean hasKey = spec.usesKeyFile();
            entry.put("hasPrivateKey", hasKey);
            if (hasKey) {
                entry.put("privateKeyText", readKey(spec.keyFile()));
            } else {
                entry.put("password", spec.password());
            }
            entry.put("hasDebug", false);
            ssh.add(entry);
            return new FakeSession();
        }

        private static String readKey(String keyFile) {
            try {
                return Files.readString(Path.of(keyFile), StandardCharsets.UTF_8);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }

        /**
         * 假会话。{@code registered} 对应 Node 的 {@code tunnel = {client, server, ...}}：
         * 只有 listen 成功后 server 才登记进单例，{@code destroyTunnel()} 才会调
         * {@code server.close()}；listen 失败那条路径只调 {@code client.end()}。
         */
        private final class FakeSession implements Session {

            private boolean registered;

            /**
             * 恒 {@code false}，逐字对齐 Node 的假 {@code net.createServer}：它返回的是个
             * 裸 {@code EventEmitter}，<b>没有 {@code listening} 属性</b>，于是 s4 起
             * {@code ensureRemoteTunnel} 的存活校验每次都判「监听已消失」→ 销毁重建。
             * golden 的 {@code tunnels.*.singleton} 因此记了三轮 connect/listen/server.close，
             * 这里返回 {@code true} 就会少一轮。
             */
            @Override
            public boolean isListening() {
                return false;
            }

            @Override
            public void listen(int listenPort, String bindHost) throws IOException {
                ObjectNode entry = Json.obj();
                entry.put("op", "listen");
                entry.put("port", listenPort);
                entry.put("host", bindHost);
                net.add(entry);
                if (!"ok".equals(listenMode)) {
                    throw new java.net.BindException("listen EADDRINUSE");
                }
                registered = true;
            }

            @Override
            public void close() {
                if (registered) {
                    ObjectNode closed = Json.obj();
                    closed.put("op", "server.close");
                    net.add(closed);
                }
                ObjectNode end = Json.obj();
                end.put("op", "client.end");
                ssh.add(end);
            }
        }
    }

    /** {@code hgClientScript} / {@code neoStateScript} 的合流：基线回读的假数据源。 */
    static final class ScriptedBaseline implements ServerBaselineReader.BaselineSourceFactory {

        final List<String> calls = new ArrayList<>();
        /** {@code readGraphState} 收到的 opts（键序 {@code uri,user,password,graphId}），不进 golden。 */
        final List<String> neo4jCalls = new ArrayList<>();
        ObjectNode script = Json.obj();
        String error;
        boolean neo4jThrows = true;
        ObjectNode neo4jState;

        /** {@code resetBaseline()}：两个通道都读不到基线（HugeGraph 库空，Neo4j 读取抛错）。 */
        void reset() {
            script = (ObjectNode) Json.read("{\"vertices\":[],\"edges\":[]}");
            error = null;
            neo4jThrows = true;
            neo4jState = null;
        }

        /** {@code populatedServer()}：服务器上有数据，能还原出基线文档。 */
        void populated() {
            ObjectNode populated = Json.obj();
            populated.set("vertices", baselineVertices());
            populated.set("edges", baselineEdges());
            populated.set("SceneText", baselineSceneTexts());
            populated.set("Scene", baselineScenes());
            script = populated;
            error = null;
        }

        void throwing(String message) {
            script = Json.obj();
            error = message;
        }

        /** {@code neoStateScript = {state: 四个空数组}}：Neo4j 库是空的。 */
        void neo4jEmpty() {
            neo4jThrows = false;
            neo4jState = neo4jState(Json.arr(), Json.arr(), Json.arr(), Json.arr());
        }

        /** {@code neoStateScript = {state: baseline*()}}：Neo4j 库里有数据，能还原出基线文档。 */
        void neo4jPopulated() {
            neo4jThrows = false;
            neo4jState = neo4jState(baselineVertices(), baselineEdges(),
                    baselineSceneTexts(), baselineScenes());
        }

        /** {@code remote} 通道的假 {@code readGraphState}；抛错文案与 dump 脚本的隔离罩同源。 */
        ServerBaselineReader.Neo4jStateReader neo4jReader() {
            return opts -> {
                neo4jCalls.add(Json.stringify(opts));
                if (neo4jThrows) {
                    throw new RuntimeException("Neo4j 基线读取未移植");
                }
                return neo4jState == null ? neo4jState(Json.arr(), Json.arr(), Json.arr(), Json.arr())
                        : neo4jState;
            };
        }

        private static ObjectNode neo4jState(JsonNode nodes, JsonNode edges,
                                             JsonNode sceneTexts, JsonNode scenes) {
            ObjectNode state = Json.obj();
            state.set("nodes", nodes);
            state.set("edges", edges);
            state.set("sceneTexts", sceneTexts);
            state.set("scenes", scenes);
            return state;
        }

        @Override
        public ServerBaselineReader.BaselineSource open(JsonNode opts) {
            ObjectNode create = Json.obj();
            // Node 记的是 {url: opts.url, graph: ..., ...}：opts.url 为 undefined 时
            // JSON.stringify 会把整个键丢掉，所以这里也必须跳过不存在的键（而不是记成 null）
            for (String key : List.of("url", "graph", "graphspace", "user", "password", "apiStyle")) {
                if (opts.has(key)) {
                    create.set(key, opts.get(key));
                }
            }
            calls.add(Json.stringify(create));
            return new ServerBaselineReader.BaselineSource() {

                @Override
                public ArrayNode readVertices(String label, String graphId) {
                    ObjectNode call = Json.obj();
                    call.put("op", "readVertices");
                    call.put("label", label);
                    call.put("graphId", graphId);
                    calls.add(Json.stringify(call));
                    failIfScripted();
                    JsonNode rows = "FunctionNode".equals(label) ? script.get("vertices") : script.get(label);
                    return JsonValues.isArray(rows) ? (ArrayNode) rows : Json.arr();
                }

                @Override
                public ArrayNode readEdges(String graphId, JsonNode edgeLabels) {
                    ObjectNode call = Json.obj();
                    call.put("op", "readEdges");
                    call.put("graphId", graphId);
                    call.set("edgeLabels", edgeLabels);
                    calls.add(Json.stringify(call));
                    failIfScripted();
                    JsonNode rows = script.get("edges");
                    return JsonValues.isArray(rows) ? (ArrayNode) rows : Json.arr();
                }

                private void failIfScripted() {
                    if (error != null) {
                        throw new RuntimeException(error);
                    }
                }
            };
        }
    }

    static ArrayNode baselineVertices() {
        return (ArrayNode) Json.read("""
                [
                  { "id": "g:node:DOMAIN:root0001", "biz_id": "DOMAIN:root0001", "node_type": "DOMAIN", "func_id": "1", "title": "域", "menu": "菜单" },
                  { "id": "g:node:CATEGORY:cat00001", "biz_id": "CATEGORY:cat00001", "node_type": "CATEGORY", "func_id": "1.1", "title": "类" },
                  { "id": "g:leaf:010101", "biz_id": "LEAF:010101", "node_type": "LEAF", "func_id": "1.1.1", "title": "叶子一", "menu": "菜单A" },
                  { "id": "g:leaf:010102", "biz_id": "LEAF:010102", "node_type": "LEAF", "func_id": "1.1.2", "title": "叶子二旧标题", "menu": "菜单A" },
                  { "id": "g:leaf:withscene", "biz_id": "LEAF:withscene", "node_type": "LEAF", "func_id": "55", "title": "有场景" }
                ]
                """);
    }

    static ArrayNode baselineEdges() {
        return (ArrayNode) Json.read("""
                [
                  { "label": "HAS_CHILD", "OUT": { "id": "g:node:DOMAIN:root0001" }, "IN": { "id": "g:node:CATEGORY:cat00001" } },
                  { "label": "HAS_CHILD", "OUT": { "id": "g:node:CATEGORY:cat00001" }, "IN": { "id": "g:leaf:010101" } },
                  { "label": "HAS_CHILD", "OUT": { "id": "g:node:CATEGORY:cat00001" }, "IN": { "id": "g:leaf:010102" } },
                  { "label": "CONFUSABLE_WITH", "OUT": { "id": "g:leaf:010101" }, "IN": { "id": "g:leaf:010102" }, "confusable_note": "旧口径" },
                  { "label": "HAS_SCENE", "OUT": { "id": "g:leaf:withscene" }, "IN": { "id": "g:scene:55:0" } }
                ]
                """);
    }

    static ArrayNode baselineScenes() {
        return (ArrayNode) Json.read("""
                [{ "id": "g:scene:55:0", "scene_type": "QUERY", "scene_index": 0, "leaf_ref": "g:leaf:withscene" }]
                """);
    }

    static ArrayNode baselineSceneTexts() {
        return (ArrayNode) Json.read("""
                [
                  { "id": "g:st:55:0:title_description:0", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "title_description", "text": "查卡号：卡号是多少" },
                  { "id": "g:st:55:0:alias:0", "leaf_ref": "g:leaf:withscene", "scene_ref": "g:scene:55:0", "text_kind": "alias", "text": "卡号查询" }
                ]
                """);
    }

    /** {@code backendScript}：null 表示用默认 summary；否则给出 summary 或抛错。 */
    static final class ScriptedBackend {

        ObjectNode summary;
        RuntimeException failure;
    }

    /** dump 脚本的 {@code makeFakeBackend}（只留 E 段用得到的那半：默认事件流 + 默认 summary）。 */
    static final class FakeGraphBackend implements GraphBackend {

        private final String id;
        private final ScriptedBackend script;

        FakeGraphBackend(String id, ScriptedBackend script) {
            this.id = id;
            this.script = script;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ObjectNode capabilities() {
            ObjectNode capabilities = Json.obj();
            boolean neo4j = "neo4j".equals(id);
            capabilities.put("nativeVector", neo4j);
            capabilities.put("multiLabel", neo4j);
            capabilities.put("externalVector", !neo4j);
            return capabilities;
        }

        @Override
        public ObjectNode deployDocument(DeployRequest request) {
            if (script != null && script.failure != null) {
                throw script.failure;
            }
            DeployProgress progress = DeployProgress.orNoop(request.onProgress());
            progress.onProgress("connecting", Json.obj());
            progress.onProgress("done", Json.obj());
            if (script != null && script.summary != null) {
                return script.summary;
            }
            ObjectNode summary = Json.obj();
            summary.put("backend", id);
            ObjectNode written = Json.obj();
            written.put("vertices", 4);
            written.put("edges", 4);
            summary.set("written", written);
            return summary;
        }
    }

    /** 假向量库：E 段的假后端不调用它，注册只是为了让 {@code resolveVectorStore} 不去建真客户端。 */
    static final class FakeVectorStore implements VectorStore {

        private final String id;

        FakeVectorStore(String id) {
            this.id = id;
        }

        @Override
        public String provider() {
            return id;
        }

        @Override
        public String mode() {
            return "ann";
        }

        @Override
        public boolean external() {
            return !"neo4j-native".equals(id);
        }

        @Override
        public ObjectNode capabilities() {
            ObjectNode capabilities = Json.obj();
            capabilities.put("ann", true);
            return capabilities;
        }

        @Override
        public ObjectNode ensure(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public ObjectNode upsert(ObjectNode args, VectorProgress progress) {
            return Json.obj();
        }

        @Override
        public double count(ObjectNode args) {
            return 0d;
        }

        @Override
        public ObjectNode pruneStale(ObjectNode args) {
            return Json.obj();
        }

        @Override
        public void close() {
            // 无资源
        }
    }

    /**
     * D 段的脚本化编排器：替掉整个 {@code deployGraph}，只按脚本推进时钟、发事件、给结果。
     *
     * <p>{@code calls} 的形状与 dump 脚本 {@code installRouteDeployGraph} 记录的完全一致，
     * 其中 {@code droppedKeys} 钉住 {@code runDeployJob} 有没有把 {@code baseMaterialsByTarget}
     * 与 {@code baseSources} 透传给编排层——漏传会让增量 diff 拿不到基线素材，
     * {@code vectors.added/changed} 恒为空，SceneText 一条都写不进去。
     */
    static final class ScriptedOrchestrator implements DeployOrchestrator {

        final List<String> calls = new ArrayList<>();
        private final AtomicLong clock;
        private ObjectNode script = Json.obj();

        ScriptedOrchestrator(AtomicLong clock) {
            this.clock = clock;
        }

        void script(ObjectNode script) {
            this.script = script == null ? Json.obj() : script;
        }

        @Override
        public ObjectNode deployGraph(JsonNode opts, java.util.function.Consumer<ObjectNode> onProgress) {
            clock.addAndGet(script.path("advance").asLong(0L));
            ObjectNode call = Json.obj();
            call.put("graphId", JsonValues.jsString(opts.get("graphId")));
            ArrayNode targetIds = Json.arr();
            ArrayNode targetShape = Json.arr();
            for (JsonNode target : opts.path("targets")) {
                targetIds.add(target.path("id").isMissingNode() || target.path("id").isNull()
                        ? NullNode.getInstance() : target.path("id"));
                targetShape.add(Json.stringify(target));
            }
            call.set("targetIds", targetIds);
            call.set("targetShape", targetShape);
            call.put("mode", JsonValues.jsString(opts.get("mode")));
            call.put("hasTemplate", JsonValues.truthy(opts.get("template")));
            JsonNode baseDocuments = opts.get("baseDocuments");
            if (JsonValues.truthy(baseDocuments)) {
                ArrayNode keys = Json.arr();
                baseDocuments.fieldNames().forEachRemaining(keys::add);
                call.set("baseDocumentKeys", keys);
            } else {
                call.putNull("baseDocumentKeys");
            }
            ArrayNode dropped = Json.arr();
            for (String key : List.of("baseMaterialsByTarget", "baseSources")) {
                if (opts.has(key)) {
                    dropped.add(key);
                }
            }
            call.set("droppedKeys", dropped);
            call.put("hasOnProgress", onProgress != null);
            calls.add(Json.stringify(call));

            java.util.function.Consumer<ObjectNode> progress = onProgress == null ? event -> {
            } : onProgress;
            for (JsonNode event : script.path("events")) {
                progress.accept((ObjectNode) event);
            }
            String reject = script.path("reject").isTextual() ? script.path("reject").asText() : null;
            if (reject != null) {
                throw new RuntimeException(reject);
            }
            if (script.has("result")) {
                return (ObjectNode) script.get("result");
            }
            ObjectNode results = Json.obj();
            for (JsonNode target : opts.path("targets")) {
                ObjectNode ok = Json.obj();
                ok.put("status", "ok");
                ObjectNode summary = Json.obj();
                summary.put("backend", JsonValues.jsString(target.get("backend")));
                ok.set("summary", summary);
                results.set(JsonValues.jsString(target.get("id")), ok);
            }
            ObjectNode result = Json.obj();
            result.put("graphId", JsonValues.jsString(opts.get("graphId")));
            result.set("results", results);
            result.put("failed", false);
            result.set("failures", Json.arr());
            return result;
        }
    }

    // ── 跑批夹具 ──

    /** 一次用例的完整装配：真 {@link DeployService} + 真 {@link SshTunnels} + 假外围。 */
    static final class Harness {

        final Path workDir;
        final AtomicLong clock = new AtomicLong(FIXED_NOW);
        final AtomicInteger randomCalls = new AtomicInteger();
        final FakeTunnelTransport transport = new FakeTunnelTransport();
        final ScriptedBaseline baseline = new ScriptedBaseline();
        final ScriptedBackend backendScript = new ScriptedBackend();
        final DeployProgressRegistry progress = new DeployProgressRegistry();
        final GraphBuilderProperties properties;
        final AssetRegistryStore registry;
        final AssetStore assetStore;
        final DeployTargets targets;
        final SshTunnels tunnels;
        final ScriptedOrchestrator scripted;
        final GraphDeployer deployer;
        final DeployService service;
        final OrgGraphController controller;
        /** 当前生效的编排器；{@link DeployService} 拿到的是读这个字段的间接 lambda，因此可热切。 */
        DeployOrchestrator current;

        Harness(Path workDir, Map<String, String> env) {
            this.workDir = workDir;
            seed(workDir);
            this.properties = DeployRoutes.properties(env);
            // Node 侧 DATA_DIR == workDir/data（沙箱副本的 __dirname/../data），Java 侧必须显式指过去
            this.properties.setDataDir(workDir.resolve("data"));
            DataPaths paths = new DataPaths(properties);
            this.registry = new AssetRegistryStore(paths);
            this.assetStore = new AssetStore(paths, properties);
            // Node 在 routes/org-graph.js 加载时跑一次 reconcileManifests()，Java 侧对应启动校准
            this.registry.reconcileManifests(assetStore);
            this.targets = new DeployTargets(properties.getDeploy());
            this.tunnels = new SshTunnels(properties.getDeploy(), transport);
            ServerBaselineReader baselineReader = new ServerBaselineReader(
                    properties.getDeploy(), targets, tunnels, baseline, baseline.neo4jReader());
            baseline.reset();

            HttpTransport forbidden = request -> {
                throw new AssertionError("对拍夹具不应发起真实 HTTP 请求: " + request.url());
            };
            GraphBackends backends = new GraphBackends(forbidden, Map.of());
            backends.registerBackend("hugegraph", new FakeGraphBackend("hugegraph", backendScript));
            backends.registerBackend("neo4j", new FakeGraphBackend("neo4j", backendScript));
            VectorStores vectorStores = new VectorStores(forbidden, Map.of());
            vectorStores.registerVectorStore("milvus", new FakeVectorStore("milvus"));
            vectorStores.registerVectorStore("neo4j-native", new FakeVectorStore("neo4j-native"));
            this.deployer = new GraphDeployer(paths.dataDir(), backends, vectorStores,
                    DeployerRoutes::fakeEmbed, () -> {
                    });
            this.scripted = new ScriptedOrchestrator(clock);
            this.current = this.deployer::deployGraph;
            this.service = new DeployService(properties, registry, assetStore, targets, progress, tunnels,
                    baselineReader, (opts, onProgress) -> current.deployGraph(opts, onProgress), clock::get,
                    () -> {
                        randomCalls.incrementAndGet();
                        return 0.5d;
                    },
                    Runnable::run);
            this.controller = DeployRoutes.controller(service);
        }

        /** D 段：把编排换成脚本化事件流。 */
        Harness scripted(String scriptJson) {
            scripted.script(scriptJson == null ? null : (ObjectNode) Json.read(scriptJson));
            current = scripted;
            return this;
        }

        /** E 段：真编排（{@link GraphDeployer} + 假后端）。 */
        Harness realOrchestrator() {
            current = deployer::deployGraph;
            return this;
        }

        ObjectNode manifestAfter() {
            Path manifestFile = workDir.resolve("data").resolve("graphs").resolve("org").resolve("custom")
                    .resolve(ASSET_ID).resolve("org-graph-manifest.json");
            ObjectNode manifest = (ObjectNode) Json.read(manifestFile);
            ObjectNode record = Json.obj();
            JsonNode deployedVersions = manifest.get("deployedVersions");
            record.set("deployedVersions", JsonValues.truthy(deployedVersions) ? deployedVersions : NullNode.getInstance());
            JsonNode auditLog = manifest.get("auditLog");
            JsonNode audit = JsonValues.isArray(auditLog) && auditLog.size() > 0
                    ? auditLog.get(auditLog.size() - 1) : NullNode.getInstance();
            if (JsonValues.isObject(audit)) {
                // appendAudit 的 at 走 Timestamps.now()（不可注入）；Node 侧同一时刻的
                // Date.now() 就是本夹具的 clock，因此按 clock 复原后逐字节可比。
                ((ObjectNode) audit).put("at", Timestamps.iso(Instant.ofEpochMilli(clock.get())));
            }
            record.set("audit", audit);
            return record;
        }
    }

    /** 假 embedder：{@code texts.map((text, i) => [1, 0.5 + i, 0.25])}（与 core 夹具同款）。 */
    private static JsonNode fakeEmbed(List<String> texts,
                                      com.graphbuilder.core.embedding.EmbeddingProgress progress) {
        if (progress != null) {
            progress.onProgress(texts.size(), texts.size());
        }
        ArrayNode vectors = Json.arr();
        for (int index = 0; index < texts.size(); index += 1) {
            ArrayNode vector = Json.arr();
            Json.putNumber(vector, 1d);
            Json.putNumber(vector, 0.5d + index);
            Json.putNumber(vector, 0.25d);
            vectors.add(vector);
        }
        return vectors;
    }

    static Harness harness(Path workDir, Map<String, String> env) {
        return new Harness(workDir, env);
    }

    // ── 路由调用与响应封装 ──

    /** {@code routeRecord(response)}：{@code {status, envelopeKeys, data, error}}。 */
    static ObjectNode routeRecord(int status, ObjectNode envelope, Path workDir) {
        ObjectNode record = Json.obj();
        record.put("status", status);
        if (envelope == null) {
            record.putNull("envelopeKeys");
            record.putNull("data");
            record.putNull("error");
            return record;
        }
        ArrayNode keys = Json.arr();
        envelope.fieldNames().forEachRemaining(keys::add);
        record.put("envelopeKeys", Json.stringify(keys));
        record.put("data", envelope.has("data") ? scrub(Json.stringify(envelope.get("data")), workDir) : null);
        record.put("error", envelope.has("error") ? scrub(Json.stringify(envelope.get("error")), workDir) : null);
        return record;
    }

    /** 一次路由调用的结果：HTTP 状态 + 响应壳。 */
    record Call(int status, ObjectNode envelope) {
    }

    /**
     * 直接调控制器方法（沙箱里没有 servlet 容器），异常经 {@link GlobalExceptionHandler} 渲染，
     * 与既有端点测试同一套路。
     */
    static Call call(Harness harness, String method, String url, ObjectNode body) {
        Map<String, String> query = queryOf(url);
        try {
            // 控制器方法本身就返回响应壳（Api.ok(...)），这里不能再包一层
            ObjectNode envelope;
            if ("POST".equals(method)) {
                envelope = harness.controller.deployGraph(body, query.get("asset"));
            } else {
                envelope = harness.controller.deployPreview(query.get("asset"), query.get("version"),
                        query.containsKey("targets") ? query.get("targets") : null);
            }
            return new Call(200, envelope);
        } catch (RuntimeException failure) {
            ResponseEntity<ObjectNode> rendered = render(failure);
            return new Call(rendered.getStatusCode().value(), rendered.getBody());
        }
    }

    private static ResponseEntity<ObjectNode> render(RuntimeException failure) {
        if (failure instanceof com.graphbuilder.core.error.GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (failure instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(failure);
    }

    /**
     * 解析查询串。刻意<b>不做</b>百分号解码之外的加工：{@code targets=} 与「没有 targets 参数」
     * 在 Node 侧是两个值（{@code ''} 与 {@code null}），前者会走 {@code || 'remote,hg-remote'}
     * 回落、后者也是——但 {@code containsKey} 的差别必须保留，供用例区分两种入参形态。
     */
    static Map<String, String> queryOf(String url) {
        Map<String, String> query = new LinkedHashMap<>();
        int mark = url.indexOf('?');
        if (mark < 0) {
            return query;
        }
        for (String pair : url.substring(mark + 1).split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            query.put(decode(key), decode(value));
        }
        return query;
    }

    private static String decode(String value) {
        return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    static String scrub(String text, Path workDir) {
        return text == null ? null : text.replace(workDir.toString(), "<work>");
    }

    static ObjectNode envelopeData(Call call) {
        return call.envelope() == null ? null : (ObjectNode) call.envelope().get("data");
    }

    /** {@code Object.assign(new Error(msg), {summary})} 的等价物。 */
    static RemoteServiceException failureWithSummary(String message, JsonNode summary) {
        return new RemoteServiceException("Error", null, message).withSummary(summary);
    }
}
