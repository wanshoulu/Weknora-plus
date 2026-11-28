package com.graphbuilder.core.quality;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.json.JsonValues;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 大图分治的连通片感知分批，对应 {@code tools/graph-audit.js:808} 的
 * {@code splitComponent} 与 {@code :868} 的 {@code partitionGraph}。
 *
 * <p><b>为什么分批而不是采样</b>：单次 prompt 塞不下 2000+ 节点，而采样会留下盲区。
 * 于是按连通片切批——每批 ≤ {@link GraphAudit#PARTITION_NODE_CAP} 个节点，
 * 全图仍然被逐批全量审查，跨批的语义重复交给 {@link AuditPrompt#buildGlobalAuditPrompt} 汇总。
 *
 * <p><b>前沿必须跨批延续</b>（{@link #splitComponent} 的关键）：收满 cap 时 BFS 队列里通常还压着
 * 大量「已认领但未展开」的节点，若每批新建前沿重新选种子，这些节点的邻居就失去连接、只能各自成碎批。
 * Node 侧的实测回归是 2237 节点的单连通图被切成 1038 批（其中 809 个单节点批），
 * 放大成 1039 次模型调用；跨批延续前沿后收敛到 {@code ceil(V/cap)} 批，
 * 且天然保持邻接节点同批（聚合-叶子不散批）。
 */
public final class AuditPartition {

    /** 跨批引用边的一条记录：{@code {edgeId, edgeType, otherId}}（otherId 是对端节点）。 */
    public record ExternalEdge(String edgeId, String edgeType, String otherId) {

        public ObjectNode toJson() {
            ObjectNode result = Json.obj();
            result.put("edgeId", edgeId);
            result.put("edgeType", edgeType);
            result.put("otherId", otherId);
            return result;
        }
    }

    /** 一批的内容：批内节点、批内边（全量）、跨批引用边（两侧各记一条）。 */
    public record Partition(int index, List<JsonNode> nodes, List<JsonNode> internalEdges,
                            List<ExternalEdge> externalEdges) {
    }

    /** {@code partitionGraph(document, limits)} 的 limits；两个字段都必须给（见类注释）。 */
    public record Limits(int partitionNodeCap, int smallComponentMax) {

        public static Limits defaults() {
            return new Limits(GraphAudit.PARTITION_NODE_CAP, GraphAudit.SMALL_COMPONENT_MAX);
        }
    }

    /** 邻接表：nodeId → edgeId[]，以及 edgeId → edge。 */
    public record Adjacency(Map<String, List<String>> adj, Map<String, JsonNode> edgeById) {
    }

    private AuditPartition() {
    }

    /**
     * 建邻接表。<b>悬挂端点被忽略</b>（{@code if (adj[e.source])}）——边指向图中不存在的节点时
     * 只登记存在的那一侧。
     */
    public static Adjacency adjacency(JsonNode document) {
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (JsonNode node : GraphAudit.nodesOf(document)) {
            adj.put(JsonValues.jsString(node.get("id")), new ArrayList<>());
        }
        Map<String, JsonNode> edgeById = new LinkedHashMap<>();
        for (JsonNode edge : GraphAudit.edgesOf(document)) {
            String edgeId = JsonValues.jsString(edge.get("id"));
            edgeById.put(edgeId, edge);
            List<String> sourceAdj = adj.get(JsonValues.jsString(edge.get("source")));
            if (sourceAdj != null) {
                sourceAdj.add(edgeId);
            }
            List<String> targetAdj = adj.get(JsonValues.jsString(edge.get("target")));
            if (targetAdj != null) {
                targetAdj.add(edgeId);
            }
        }
        return new Adjacency(adj, edgeById);
    }

    public static List<Partition> partitionGraph(JsonNode document) {
        return partitionGraph(document, Limits.defaults());
    }

    /**
     * 连通片感知分批：
     * <ul>
     *   <li>大连通片（&gt; {@code partitionNodeCap}）沿 BFS 前沿切分，邻接节点尽量同批；</li>
     *   <li>小连通片（≤ {@code smallComponentMax}）并入杂批，避免批次数爆炸；</li>
     *   <li>中等连通片独立成批。</li>
     * </ul>
     *
     * <p><b>已知缺陷（Node 侧同源，照抄）</b>：连通片 BFS 会对 {@code adj[other]} 直接解引用，
     * 于是「大图 + 悬挂边」会抛 NPE 而不是走到边分派处那句 {@code si === undefined → return}
     * ——那条跳过分支在 Node 里同样是死代码。路由层因此对这种输入返回 500
     * {@code ORG_GRAPH_ERROR}，两侧一致（golden 的 {@code partition.danglingEdgeThrows} 与
     * {@code routes.auditPartitionedDanglingEdge} 双向登记）。
     */
    public static List<Partition> partitionGraph(JsonNode document, Limits limits) {
        List<JsonNode> nodes = GraphAudit.nodesOf(document);
        List<JsonNode> edges = GraphAudit.edgesOf(document);
        int cap = limits.partitionNodeCap();
        Adjacency adjacency = adjacency(document);
        Map<String, List<String>> adj = adjacency.adj();
        Map<String, JsonNode> edgeById = adjacency.edgeById();

        Set<String> visited = new LinkedHashSet<>();
        List<List<String>> components = new ArrayList<>();
        for (JsonNode node : nodes) {
            String start = JsonValues.jsString(node.get("id"));
            if (visited.contains(start)) {
                continue;
            }
            List<String> component = new ArrayList<>();
            Deque<String> queue = new ArrayDeque<>();
            queue.add(start);
            visited.add(start);
            while (!queue.isEmpty()) {
                String id = queue.removeFirst();
                component.add(id);
                for (String edgeId : adj.get(id)) {
                    JsonNode edge = edgeById.get(edgeId);
                    String other = otherEndpoint(edge, id);
                    if (!visited.contains(other)) {
                        visited.add(other);
                        queue.add(other);
                    }
                }
            }
            components.add(component);
        }

        List<List<String>> batches = new ArrayList<>();
        List<String> smallPool = new ArrayList<>();
        for (List<String> component : components) {
            if (component.size() > cap) {
                batches.addAll(splitComponent(component, cap, adj, edgeById));
            } else if (component.size() <= limits.smallComponentMax()) {
                smallPool.addAll(component);
            } else {
                batches.add(component);
            }
        }
        for (int index = 0; index < smallPool.size(); index += cap) {
            batches.add(new ArrayList<>(smallPool.subList(index, Math.min(index + cap, smallPool.size()))));
        }

        Map<String, Integer> partitionOf = new LinkedHashMap<>();
        for (int index = 0; index < batches.size(); index += 1) {
            for (String id : batches.get(index)) {
                partitionOf.put(id, index);
            }
        }
        List<Partition> partitions = new ArrayList<>();
        for (int index = 0; index < batches.size(); index += 1) {
            partitions.add(new Partition(index, new ArrayList<>(), new ArrayList<>(), new ArrayList<>()));
        }
        for (JsonNode node : nodes) {
            Integer slot = partitionOf.get(JsonValues.jsString(node.get("id")));
            if (slot != null) {
                partitions.get(slot).nodes().add(node);
            }
        }
        for (JsonNode edge : edges) {
            Integer source = partitionOf.get(JsonValues.jsString(edge.get("source")));
            Integer target = partitionOf.get(JsonValues.jsString(edge.get("target")));
            // 悬挂端点由 schema 校验器负责（实践中不可达：BFS 会先抛，见方法注释）
            if (source == null || target == null) {
                continue;
            }
            if (source.equals(target)) {
                partitions.get(source).internalEdges().add(edge);
                continue;
            }
            String edgeId = JsonValues.jsString(edge.get("id"));
            String edgeType = JsonValues.jsString(edge.get("type"));
            partitions.get(source).externalEdges()
                    .add(new ExternalEdge(edgeId, edgeType, JsonValues.jsString(edge.get("target"))));
            partitions.get(target).externalEdges()
                    .add(new ExternalEdge(edgeId, edgeType, JsonValues.jsString(edge.get("source"))));
        }
        return partitions;
    }

    /**
     * 连通片过大时切分：沿 BFS 前沿持续扩展，收满 cap 就切一批，<b>前沿跨批延续</b>。
     *
     * <p>{@code remaining}（尚未认领）与 {@code frontier}（已认领未输出）互斥：认领即从 remaining
     * 移除并进入 frontier，输出即从 frontier 移出。前沿耗尽而仍有剩余节点时（{@code compIds}
     * 内部不连通），从剩余节点中选<b>剩余邻居最多者</b>重新起头；并列时因为用严格 {@code >} 比较，
     * 取到的是先遍历到的那个（{@code remaining} 是插入序集合）。
     */
    public static List<List<String>> splitComponent(List<String> compIds, int cap,
                                                    Map<String, List<String>> adj,
                                                    Map<String, JsonNode> edgeById) {
        Set<String> remaining = new LinkedHashSet<>(compIds);
        Deque<String> frontier = new ArrayDeque<>();
        List<List<String>> chunks = new ArrayList<>();
        Map<String, Integer> remainingDegree = new LinkedHashMap<>();
        for (String id : compIds) {
            int neighbours = 0;
            for (String edgeId : adj.get(id)) {
                String other = otherEndpoint(edgeById.get(edgeId), id);
                if (!other.equals(id) && remaining.contains(other)) {
                    neighbours += 1;
                }
            }
            remainingDegree.put(id, neighbours);
        }
        while (!frontier.isEmpty() || !remaining.isEmpty()) {
            if (frontier.isEmpty()) {
                String seed = null;
                int best = -1;
                for (String id : remaining) {
                    Integer degree = remainingDegree.get(id);
                    if (degree != null && degree > best) {
                        best = degree;
                        seed = id;
                    }
                }
                if (seed == null) {
                    break;
                }
                claim(seed, remaining, remainingDegree, adj, edgeById, frontier);
            }
            List<String> chunk = new ArrayList<>();
            while (!frontier.isEmpty() && chunk.size() < cap) {
                String id = frontier.removeFirst();
                chunk.add(id);
                for (String edgeId : adj.get(id)) {
                    String other = otherEndpoint(edgeById.get(edgeId), id);
                    if (!other.equals(id) && remaining.contains(other)) {
                        claim(other, remaining, remainingDegree, adj, edgeById, frontier);
                    }
                }
            }
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
        }
        return chunks;
    }

    private static void claim(String id, Set<String> remaining, Map<String, Integer> remainingDegree,
                              Map<String, List<String>> adj, Map<String, JsonNode> edgeById,
                              Deque<String> frontier) {
        if (!remaining.remove(id)) {
            return;
        }
        remainingDegree.remove(id);
        for (String edgeId : adj.get(id)) {
            String other = otherEndpoint(edgeById.get(edgeId), id);
            Integer degree = remainingDegree.get(other);
            if (degree != null) {
                remainingDegree.put(other, degree - 1);
            }
        }
        frontier.add(id);
    }

    /** {@code e.source === id ? e.target : e.source}；两侧都按 {@code String()} 归一后比较。 */
    private static String otherEndpoint(JsonNode edge, String id) {
        String source = JsonValues.jsString(edge.get("source"));
        return source.equals(id) ? JsonValues.jsString(edge.get("target")) : source;
    }
}
