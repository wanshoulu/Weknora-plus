package com.graphbuilder.server.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.error.GraphBuilderException;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.server.web.GlobalExceptionHandler;
import com.graphbuilder.server.web.OrgGraphController;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code POST /api/org-graph/source-model/export} 路由面，逐场景对齐 {@code parity/dump-docparse.js}
 * F3 段在 Node 版 {@code routes/org-graph.js} 上实跑产出的 golden（14 个场景）。
 *
 * <p>走的是<b>真实的 {@code OrgGraphController}</b>而不是服务层：这个端点的契约一半在响应头里
 * （{@code Content-Disposition} 的 RFC 5987 文件名编码、{@code X-Source-Scope}、{@code X-Source-Digest}），
 * 而响应体是<b>裸二进制</b>、不套 {@code {success,data}} 壳——只测服务层这两条都验不到。
 *
 * <p>字节流不逐字节比对：SheetJS 与 {@code SimpleXlsxWriter} 写出的 ZIP 容器必然不同
 * （压缩级别、条目时间戳、是否用共享字符串表）。对拍口径是 {@link XlsxProbe} <b>读回后的 AOA</b>
 * 与响应头，{@code Content-Length} 只做自洽校验。详见 docs/03-parity-testing.md §3.8。
 */
@DisplayName("源表导出路由：POST /source-model/export")
class SourceModelExportEndpointTest {

    private static final GlobalExceptionHandler HANDLER = new GlobalExceptionHandler();

    @TempDir
    Path dataDir;

    private DocParseRoutes.Harness harness;

    @BeforeEach
    void setUp() throws IOException {
        harness = DocParseRoutes.harness(dataDir);
    }

    // ── 模型来源 ──

    @Test
    @DisplayName("草稿源表：scope 缺省即 draft，X-Source-Digest 报归一化后的摘要")
    void exportFromDraft() {
        assertBinary("exportDraft", body().put("asset", "asset-a"), null);
        assertBinary("exportDraftExplicitScope", body().put("asset", "asset-a").put("scope", "draft"), null);
        // 导出不写盘：目录树与夹具树逐条一致
        assertThat(EnhanceRoutes.tree(harness.assetDir("asset-a"))).isEqualTo(DocParseRoutes.goldenTree("exportDraft"));
    }

    @Test
    @DisplayName("版本快照：显式版本名与「留空取 active」都报到具体版本名，而不是请求里的 scope 原值")
    void exportFromVersion() {
        assertBinary("exportVersion", body().put("asset", "asset-a")
                .put("scope", "version").put("version", "org-graph-v2"), null);
        assertBinary("exportVersionActive", body().put("asset", "asset-a").put("scope", "version"), null);
    }

    @Test
    @DisplayName("请求显式带 model：不落盘也能导出，scope 标签沿用请求原值（缺省 draft）")
    void exportExplicitModel() {
        ObjectNode body = body().put("asset", "asset-a").put("fileName", "显式模型");
        body.set("model", DocParseRoutes.conflictModel());
        assertBinary("exportExplicitModel", body, null);
    }

    @Test
    @DisplayName("无草稿源表但有草稿文档 → 按图谱反推（graph-backfill），导出 18 列标准表头")
    void exportGraphBackfill() {
        assertBinary("exportGraphBackfill", body().put("asset", "asset-c"), null);
    }

    // ── 文件名与表名 ──

    @Test
    @DisplayName("自定义文件名/表名走 RFC 5987 百分号编码；缺省名用 assetId 兜底")
    void exportNaming() {
        assertBinary("exportCustomNames", body().put("asset", "asset-a")
                .put("fileName", "导出名.xlsx").put("sheetName", "导出表"), null);
        assertBinary("exportDefaultAsset", body(), null);
    }

    // ── 错误出口 ──

    @Test
    @DisplayName("版本作用域的三条 404：无 active 版本、版本无源表快照、manifest 里没有该版本名")
    void versionNotFound() {
        // v1 是「发布早于 SourceModel 落盘」的历史版本：只查快照文件，不查 manifest
        assertError("exportVersionNoSnapshot", () -> export(body().put("asset", "asset-a")
                .put("scope", "version").put("version", "org-graph-v1"), null));
        assertError("exportVersionUnknown", () -> export(body().put("asset", "asset-a")
                .put("scope", "version").put("version", "org-graph-v9"), null));
        assertError("exportVersionMissing", () -> export(body().put("asset", "asset-b").put("scope", "version"), null));
    }

