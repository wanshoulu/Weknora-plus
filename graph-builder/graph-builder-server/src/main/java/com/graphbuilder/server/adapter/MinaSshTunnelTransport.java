package com.graphbuilder.server.adapter;

import com.graphbuilder.core.logging.AppLog;
import com.graphbuilder.core.logging.AppLogger;
import com.graphbuilder.server.spi.SshTunnelSpec;
import com.graphbuilder.server.spi.SshTunnelTransport;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelDirectTcpip;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link SshTunnelTransport} 的默认实现：Apache MINA SSHD（替代 Node 的 {@code ssh2}）。
 *
 * <p>选 MINA 而不是 JSch：JSch 上游早已停更（社区 fork 的授权与包名都在漂），
 * MINA SSHD 是 Apache 2.0、仍在维护，且默认走 NIO2，不需要额外引 {@code mina-core}
 * （那是 {@code sshd-mina} 传输实现才要的）。
 *
 * <p>与 Node 版的行为差异（都是传输层细节，不影响 {@code SshTunnels} 的状态机）：
 * <ul>
 *   <li><b>转发管道</b>：Node 是 {@code sock.pipe(stream).pipe(sock)}；MINA 的
 *       {@link ChannelDirectTcpip} <b>不能</b>用 {@code setIn/setOut}——它的
 *       {@code doOpen()} 会用自己的管道覆盖 {@code in}，在 {@code open()} 之前设进去的流会被丢掉
 *       （现象：连接建得起来，但请求一个字节都发不出去，客户端直接挂死）。本类改成
 *       {@code open()} 之后用 {@code getInvertedIn()/getInvertedOut()} 各起一条线程手动泵。</li>
 *   <li><b>保活</b>：Node 传 {@code keepaliveInterval}；MINA 对应
 *       {@link CoreModuleProperties#HEARTBEAT_INTERVAL}，在 client 级别设置。</li>
 *   <li><b>调试日志</b>：Node 的 {@code debug} 回调打到 stderr；MINA 用 {@code java.util.logging}，
 *       {@code spec.debug()} 为真时把本类与 {@code org.apache.sshd} 的级别放到 FINE。</li>
 *   <li><b>断开感知</b>：Node 挂 {@code client.once('close'/'error')} 直接调 {@code destroyTunnel()}；
 *       MINA 侧本类拿不到 {@code SshTunnels} 的单例状态，改成「关闭回调里收摊自己」+
 *       {@link Session#isListening()} 返回 {@code false}，由 {@code SshTunnels.ensure} 在下一次
 *       调用时销毁旧会话并重建。净效果一致，且不引入 transport → service 的反向依赖。</li>
 *   <li><b>转发日志的模块名与文案</b>：Node 三份隧道文件各写一份（{@code '隧道转发失败'} /
 *       {@code 'HugeGraph 隧道转发失败'} / {@code 'Milvus 隧道转发失败'}，且只有 neo4j 带
 *       {@code remotePort}）；Java 三通道共用一条代码路径，统一成不带产品名的文案 +
 *       {@code {target, remotePort, error}} 全量上下文（偏离登记见 docs/01 §6）。</li>
 * </ul>
 *
 * <p><b>验证口径</b>：沙箱禁一切 socket，本类的建连 / 转发路径无法在 CI 里实跑，
 * 只保证编译期契约与 {@link SshTunnelTransport} 一致；状态机（直连优先、单例复用、
 * 端口占用回落、认证缺失报错）由 {@code SshTunnels} 承载，那部分用假 transport 逐字对拍。
 * 真连远端的验收放到宿主环境做一次冒烟（与 Neo4j HTTP 传输同一处理，见 docs/03 §7）。
 */
public final class MinaSshTunnelTransport implements SshTunnelTransport {

    /** 单条转发通道打开的等待上限：与 {@code readyTimeout} 同号，避免握手慢时整条连接卡死。 */
    private static final long CHANNEL_OPEN_TIMEOUT_MILLIS = 20_000L;

    @Override
    public boolean isPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), (int) PORT_PROBE_TIMEOUT_MILLIS);
            return true;
        } catch (IOException | RuntimeException error) {
            return false;
        }
    }

    @Override
    public Session connect(SshTunnelSpec spec) throws IOException {
        SshClient client = SshClient.setUpDefaultClient();
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, Duration.ofMillis(spec.keepaliveIntervalMillis()));
        CoreModuleProperties.IDLE_TIMEOUT.set(client, Duration.ZERO);
        if (spec.debug()) {
            // 对应 Node 的 `debug: (d) => console.error('[neo4j-tunnel][ssh2]', d)`
            java.util.logging.Logger.getLogger("org.apache.sshd")
                    .setLevel(java.util.logging.Level.FINE);
        }
        client.start();
        ClientSession session = null;
        try {
            session = client.connect(spec.username(), spec.host(), spec.port())
                    .verify(spec.readyTimeoutMillis())
                    .getSession();
            if (spec.usesKeyFile()) {
                for (KeyPair keyPair : loadKeyPairs(session, spec.keyFile())) {
                    session.addPublicKeyIdentity(keyPair);
                }
            } else {
                session.addPasswordIdentity(spec.password());
            }
            session.auth().verify(spec.readyTimeoutMillis());
            return new MinaSession(client, session, spec);
        } catch (IOException | RuntimeException error) {
            closeQuietly(session);
            try {
                client.stop();
            } catch (RuntimeException ignored) {
                // 收尾失败不该盖掉真正的建连错误
            }
            throw new IOException("SSH 建连失败 " + spec.host() + ":" + spec.port() + " → "
                    + messageOf(error), error);
        }
    }

    private static List<KeyPair> loadKeyPairs(ClientSession session, String keyFile) throws IOException {
        Path path = Path.of(keyFile);
        if (!Files.isRegularFile(path)) {
            throw new IOException("SSH 私钥文件不存在: " + keyFile);
        }
        try {
            List<KeyPair> keys = new ArrayList<>();
            SecurityUtils.getKeyPairResourceParser()
                    .loadKeyPairs(session, path, FilePasswordProvider.EMPTY)
                    .forEach(keys::add);
            if (keys.isEmpty()) {
                throw new IOException("SSH 私钥文件里没有可用密钥: " + keyFile);
            }
            return keys;
        } catch (IOException error) {
            throw error;
        } catch (RuntimeException | java.security.GeneralSecurityException error) {
            throw new IOException("SSH 私钥读取失败 " + keyFile + " → " + messageOf(error), error);
        }
    }

    private static String messageOf(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message == null || message.isEmpty() ? String.valueOf(error) : message;
    }

    private static void closeQuietly(ClientSession session) {
        if (session == null) {
            return;
        }
        try {
            session.close();
        } catch (IOException | RuntimeException ignored) {
            // 与 Node 的 destroyTunnel 一致：收尾异常一律吞掉
        }
    }

    /** 一条已认证会话 + 它自己的本地监听。 */
    private static final class MinaSession implements Session {

        private final SshClient client;
        private final ClientSession session;
        private final SshTunnelSpec spec;
        private final AppLogger log;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final List<ChannelDirectTcpip> channels = new ArrayList<>();
        private ServerSocket serverSocket;
        private Thread acceptThread;

        MinaSession(SshClient client, ClientSession session, SshTunnelSpec spec) {
            this.client = client;
            this.session = session;
            this.spec = spec;
            this.log = AppLog.createLogger(spec.channel());
            // Node: client.once('close'/'error', () => destroyTunnel())——SSH 断了就收摊本地监听，
            // 让 isListening() 转假；SshTunnels.ensure 下一次调用时会销毁旧会话并重建。
            // 两个回调分开挂，正对应 Node 的 'close'（无异常）与 'error'（带异常）两条支路。
            session.addSessionListener(new SessionListener() {
                @Override
                public void sessionException(org.apache.sshd.common.session.Session current, Throwable cause) {
                    onTunnelLost("SSH 连接异常，隧道失效（下次连接前自动重建）", cause);
                }

                @Override
                public void sessionClosed(org.apache.sshd.common.session.Session current) {
                    onTunnelLost("SSH 连接已关闭，隧道失效（下次连接前自动重建）", null);
                }
            });
        }

        /**
         * Node 的 {@code onTunnelLost}：只处理「自己」的隧道。
         *
         * <p>{@code closed} 已置位说明是 {@link #close()} 自己触发的收尾（含 {@code SshTunnels}
         * 主动销毁与进程退出），此时再打一条「隧道失效」是噪音——Node 侧靠
         * {@code tunnel.client !== client} 挡掉的正是这一类。
         */
        private void onTunnelLost(String message, Throwable cause) {
            if (closed.get()) {
                return;
            }
            if (cause == null) {
                log.warn(message, AppLog.fields().put("sshHost", spec.host()).build());
            } else {
                log.warn(message, AppLog.fields()
                        .put("sshHost", spec.host())
                        .error("error", cause)
                        .build());
            }
            close();
        }

        @Override
        public boolean isListening() {
            ServerSocket socket = serverSocket;
            return !closed.get() && socket != null && socket.isBound() && !socket.isClosed()
                    && session.isOpen();
        }

        @Override
        public void listen(int listenPort, String bindHost) throws IOException {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            try {
                socket.bind(new InetSocketAddress(bindHost, listenPort));
            } catch (IOException error) {
                // 端口已占用必须原样是 BindException：SshTunnels 只在这种情况下
                // 才回落到「复用已有隧道」，其它监听失败要上抛
                socket.close();
                throw error;
            }
            this.serverSocket = socket;
            Thread thread = new Thread(this::acceptLoop, "gb-" + spec.channel() + "-tunnel-accept");
            thread.setDaemon(true);
            this.acceptThread = thread;
            thread.start();
        }

        private void acceptLoop() {
            ServerSocket socket = serverSocket;
            while (!closed.get() && socket != null && !socket.isClosed()) {
                Socket accepted;
                try {
                    accepted = socket.accept();
                } catch (IOException | RuntimeException error) {
                    if (!closed.get()) {
                        log.warn("隧道监听异常，隧道失效（下次连接前自动重建）", AppLog.fields()
                                .error("error", error)
                                .build());
                        close();
                    }
                    return;
                }
                forward(accepted);
            }
        }

        private void forward(Socket accepted) {
            log.debug("隧道收到新连接", AppLog.fields()
                    .put("remotePort", (long) accepted.getPort())
                    .build());
            try {
                // 对应 Node 的 client.forwardOut('127.0.0.1', 0, cfg.forwardHost, cfg.forwardPort, cb)：
                // ⚠ MINA 的签名是 (local, remote)，**第一个参数是本端来源、第二个才是转发目标**。
                // 反过来写远端会去连「本端临时端口」，sshd 日志是
                // `error: connect_to 127.0.0.1 port <临时端口>: failed.`，客户端只看到 EOF，
                // 上游报「HTTP/1.1 header parser received no bytes」（Neo4j / HugeGraph 都一样）。
                ChannelDirectTcpip channel = session.createDirectTcpipChannel(
                        new SshdSocketAddress(accepted.getInetAddress().getHostAddress(), accepted.getPort()),
                        new SshdSocketAddress(spec.forwardHost(), spec.forwardPort()));
                channel.open().verify(CHANNEL_OPEN_TIMEOUT_MILLIS);
                synchronized (channels) {
                    channels.add(channel);
                }
                channel.addCloseFutureListener(future -> {
                    log.debug("隧道转发流关闭", AppLog.fields()
                            .put("remotePort", (long) accepted.getPort())
                            .build());
                    closeSocket(accepted, log);
                });

                // 两个方向各一条守护线程：本端 → 远端写 getInvertedIn()，远端 → 本端读 getInvertedOut()。
                // 这里不能沿用 setIn/setOut：ChannelDirectTcpip.doOpen() 会自建管道并覆盖 in。
                Thread uplink = pumpThread("gb-" + spec.channel() + "-tunnel-up-" + accepted.getPort(),
                        accepted.getInputStream(), channel.getInvertedIn(), accepted, channel, false);
                Thread downlink = pumpThread("gb-" + spec.channel() + "-tunnel-down-" + accepted.getPort(),
                        channel.getInvertedOut(), accepted.getOutputStream(), accepted, channel, true);
                uplink.start();
                downlink.start();
            } catch (IOException | RuntimeException error) {
                log.warn("隧道转发失败", AppLog.fields()
                        .put("target", spec.forwardHost() + ":" + spec.forwardPort())
                        .put("remotePort", (long) accepted.getPort())
                        .error("error", error)
                        .build());
                closeSocket(accepted, log);
            }
        }

        /**
         * 单向泵数据。{@code closeOnEnd} 区分两个方向：
         * 本端读完（客户端不再发数据）只是半关闭，必须等远端把响应写完；
         * 远端读完才代表这次转发结束，可以收掉本端连接、关通道。
         */
        private Thread pumpThread(String name, InputStream from, OutputStream to, Socket owner,
                                  ChannelDirectTcpip channel, boolean closeOnEnd) {
            Thread thread = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try {
                    int read;
                    while ((read = from.read(buffer)) >= 0) {
                        if (read == 0) {
                            continue;
                        }
                        to.write(buffer, 0, read);
                        to.flush();
                    }
                } catch (IOException | RuntimeException error) {
                    if (!closed.get()) {
                        log.debug("隧道转发流中断", AppLog.fields()
                                .put("remotePort", (long) owner.getPort())
                                .error("error", error)
                                .build());
                    }
                } finally {
                    if (closeOnEnd) {
                        closeChannel(channel);
                        closeSocket(owner, log);
                    }
                }
            }, name);
            thread.setDaemon(true);
            return thread;
        }

        private static void closeChannel(ChannelDirectTcpip channel) {
            try {
                channel.close();
            } catch (IOException | RuntimeException ignored) {
                // 通道已断时 close 也会抛，与 Node 的 destroyTunnel 一样吞掉
            }
        }

        private static void closeSocket(Socket socket, AppLogger log) {
            try {
                socket.close();
                log.debug("隧道客户端连接关闭", AppLog.fields()
                        .put("remotePort", (long) socket.getPort())
                        .build());
            } catch (IOException | RuntimeException ignored) {
                // 转发通道已关，socket 关不掉也无从补救
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                if (serverSocket != null) {
                    serverSocket.close();
                }
            } catch (IOException | RuntimeException ignored) {
                // Node: try { tunnel.server.close(); } catch (e) { /* 忽略 */ }
            }
            synchronized (channels) {
                for (ChannelDirectTcpip channel : channels) {
                    try {
                        channel.close();
                    } catch (IOException | RuntimeException ignored) {
                        // 同上
                    }
                }
                channels.clear();
            }
            closeQuietly(session);
            try {
                client.stop();
            } catch (RuntimeException ignored) {
                // Node: try { tunnel.client.end(); } catch (e) { /* 忽略 */ }
            }
            Thread thread = acceptThread;
            if (thread != null) {
                thread.interrupt();
            }
        }
    }
}
