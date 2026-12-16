package com.graphbuilder.server.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;

import java.io.IOException;
import java.net.MalformedURLException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SpaResourceResolver} 的回落真值表。
 *
 * <p>这里钉的是三件互相拉扯的事，任何一件写歪都会以「前端白屏」或「接口 404 变成 200 HTML」的形式
 * 暴露在线上，而且都不是编译期能发现的：
 * <ol>
 *   <li>真实静态文件必须原样命中（含 {@code /tools/graph-intent-visual.html}——
 *       {@code GraphDisplayView.tsx} 的图谱展示区就是它的 iframe，拿不到就整块白屏）；</li>
 *   <li>前端深链（{@code /builder}、{@code /review}、{@code /knowledge/graph/*}）必须回落
 *       {@code index.html}，否则刷新即 404；</li>
 *   <li>{@code api/} 与 {@code healthz} <b>绝不能</b>回落，必须返回 null 让
 *       {@link GlobalExceptionHandler} 出 404 JSON 契约。</li>
 * </ol>
 *
 * <p>location 刻意用 {@link UrlResource}：生产侧 {@code addResourceLocations(dist.toUri())}
 * 拿到的就是 URL 形态，而 {@code PathResourceResolver.isResourceUnderLocation} 第一句就比
 * {@code resource.getClass() != location.getClass()}，换成 {@code FileSystemResource} 会走进
 * 另一条分支，路径穿越那条用例等于没测。
 */
@DisplayName("SPA 静态资源回落真值表")
class SpaResourceResolverTest {

    private final SpaResourceResolver resolver = new SpaResourceResolver();

    // ── 真实文件命中 ──

    @Test
    @DisplayName("index.html / assets / tools 三类真实文件原样命中，不回落")
    void servesRealFiles(@TempDir Path dist) throws IOException {
        write(dist, "index.html", "<!doctype html><div id=root></div>");
        write(dist, "assets/index-BTeq6LGc.js", "console.log(1)");
        write(dist, "tools/graph-intent-visual.html", "<html>visual</html>");
        write(dist, "tools/vendor/vis-network.min.js", "vis");

        assertThat(read(dist, "index.html")).contains("<div id=root>");
        assertThat(read(dist, "assets/index-BTeq6LGc.js")).contains("console.log(1)");
        assertThat(read(dist, "tools/graph-intent-visual.html")).contains("visual");
        assertThat(read(dist, "tools/vendor/vis-network.min.js")).isEqualTo("vis");
    }

    // ── SPA 深链回落 ──

    @Test
    @DisplayName("前端深链（含多级与 legacy 路径）回落 index.html，带不带前导斜杠都一样")
    void fallsBackToIndexForClientRoutes(@TempDir Path dist) throws IOException {
        write(dist, "index.html", "<!doctype html>SPA");

        for (String path : new String[]{"builder", "/builder", "review", "auto-build",
                "vector-qa", "management", "knowledge/graph/builder", "some/unknown/deep/link"}) {
            assertThat(read(dist, path)).as("深链 %s", path).contains("SPA");
        }
    }

    @Test
    @DisplayName("根路径 / 命中 index.html（location 自带结尾斜杠，resourcePath 为空串）")
    void servesIndexAtRoot(@TempDir Path dist) throws IOException {
        write(dist, "index.html", "<!doctype html>ROOT");
        assertThat(read(dist, "")).contains("ROOT");
    }

    // ── 接口前缀不回落 ──

    @Test
    @DisplayName("api/ 与 healthz 前缀一律返回 null，交给 GlobalExceptionHandler 出 404 JSON")
    void neverFallsBackForServicePaths(@TempDir Path dist) throws IOException {
        write(dist, "index.html", "<!doctype html>SPA");

        for (String path : new String[]{"api", "api/", "/api",
                "api/org-graph/nope", "/api/org-graph/nope",
                "api/graph-builder/tools/unknown",
                "api/vector-qa/query",
                "healthz", "/healthz", "healthz/deep"}) {
            assertThat(resolve(dist, path)).as("接口路径 %s 不应回落", path).isNull();
        }
    }

    // ── 安全 ──

    @Test
    @DisplayName("路径穿越拿不到 dist 外的文件：父类 checkResource 拦截后只剩 null 或 index.html 两种结果")
    void blocksPathTraversal(@TempDir Path root) throws IOException {
        Path dist = root.resolve("dist");
        write(dist, "index.html", "<!doctype html>SPA");
        write(root, "secret.txt", "TOP-SECRET");

        // 要钉的性质是「越出 dist 的文件绝不外泄」。父类 checkResource 判定越界后返回 null，
        // 本类随即走 SPA 回落到 index.html——这是可接受的（不含任何敏感内容）。
        // 生产链路上其实还有一道更早的闸：ResourceHttpRequestHandler.isInvalidPath 对任何
        // 含 ".." 的路径直接 404，压根到不了这里；本用例是绕过那层直接压 resolver。
        for (String path : new String[]{"../secret.txt", "../../secret.txt",
                "tools/../../secret.txt"}) {
            Resource resolved = resolve(dist, path);
            assertThat(resolved == null || resolved.getURL().toExternalForm().endsWith("/dist/index.html"))
                    .as("穿越路径 %s 不应命中 dist 外的文件，实际解析到 %s", path, resolved)
                    .isTrue();
        }
    }

    // ── 退化形态 ──

    @Test
    @DisplayName("dist 里没有 index.html 时回落返回 null，不抛异常")
    void noIndexMeansNoFallback(@TempDir Path dist) throws IOException {
        write(dist, "assets/app.js", "console.log(1)");

        assertThat(read(dist, "assets/app.js")).contains("console.log(1)");
        assertThat(resolve(dist, "builder")).isNull();
    }

    // ── 夹具 ──

    private String read(Path dist, String resourcePath) throws IOException {
        Resource resource = resolve(dist, resourcePath);
        assertThat(resource).as("路径 %s 应被解析到", resourcePath).isNotNull();
        return new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private Resource resolve(Path dist, String resourcePath) throws IOException {
        return resolver.getResource(resourcePath, location(dist));
    }

    private static UrlResource location(Path dist) {
        try {
            // toUri() 对目录自带结尾斜杠，与生产侧 addResourceLocations 的入参形态一致
            return new UrlResource(dist.toUri());
        } catch (MalformedURLException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void write(Path root, String relativePath, String content) throws IOException {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }
}
