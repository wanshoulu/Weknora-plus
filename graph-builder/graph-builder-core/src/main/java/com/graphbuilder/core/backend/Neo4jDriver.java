package com.graphbuilder.core.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Neo4j 连接的最小 SPI：{@code driver → session → (run | beginTransaction)}。
 *
 * <p><b>为什么要这层接缝</b>：Node 侧 {@code neo4j-backend.js} 直接用官方 Bolt driver
 * （{@code neo4j-driver}）。按既定选型（docs/00-migration-plan.md §2.2），Java 侧<b>不引入</b>
 * {@code neo4j-driver}，改走 HTTP tx 端点（{@link Neo4jHttpDriver}），避免与宿主平台的
 * driver 版本冲突。但「写入主体」的对拍必须落在一个稳定接缝上——传输层两侧注定不同
 * （错误码、重试、事务语义），能逐字对拍的是<b>语句序列</b>：每条 {@code (cypher, params)}
 * 的文本、顺序、批次切分与事务边界。于是接缝定在本接口：Node 侧替换 {@code require.cache}
 * 里的 driver，Java 侧注入 {@link Factory}，两边的假实现都只做三件事——记录调用、
 * 按脚本回响应、统计 session / tx 生命周期（见 docs/03-parity-testing.md §3.12）。
 *
 * <p><b>与 Bolt 语义的对齐点</b>：
 * <ul>
 *   <li>{@link #session()} 对应 {@code driver.session()}（默认读模式），
 *       {@link #writeSession()} 对应 {@code driver.session({defaultAccessMode: WRITE})}；</li>
 *   <li>{@link Record#get(String)} 对<b>未知字段抛错</b>——Bolt 就是这个行为，
 *       也正是 {@code waitIndexOnline} 里那个 {@code try/catch(row.get('failureMessage'))} 的由来；</li>
 *   <li>{@link Session#run(String)}（不带参数）与 {@code run(cypher, null)} 等价：
 *       Node 侧 {@code CREATE INDEX} 就是单参调用，对拍 golden 把它记成 {@code params: null}。</li>
 * </ul>
 *
 * <p>参数值的类型约定：{@code rows} 传 {@code ArrayNode}（批量行），整数（{@code limit} /
 * {@code skip}）传 {@link Long} 而不是 {@link Double}——Cypher 的 {@code LIMIT} 只接受整数，
 * {@code 2000.0} 会被服务端拒绝（Node 用 {@code neo4j.int()} 表达的正是同一件事）。
 */
public interface Neo4jDriver extends AutoCloseable {

    /** 默认读模式的 session（{@code readPaged} 用它，失败后可整条重建）。 */
    Session session();

    /** 写模式 session（{@code deployDocument} 全程只用一条）。 */
    Session writeSession();

    @Override
    void close();

    /** 一条连接。{@link #close()} 幂等：分页重试路径会关掉半死连接再换新的。 */
    interface Session extends AutoCloseable {

        default Result run(String cypher) {
            return run(cypher, null);
        }

        Result run(String cypher, Map<String, Object> params);

        Transaction beginTransaction();

        @Override
        void close();
    }

    /** 显式事务：每批写入一个，失败必须 {@link #rollback()}（否则事务内存不释放）。 */
    interface Transaction {

        default Result run(String cypher) {
            return run(cypher, null);
        }

        Result run(String cypher, Map<String, Object> params);

        void commit();

        void rollback();
    }

    /** 查询结果：只暴露记录列表（Neo4j 通道的语句都是「一次拿全」，不需要流式消费）。 */
    final class Result {

        private final List<Record> records;

        public Result(List<Record> records) {
            this.records = records == null ? List.of() : List.copyOf(records);
        }

        public static Result empty() {
            return new Result(List.of());
        }

        public static Result of(Record... records) {
            return new Result(List.of(records));
        }

        public List<Record> records() {
            return records;
        }

        /** {@code r.records[0]}：没有记录时是 null（调用方按 Node 的 {@code record ? … : 0} 处理）。 */
        public Record first() {
            return records.isEmpty() ? null : records.get(0);
        }
    }

    /**
     * 一条记录：既支持 {@code get("name")} 也支持 {@code get(0)}。
     *
     * <p>值的类型是「传输层给的原始形态」：HTTP 通道是 {@code String / Long / Double /
     * Boolean / List / Map / null}，对拍用的假 driver 直接放 {@code JsonNode}。
     * 归一化统一收在 {@code Neo4jBackend} 的 {@code numberOrZero} / {@code text} 两个助手上。
     */
    final class Record {

        private final List<String> keys;
        private final List<Object> values;

        public Record(List<String> keys, List<Object> values) {
            this.keys = List.copyOf(keys);
            this.values = new ArrayList<>(values);
        }

        /** 按「键, 值」对构造（顺序即 {@code RETURN} 的列序，{@code get(0)} 依赖它）。 */
        public static Record of(Object... pairs) {
            List<String> keys = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            for (int index = 0; index < pairs.length; index += 2) {
                keys.add((String) pairs[index]);
                values.add(pairs[index + 1]);
            }
            return new Record(keys, values);
        }

        public List<String> keys() {
            return keys;
        }

        public int size() {
            return keys.size();
        }

        /** 未知字段抛错（对齐 Bolt）。 */
        public Object get(String key) {
            int at = keys.indexOf(key);
            if (at < 0) {
                throw new IllegalArgumentException("记录里没有字段 " + key);
            }
            return values.get(at);
        }

        public boolean has(String key) {
            return keys.contains(key);
        }

        /** 越界返回 null：Neo4j 通道的 {@code get(0)} 只用在恒有单列的 count 语句上。 */
        public Object get(int index) {
            return index >= 0 && index < values.size() ? values.get(index) : null;
        }
    }

    /**
     * driver 工厂：{@code neo4j.driver(uri, auth.basic(user, password), …)} 的等价物。
     *
     * <p>宿主平台若自带 Bolt driver（或要走连接池 / 内网代理），
     * 用自己的实现覆盖即可：{@code new Neo4jBackend(transport, env, clock, sleeper, embedding, factory)}，
     * 或 {@code GraphBackends.registerBackend("neo4j", …)} 整体换掉后端。
     */
    @FunctionalInterface
    interface Factory {

        Neo4jDriver open(String uri, String user, String password);
    }
}
