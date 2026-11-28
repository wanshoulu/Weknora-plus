package com.graphbuilder.server.spi;

import java.io.IOException;

/**
 * SSH 本地端口转发 SPI：替代 Node 版的 {@code ssh2}，默认实现用 Apache MINA SSHD。
 *
 * <p>为什么要隔离（docs/00-migration-plan.md §2.2）：目标图库常常只在服务器本机可达
 * （Node 仓库注释里的原始场景是「Milvus 19530 未对公网放行」），所以部署链路需要一个
 * 进程内的 {@code 127.0.0.1:<listenPort> → 远端 <forwardHost>:<forwardPort>} 转发。
 * SSH 客户端库是重依赖且授权敏感（本仓库刻意不用 JSch），宿主平台也往往已有自己的
 * 网络出口方案（VPC peering、堡垒机代理、mTLS 网关）——把它们挡在这个接口后面，
 * 宿主注册同类型 Bean 即可整体替换，{@code graph-builder-core} 完全不感知。
 *
 * <p><b>方法切分刻意贴着 Node 的三条 socket 操作</b>，这样状态机（直连优先 → 单例复用 →
 * 端口已被占用则复用 → 建连 → 监听失败则视为已有隧道）留在
 * {@code com.graphbuilder.server.service.SshTunnels} 里逐字对拍，SPI 只负责「能不能连上」：
 * <ol>
 *   <li>{@link #isPortOpen}：Node 的 {@code net.connect(port,'127.0.0.1')} + 1500ms 超时；</li>
 *   <li>{@link #connect}：Node 的 {@code new Client().connect(connectCfg)} + 等 {@code ready}；</li>
 *   <li>{@link Session#listen}：Node 的 {@code net.createServer(sock => client.forwardOut(...))}
 *       + {@code server.listen(port,'127.0.0.1')}。<b>转发管道的搭建是 listen 的实现细节</b>，
 *       调用方只关心「监听上了没有」。</li>
 * </ol>
 *
 * <p>实现方必须保证 {@link Session#close()} 幂等且不抛异常——Node 的 {@code destroyTunnel}
 * 对 {@code server.close()} 与 {@code client.end()} 都是 try/catch 吞掉的。
 *
 * <p>实现方还必须保证 {@link Session#isListening()} 在「SSH 被静默断开 / 本地监听已关」后
 * 返回 {@code false}：{@code SshTunnels.ensure} 靠它决定是复用单例还是销毁重建
 * （Node 侧读的是 {@code tunnel.server.listening}）。
 *
 * @see SshTunnelSpec
 */
public interface SshTunnelTransport {

    /** Node 侧 {@code isPortOpen} 的 {@code socket.setTimeout(1500)}。 */
    long PORT_PROBE_TIMEOUT_MILLIS = 1_500L;

    /**
     * {@code 127.0.0.1:<port>} 是否已被监听。
     *
     * <p>已有进程 / 手工隧道占用的端口可能就是可用转发，Node 直接复用它而不重建。
     * 探测失败（连接被拒、超时、无权限）一律返回 {@code false}，<b>不抛异常</b>。
     */
    boolean isPortOpen(int port);

    /**
     * 建立 SSH 会话并完成认证。
     *
     * @throws IOException 建连 / 认证 / 私钥读取失败。调用方会把 {@code e.getMessage()}
     *                     拼进 {@code ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED(502)} 的文案里，
     *                     因此实现方应当给出可操作的中文或标准异常文案
     */
    Session connect(SshTunnelSpec spec) throws IOException;

    /**
     * 一条已认证的 SSH 会话。生命周期由 {@code SshTunnels} 管（单例复用 + {@code close} 清态）。
     */
    interface Session extends AutoCloseable {

        /**
         * 在 {@code bindHost:listenPort} 上监听，并把每个接入连接转发到
         * {@code spec.forwardHost():spec.forwardPort()}。
         *
         * <p><b>端口已被占用</b>时必须抛 {@link java.net.BindException}（{@code IOException} 的子类）：
         * 调用方据此走「视为已有隧道，直接复用该端口」的回落分支（Node 侧
         * {@code if (e.code === 'EADDRINUSE') return url}）。<b>其它</b>监听失败（端口被系统保留、
         * 无权限、地址不可用）必须原样上抛——一律当成「端口被占」会返回一个没人监听的地址，
         * 把配置错误伪装成部署期的连接失败。
         */
        void listen(int listenPort, String bindHost) throws IOException;

        /**
         * 本地监听是否仍然存活（Node 的 {@code tunnel.server.listening}）。
         *
         * <p>{@code SshTunnels.ensure} 在复用单例<b>之前</b>调它：SSH 被静默断开
         * （keepalive 超时、服务端踢线、中间设备回收连接）后本地监听也随之关闭，
         * 若直接把旧地址返回给调用方，它会连到一个没人监听的本地端口（{@code ECONNREFUSED}），
         * 表现为「部署莫名失败」而不是「隧道重建」。返回 {@code false} 时调用方会
         * {@link #close()} 掉旧会话并重新建连。
         *
         * <p>默认 {@code true} 是给「宿主自己的网络出口方案」留的：VPC peering / 堡垒机代理
         * 这类没有本地监听的实现不需要存活探测。
         */
        default boolean isListening() {
            return true;
        }

        /**
         * 关闭监听与会话。幂等，且不抛异常（对应 Node 的 {@code destroyTunnel}）。
         */
        @Override
        void close();
    }
}