    @Test
    @DisplayName("版本名非法 → 400，且发生在路径拼接之前（../evil 不会碰文件系统）")
    void invalidVersionName() {
        assertError("exportVersionInvalidName", () -> export(body().put("asset", "asset-a")
                .put("scope", "version").put("version", "../evil"), null));
        assertThat(EnhanceRoutes.tree(harness.assetDir("asset-a"))).isEqualTo(DocParseRoutes.goldenTree("exportDraft"));
    }

    @Test
    @DisplayName("资产无草稿无源表 → 404 SOURCE_MODEL_NOT_FOUND；资产不存在 → 404 ASSET_NOT_FOUND")
    void missingModelAndAsset() {
        assertError("exportNoModel", () -> export(body().put("asset", "asset-b"), null));
        assertError("exportUnknownAsset", () -> export(body().put("asset", "nope"), null));
    }

    // ── 断言助手 ──

    private static ObjectNode body() {
        return Json.obj();
    }

    private ResponseEntity<byte[]> export(ObjectNode body, String queryAsset) {
        OrgGraphController controller = harness.controller();
        return controller.exportSourceModel(body, queryAsset);
    }

    private void assertBinary(String scenario, ObjectNode body, String queryAsset) {
        ResponseEntity<byte[]> response = export(body, queryAsset);
        assertThat(DocParseRoutes.goldenStatus(scenario)).isEqualTo(200);
        assertThat(response.getStatusCode().value()).as("%s status", scenario).isEqualTo(200);

        ObjectNode headers = headersOf(response);
        ObjectNode golden = DocParseRoutes.goldenHeaders(scenario);
        // 字节流长度注定不同（容器实现不同），只做自洽校验后从比对里剔除
        assertThat(headers.get("Content-Length").asText()).as("%s Content-Length", scenario)
                .isEqualTo(String.valueOf(response.getBody().length));
        headers.remove("Content-Length");
        golden = golden.deepCopy();
        golden.remove("Content-Length");
        assertThat(Json.write(headers)).as("golden.routes.%s.headers", scenario).isEqualTo(Json.write(golden));

        assertThat(Json.write(XlsxProbe.read(response.getBody())))
                .as("golden.routes.%s.binary.sheets", scenario)
                .isEqualTo(Json.write(DocParseRoutes.goldenSheets(scenario)));
    }

    /** 与 Node 侧 {@code Object.keys(headers).sort()} 同构：键名升序、值转字符串。 */
    private static ObjectNode headersOf(ResponseEntity<byte[]> response) {
        TreeMap<String, String> sorted = new TreeMap<>();
        response.getHeaders().forEach((name, values) -> sorted.put(name, String.join(",", values)));
        ObjectNode headers = Json.obj();
        sorted.forEach(headers::put);
        return headers;
    }

    private void assertError(String scenario, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(Exception.class, error -> {
            ResponseEntity<ObjectNode> response = render(error);
            assertThat(response.getStatusCode().value()).as("%s status", scenario)
                    .isEqualTo(DocParseRoutes.goldenStatus(scenario));
            ObjectNode envelope = response.getBody();
            ArrayNode keys = Json.arr();
            envelope.fieldNames().forEachRemaining(keys::add);
            assertThat(Json.write(keys)).as("%s envelopeKeys", scenario)
                    .isEqualTo(DocParseRoutes.goldenEnvelopeKeys(scenario));
            assertThat(EnhanceRoutes.normalized(envelope.get("error"))).as("golden.routes.%s.error", scenario)
                    .isEqualTo(DocParseRoutes.goldenError(scenario));
        });
    }

    private static ResponseEntity<ObjectNode> render(Exception error) {
        if (error instanceof GraphBuilderException domain) {
            return HANDLER.onGraphBuilderError(domain);
        }
        if (error instanceof IllegalArgumentException argument) {
            return HANDLER.onIllegalArgument(argument);
        }
        return HANDLER.onUnexpected(error);
    }
}
