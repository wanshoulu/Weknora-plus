package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.ErrorCodes;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.query.ContentQuery;
import com.graphbuilder.core.query.VersionDiff;
import com.graphbuilder.server.store.AssetDefinition;
import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import org.springframework.stereotype.Service;

/**
 * 已发布版本的内容浏览：实体检索、单实体详情、版本对比。
 *
 * <p>对应 {@code GET /api/org-graph/assets/:id/{content,entities/:nodeId,diff}} 三个只读端点。
 * 本类只负责「解析资产 → 定版 → 载入版本文档」，检索与比对口径全部落在零 Spring 依赖的
 * {@link ContentQuery} 与 {@link VersionDiff} 里，便于脱离容器逐条对拍。
 *
 * <p>定版规则与 Node 一致：{@code version} 查询参数优先，缺省取 manifest 的
 * {@code active_version}；两者都没有报 404 {@code ORG_GRAPH_NO_PUBLISHED_VERSION}
 * （已发布版本才进内容浏览，草稿走 {@code /load}）。资产解析走
 * {@link AssetRegistryStore#resolveStrict}，传空 id 不会意外命中第一个资产。
 */
@Service
public class AssetContentService {

    private final AssetRegistryStore registry;
    private final AssetStore assetStore;

    public AssetContentService(AssetRegistryStore registry, AssetStore assetStore) {
        this.registry = registry;
        this.assetStore = assetStore;
    }

    /** {@code GET /assets/:id/content?q=&type=&limit=&offset=&version=} */
    public ObjectNode content(String assetId, String version, String q, String type, String limit, String offset) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        String resolved = resolveVersion(asset, version, assetId);
        ObjectNode document = assetStore.loadVersionFile(asset, resolved);
        return ContentQuery.content(assetId, resolved, document, new ContentQuery.Options(q, type, limit, offset));
    }

    /** {@code GET /assets/:id/entities/:nodeId?version=}；{@code nodeId} 已由容器完成 URL 解码。 */
    public ObjectNode entity(String assetId, String nodeId, String version) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        String resolved = resolveVersion(asset, version, assetId);
        ObjectNode document = assetStore.loadVersionFile(asset, resolved);
        return ContentQuery.entity(assetId, resolved, document, nodeId);
    }

    /**
     * {@code GET /assets/:id/diff?from=&to=}：{@code to} 缺省取 active 版本，{@code from} 无缺省。
     * 两个参数都齐了才去读文件，缺任一报 400 {@code ORG_GRAPH_DIFF_PARAMS}（先于版本不存在的 404）。
     */
    public ObjectNode diff(String assetId, String from, String to) {
        AssetDefinition asset = registry.resolveStrict(assetId);
        String target = firstNonEmpty(to, activeVersion(asset));
        if (from == null || from.isEmpty() || target.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.DIFF_PARAMS, "缺少 from/to 版本参数", 400);
        }
        ObjectNode fromDocument = assetStore.loadVersionFile(asset, from);
        ObjectNode toDocument = assetStore.loadVersionFile(asset, target);
        return VersionDiff.diff(assetId, from, target, fromDocument, toDocument);
    }

    /** JS: {@code searchParams.get('version') || manifest.active_version}，都缺则 404。 */
    private String resolveVersion(AssetDefinition asset, String version, String assetId) {
        String resolved = firstNonEmpty(version, activeVersion(asset));
        if (resolved.isEmpty()) {
            throw new GraphBuilderException(ErrorCodes.NO_PUBLISHED_VERSION,
                    "该资产还没有已发布版本：" + assetId, 404);
        }
        return resolved;
    }

    private String activeVersion(AssetDefinition asset) {
        JsonNode active = assetStore.loadManifest(asset).get("active_version");
        return active != null && active.isTextual() ? active.textValue() : "";
    }

    /** JS: {@code first || second}（空串按缺失处理）。 */
    private static String firstNonEmpty(String first, String second) {
        return first == null || first.isEmpty() ? second : first;
    }
}
