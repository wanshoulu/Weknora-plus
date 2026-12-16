package com.graphbuilder.server.service;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * {@code startVectorQaMaintenance()}（{@code routes/vector-qa.js:619–628}，批次 V7）。
 *
 * <p>两件事：<b>启动时一次</b>「恢复状态 + 清理过期」（{@link VectorQaJobRegistry#reconcileAll()}），
 * 之后<b>每小时一次</b>只清理过期（{@link VectorQaJobRegistry#prune()}）。
 *
 * <p><b>两处 Java 特有的取舍</b>：
 * <ol>
 *   <li>Node 的 {@code pruneTimer.unref()} 是「这个定时器<b>不</b>把进程钉在事件循环上」。
 *       Java 没有 unref，对位物是<b>守护线程</b>：{@link ThreadFactory} 里
 *       {@code setDaemon(true)}，于是 JVM 不会因为这一个定时器而拒绝退出；</li>
 *   <li>{@code if (!pruneTimer)} 的幂等守卫在这里是 {@link #start()} 的
 *       {@code scheduled == null} 判定——重复调 {@code start()} 只<b>重跑</b>前半
 *       （reconcile + prune），定时器<b>只装一次</b>。golden 的
 *       {@code maintenancePrunesExpiredAndLogsOneLine} 与
 *       {@code maintenanceReconcilesInterruptedTasksOnStart} 各调一次，
 *       钉的正是「前半每次都跑、后半只装一次」这个不对称。</li>
 * </ol>
 *
 * <p><b>第三件事是批次 V8b 补的、Node 侧没有对位物的关停保险</b>
 * （{@code docs/05-vector-qa-migration-plan.md} §4.4「父死子亡」的<b>父进程那一半</b>）：
 * <ol start="3">
 *   <li>{@link #start()} 另外装一个 JVM shutdown hook（{@link #HOOK_THREAD_NAME}），
 *       hook 体只做一件事——{@link VectorQaJobRegistry#cancelAllInFlight()}，
 *       也就是「SIGTERM → 等 {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms → SIGKILL」
 *       把计算子进程收干净。Node 不需要这一半：它的 fork 子进程在父进程消失时靠
 *       {@code process.on('disconnect')} 自己退，而 Java 的子进程<b>会活下来</b>；</li>
 *   <li>{@link #stop()}（生产由 {@code @Bean(destroyMethod = "stop")} 调）<b>先取消在跑与排队的作业</b>，
 *       再关定时器、再摘 hook。于是两条路都通：正常 {@code SIGTERM} → Spring 关上下文 →
 *       {@code destroyMethod} 那一路；上下文没关成就退（{@code Runtime.halt}、
 *       宿主直接拔电之外的任何 {@code System.exit}）→ hook 那一路。</li>
 * </ol>
 *
 * <p>⚠ 两路<b>撞在一起</b>是常态（Spring 自己的 shutdown hook 关上下文 → {@code destroyMethod}，
 * 与本类的 hook <b>同一毫秒并发</b>），这里<b>刻意不加「只取消一次」的一次性闸门</b>：
 * 闸门会留一个洞——万一两路之间又排进来一个作业（关停期间还有请求进来），闸门会让它
 * <b>永远没人取消</b> ⇒ 正好留下本类要消灭的那个孤儿。
 *
 * <p>⚠⚠ 但「不加闸门」<b>不等于</b>「靠 {@code cancelAllInFlight()} 天然幂等」——那句话在<b>并发</b>下
 * 是<b>假的</b>（批次 V8f 的真机 bug，宿主机 §5.1 实测）：{@code cancelTaskWork} 对<b>活跃</b>运行
 * 只置 {@code cancelled} 标志、<b>不清</b> {@code runActive}（清它是 waiter 线程在子进程退出<b>之后</b>的事）
 * ⇒ 同一毫秒进来的两路<b>都</b>数到同一个作业、<b>各打一行</b>「已取消在跑/排队作业 1 个」，
 * 还各发一发 {@code terminate()}、各等一轮 {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms
 * （取消本身幂等 ⇒ <b>行为无害</b>，盘上照样 {@code cancelled}、子进程照样收干净，只是日志多一行、
 * 关停墙钟可能翻倍）。「第一路收完之后队列已空」只在<b>顺序</b>调用时成立，而旧测试
 * {@code hookAndDestroyPathDoNotCancelTwice} 钉的正是顺序那一面 ⇒ 真机并发时它<b>照不到</b>。
 *
 * <p>✅ 互斥现在由 {@link VectorQaJobRegistry#cancelAllInFlight()} 内部的<b>逐 job 认领</b>保证：
 * 认领挂在 <b>job 对象</b>上而不是挂在方法上 ⇒ 日志只打一行、SIGTERM 只发一发、只等一轮，
 * 而<b>仍然没有</b>上面那个闸门的洞（两路之间新排进来的作业是新的 job、标志天然是 {@code false}，
 * 后到的那一路照样认领）。
 *
 * <p>⚠⚠ 但逐 job 认领又把<b>另一件坏事</b>顺手带出来了（批次 V8h 的真机 bug，宿主机 §5.1 实测：
 * 那行日志从 stdout 里<b>彻底消失</b>，{@code grep -c} = 0，而行为面全对）：<b>认领不到的那一路会立刻返回</b>。
 * 真机上 hook 那一路没有「关上下文」的开销、天生有 head start ⇒ <b>几乎总是它抢到认领</b>
 * ⇒ {@link #stop()} 那一轮数到 {@code 0}、<b>毫秒级返回</b> ⇒ {@code context.close()} 立刻走完。
 * 而 Spring 的 {@code SpringApplicationShutdownHook.run()} 是<b>三步顺序</b>的：
 * ① 关上下文（{@code destroyMethod} 就在这里面）⇒ ② … ⇒ ③ <b>停日志系统</b>
 * （{@code logging.register-shutdown-hook} 缺省 {@code true} ⇒ {@code LogbackLoggingSystem}
 * 的 shutdown handler 就是 {@code LoggerContext.stop()}，挂在第三步）。
 * 于是 hook 那一路等满 {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms 之后才写的那行日志
 * <b>落进了已经停掉的 appender</b>——探针实测：{@code logSink.info} <b>确实被调用了</b>
 * （trace 里看得见），stdout 里却<b>一行都没有</b>。
 * ⚠ V8f 之前之所以看得见（那时是<b>两行</b>），恰恰是因为两路各跑完整一轮 ⇒ {@code stop()}
 * 把 {@code context.close()} <b>阻塞了 ~10 s</b> ⇒ logback 一直活着。V8f 修掉「两行」的同时，
 * 也无意中拆掉了「挡住 logback teardown」这个<b>副作用</b> ⇒ 变成 0 行。
 *
 * <p>✅ 修法是把那个副作用<b>升格成显式契约</b>（{@link #roundLatch} 「关停轮次闩」）：
 * <b>后到的那一路必须 join 先到那一路的完整一轮——含日志语句本身——才返回</b>。
 * 于是无论哪一路先抢到作业，{@code stop()} 都不会在「本轮的取消 + 日志」做完之前返回
 * ⇒ {@code context.close()} 被挡住 ⇒ logback 还活着 ⇒ <b>那一行必然落盘，且只有一行</b>。
 * ⚠ join 的是<b>同一轮</b>、不是「再来一轮」⇒ 墙钟仍是一轮，V8f 压回来的「不翻倍」没丢；
 * join <b>有上界</b>（{@link #ROUND_JOIN_MILLIS}，见该常量的注释）⇒ 绝不会把关停挂死；
 * join 之后<b>仍然跑自己那一遍</b> ⇒ 上面那个「一次性闸门会漏掉新排进来的作业」的洞也没被重新打开。
 * ⚠ 别去改 {@code logging.register-shutdown-hook} 来「修」这一条：
 * 那只是把症状掩掉（且宿主自己的配置未必跟着改），
 * 真因是「日志语句跟日志系统 teardown 之间没有发生顺序关系」。
 *
 * <p>⚠ hook <b>必须摘</b>：不摘的话每个 Spring 上下文都在 JVM 上留一个钩子，
 * 测试里一个用例一份 registry，几十个钩子各持一份 registry 不放（既是内存泄漏，
 * 也会让「JVM 退出前跑完所有 hook」这件事变慢）。摘的时候 {@link RuntimeException} 一律吞掉：
 * JVM 正在退出时 {@code removeShutdownHook} 抛 {@link IllegalStateException}，
 * 而那一刻 hook 自己正要跑，摘不掉也无所谓。
 *
 * <p>{@link #stop()} 也是给测试的收尾：守护线程虽然不挡退出，
 * 但一个用例一份 registry，不关就会在 surefire 的同一个 JVM 里攒出几十个空转线程。
 */
public final class VectorQaMaintenance {

    /** {@code const PRUNE_INTERVAL_MS = 60 * 60 * 1000}。 */
    public static final long PRUNE_INTERVAL_MS = 60L * 60 * 1000;

    /** 守护线程的名字（jstack / 日志里认得出是谁）。 */
    public static final String THREAD_NAME = "vector-qa-prune";

    /** 关停 hook 的线程名（{@code jstack} 里与 {@link #THREAD_NAME} 一样认得出是谁）。 */
    public static final String HOOK_THREAD_NAME = "vector-qa-shutdown";

    /**
     * 后到那一路 join 先到那一路的<b>上界</b>（批次 V8h）。
     *
     * <p>取「一轮关停最多能花多久」的上界：{@link VectorQaJobRegistry#cancelAllInFlight()}
     * 对活跃运行最多等<b>两轮</b> {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms
     * （SIGTERM 一轮 + 升级 SIGKILL 再一轮），再留 1 s 给写盘与日志 ≈ <b>11 s</b>。
     * ⚠ 这个上界只是「绝不把关停挂死」的安全阀，正常路径上 join 的是同一轮、
     * 先到那一路一完就醒；它远小于 Spring 自己等上下文关完的 10 分钟，
     * 也仍满足手册§5.1「{@code TimeoutStopSec} > 10 s（建议 60）」。
     * ⚠ 真超界（例如待取消的任务多到写盘就花掉 11 s）时 {@code stop()} 会先行返回、
     * 那行日志仍可能丢：见 {@code docs/04-integration-guide.md} §5.6 的第五条陷阱。
     */
    static final long ROUND_JOIN_MILLIS = VectorQaJobRegistry.KILL_WAIT_MILLIS * 2 + 1_000L;

    private final VectorQaJobRegistry registry;
    private ScheduledExecutorService scheduler;
    private Thread shutdownHook;

    /**
     * 「关停轮次闩」的锁：<b>只</b>护 {@link #roundLatch} 这一个字段，
     * 持锁段里<b>绝不</b> await / 绝不取消作业 ⇒ 不可能自锁。
     */
    private final Object roundLock = new Object();

    /**
     * 当前正在跑的那一轮关停（{@code null} = 没有）。后到那一路要 join 它
     * 才能往下走——这就是「日志写完之前 {@code stop()} 不返回」那条契约的载体。
     * ⚠ 刻意<b>不</b>放进 {@link VectorQaJobRegistry}：要挡住的是<b>日志语句</b>，
     * 而那句话在本类而不在 registry（registry 一行未改 ⇒ V8g 的锁边界全保持）。
     */
    private CountDownLatch roundLatch;

    public VectorQaMaintenance(VectorQaJobRegistry registry) {
        this.registry = registry;
    }

    public VectorQaJobRegistry registry() {
        return registry;
    }

    /**
     * 幂等地跑一次「恢复 + 清理」，并<b>至多装一次</b>每小时的定时器与关停 hook。
     *
     * <p>⚠ 清理<b>只跑一次</b>：{@link VectorQaJobRegistry#reconcileAll()} 的尾巴就是
     * {@code prune()}（对位 Node 的 {@code listTaskIds().forEach(...); prune();}），
     * 这里再补一发就会多打一行「已清理过期任务 N 个」——
     * {@code maintenancePrunesExpiredAndLogsOneLine} 钉的正是<b>一行</b>。
     */
    public synchronized void start() {
        registry.reconcileAll();
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory());
            scheduler.scheduleWithFixedDelay(registry::prune, PRUNE_INTERVAL_MS, PRUNE_INTERVAL_MS,
                    TimeUnit.MILLISECONDS);
        }
        if (shutdownHook == null) {
            Thread hook = new Thread(this::cancelInFlight, HOOK_THREAD_NAME);
            // daemon 位是**继承创建者**的：显式钉成 false，别让它跟着调用方漂
            hook.setDaemon(false);
            try {
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHook = hook;
            } catch (IllegalStateException alreadyShuttingDown) {
                // JVM 已经在退出了：装不上就算了，退出序列自己会把 hook 跑完
            }
        }
    }

    /** 定时器装了没有（对拍与装配测试读它，不去等一小时）。 */
    public synchronized boolean scheduled() {
        return scheduler != null;
    }

    /**
     * 关停 hook（{@code null} = 没装 / 已摘）。装配与单测读它：既能断「{@code initMethod} 真装了 hook」，
     * 也能直接 {@code shutdownHook().run()} 把 hook 体在当前线程里跑一遍
     * （{@link Thread#run()} 对<b>没启动过</b>的线程就是「直接调那个 {@code Runnable}」），
     * 于是不必真去退一个 JVM 才能验关停面。
     */
    public synchronized Thread shutdownHook() {
        return shutdownHook;
    }

    /**
     * 关停：<b>先</b>取消在跑与排队的作业（SIGTERM → {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms
     * → SIGKILL），<b>再</b>关定时器，<b>最后</b>摘 hook。重复调用是空操作。
     *
     * <p>顺序有讲究：先取消，才不会「定时器已关、作业还在跑」地退出去；
     * hook 放到最后摘，是因为摘早了万一取消这一步抛异常，JVM 就再没有第二道保险。
     *
     * <p>⚠ 本方法<b>会阻塞</b>（这是契约，不是副作用）：除了自己那一轮的
     * {@value VectorQaJobRegistry#KILL_WAIT_MILLIS} ms × 2，若 hook 那一路已先抢到作业，
     * 还要 join 它的完整一轮（上界 {@link #ROUND_JOIN_MILLIS}）。生产上它跑在
     * {@code context.close()} 里面 ⇒ 正是这个阻塞把 logback 的 teardown 挡在了日志之后（批次 V8h）。
     * 宿主侧的 {@code TimeoutStopSec} 要留够（手册 §5.1：> 10 s，建议 60）。
     */
    public synchronized void stop() {
        cancelInFlight();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        Thread hook = shutdownHook;
        shutdownHook = null;
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException shuttingDown) {
                // JVM 正在退出：这一刻 hook 自己就在跑，摘不掉也无所谓
            }
        }
    }

    /**
     * hook 体与 {@link #stop()} 共用的那一半：<b>只</b>取消作业，不碰定时器、不摘 hook。
     *
     * <p>刻意<b>不</b>走 {@code synchronized}：hook 线程与 Spring 的 destroy 线程可能同时到这里，
     * 抢 {@code this} 的监视器只会让后到的那一路<b>阻塞着</b>等前一路把 5 s + 5 s 走完
     * ⇒ 关停墙钟直接翻倍；互斥已经在 {@link VectorQaJobRegistry#cancelAllInFlight()} 里
     * 按<b>逐 job 认领</b>做好了（没认领到的那一路立刻返回 {@code 0} ⇒ 下面 {@code cancelled > 0}
     * 的判定让日志只打一行）。⚠ 别把这里改成 {@code synchronized}「顺手去重」。
     * ⚠ 也正因如此，{@link #stop()}（持 {@code this} 监视器）里调它才不会与 hook 那一路互等：
     * 后到那一路等的是 {@link #roundLatch}（<b>不</b>需要 {@code this}）⇒ 无死锁。
     *
     * <p>⚠⚠ 但「立刻返回 {@code 0}」<b>不能</b>直接当成行为（批次 V8h）：
     * 后到那一路必须先 {@link #enterRound()} join 先到那一路的<b>完整一轮</b>（含日志语句），
     * 否则真机上那行日志会写进已被 Spring 停掉的 logback（见类注释的 V8h 那两段）。
     *
     * <p>异常一律收进日志：关停路径上抛出去只会让 hook 线程带着栈痕死掉，作业照样没人收。
     */
    private void cancelInFlight() {
        CountDownLatch owned = enterRound();
        try {
            int cancelled = registry.cancelAllInFlight();
            if (cancelled > 0) {
                registry.logSink().info("[vector-qa] 关停：已取消在跑/排队作业 " + cancelled + " 个");
            }
        } catch (RuntimeException error) {
            registry.logSink().error("[vector-qa] 关停取消失败 " + VectorQaLogSink.stackTraceOf(error));
        } finally {
            // ⚠ 必须在上面那句日志<b>之后</b>才 countDown：先放闩就等于没挡（H02）
            exitRound(owned);
        }
    }

    /**
     * 进一轮关停：先把自己的闩挂上去，再 join 已在跑的那一轮（≤ {@link #ROUND_JOIN_MILLIS}）。
     *
     * <p>⚠ 顺序有讲究：<b>先换闩再 await</b>。反过来（先 await 再换）会留一个窗口：
     * 第三路在我 await 期间进来会看到「没人在跑」而直接往下走。
     * 换完之后第三路 join 的是<b>我</b>，我 join 的是前一轮 ⇒ 串成一条链，仍是有界等待。
     *
     * @return 本轮属于自己的闩（交给 {@link #exitRound} 在 {@code finally} 里放）
     */
    private CountDownLatch enterRound() {
        CountDownLatch previous;
        CountDownLatch mine = new CountDownLatch(1);
        synchronized (roundLock) {
            previous = roundLatch;
            roundLatch = mine;
        }
        if (previous != null) {
            try {
                previous.await(ROUND_JOIN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                // 关停路径上被打断也要把自己那一轮跑完：作业不能没人收
                Thread.currentThread().interrupt();
            }
        }
        return mine;
    }

    /** 放闩：摘字段 + {@code countDown}。⚠ 叫用点必须在日志语句<b>之后</b>（见 {@link #cancelInFlight()}）。 */
    private void exitRound(CountDownLatch mine) {
        synchronized (roundLock) {
            if (roundLatch == mine) {
                roundLatch = null;
            }
        }
        mine.countDown();
    }

    private static ThreadFactory daemonFactory() {
        return runnable -> {
            Thread thread = new Thread(runnable, THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        };
    }
}
