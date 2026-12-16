package com.graphbuilder.server.spi;

/**
 * 一条 SSH 本地端口转发的完整配置，对应 Node 侧 {@code *-ssh-tunnel.js} 的
 * {@code readConfig()} 返回值加上 {@code ssh2} 的 {@code connectCfg} 两个常量。
 *
 * <p>做成 record 而不是直接传 {@code GraphBuilderProperties.Deploy.SshTunnel}：
 * 后者是 Spring 的可变配置对象，SPI 实现方（含宿主自带的）不该依赖本工程的配置类；
 * 而且 {@code readConfig()} 的<b>回落与校验</b>属于业务语义，必须在进 SPI 之前跑完，
 * 否则三个通道各写一遍必然分叉。
 *
 * @param channel               通道名，仅用于日志前缀（{@code neo4j-tunnel} / {@code hugegraph-tunnel} / {@code milvus-tunnel}）
 * @param host                  SSH 主机（{@code *_SSH_HOST}，trim 后非空，否则 {@code readConfig} 就抛错了）
 * @param port                  SSH 端口（{@code Number(*_SSH_PORT) || 22}）
 * @param username              SSH 用户（{@code *_SSH_USER || 'root'}）
 * @param password              SSH 密码；与 {@code keyFile} 至少要有一个非空
 * @param keyFile               私钥路径；非空时优先于密码（与 Node 的 {@code if (cfg.keyFile)} 一致）
 * @param listenPort            本地监听端口（{@code Number(*_SSH_LISTEN_PORT) || 各通道默认}）
 * @param forwardHost           远端转发目标主机（{@code *_SSH_FORWARD_HOST || '127.0.0.1'}）
 * @param forwardPort           远端转发目标端口（{@code Number(*_SSH_FORWARD_PORT) || 各通道默认}）
 * @param readyTimeoutMillis    建连 + 认证超时（Node 的 {@code readyTimeout: 20000}）
 * @param keepaliveIntervalMillis 保活间隔；neo4j 通道是 10s，另两个沿用 {@code ssh2} 默认的 15s
 *                              （见 {@link #DEFAULT_KEEPALIVE_INTERVAL_MILLIS}）
 * @param keepaliveCountMax     连续多少次心跳无响应才判断开；与间隔相乘就是「多久没响应算断开」。
 *                              实现方若不支持该语义（如底层库只有 idle timeout），可忽略本字段，
 *                              但<b>必须</b>保证 {@link SshTunnelTransport.Session#isListening()}
 *                              在连接断开后返回 {@code false}，否则失效隧道会被一直复用
 * @param debug                 是否输出 SSH 协议级调试日志（Node 的 {@code NEO4J_SSH_DEBUG === 'true'}，严格相等）
 */
public record SshTunnelSpec(
        String channel,
        String host,
        int port,
        String username,
        String password,
        String keyFile,
        int listenPort,
        String forwardHost,
        int forwardPort,
        long readyTimeoutMillis,
        long keepaliveIntervalMillis,
        int keepaliveCountMax,
        boolean debug) {

    /** Node 侧 {@code ssh2} 的 {@code readyTimeout}，三个通道都是这个值。 */
    public static final long DEFAULT_READY_TIMEOUT_MILLIS = 20_000L;

    /** {@code ssh2} 的 {@code keepaliveInterval} 默认值：hugegraph / milvus 两个通道沿用。 */
    public static final long DEFAULT_KEEPALIVE_INTERVAL_MILLIS = 15_000L;

    /** {@code ssh2} 的 {@code keepaliveCountMax} 默认值：hugegraph / milvus 两个通道沿用。 */
    public static final int DEFAULT_KEEPALIVE_COUNT_MAX = 3;

    /**
     * neo4j 通道的保活间隔：10s 一次心跳，配合 {@link #NEO4J_KEEPALIVE_COUNT_MAX} 约 100s 才判断开。
     *
     * <p>{@code ssh2} 默认的 15s × 3（≈45s）在网络抖动 / 中间设备丢包时过于敏感，会把<b>仍在用</b>
     * 的隧道误判为失效——部署先跑分钟级的向量化，等真正要写库时隧道已经没了，
     * 表现为「Neo4j 同步失败」而日志里只有一条 ECONNREFUSED。
     * ⚠ Node 只调了 neo4j 通道（另两个仍是 15s × 3），Java 三通道合一但<b>逐通道保留各自的值</b>，
     * 因为 {@code keepaliveInterval} 是 golden 逐字比对的字段。
     */
    public static final long NEO4J_KEEPALIVE_INTERVAL_MILLIS = 10_000L;

    /** neo4j 通道连续多少次心跳无响应才判断开（Node 的 {@code KEEPALIVE_COUNT_MAX}）。 */
    public static final int NEO4J_KEEPALIVE_COUNT_MAX = 10;

    /** 是否走私钥认证（{@code if (cfg.keyFile) privateKey = fs.readFileSync(...) else password}）。 */
    public boolean usesKeyFile() {
        return keyFile != null && !keyFile.isEmpty();
    }
}
