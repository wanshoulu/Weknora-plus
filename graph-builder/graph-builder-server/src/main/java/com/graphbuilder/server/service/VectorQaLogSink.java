package com.graphbuilder.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * vector-qa 往「控制台」写的那几行的出口（批次 V7）。
 *
 * <p>Node 侧是裸的 {@code console.log} / {@code console.error}，而生成器把它们<b>整个换掉</b>
 * 收进观测面（{@code parity/dump-vectorqa.js} 的 {@code rtLogs}）——于是「清理了几个过期任务」
 * 这句中文文案成了<b>可对的契约</b>。Java 侧要复现同一件事，就得有一个能换的出口：
 * 生产用 {@link #SYSTEM}，对拍时换成一个收集器。
 *
 * <p>⚠ <b>{@link #SYSTEM} 必须走 SLF4J，绝不能换成 {@code System.Logger}</b>（批次 V8e 的真机 bug）：
 * {@code System.Logger} 在 Boot 下是 {@code System.Logger → JUL → SLF4JBridgeHandler} 的两跳，
 * 而 {@code java.util.logging.LogManager} 自己注册了一个关停钩子（{@code LogManager$Cleaner}），
 * 它在 JVM 关停时会先 {@code reset()} 掉<b>所有</b> JUL handler ⇒ 桥被拆。探针实测：
 * 运行期 JUL 根 handler 是 {@code 1[org.slf4j.bridge.SLF4JBridgeHandler]}，
 * <b>关停时刻变成 {@code 0[]}</b>，于是关停路径上的 {@code System.Logger} 日志<b>一个字都不落盘</b>
 * （3/3 次复现，不是竞态）；同一时刻直接走 SLF4J 的那条<b>每次都落</b>。
 * 后果就是优雅关停的行为全对（作业取消、盘上 {@code cancelled}、无孤儿进程），
 * 但手册 §5.1 的验收判据「{@code [vector-qa] 关停：已取消在跑/排队作业 N 个}」这一行<b>凭空消失</b>。
 * {@code logging.register-shutdown-hook} 开关两种取值下结论都一样（SLF4J 那条照落）。
 *
 * <p>⚠⚠ 但 SLF4J <b>也不是万能的</b>（批次 V8h 的真机 bug，宿主机 §5.1 实测：
 * 行为面全对、那行却 <b>0 行</b>）：换到 SLF4J 只保证了「有人接」，
 * <b>不</b>保证「接的时候 logback 还活着」。{@code logging.register-shutdown-hook}
 * 缺省是 {@code true}，于是 {@code LogbackLoggingSystem} 的 shutdown handler
 * （就是 {@code LoggerContext.stop()}）被挂进 Spring 自己的
 * {@code SpringApplicationShutdownHook}，而那个 hook 是<b>三步顺序</b>的：
 * ① 关上下文（{@code destroyMethod} 在这里面）⇒ ② … ⇒ ③ 停日志系统。
 * ⇒ <b>关停路径上的日志必须在上下文关完之前写完</b>，否则写进的是死 appender。
 * 那一行的写出时机由 {@link VectorQaMaintenance} 的「关停轮次闩」保证：
 * 后到的那一路（通常就是 {@code destroyMethod=stop}）<b>不会</b>在先到那一路
 * 把日志写完之前返回 ⇒ {@code context.close()} 被挡住 ⇒ logback 还活着。
 * ⚠ 所以别把「换门面」当成「关停日志一定能落盘」的充分条件；
 * 也别用「把 {@code logging.register-shutdown-hook} 关掉」去修它（那只是掩盖，
 * 且宿主自己的配置未必跟着改）。
 *
 * <p>logger 名<b>刻意保持</b> {@code "com.graphbuilder.server.vectorqa"} 这个字面量
 * （不是类名）：换成 SLF4J 之后运行期的输出形状与级别过滤（{@code logging.level.com.graphbuilder}）
 * 与从前逐字相同，宿主侧任何按名字配的 appender 也不用改。
 *
 * <p><b>一条 = 一次调用</b>：Node 的 {@code console.error('[vector-qa]', error.stack)} 是
 * <b>两个</b>实参，收集时按 {@code items.map(String).join(' ')} 拼成一行
 * ⇒ 调用方必须<b>自己拼好</b>再传进来（{@link #stackTraceOf} 就是那半个 {@code error.stack}）。
 * 拼错了 golden 的 {@code sideEffects.logs} 会立刻红。
 *
 * <p>⚠ 擦除口径（「只留第一物理行 + {@code XxxError: …} → {@code <error>} + 擦绝对路径」）
 * 在<b>对拍侧</b>做（{@code VectorQaRoutesGolden.scrubLog}），不在这里：生产日志要留全栈。
 */
public interface VectorQaLogSink {

    /** {@code console.log(...)}。 */
    void info(String message);

    /** {@code console.error(...)}。 */
    void error(String message);

    /** 生产实现：走 SLF4J（INFO / ERROR），理由见类注释里那条「关停时 JUL 桥被拆」。 */
    VectorQaLogSink SYSTEM = new VectorQaLogSink() {

        private final Logger logger = LoggerFactory.getLogger(LOGGER_NAME);

        @Override
        public void info(String message) {
            logger.info(message);
        }

        @Override
        public void error(String message) {
            logger.error(message);
        }
    };

    /**
     * {@link #SYSTEM} 用的 logger 名。<b>刻意是字面量而不是任何类名</b>：
     * 它对齐的是 Node 侧那几行 {@code console.log('[vector-qa]', …)} 的<b>子系统</b>，
     * 而 vector-qa 的日志分散在 service / web 两个包的多个类里，用类名会把同一个子系统劈成好几个 logger。
     */
    String LOGGER_NAME = "com.graphbuilder.server.vectorqa";

    /**
     * {@code error && error.stack ? error.stack : error} 的 Java 对位物：
     * {@code printStackTrace} 的文本，<b>第一行</b>是 {@code 类名: 消息}
     * （与 JS 栈的第一行 {@code TypeError: 消息} 同形，于是同一个擦除正则两侧都吃得下）。
     */
    static String stackTraceOf(Throwable error) {
        if (error == null) {
            return "null";
        }
        StringWriter writer = new StringWriter();
        error.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }
}
