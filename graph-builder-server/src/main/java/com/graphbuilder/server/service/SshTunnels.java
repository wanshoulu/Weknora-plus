package com.graphbuilder.server.service;

import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.server.config.GraphBuilderProperties;
import com.graphbuilder.server.spi.SshTunnelSpec;
import com.graphbuilder.server.spi.SshTunnelTransport;

import jakarta.annotation.PreDestroy;

import java.io.IOException;
import java.net.BindException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 三条 SSH 隧道的进程内单例管理，移植自 {@code tools/neo4j-ssh-tunnel.js} /
 * {@code tools/hugegraph-ssh-tunnel.js} / {@code tools/milvus-ssh-tunnel.js}。
 *
 * <p>三份 Node 文件几乎同构，差异只有五处：环境变量前缀、{@code directUrl} 读的键、
 * 本地监听 / 远端转发的默认端口、错误文案里的产品名、返回 URL 的 scheme。
 * 这里收成一个 {@link Descriptor} + 一份状态机，避免同一段逻辑写三遍后各自漂。
 *
 * <p><b>为什么需要隧道</b>：目标图库常常只在服务器本机可达（Node 仓库注释里的原始场景是
 * 「Milvus 19530 未对公网放行」）。配了直连 URL 就全链路跳过隧道；只配了
 * {@code *_SSH_HOST} 时，{@link DeployTargets} 先把目标地址<b>推导</b>成
 * {@code 127.0.0.1:<listenPort>}（那只是「目标可用」的判定，还没连），
 * 真正建连发生在部署前的 {@link #ensure}。
 *
 * <p><b>状态机与 Node 逐字一致</b>（顺序不能调）：
 * <ol>
 *   <li>{@code directUrl()} 非空 → 原样返回，不碰任何 socket；</li>
 *   <li>{@code readConfig()} —— <b>在单例检查之前</b>，所以「配了隧道但认证缺失」即使已有
 *       活跃隧道也会抛错，这是 Node 的行为（{@code const cfg = readConfig(); if (tunnel) return ...}）；</li>
 *   <li>已有单例 → 先验 {@link SshTunnelTransport.Session#isListening()}：还活着就直接返回它的
 *       监听地址；<b>已失效则销毁并继续往下重建</b>（Node 的 {@code tunnel.server.listening}）；</li>
 *   <li>{@code isPortOpen(listenPort)} → 已有进程 / 手工隧道占用的端口可能就是可用转发，直接复用；</li>
 *   <li>建连 + 认证；</li>
 *   <li>{@code listen()} 抛 {@link BindException}（端口已占用）→ 关掉会话，<b>仍返回该端口的地址</b>，
 *       视为已有隧道；其它监听失败<b>原样上抛</b>，绝不返回一个没人监听的地址；</li>
 *   <li>成功 → 登记单例、打一行就绪日志、返回地址。</li>
 * </ol>
 *
 * <p><b>为什么第 3 步要验存活</b>：部署会先跑向量化（分钟级），期间 SSH 可能被 keepalive 超时
 * 或服务端踢线静默断开；断开会连带关掉本地监听，此时旧地址已指向一个没人监听的端口。
 * 因此<b>耗时操作之后必须重新 {@code ensure}</b>，不要缓存上一次返回的地址——
 * {@code GraphDeployer} 的 {@code refreshTargetUri} 回调就是为此存在的。
 *
 * <p>⚠ Node 在 {@code listen()} 成功之后还有一道 {@code if (lost)} 兜底（「监听成功到登记单例
 * 之间 SSH 就断了」的窄竞态），Java 侧<b>刻意不搬</b>：它依赖 {@code client.once('close')}
 * 这个事件时序，而 {@link SshTunnelTransport.Session} 只有 {@code isListening()} 一个存活探针，
 * 复用它会与第 3 步的语义打架。少这一道的后果只是「本次调用可能返回一条刚死的隧道」，
 * 而下一次 {@code ensure} 必定探测到并重建——{@code refreshTargetUri} 恰好就在每个目标连接前
 * 重新 {@code ensure} 一次，所以自愈点与 Node 一致（偏离登记见 docs/01 §6）。
 *
 * <p><b>日志</b>：模块名就是 {@link Descriptor#channel()}（{@code neo4j-tunnel} /
 * {@code hugegraph-tunnel} / {@code milvus-tunnel}），与 Node 三份文件各自的
 * {@code createLogger(...)} 同名。就绪是 {@code info}，端口复用与监听失效重建是 {@code debug} /
 * {@code warn}。转发管道内部的逐连接日志在 {@code MinaSshTunnelTransport} 里，同模块名。
 *
 * <p><b>线程安全</b>：Node 靠事件循环单线程；Java 侧 {@code POST /deploy-graph} 在请求线程里
 * ensure、后台作业线程也会经 {@code readServerBaseline} 再 ensure 一次，因此单例的读改写
 * 全部收在每条隧道自己的监视器上。三条隧道<b>各自独立加锁</b>——Neo4j 建连慢不该挡住 Milvus。
 *
 * <p><b>没有 transport 时</b>：宿主未提供 {@code org.apache.sshd:sshd-core}（本模块标了
 * {@code <optional>}）时 {@code SshTunnelConfiguration} 整体退避，这里拿到 null。
 * 语义上等价于「本机没有建隧道的能力」，抛 {@link IllegalStateException} 让路由收成
 * 502 {@code ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED}——文案与 Node 不同属登记在案的偏离
 * （Node 侧不存在「ssh2 缺失」这个状态），见 docs/03-parity-testing.md §7。
 */
public final class SshTunnels {

    /** 通道名 → 日志器（{@code AppLog.createLogger} 只是包一层模块名，缓存下来避免每次调用新建）。 */
    private static final Map<String, AppLogger> LOGGERS = new ConcurrentHashMap<>();

    /** 本地监听的绑定地址，Node 三个通道都写死 {@code '127.0.0.1'}（不对外暴露）。 */
    public static final String BIND_HOST = "127.0.0.1";

    private static final int DEFAULT_SSH_PORT = 22;
    private static final String DEFAULT_SSH_USER = "root";
    private static final String DEFAULT_FORWARD_HOST = "127.0.0.1";

    /**
     * 一条隧道的全部静态差异。
     *
     * @param channel             日志前缀里的通道名（{@code neo4j-tunnel} 等）
     * @param scheme              返回 URL 的 scheme：Neo4j 是 {@code bolt}，另两个是 {@code http}
     * @param directKey           直连地址的环境变量名，只出现在错误文案里
     * @param sshPrefix           SSH 配置的环境变量前缀，只出现在错误文案里
     * @param product             产品名，只出现在错误文案里（{@code Neo4j} / {@code HugeGraph} / {@code Milvus}）
     * @param defaultListenPort   {@code Number(*_SSH_LISTEN_PORT) || 默认}
     * @param defaultForwardPort  {@code Number(*_SSH_FORWARD_PORT) || 默认}
     * @param debugEnvKey         协议级调试日志的开关环境变量名；null 表示 Node 侧没有这个开关
     * @param readyLogMessage     隧道就绪日志的消息文本。Node 三份文件并不统一：neo4j 是
     *                            {@code 'SSH 隧道就绪'}，另两个带产品名（{@code 'HugeGraph SSH 隧道就绪'}）
     * @param keepaliveIntervalMillis 保活间隔；只有 neo4j 调过（10s），另两个沿用 {@code ssh2} 默认 15s
     * @param keepaliveCountMax   连续多少次心跳无响应才判断开；neo4j 是 10，另两个是 {@code ssh2} 默认 3
     */
    public record Descriptor(String channel, String scheme, String directKey, String sshPrefix,
                             String product, int defaultListenPort, int defaultForwardPort,
                             String debugEnvKey, String readyLogMessage,
                             long keepaliveIntervalMillis, int keepaliveCountMax) {

        /** {@code 未配置 <directKey> 或 <prefix>_HOST（<product> 连接地址二选一）} */
        public String notConfiguredMessage() {
            return "未配置 " + directKey + " 或 " + sshPrefix + "_HOST（" + product + " 连接地址二选一）";
        }

        /** {@code <product> SSH 隧道缺少认证配置（<prefix>_PASSWORD 或 <prefix>_KEY_FILE）} */
        public String missingAuthMessage() {
            return product + " SSH 隧道缺少认证配置（" + sshPrefix + "_PASSWORD 或 " + sshPrefix + "_KEY_FILE）";
        }

        /** 本通道的日志器（模块名 = {@link #channel()}）。 */
        public AppLogger logger() {
            return LOGGERS.computeIfAbsent(channel, AppLog::createLogger);
        }

        /** 本地监听地址：{@code bolt://127.0.0.1:<port>} 或 {@code http://127.0.0.1:<port>}。 */
        public String url(int listenPort) {
            return scheme + "://" + BIND_HOST + ":" + listenPort;
        }
    }

    /** Neo4j：默认监听 17687 → 远端 7687（bolt）。 */
    public static final Descriptor NEO4J = new Descriptor("neo4j-tunnel", "bolt",
            "NEO4J_DEPLOY_URL", "NEO4J_SSH", "Neo4j", 17687, 7687, "NEO4J_SSH_DEBUG",
            "SSH 隧道就绪", SshTunnelSpec.NEO4J_KEEPALIVE_INTERVAL_MILLIS,
            SshTunnelSpec.NEO4J_KEEPALIVE_COUNT_MAX);

    /** HugeGraph：默认监听 18080 → 远端 8080（REST）。 */
    public static final Descriptor HUGEGRAPH = new Descriptor("hugegraph-tunnel", "http",
            "HUGEGRAPH_DEPLOY_URL", "HUGEGRAPH_SSH", "HugeGraph", 18080, 8080, null,
            "HugeGraph SSH 隧道就绪", SshTunnelSpec.DEFAULT_KEEPALIVE_INTERVAL_MILLIS,
            SshTunnelSpec.DEFAULT_KEEPALIVE_COUNT_MAX);

    /** Milvus：默认监听 19531 → 远端 19530（RESTful v2 与 gRPC 同在 proxy 端口）。 */
    public static final Descriptor MILVUS = new Descriptor("milvus-tunnel", "http",
            "MILVUS_URL", "MILVUS_SSH", "Milvus", 19531, 19530, null,
            "Milvus SSH 隧道就绪", SshTunnelSpec.DEFAULT_KEEPALIVE_INTERVAL_MILLIS,
            SshTunnelSpec.DEFAULT_KEEPALIVE_COUNT_MAX);

    private static final Map<String, Descriptor> DESCRIPTORS = buildDescriptors();

    private final GraphBuilderProperties.Deploy deploy;
    private final SshTunnelTransport transport;
    private final Map<String, State> states = new LinkedHashMap<>();

    public SshTunnels(GraphBuilderProperties.Deploy deploy, SshTunnelTransport transport) {
        this.deploy = deploy == null ? new GraphBuilderProperties.Deploy() : deploy;
        this.transport = transport;
        for (Descriptor descriptor : DESCRIPTORS.values()) {
            states.put(descriptor.channel(), new State());
        }
    }

    private static Map<String, Descriptor> buildDescriptors() {
        Map<String, Descriptor> map = new LinkedHashMap<>();
        map.put("neo4j", NEO4J);
        map.put("hugegraph", HUGEGRAPH);
        map.put("milvus", MILVUS);
        return Collections.unmodifiableMap(map);
    }

    /** 通道名（{@code neo4j} / {@code hugegraph} / {@code milvus}）→ 描述符。 */
    public static Descriptor descriptor(String channel) {
        Descriptor descriptor = DESCRIPTORS.get(channel);
        if (descriptor == null) {
            throw new IllegalArgumentException("未知隧道通道: " + channel);
        }
        return descriptor;
    }

    /** 三条通道的注册顺序（golden 的遍历口径）。 */
    public static Iterable<String> channels() {
        return DESCRIPTORS.keySet();
    }

    // ── Node 的具名导出 ──

    /** {@code neo4jDirectUrl()}：{@code NEO4J_DEPLOY_URL} 去空白 + 去尾部斜杠。 */
    public String neo4jDirectUrl() {
        return directUrl(NEO4J);
    }

    /** {@code hugeGraphDirectUrl()}。 */
    public String hugeGraphDirectUrl() {
        return directUrl(HUGEGRAPH);
    }

    /** {@code milvusDirectUrl()}。 */
    public String milvusDirectUrl() {
        return directUrl(MILVUS);
    }

    /** {@code ensureRemoteTunnel()}：返回可用的 bolt URI。 */
    public String ensureNeo4jTunnel() {
        return ensure(NEO4J);
    }

    /** {@code ensureHugeGraphTunnel()}：返回可用的 HugeGraph REST URL。 */
    public String ensureHugeGraphTunnel() {
        return ensure(HUGEGRAPH);
    }

    /** {@code ensureMilvusTunnel()}：返回可用的 Milvus REST URL。 */
    public String ensureMilvusTunnel() {
        return ensure(MILVUS);
    }

    /** {@code closeRemoteTunnel()}。 */
    public void closeNeo4jTunnel() {
        close(NEO4J);
    }

    /** {@code closeHugeGraphTunnel()}。 */
    public void closeHugeGraphTunnel() {
        close(HUGEGRAPH);
    }

    /** {@code closeMilvusTunnel()}。 */
    public void closeMilvusTunnel() {
        close(MILVUS);
    }

    // ── 通用入口 ──

    /**
     * 直连地址（{@code String(env.X || '').trim().replace(/\\/+$/, '')}）。
     *
     * <p>与 {@link DeployTargets#directUrl} 是同一行逻辑的两份实现——Node 侧
     * {@code graph-deployer.js} 也是直接调隧道模块的这个函数，Java 侧为了避免
     * {@code DeployTargets}（批次 2C-1，已对拍）反向依赖本类而各自实现，
     * 两边都由 golden 的 {@code tunnels.*.directUrl} 段钉住。
     */
    public String directUrl(Descriptor descriptor) {
        return DeployTargets.directUrl(directRaw(descriptor));
    }

    /** 按描述符读配置并校验，对应 Node 的 {@code readConfig()}（不导出，但错误文案是契约）。 */
    public SshTunnelSpec readConfig(Descriptor descriptor) {
        GraphBuilderProperties.Deploy.SshTunnel ssh = sshOf(descriptor);
        String host = trim(ssh.getHost());
        if (host.isEmpty()) {
            throw error(descriptor.notConfiguredMessage());
        }
        String password = orEmpty(ssh.getPassword());
        String keyFile = orEmpty(ssh.getKeyFile());
        if (password.isEmpty() && keyFile.isEmpty()) {
            throw error(descriptor.missingAuthMessage());
        }
        // Node: debug: process.env.NEO4J_SSH_DEBUG === 'true' ? fn : undefined —— 严格字符串相等。
        // 刻意用 String 而不是 boolean 承接：Spring 的宽松绑定会把 "yes"/"on"/"1" 也当成 true。
        boolean debug = descriptor.debugEnvKey() != null && "true".equals(trim(rawDebug(descriptor)));
        return new SshTunnelSpec(descriptor.channel(), host,
                orDefault(ssh.getPort(), DEFAULT_SSH_PORT),
                orDefault(ssh.getUsername(), DEFAULT_SSH_USER),
                password, keyFile,
                orDefault(ssh.getListenPort(), descriptor.defaultListenPort()),
                orDefault(ssh.getForwardHost(), DEFAULT_FORWARD_HOST),
                orDefault(ssh.getForwardPort(), descriptor.defaultForwardPort()),
                SshTunnelSpec.DEFAULT_READY_TIMEOUT_MILLIS,
                descriptor.keepaliveIntervalMillis(),
                descriptor.keepaliveCountMax(),
                debug);
    }

    /** {@code ensure*Tunnel()}：见类注释里的七步状态机。 */
    public String ensure(Descriptor descriptor) {
        String direct = directUrl(descriptor);
        if (!direct.isEmpty()) {
            return direct;
        }
        SshTunnelSpec spec = readConfig(descriptor);
        AppLogger log = descriptor.logger();
        State state = states.get(descriptor.channel());
        synchronized (state) {
            // 单例复用前必须校验监听仍在：SSH 被静默断开后本地监听已关闭，
            // 直接返回旧地址会让调用方连到不存在的本地端口（ECONNREFUSED）。失效则销毁后重建。
            if (state.session != null) {
                if (state.session.isListening()) {
                    return descriptor.url(state.listenPort);
                }
                log.warn("隧道监听已消失，自动重建", AppLog.fields()
                        .put("listenPort", (long) state.listenPort)
                        .put("sshHost", spec.host())
                        .build());
                destroyLocked(state);
            }
            if (transport == null) {
                throw new IllegalStateException(descriptor.product()
                        + " SSH 隧道不可用：未找到 SshTunnelTransport 实现（宿主未提供 org.apache.sshd:sshd-core，"
                        + "也未注册自定义隧道 Bean）。请改配直连地址 " + descriptor.directKey() + "。");
            }
            // 已有进程/手工隧道占用的端口可能是可用转发，直接复用该端口
            if (transport.isPortOpen(spec.listenPort())) {
                log.debug("本地隧道端口已占用，直接复用", AppLog.fields()
                        .put("listenPort", (long) spec.listenPort())
                        .build());
                return descriptor.url(spec.listenPort());
            }
            SshTunnelTransport.Session session;
            try {
                session = transport.connect(spec);
            } catch (IOException failure) {
                throw new RuntimeException(messageOf(failure), failure);
            }
            try {
                session.listen(spec.listenPort(), BIND_HOST);
            } catch (IOException | RuntimeException failure) {
                session.close();
                // 只有「端口已占用」（并发建隧道 / 已有手工隧道）才能当成可复用的隧道；
                // 端口被系统保留、无权限等其它错误必须上抛，否则会返回一个没人监听的地址。
                if (!isAddressInUse(failure)) {
                    if (failure instanceof IOException io) {
                        throw new RuntimeException(messageOf(io), io);
                    }
                    throw (RuntimeException) failure;
                }
                log.debug("本地隧道端口已被占用，复用已有隧道", AppLog.fields()
                        .put("listenPort", (long) spec.listenPort())
                        .build());
                return descriptor.url(spec.listenPort());
            }
            state.session = session;
            state.listenPort = spec.listenPort();
            log.info(descriptor.readyLogMessage(), AppLog.fields()
                    .put("listen", BIND_HOST + ":" + spec.listenPort())
                    .put("ssh", spec.host() + ":" + spec.port())
                    .put("forward", spec.forwardHost() + ":" + spec.forwardPort())
                    .build());
            return descriptor.url(spec.listenPort());
        }
    }

    /** {@code close*Tunnel()} → {@code destroyTunnel()}：幂等，收尾异常一律吞掉。 */
    public void close(Descriptor descriptor) {
        State state = states.get(descriptor.channel());
        synchronized (state) {
            destroyLocked(state);
        }
    }

    /** {@code destroyTunnel()} 的主体：调用方必须已持有该 {@link State} 的监视器。 */
    private static void destroyLocked(State state) {
        SshTunnelTransport.Session session = state.session;
        state.session = null;
        state.listenPort = 0;
        if (session != null) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
                // Node: try { ... } catch (e) { /* 忽略 */ }
            }
        }
    }

    /**
     * Node 的 {@code e.code === 'EADDRINUSE'}：JDK 侧的对应物是 {@link BindException}。
     *
     * <p>额外认一下 message 里的 {@code EADDRINUSE} / {@code Address already in use}：
     * SPI 实现方可能把底层异常包一层再抛，包过之后类型就丢了，只靠 {@code instanceof}
     * 会把「端口被占」误判成硬失败。
     */
    private static boolean isAddressInUse(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof BindException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("EADDRINUSE") || message.contains("Address already in use"))) {
                return true;
            }
            if (current.getCause() == current) {
                return false;
            }
        }
        return false;
    }

    /** 当前是否有活跃单例（运维探针与测试用）。 */
    public boolean isActive(Descriptor descriptor) {
        State state = states.get(descriptor.channel());
        synchronized (state) {
            return state.session != null;
        }
    }

    /** 活跃单例的监听端口；无单例时为 0。 */
    public int activeListenPort(Descriptor descriptor) {
        State state = states.get(descriptor.channel());
        synchronized (state) {
            return state.session == null ? 0 : state.listenPort;
        }
    }

    /** 关掉全部隧道（进程退出前调用，对应 Node CLI 的 {@code close*Tunnel()}）。 */
    @PreDestroy
    public void closeAll() {
        for (Descriptor descriptor : DESCRIPTORS.values()) {
            close(descriptor);
        }
    }

    // ── 内部 ──

    private static final class State {
        private SshTunnelTransport.Session session;
        private int listenPort;
    }

    private GraphBuilderProperties.Deploy.SshTunnel sshOf(Descriptor descriptor) {
        if (NEO4J.equals(descriptor)) {
            return deploy.getNeo4j().getSsh();
        }
        if (HUGEGRAPH.equals(descriptor)) {
            return deploy.getHugegraph().getSsh();
        }
        return deploy.getMilvus().getSsh();
    }

    private String directRaw(Descriptor descriptor) {
        Supplier<String> raw;
        if (NEO4J.equals(descriptor)) {
            raw = deploy.getNeo4j()::getUrl;
        } else if (HUGEGRAPH.equals(descriptor)) {
            raw = deploy.getHugegraph()::getUrl;
        } else {
            raw = deploy.getMilvus()::getUrl;
        }
        return raw.get();
    }

    /**
     * 调试开关的原始文本。{@link GraphBuilderProperties.Deploy.SshTunnel#getDebug()} 是 String
     * 而不是 boolean，正是为了保住 Node 的 {@code === 'true'} 严格相等语义。
     */
    private String rawDebug(Descriptor descriptor) {
        return sshOf(descriptor).getDebug();
    }

    private static String messageOf(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isEmpty() ? String.valueOf(error) : message;
    }

    private static RuntimeException error(String message) {
        // Node 的裸 new Error(msg)（无 code）→ 统一用 RemoteServiceException("Error", null, msg)
        return new com.graphbuilder.core.http.RemoteServiceException("Error", null, message);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** {@code String(x || '')}：null 归空串，其余原样（<b>不 trim</b>——纯空白密码是合法值）。 */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** {@code String(x || fallback)}：null 与空串都回落。 */
    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** {@code Number(x) || fallback}：只有 0 需要回落（int 不可能是 NaN），负数照原样透出。 */
    private static int orDefault(int value, int fallback) {
        return value == 0 ? fallback : value;
    }
}
