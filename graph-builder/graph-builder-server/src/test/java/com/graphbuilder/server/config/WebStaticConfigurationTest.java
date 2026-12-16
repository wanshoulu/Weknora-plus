package com.graphbuilder.server.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 前端托管的「该不该注册」决策，与 {@code application.yml} 那层 {@code ${WEB_DIST_DIR:web/dist}}
 * 间接到底通不通。
 *
 * <p>这两件事单独看都很小，合起来却是「宿主以 starter 方式集成时会不会被我们的默认值误伤」的
 * 唯一防线：默认值 {@code web/dist} 是<b>相对进程工作目录</b>的，宿主的工作目录下万一真有个
 * 同名目录，就会莫名其妙多出一个 {@code /**} 的兜底 handler，把宿主自己的 SPA 路由盖掉。
 * 判据收窄到「目录里必须有 {@code index.html}」正是为了这件事，所以真值表要逐格钉住。
 *
 * <p>第二条用例走 {@link ApplicationContextRunner}（**非 web** 上下文，一个端口都不绑）——
 * {@code WebStaticConfiguration} 上有 {@code @ConditionalOnWebApplication}，非 web 上下文里
 * 整体退避，但 {@code GraphBuilderProperties} 照常绑定，正好用来验 yml 的环境变量间接。
 * 这与 {@code ServerConfigurationWiringTest} 钉 {@code DEEPSEEK_KEY} 是同一套路数（台账 #145）。
 * 是同一套路数（台账 #145）。
 */
@DisplayName("前端产物托管的启用判据与 yml 绑定")
class WebStaticConfigurationTest {

    // ── resolveDistRoot 真值表 ──

    @Test
    @DisplayName("目录里有 index.html 才启用：给出归一化绝对路径")
    void enablesWhenIndexHtmlPresent(@TempDir Path dist) throws IOException {
        Files.writeString(dist.resolve("index.html"), "<!doctype html>", StandardCharsets.UTF_8);

        assertThat(WebStaticConfiguration.resolveDistRoot(web(dist)))
                .contains(dist.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("目录存在但缺 index.html ⇒ 退避（宿主同名目录误伤的那道防线）")
    void disabledWithoutIndexHtml(@TempDir Path dist) throws IOException {
        Files.createDirectories(dist.resolve("assets"));
        Files.writeString(dist.resolve("assets/app.js"), "console.log(1)", StandardCharsets.UTF_8);

        assertThat(WebStaticConfiguration.resolveDistRoot(web(dist))).isEmpty();
    }

    @Test
    @DisplayName("目录不存在 ⇒ 退避，不抛异常")
    void disabledWhenDirectoryMissing(@TempDir Path root) {
        assertThat(WebStaticConfiguration.resolveDistRoot(web(root.resolve("nope")))).isEmpty();
    }

    @Test
    @DisplayName("index.html 是目录而不是文件 ⇒ 退避")
    void disabledWhenIndexHtmlIsDirectory(@TempDir Path dist) throws IOException {
        Files.createDirectories(dist.resolve("index.html"));

        assertThat(WebStaticConfiguration.resolveDistRoot(web(dist))).isEmpty();
    }

    @Test
    @DisplayName("dist-dir 为 null 或空串（WEB_DIST_DIR= 显式关闭）⇒ 退避")
    void disabledWhenBlank(@TempDir Path dist) throws IOException {
        Files.writeString(dist.resolve("index.html"), "<!doctype html>", StandardCharsets.UTF_8);

        assertThat(WebStaticConfiguration.resolveDistRoot(web(null))).isEmpty();
        assertThat(WebStaticConfiguration.resolveDistRoot(web(Paths.get("")))).isEmpty();
        assertThat(WebStaticConfiguration.resolveDistRoot(web(Paths.get("   ")))).isEmpty();
    }

    @Test
    @DisplayName("相对路径按进程工作目录解析后归一化（dist/tools/.. ⇒ dist）")
    void normalizesRelativeAndDotDot(@TempDir Path dist) throws IOException {
        Files.writeString(dist.resolve("index.html"), "<!doctype html>", StandardCharsets.UTF_8);
        Files.createDirectories(dist.resolve("tools"));

        Path viaParent = dist.resolve("tools").resolve("..");
        assertThat(WebStaticConfiguration.resolveDistRoot(web(viaParent)))
                .contains(dist.toAbsolutePath().normalize());

        Path relative = Paths.get("").toAbsolutePath().relativize(dist.toAbsolutePath());
        assertThat(WebStaticConfiguration.resolveDistRoot(web(relative)))
                .as("相对路径 %s", relative)
                .contains(dist.toAbsolutePath().normalize());
    }

    // ── yml 绑定 ──

    @Test
    @DisplayName("yml 默认 web/dist，WEB_DIST_DIR 能覆盖，置空则绑成空值")
    void ymlBindsWebDistDir() {
        propertiesRunner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(properties(context).getWeb().getDistDir())
                    .isEqualTo(Paths.get("web", "dist"));
        });

        propertiesRunner()
                .withPropertyValues("WEB_DIST_DIR=/opt/gb/web/dist")
                .run(context -> assertThat(properties(context).getWeb().getDistDir())
                        .isEqualTo(Paths.get("/opt/gb/web/dist")));

        // 空串：不同 Spring 版本可能绑成 null 或空 Path，两种都算「已关闭」，
        // resolveDistRoot 对两者一律退避——这里钉的是这个对外可观察的结果
        propertiesRunner()
                .withPropertyValues("WEB_DIST_DIR=")
                .run(context -> {
                    Path bound = properties(context).getWeb().getDistDir();
                    assertThat(bound == null || bound.toString().isBlank()).isTrue();
                    assertThat(WebStaticConfiguration.resolveDistRoot(
                            properties(context).getWeb())).isEmpty();
                });
    }

    @Test
    @DisplayName("data-dir 默认已改成仓内 ./data，不再指向待废弃的 ../graph-builder/data")
    void ymlDefaultsDataDirToRepoLocal() {
        propertiesRunner().run(context ->
                assertThat(properties(context).getDataDir()).isEqualTo(Paths.get("data")));
    }

    // ── 夹具 ──

    private static GraphBuilderProperties.Web web(Path distDir) {
        GraphBuilderProperties.Web web = new GraphBuilderProperties.Web();
        web.setDistDir(distDir);
        return web;
    }

    private static ApplicationContextRunner propertiesRunner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnly.class)
                .withInitializer(new ConfigDataApplicationContextInitializer());
    }

    private static GraphBuilderProperties properties(
            org.springframework.context.ApplicationContext context) {
        return context.getBean(GraphBuilderProperties.class);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GraphBuilderProperties.class)
    static class PropertiesOnly {
    }
}
