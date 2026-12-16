package com.graphbuilder.server.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * jar 内置模板库的启动期播种。
 *
 * <p>这里压的是<b>真实 classpath</b>：{@code graph-builder-server/pom.xml} 在构建期把仓内
 * {@code data/graph-builder-templates/} 拷进 {@code target/classes/graph-builder-templates/}，
 * 所以「jar 里到底有没有那份模板」本身就是被测对象之一——pom 里那条 {@code <resource>} 写歪了、
 * 或者哪天有人把 {@code data/graph-builder-templates/} 挪走，这条用例会直接红。
 *
 * <p>逐字节比对用的是<b>测试夹具那份</b>（{@code src/test/resources/fixtures/template.intent.v4.json}）
 * 而不是 {@code ../data/} 下那份：前者在测试 classpath 上、与 cwd 无关，后者会让单测依赖仓库目录布局。
 * 两份按仓规必须逐字节相同：{@code template.intent.v4.json} 在本仓共 3 份副本
 * （{@code data/graph-builder-templates/} 与两个模块的 {@code src/test/resources/fixtures/}），
 * 本用例钉住「jar 里那份 ⇄ server 夹具」这一条边；core 夹具那一份没有自动比对，改模板时三份一起改。
 *
 * <p>「绝不覆盖」是这里最重要的一条：模板是<b>会被人在数据目录里改</b>的东西，一次覆盖等于
 * 在启动期静默回滚用户编辑，而且没有任何请求痕迹可查。
 */
@DisplayName("jar 内置模板库的启动期播种")
class BuiltinTemplateLibraryTest {

    private static final String BUILTIN_DIR = "graph-builder-templates";
    private static final String TEMPLATE_FILE = "template.intent.v4.json";

    private final BuiltinTemplateLibrary library = new BuiltinTemplateLibrary();

    @Test
    @DisplayName("空数据目录：补出 template.intent.v4.json，与夹具逐字节相同且可解析")
    void seedsBuiltinTemplateIntoEmptyLibrary(@TempDir Path dataDir) throws IOException {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);

        BuiltinTemplateLibrary.Result result = library.seed(libraryDir, BUILTIN_DIR);

        assertThat(result.copied()).containsExactly(TEMPLATE_FILE);
        assertThat(result.skipped()).isEmpty();
        assertThat(result.failed()).isEmpty();

        Path seeded = libraryDir.resolve(TEMPLATE_FILE);
        assertThat(seeded).exists();
        assertThat(Files.readString(seeded, StandardCharsets.UTF_8)).isEqualTo(fixtureText());

        JsonNode template = Json.read(seeded);
        assertThat(template.path("template_id").asText()).isEqualTo("intent-graph-v4");
        assertThat(template.path("node_types").isArray()).isTrue();
        assertThat(template.path("node_types").size()).isPositive();
        assertThat(template.path("edge_types").size()).isPositive();
    }

    @Test
    @DisplayName("播种完就能被模板库清单读到：key = 文件名去掉 .json")
    void seededFileIsLoadableByKey(@TempDir Path dataDir) throws IOException {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);
        library.seed(libraryDir, BUILTIN_DIR);

        // loadTemplateByKey 拼的就是 <libraryDir>/<key>.json，key 必须是文件名而不是内部 template_id
        String key = TEMPLATE_FILE.substring(0, TEMPLATE_FILE.length() - ".json".length());
        assertThat(key).isEqualTo("template.intent.v4");
        assertThat(libraryDir.resolve(key + ".json")).exists();
        assertThat(libraryDir.resolve("intent-graph-v4.json")).doesNotExist();
    }

    @Test
    @DisplayName("幂等：第二次播种一个都不拷，全进 skipped")
    void secondRunCopiesNothing(@TempDir Path dataDir) throws IOException {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);
        library.seed(libraryDir, BUILTIN_DIR);

        BuiltinTemplateLibrary.Result second = library.seed(libraryDir, BUILTIN_DIR);

        assertThat(second.copied()).isEmpty();
        assertThat(second.nothingCopied()).isTrue();
        assertThat(second.skipped()).containsExactly(TEMPLATE_FILE);
        assertThat(second.failed()).isEmpty();
    }

    @Test
    @DisplayName("绝不覆盖：数据目录里已被改过的同名文件原样保留")
    void neverOverwritesExistingFile(@TempDir Path dataDir) throws IOException {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);
        Files.createDirectories(libraryDir);
        Files.writeString(libraryDir.resolve(TEMPLATE_FILE),
                "{\"template_id\":\"我在本地改过\"}", StandardCharsets.UTF_8);

        BuiltinTemplateLibrary.Result result = library.seed(libraryDir, BUILTIN_DIR);

        assertThat(result.copied()).isEmpty();
        assertThat(result.skipped()).containsExactly(TEMPLATE_FILE);
        assertThat(Files.readString(libraryDir.resolve(TEMPLATE_FILE), StandardCharsets.UTF_8))
                .contains("我在本地改过");
    }

    @Test
    @DisplayName("builtinDir 置空或指向不存在的目录：整体不动，也不抛异常、不建目录")
    void disabledOrMissingDirIsNoop(@TempDir Path dataDir) {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);

        for (String builtinDir : new String[]{null, "", "   ", "no-such-builtin-dir"}) {
            BuiltinTemplateLibrary.Result result = library.seed(libraryDir, builtinDir);
            assertThat(result.copied()).as("builtinDir=%s", builtinDir).isEmpty();
            assertThat(result.failed()).isEmpty();
        }
        assertThat(libraryDir).doesNotExist();
    }

    @Test
    @DisplayName("播种后不留 .seeding 临时文件")
    void leavesNoTempFiles(@TempDir Path dataDir) throws IOException {
        Path libraryDir = dataDir.resolve(BUILTIN_DIR);
        library.seed(libraryDir, BUILTIN_DIR);

        try (Stream<Path> files = Files.list(libraryDir)) {
            assertThat(files.map(path -> path.getFileName().toString()).toList())
                    .noneMatch(name -> name.endsWith(".seeding"));
        }
    }

    private static String fixtureText() throws IOException {
        try (InputStream in = BuiltinTemplateLibraryTest.class.getResourceAsStream("/fixtures/" + TEMPLATE_FILE)) {
            assertThat(in).as("测试夹具 /fixtures/%s 应在 classpath 上", TEMPLATE_FILE).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
