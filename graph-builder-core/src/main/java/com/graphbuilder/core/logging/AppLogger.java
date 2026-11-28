package com.graphbuilder.core.logging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.LongSupplier;

/**
 * 一个模块的日志入口，对应 {@code tools/logger.js} 里 {@code createLogger(module)} 的返回值。
 *
 * <p>四个级别各三种重载：只带消息、带结构化上下文、带异常。Node 的 {@code meta} 可以是
 * 对象也可以是 {@code Error}（{@code sanitizeMeta} 会把 Error 折成 {@code errorFields}），
 * Java 拆成两条显式重载，避免调用点再去手动包一层。
 *
 * <p>{@link #timer()} 对应 Node 的 {@code log.timer()}：业务链路计时，
 * 每条日志自动带上 {@code durationMs}。
 */
public final class AppLogger {

    private final String module;
    private final AppLog.Sink sink;

    AppLogger(String module, AppLog.Sink sink) {
        this.module = module;
        this.sink = sink;
    }

    /** 模块名（行里的 {@code [module]} 段）。 */
    public String module() {
        return module;
    }

    public void debug(String message) {
        write("debug", message, null);
    }

    public void debug(String message, JsonNode meta) {
        write("debug", message, meta);
    }

    public void debug(String message, Throwable error) {
        write("debug", message, AppLog.errorFields(error));
    }

    public void info(String message) {
        write("info", message, null);
    }

    public void info(String message, JsonNode meta) {
        write("info", message, meta);
    }

    public void info(String message, Throwable error) {
        write("info", message, AppLog.errorFields(error));
    }

    public void warn(String message) {
        write("warn", message, null);
    }

    public void warn(String message, JsonNode meta) {
        write("warn", message, meta);
    }

    public void warn(String message, Throwable error) {
        write("warn", message, AppLog.errorFields(error));
    }

    public void error(String message) {
        write("error", message, null);
    }

    public void error(String message, JsonNode meta) {
        write("error", message, meta);
    }

    public void error(String message, Throwable error) {
        write("error", message, AppLog.errorFields(error));
    }

    /** 业务链路计时：{@code Timer t = log.timer(); t.info("完成")}。 */
    public Timer timer() {
        return new Timer(this, System::currentTimeMillis);
    }

    /** 计时器（时钟可注入，供测试固定 {@code durationMs}）。 */
    public Timer timer(LongSupplier clock) {
        return new Timer(this, clock);
    }

    private void write(String level, String message, JsonNode meta) {
        AppLog.write(level, module, message, meta, sink);
    }

    /**
     * {@code log.timer()} 的返回值。
     *
     * <p>{@code Object.assign({durationMs}, meta)} 的键序语义在这里复刻：{@code durationMs} 永远
     * 排第一，调用方若也塞了 {@code durationMs} 会覆盖它（与 Node 一致）。
     */
    public static final class Timer {

        private final AppLogger logger;
        private final LongSupplier clock;
        private final long startedAt;

        Timer(AppLogger logger, LongSupplier clock) {
            this.logger = logger;
            this.clock = clock;
            this.startedAt = clock.getAsLong();
        }

        /** {@code elapsed()}：自计时开始经过的毫秒数。 */
        public long elapsed() {
            return clock.getAsLong() - startedAt;
        }

        public void debug(String message, JsonNode meta) {
            logger.debug(message, withDuration(meta));
        }

        public void info(String message, JsonNode meta) {
            logger.info(message, withDuration(meta));
        }

        public void warn(String message, JsonNode meta) {
            logger.warn(message, withDuration(meta));
        }

        public void error(String message, JsonNode meta) {
            logger.error(message, withDuration(meta));
        }

        public void error(String message, Throwable error) {
            logger.error(message, withDuration(AppLog.errorFields(error)));
        }

        private ObjectNode withDuration(JsonNode meta) {
            ObjectNode merged = AppLog.fields().put("durationMs", elapsed()).build();
            if (meta != null && meta.isObject()) {
                merged.setAll((ObjectNode) meta);
            } else if (meta != null && !meta.isNull() && !meta.isMissingNode()) {
                merged.set("value", meta);
            }
            return merged;
        }
    }
}
