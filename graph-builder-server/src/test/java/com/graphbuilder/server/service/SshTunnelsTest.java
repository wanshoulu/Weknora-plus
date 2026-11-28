package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.spi.SshTunnelSpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 三条 SSH 隧道（{@code tools/neo4j-ssh-tunnel.js} / {@code hugegraph-ssh-tunnel.js} /
 * {@code milvus-ssh-tunnel.js}）对 {@link SshTunnels} 的移植对拍，逐场景对齐
 * {@code parity/dump-deployer.js} A 段在 Node 版上实跑产出的 golden。
 *
 * <p>A 段的三个子段各自钉住一层：
 * <ul>
 *   <li>{@code exports}：Node 三份文件各有 3 个模块导出，Java 收成一个类后靠
 *       {@link #EXPORT_TO_JAVA} 显式映射 + 反射断言「一个都没丢」。刻意不做字符串比对——
 *       {@code ensureRemoteTunnel} 与 {@code ensureNeo4jTunnel} 是同一件事的两个名字，
 *       映射表本身就是文档。</li>
 *   <li>{@code directUrl}：{@code String(env.X || '').trim().replace(/\/+$/, '')}，
 *       纯函数，8 组入参含「纯斜杠」这种边界。</li>
 *   <li>{@code ensure} + {@code singleton}：状态机（直连优先 → 读配置 → 单例复用<b>并校验监听存活</b>
 *       → 端口占用复用 → 建连 → 监听失败仅在端口已占用时视为已有隧道 → 登记单例）。socket 由
 *       {@link DeployerRoutes.FakeTunnelTransport} 顶掉，状态机本身真跑。
 *       ⚠ hugegraph / milvus 的 {@code singleton} 有一处<b>登记的刻意偏离</b>，见
 *       {@link #withLivenessRebuild}。</li>
 * </ul>
 *
 * <p><b>沙箱里没有 socket</b>，因此 SSHD 传输层本身不做运行时对拍（登记在
 * docs/03-parity-testing.md 的偏离台账）；这里对拍的是 {@link SshTunnelSpec} 的组装口径与
 * 状态机顺序——golden 的 {@code ssh[]} 日志逐字段记录了 Node 传给 {@code ssh2} 的
 * {@code connectCfg}，Java 侧对应传给 SPI 的 spec。
 */
@DisplayName("SSH 隧道三通道：exports / directUrl / ensure / 单例复用")
class SshTunnelsTest {

    /** golden.tunnels 的键序 == dump 脚本 TUNNEL_SPECS 的顺序。 */
    private static final List<String> CHANNEL_NAMES = List.of("neo4j", "hugegraph", "milvus");

    /** Neo4j 比另两个通道多 debugFlag / debugFlagOff 两组（Node 只有它有 NEO4J_SSH_DEBUG 开关）。 */
    private static final int NEO4J_ENSURE_CASES = 13;
    private static final int OTHER_ENSURE_CASES = 11;

    /** Node 模块导出名 → {@link SshTunnels} 的 Java 方法名。 */
    private static final Map<String, String> EXPORT_TO_JAVA = exportToJava();

    /**
     * directUrl 段的 8 组入参：键 == golden 的 caseName（顺序也一致），
     * 值 == Node 侧塞进 env 的原始文本，null 表示「这个键根本不存在」。
     */
    private static final Map<String, String> DIRECT_URL_INPUTS = directUrlInputs();

    private static final Map<String, Channel> CHANNELS = channels();

    @TempDir
    Path workDir;

    @BeforeEach
    void setUp() {
        // keyFile 用例的 env 指向 <work>/fake_id_rsa，seed 会把它写出来
        DeployerRoutes.seed(workDir);
    }

    // ── exports ──

    @Test
    @DisplayName("A 段守卫：三通道齐备，Node 的每个模块导出都映射到 SshTunnels 的公开无参方法")
    void everyNodeExportHasItsJavaCounterpart() {
        DeployerRoutes.assertSectionSize("tunnels", DeployerRoutes.TUNNEL_CASES);
        assertThat(DeployerRoutes.caseNames("tunnels")).isEqualTo(CHANNEL_NAMES);
        for (String name : CHANNEL_NAMES) {
            List<String> exports = textList(DeployerRoutes.tunnel(name).get("exports").asText());
            assertThat(exports).as("golden.tunnels.%s.exports", name).hasSize(3);
            for (String nodeExport : exports) {
                assertThat(EXPORT_TO_JAVA)
                        .as("golden.tunnels.%s.exports 里的 %s 应有 Java 对应物", name, nodeExport)
                        .containsKey(nodeExport);
                assertPublicNoArgMethod(EXPORT_TO_JAVA.get(nodeExport));
            }
            DeployerRoutes.markCovered("tunnels", name);
        }
    }

    // ── directUrl ──

    @Test
    @DisplayName("directUrl 8 组：trim + 去尾部斜杠，纯斜杠归空串，未配置归空串")
    void directUrlMatchesGolden() {
        for (String name : CHANNEL_NAMES) {
            Channel channel = CHANNELS.get(name);
            JsonNode goldenDirect = DeployerRoutes.tunnel(name).get("directUrl");
            assertThat(fieldNames(goldenDirect))
                    .as("golden.tunnels.%s.directUrl 的用例清单", name)
                    .isEqualTo(mapKeys(DIRECT_URL_INPUTS));
            for (Map.Entry<String, String> entry : DIRECT_URL_INPUTS.entrySet()) {
                Map<String, String> env = new LinkedHashMap<>();
                if (entry.getValue() != null) {
                    env.put(channel.directKey(), entry.getValue());
                }
                String actual = tunnels(env).directUrl(channel.descriptor());
                assertThat(actual)
                        .as("golden.tunnels.%s.directUrl.%s", name, entry.getKey())
                        .isEqualTo(goldenDirect.get(entry.getKey()).asText());
            }
        }
    }

    // ── ensure ──

    @Test
    @DisplayName("ensure 35 组：{env,listenMode,ok,value,error,net,ssh} 与 golden 逐字节一致")
    void ensureMatchesGolden() {
        int total = 0;
        for (String name : CHANNEL_NAMES) {
            Channel channel = CHANNELS.get(name);
            JsonNode cases = DeployerRoutes.tunnel(name).get("ensure");
            List<String> caseNames = fieldNames(cases);
            assertThat(caseNames)
                    .as("golden.tunnels.%s.ensure 的用例数", name)
                    .hasSize("neo4j".equals(name) ? NEO4J_ENSURE_CASES : OTHER_ENSURE_CASES);
            for (String caseName : caseNames) {
                total += 1;
                String expected = cases.get(caseName).asText();
                ObjectNode goldenRecord = (ObjectNode) Json.read(expected);
                DeployerRoutes.FakeTunnelTransport transport = new DeployerRoutes.FakeTunnelTransport();
                transport.listenMode = goldenRecord.get("listenMode").asText();
                Map<String, String> env = DeployerRoutes.envOf(goldenRecord.get("env"), workDir);
                SshTunnels tunnels = tunnels(env, transport);

                ObjectNode record = Json.obj();
                record.set("env", goldenRecord.get("env"));
                record.put("listenMode", goldenRecord.get("listenMode").asText());
                String value = null;
                String message = null;
                try {
                    value = tunnels.ensure(channel.descriptor());
                } catch (RuntimeException failure) {
                    message = failure.getMessage();
                }
                boolean ok = message == null;
                record.put("ok", ok);
                if (ok) {
                    record.put("value", value);
                    record.putNull("error");
                } else {
                    record.putNull("value");
                    record.put("error", message);
                }
                // captureEnsure 先快照日志再复位单例，Java 侧同样先比对再 close
                record.set("net", transport.net);
                record.set("ssh", transport.ssh);
                assertThat(Json.stringify(record))
                        .as("golden.tunnels.%s.ensure.%s", name, caseName)
                        .isEqualTo(expected);
                tunnels.close(channel.descriptor());
            }
        }
        assertThat(total).as("三通道 ensure 用例总数").isEqualTo(NEO4J_ENSURE_CASES + 2 * OTHER_ENSURE_CASES);
    }

    // ── 单例复用 ──

    @Test
    @DisplayName("单例复用：ensure→ensure 命中同一隧道，close 后重建，close 幂等")
    void singletonReuseMatchesGolden() {
        for (String name : CHANNEL_NAMES) {
            Channel channel = CHANNELS.get(name);
            DeployerRoutes.FakeTunnelTransport transport = new DeployerRoutes.FakeTunnelTransport();
            transport.listenMode = "ok";
            Map<String, String> env = new LinkedHashMap<>();
            env.put(channel.prefix() + "_HOST", "10.0.0.9");
            env.put(channel.prefix() + "_PASSWORD", "pw");
            SshTunnels tunnels = tunnels(env, transport);

            ObjectNode record = Json.obj();
            record.set("log", singletonLog(tunnels, channel.descriptor()));
            record.set("net", transport.net);
            record.set("ssh", transport.ssh);
            ObjectNode expected = Json.readObject(DeployerRoutes.tunnel(name).get("singleton").asText());
            assertThat(Json.stringify(record))
                    .as("golden.tunnels.%s.singleton", name)
                    .isEqualTo(Json.stringify("neo4j".equals(name) ? expected : withLivenessRebuild(expected)));
        }
    }

    /**
     * hugegraph / milvus 的<b>登记偏离</b>（docs/03-parity-testing.md §7）：把 golden 里
     * 「第二次 ensure 直接命中单例」改成「先销毁再重建」，也就是 Java 三通道共用一份状态机后
     * 实际会跑出的那条轨迹。
     *
     * <p>Node 侧 commit {@code 2762ce2} 只给 {@code neo4j-ssh-tunnel.js} 加了
     * {@code tunnel.server.listening} 存活校验，另两份文件仍是 {@code if (tunnel) return url}——
     * 同一个失效模式（SSH 被静默断开后本地监听已关，旧地址指向没人监听的端口 ⇒ ECONNREFUSED）
     * 在 HugeGraph / Milvus 通道上照样成立，只是那次故障是从 Neo4j 报上来的。Java 侧一份
     * {@link SshTunnels} 服务三个通道，<b>刻意不把这个漏修复制过来</b>。
     *
     * <p>⚠ 用「变换 golden」而不是「写死 Java 的期望」是有意为之：Node 哪天给另两份文件补上
     * 存活校验，golden 就会变成三轮，这个变换会多插一轮 ⇒ 断言变红，提示删掉本方法。
     *
     * <p>返回值契约（{@code log} 四步）两侧完全一致，偏离只体现在 socket 轨迹上。
     */
    private static ObjectNode withLivenessRebuild(ObjectNode golden) {
        ObjectNode spliced = golden.deepCopy();
        // 端口从 golden 自己的第一条 net 记录里取：hugegraph 是 18080、milvus 是 19531
        int port = golden.path("net").path(0).path("port").asInt();
        // net: [connect, listen] + [server.close, connect, listen] + 原样
        splice(spliced, "net", 2, List.of(op("server.close"), probe(port), listen(port)));
        // ssh: [connectCfg] + [client.end, connectCfg] + 原样
        ObjectNode config = (ObjectNode) golden.path("ssh").get(0);
        splice(spliced, "ssh", 1, List.of(op("client.end"), config.deepCopy()));
        return spliced;
    }

    private static void splice(ObjectNode record, String key, int at, List<JsonNode> inserted) {
        ArrayNode target = Json.arr();
        ArrayNode source = (ArrayNode) record.get(key);
        for (int index = 0; index < source.size(); index++) {
            if (index == at) {
                inserted.forEach(target::add);
            }
            target.add(source.get(index).deepCopy());
        }
        record.set(key, target);
    }

    private static ObjectNode op(String name) {
        ObjectNode entry = Json.obj();
        entry.put("op", name);
        return entry;
    }

    /** {@code isPortOpen} 的探测记录（Node 假 socket 恒 emit('error') ⇒ 恒 false）。 */
    private static ObjectNode probe(int port) {
        ObjectNode entry = Json.obj();
        entry.put("op", "connect");
        entry.put("port", port);
        entry.put("host", "127.0.0.1");
        return entry;
    }

    private static ObjectNode listen(int port) {
        ObjectNode entry = Json.obj();
        entry.put("op", "listen");
        entry.put("port", port);
        entry.put("host", "127.0.0.1");
        return entry;
    }

    // ── 非 golden 的补充断言 ──

    @Test
    @DisplayName("非 golden：NEO4J_SSH_DEBUG 是严格字符串相等（'true' 才算开，'yes' 不算）")
    void debugFlagIsStrictStringEquality() {
        // golden 的 hasDebug 恒 false（Node 把 debug 挂在 new Client({debug})，假 ssh2 只记 connectCfg），
        // 所以「开关到底怎么判」必须由这条独立单测钉住。
        assertThat(readConfigDebug(SshTunnels.NEO4J, "NEO4J_SSH_DEBUG", "true")).isTrue();
        assertThat(readConfigDebug(SshTunnels.NEO4J, "NEO4J_SSH_DEBUG", " true ")).isTrue();
        assertThat(readConfigDebug(SshTunnels.NEO4J, "NEO4J_SSH_DEBUG", "yes")).isFalse();
        assertThat(readConfigDebug(SshTunnels.NEO4J, "NEO4J_SSH_DEBUG", "TRUE")).isFalse();
        assertThat(readConfigDebug(SshTunnels.NEO4J, "NEO4J_SSH_DEBUG", "")).isFalse();
        // 另两个通道 Node 侧没有这个开关：即便 env 里塞了 true 也必须是关
        assertThat(readConfigDebug(SshTunnels.HUGEGRAPH, "HUGEGRAPH_SSH_DEBUG", "true")).isFalse();
        assertThat(readConfigDebug(SshTunnels.MILVUS, "MILVUS_SSH_DEBUG", "true")).isFalse();
    }

    @Test
    @DisplayName("非 golden：宿主没有 SSHD 时 ensure 抛 IllegalStateException，不静默降级")
    void missingTransportFailsLoudly() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("NEO4J_SSH_HOST", "10.0.0.9");
        env.put("NEO4J_SSH_PASSWORD", "pw");
        SshTunnels tunnels = new SshTunnels(DeployRoutes.properties(env).getDeploy(), null);
        assertThatThrownBy(() -> tunnels.ensure(SshTunnels.NEO4J))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SshTunnelTransport")
                .hasMessageContaining("NEO4J_DEPLOY_URL");
        // 配了直连地址就不该碰到传输层（properties 是构造时快照，因此要重建 SshTunnels）
        env.put("NEO4J_DEPLOY_URL", "bolt://direct:7687");
        assertThat(tunnels(env).ensure(SshTunnels.NEO4J)).isEqualTo("bolt://direct:7687");
    }

    @Test
    @DisplayName("非 golden：readConfig 在单例检查之前——认证缺失即使已有活跃隧道也照样抛错")
    void readConfigRunsBeforeSingletonCheck() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("MILVUS_SSH_HOST", "10.0.0.9");
        env.put("MILVUS_SSH_PASSWORD", "pw");
        DeployerRoutes.FakeTunnelTransport transport = new DeployerRoutes.FakeTunnelTransport();
        transport.listenMode = "ok";
        SshTunnels tunnels = tunnels(env, transport);
        assertThat(tunnels.ensure(SshTunnels.MILVUS)).isEqualTo("http://127.0.0.1:19531");
        assertThat(tunnels.isActive(SshTunnels.MILVUS)).isTrue();
        assertThat(tunnels.activeListenPort(SshTunnels.MILVUS)).isEqualTo(19531);

        // Node: const cfg = readConfig(); if (tunnel) return url; —— 顺序不能调
        Map<String, String> broken = new LinkedHashMap<>(env);
        broken.put("MILVUS_SSH_PASSWORD", "");
        SshTunnels stripped = new SshTunnels(DeployRoutes.properties(broken).getDeploy(), transport);
        assertThatThrownBy(() -> stripped.ensure(SshTunnels.MILVUS))
                .hasMessage("Milvus SSH 隧道缺少认证配置（MILVUS_SSH_PASSWORD 或 MILVUS_SSH_KEY_FILE）");
    }

    @AfterAll
    static void coverage() {
        DeployerRoutes.assertSectionCovered("tunnels");
    }

    // ── 夹具 ──

    private static ArrayNode singletonLog(SshTunnels tunnels, SshTunnels.Descriptor descriptor) {
        List<String> steps = List.of("first", "second", "afterClose", "closeTwice");
        List<String> values = new ArrayList<>();
        values.add(tunnels.ensure(descriptor));
        values.add(tunnels.ensure(descriptor));
        tunnels.close(descriptor);
        values.add(tunnels.ensure(descriptor));
        tunnels.close(descriptor);
        tunnels.close(descriptor);
        values.add(null);
        ArrayNode log = Json.arr();
        for (int index = 0; index < steps.size(); index += 1) {
            ObjectNode entry = Json.obj();
            entry.put("step", steps.get(index));
            if (values.get(index) == null) {
                entry.putNull("value");
            } else {
                entry.put("value", values.get(index));
            }
            log.add(entry);
        }
        return log;
    }

    private boolean readConfigDebug(SshTunnels.Descriptor descriptor, String debugKey, String raw) {
        Map<String, String> env = new LinkedHashMap<>();
        String prefix = descriptor.sshPrefix();
        env.put(prefix + "_HOST", "10.0.0.9");
        env.put(prefix + "_PASSWORD", "pw");
        env.put(debugKey, raw);
        return tunnels(env).readConfig(descriptor).debug();
    }

    private SshTunnels tunnels(Map<String, String> env) {
        return tunnels(env, new DeployerRoutes.FakeTunnelTransport());
    }

    private static SshTunnels tunnels(Map<String, String> env, DeployerRoutes.FakeTunnelTransport transport) {
        GraphBuilderProperties properties = DeployRoutes.properties(env);
        return new SshTunnels(properties.getDeploy(), transport);
    }

    private static void assertPublicNoArgMethod(String name) {
        Method method;
        try {
            method = SshTunnels.class.getMethod(name);
        } catch (NoSuchMethodException error) {
            throw new AssertionError("SshTunnels 应声明公开无参方法 " + name, error);
        }
        assertThat(method.getParameterCount()).as("%s 的形参个数", name).isZero();
    }

    private static List<String> textList(String json) {
        List<String> values = new ArrayList<>();
        for (JsonNode node : Json.read(json)) {
            values.add(node.asText());
        }
        return values;
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> mapKeys(Map<String, ?> map) {
        return new ArrayList<>(map.keySet());
    }

    private static Map<String, String> exportToJava() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("ensureRemoteTunnel", "ensureNeo4jTunnel");
        map.put("closeRemoteTunnel", "closeNeo4jTunnel");
        map.put("neo4jDirectUrl", "neo4jDirectUrl");
        map.put("ensureHugeGraphTunnel", "ensureHugeGraphTunnel");
        map.put("closeHugeGraphTunnel", "closeHugeGraphTunnel");
        map.put("hugeGraphDirectUrl", "hugeGraphDirectUrl");
        map.put("ensureMilvusTunnel", "ensureMilvusTunnel");
        map.put("closeMilvusTunnel", "closeMilvusTunnel");
        map.put("milvusDirectUrl", "milvusDirectUrl");
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, String> directUrlInputs() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("unset", null);
        map.put("empty", "");
        map.put("blank", "   ");
        map.put("plain", "http://10.0.0.1:8080");
        map.put("trailingSlash", "http://10.0.0.1:8080/");
        map.put("trailingSlashes", "http://10.0.0.1:8080///");
        map.put("padded", "  bolt://10.0.0.1:7687//  ");
        map.put("slashOnly", "///");
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, Channel> channels() {
        Map<String, Channel> map = new LinkedHashMap<>();
        map.put("neo4j", new Channel(SshTunnels.NEO4J, "NEO4J_DEPLOY_URL", "NEO4J_SSH"));
        map.put("hugegraph", new Channel(SshTunnels.HUGEGRAPH, "HUGEGRAPH_DEPLOY_URL", "HUGEGRAPH_SSH"));
        map.put("milvus", new Channel(SshTunnels.MILVUS, "MILVUS_URL", "MILVUS_SSH"));
        return Collections.unmodifiableMap(map);
    }

    /** 一条通道的三处静态差异（描述符 + 两个环境变量名）。 */
    private record Channel(SshTunnels.Descriptor descriptor, String directKey, String prefix) {
    }
}
