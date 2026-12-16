package com.graphbuilder.server.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link VectorQaLogSink#SYSTEM} 这个<b>生产出口</b>的回归钉（批次 V8e，Bug B）。
 *
 * <p><b>为什么这一层要单独钉</b>：既有测试全都把 sink 换成收集器
 * （{@code VectorQaMaintenanceTest.CollectingLogs}、对拍侧的 {@code rtLogs}），
 * 于是「这行日志到底走哪个日志框架、关停时能不能落盘」<b>一例都没经过</b>。
 * 宿主机 §5.1 抓到的正是这一面：优雅关停的<b>行为</b>全对（作业取消、盘上 {@code cancelled}、
 * 无孤儿进程），但那行「{@code [vector-qa] 关停：已取消在跑/排队作业 1 个}」在 stdout 里
 * <b>凭空消失</b>，整个日志文件没有任何 shutdown 痕迹。
 *
 * <p><b>根因</b>（探针 3/3 次复现，不是竞态）：{@code System.Logger} 在 JDK 里由
 * {@code sun.util.logging.internal.LoggingProviderImpl$JULWrapper} 实现 ⇒ <b>两跳</b>
 * {@code System.Logger → JUL → SLF4JBridgeHandler → logback}；而
 * {@code java.util.logging.LogManager} 自己注册了关停钩子（{@code LogManager$Cleaner}），
 * JVM 关停时它先 {@code reset()} 掉<b>所有</b> JUL handler ⇒ 桥被拆。探针实测运行期
 * JUL 根 handler 是 {@code 1[org.slf4j.bridge.SLF4JBridgeHandler]}，<b>关停时刻变成 {@code 0[]}</b>
 * ⇒ 关停路径上的 {@code System.Logger} 日志一个字都不落；同一时刻直接走 SLF4J 的那条<b>每次都落</b>
 * （{@code logging.register-shutdown-hook} 两种取值下结论相同）。
 * 于是 {@link #stillReachesLogbackAfterTheJulBridgeIsTornDown} 就是那颗钉子：
 * 它把 JUL 根 handler 全摘掉来<b>复现关停时刻</b>，旧实现在这一例上必红。
 *
 * <p>⚠ 期望值一律写<b>字面量</b>（V6 立的纪律）：logger 名写
 * {@code "com.graphbuilder.server.vectorqa"} 而<b>不引</b> {@code VectorQaLogSink.LOGGER_NAME}。
 */
@DisplayName("vector-qa 生产日志出口：关停时也必须落盘（JUL 桥被拆的那一面）")
class VectorQaLogSinkTest {

    private static final String LOGGER_NAME = "com.graphbuilder.server.vectorqa";

    private Logger logger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> appender;
    private final List<Handler> detachedJulHandlers = new ArrayList<>();

    @BeforeEach
    void attachAppender() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        logger = context.getLogger(LOGGER_NAME);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void restoreEverything() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previousLevel);
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        for (int index = detachedJulHandlers.size() - 1; index >= 0; index--) {
            root.addHandler(detachedJulHandlers.get(index));
        }
        detachedJulHandlers.clear();
    }

    @Test
    @DisplayName("运行期：info → INFO、error → ERROR，logger 名是那个子系统字面量")
    void runtimeCallsReachLogbackWithTheirLevels() {
        VectorQaLogSink.SYSTEM.info("[vector-qa] 清理了 2 个过期任务");
        VectorQaLogSink.SYSTEM.error("[vector-qa] 向量化作业异常 boom");

        assertThat(messages()).containsExactly(
                "[vector-qa] 清理了 2 个过期任务",
                "[vector-qa] 向量化作业异常 boom");
        assertThat(levels()).containsExactly(Level.INFO, Level.ERROR);
        assertThat(appender.list).allSatisfy(event ->
                assertThat(event.getLoggerName())
                        .as("名字换了，宿主按名字配的 appender 与 logging.level 就都失效")
                        .isEqualTo(LOGGER_NAME));
    }

    @Test
    @DisplayName("根因钉：JUL 根 handler 全摘掉（= 真机 SIGTERM 时刻）之后仍然落盘")
    void stillReachesLogbackAfterTheJulBridgeIsTornDown() {
        tearOutJulRootHandlers();
        assertThat(java.util.logging.Logger.getLogger("").getHandlers())
                .as("先确认现场：这一刻 JUL 已经没有出口了，LogManager$Cleaner 关停时就是这个样子")
                .isEmpty();

        VectorQaLogSink.SYSTEM.info("[vector-qa] 关停：已取消在跑/排队作业 1 个");
        VectorQaLogSink.SYSTEM.error("[vector-qa] 关停取消失败 boom");

        assertThat(messages())
                .as("System.Logger 的两跳会被拆掉的桥吞掉，SLF4J 不会——手册 §5.1 的验收判据就是第一行")
                .containsExactly("[vector-qa] 关停：已取消在跑/排队作业 1 个",
                        "[vector-qa] 关停取消失败 boom");
        assertThat(levels()).containsExactly(Level.INFO, Level.ERROR);
    }

    @Test
    @DisplayName("消息逐字透传：{} 与 {0} 都不被当成占位符（调用方自己拼好整行）")
    void messageIsPassedThroughVerbatim() {
        VectorQaLogSink.SYSTEM.info("[vector-qa] 花括号 {} 与 {0} 原样上");

        assertThat(messages()).containsExactly("[vector-qa] 花括号 {} 与 {0} 原样上");
        assertThat(appender.list.get(0).getArgumentArray())
                .as("没有走参数化那条路，所以不存在「占位符对不上」的形变")
                .isNull();
    }

    @Test
    @DisplayName("stackTraceOf：第一行是「类名: 消息」（与 JS 栈第一行同形，两侧共用一个擦除正则）")
    void stackTraceFirstLineMatchesTheJsShape() {
        String trace = VectorQaLogSink.stackTraceOf(new IllegalStateException("坏了"));

        assertThat(trace.split("\n")[0].trim()).isEqualTo("java.lang.IllegalStateException: 坏了");
        assertThat(trace).as("生产日志要留全栈，擦除在对拍侧做").contains("\tat ");
        assertThat(VectorQaLogSink.stackTraceOf(null)).isEqualTo("null");
    }

    private List<String> messages() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<Level> levels() {
        return appender.list.stream().map(ILoggingEvent::getLevel).toList();
    }

    /** 复现「{@code LogManager$Cleaner} 在关停时刻 {@code reset()} 掉所有 JUL handler」那一步。 */
    private void tearOutJulRootHandlers() {
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        for (Handler handler : root.getHandlers()) {
            root.removeHandler(handler);
            detachedJulHandlers.add(handler);
        }
    }
}
