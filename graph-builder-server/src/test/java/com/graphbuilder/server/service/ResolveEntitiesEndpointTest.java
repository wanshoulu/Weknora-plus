package com.graphbuilder.server.service;

import com.graphbuilder.server.service.QualityToolsRoutes.Harness;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

/**
 * {@code POST /api/org-graph/resolve-entities} 的响应契约，逐场景对齐
 * {@code parity/dump-qualitytools.js} H 段在 Node 版真实路由上的实跑输出（13 个场景）。
 *
 * <p>这个端点<b>零模型调用</b>，所以桩模型在这里一次都不该被触发（golden 的每条
 * {@code llmCalls} 都是空数组，{@link QualityToolsRoutes#assertScenario} 会逐条核）。
 *
 * <p>三条最容易在移植时被「顺手统一掉」的差异，都各有专门场景钉住：
 * <ul>
 *   <li>document 缺失的文案带「（图文档）」后缀，而 {@code /fill-gaps} 的同名错误码<b>不带</b>；</li>
 *   <li>模板缺失/损坏被<b>吞掉</b>（{@code template=null}）而不是 500，于是仍然 200 并照常合并，
 *       只是不再做「模板外类型」检查、也就不出那条告警；</li>
 *   <li>document 校验<b>先于</b> asset 解析：{@code {asset:"nope"}}（无 document）是 400 而不是 404。</li>
 * </ul>
 */
@DisplayName("实体消解路由：POST /resolve-entities 的 13 个场景")
class ResolveEntitiesEndpointTest {

    @TempDir
    Path dataDir;

    private Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = QualityToolsRoutes.harness(dataDir);
    }

    private void run(String name) {
        QualityToolsRoutes.assertScenario(harness, name);
    }

    @AfterAll
    static void guardSection() {
        QualityToolsRoutes.assertSectionSize();
        QualityToolsRoutes.assertPrefixCovered("resolve", 13);
    }

    @Test
    @DisplayName("正常消解：重复合并 + 边重定向 + 模板外类型告警，响应四键同序")
    void happyPaths() {
        run("resolveOk");
        run("resolveNoDuplicates");
    }

    @Test
    @DisplayName("模板不可用被吞掉：缺失与损坏都仍然 200，只是不做模板外类型检查")
    void templateUnavailableSwallowed() {
        run("resolveTemplateMissingSwallowed");
        run("resolveTemplateCorruptSwallowed");
    }

    @Test
    @DisplayName("asset 三级来源：body 优先于 query，都没有则回落到注册表第一个资产")
    void assetResolution() {
        run("resolveQueryAsset");
        run("resolveDefaultAsset");
        run("resolveBodyAssetWinsOverQuery");
        run("resolveUnknownAsset");
    }

    @Test
    @DisplayName("400 与顺序：document 缺失/非对象/nodes 非数组都是 400，且先于 asset 解析")
    void documentValidation() {
        run("resolveMissingDocument");
        run("resolveDocumentNotObject");
        run("resolveNodesNotArray");
        run("resolveDocumentCheckedBeforeAsset");
        run("resolveEmptyBody");
    }
}
