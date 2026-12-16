package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.JsonValues;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 部署进度表：{@code GET /deploy-progress} 的数据源（key = {@code assetId + ':' + deployId}）。
 *
 * <p>移植自 {@code routes/org-graph.js} 的模块级 {@code deployProgress} Map。<b>内存态，
 * 进程重启即失</b>——Node 侧就是这个语义，前端轮询也只在一个部署会话内有意义，
 * 因此刻意不落盘、不进 Redis：多副本部署时由网关把同一 {@code deployId} 的轮询粘到同一实例
 * （与 {@link EnhanceTaskRegistry} 同款取舍）。
 *
 * <p>Node 侧靠事件循环单线程保证「读改」原子；Java 侧部署任务跑在后台线程、轮询跑在请求线程，
 * 因此全部方法收在同一个监视器上。存的是<b>同一个对象引用</b>（不是快照）：
 * 后台线程边跑边改，轮询线程读到的是当下的中间态，这正是进度条要的效果。
 *
 * <p>刻意不是 Spring bean：生命周期跟着进程走，由 {@link DeployService} 持有。
 */
public class DeployProgressRegistry {

    private final Map<String, ObjectNode> entries = new LinkedHashMap<>();

    /** 进度记录的 key 口径（Node: {@code dpAssetId + ':' + dpDeployId}）。 */
    public static String key(String assetId, String deployId) {
        return assetId + ":" + deployId;
    }

    /** 登记 / 覆盖一条进度记录。 */
    public synchronized void put(String assetId, String deployId, ObjectNode progress) {
        entries.put(key(assetId, deployId), progress);
    }

    /** 按 {@code assetId + deployId} 精确取；没有则返回 {@code null}。 */
    public synchronized ObjectNode get(String assetId, String deployId) {
        return entries.get(key(assetId, deployId));
    }

    /**
     * 取该资产下 {@code startedAt} 最大的一条（前端不带 deployId 时用）。
     *
     * <p>比较用严格 {@code >}，因此并列时保留<b>先插入</b>的那条——与 Node 的
     * {@code Map.forEach} + {@code v.startedAt > latest.startedAt} 同效（LinkedHashMap 保插入序）。
     * 前缀匹配是 {@code startsWith(assetId + ':')}，带冒号，所以 {@code asset-a} 的记录
     * 不会被 {@code asset-ab} 查到。
     */
    public synchronized ObjectNode latestFor(String assetId) {
        String prefix = assetId + ":";
        ObjectNode latest = null;
        for (Map.Entry<String, ObjectNode> entry : entries.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            ObjectNode candidate = entry.getValue();
            if (latest == null || startedAt(candidate) > startedAt(latest)) {
                latest = candidate;
            }
        }
        return latest;
    }

    /** 当前记录数（测试与运维探针用）。 */
    public synchronized int size() {
        return entries.size();
    }

    private static double startedAt(ObjectNode progress) {
        return JsonValues.jsNumber(progress == null ? null : progress.get("startedAt"));
    }
}
