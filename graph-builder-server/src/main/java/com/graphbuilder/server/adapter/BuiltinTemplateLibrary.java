package com.graphbuilder.server.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * jar 内置模板库 → 数据目录模板库的<b>启动期播种器</b>（幂等）。
 *
 * <p>要解决的问题：模板库唯一源是 {@code data/graph-builder-templates/}，而数据目录是
 * <b>运行期</b>的（{@code DATA_DIR} 可指向任意空目录、容器里常常是空卷）。空库下
 * {@code GET /api/org-graph/templates} 返回空表 ⇒ 前端「注册资产」弹窗没有模板可选，
 * {@code POST /api/org-graph/assets} 只能靠上传 {@code template} JSON 走通。
 * 播种之后，全新环境起来就带着 {@code template.intent.v4.json}。
 *
 * <p>jar 里那份由 {@code graph-builder-server/pom.xml} 在<b>构建期</b>从仓内
 * {@code data/graph-builder-templates/} 拷进来，所以模板仍然只有一份手维护的源，
 * 不存在第 4 份需要同步的副本。
 *
 * <p><b>仓规</b>：{@code template.intent.v4.json} 在本仓有 3 份必须<b>逐字节相同</b>的副本——
 * {@code data/graph-builder-templates/} 与两个模块的 {@code src/test/resources/fixtures/}。
 * 改一处必须同步另外两处。「jar 里那份（源自 {@code data/}）⇄ server 夹具」由
 * {@code BuiltinTemplateLibraryTest} 钉住，core 夹具那一份没有自动比对。
 *
 * <h2>绝不覆盖</h2>
 * 目标文件已存在就<b>跳过</b>，不做版本比较、不做覆盖。理由与配置装载一贯的口径
 * （「显式配的路径读不到就原样报错，不悄悄换成 jar 里的默认配置」）是同一类考量：
 * 模板是<b>会被人在数据目录里改</b>的东西，
 * 一次覆盖就等于静默回滚用户的编辑，而且回滚发生在启动期、没有任何请求痕迹。
 * 要升级内置模板请换文件名（新 key），或先删掉数据目录里的旧文件。
 *
 * <h2>失败不致命</h2>
 * 扫描失败、单个文件写失败都只 {@code WARN} 并记进 {@link Result#failed()}，
 * 不抛异常阻断启动：模板库为空只是「注册资产要自己传模板」，不是服务不可用。
 * 但失败必须<b>可见</b>——启动日志会点名是哪个文件，healthz 之外这是唯一的观察点。
 *
 * <p>写盘走「同目录临时文件 + 原子 move」，避免播种中途被打断留下半截 JSON
 * （半截文件会让 {@code listTemplateLibrary} 把它标成 {@code error: 模板解析失败}，
 * 而且因为「已存在就跳过」的规则，下次启动也不会自愈）。
 */
public class BuiltinTemplateLibrary {

    private static final Logger LOG = LoggerFactory.getLogger(BuiltinTemplateLibrary.class);
    private static final String JSON_SUFFIX = ".json";
    private static final String SEEDING_SUFFIX = ".seeding";

    private final ResourcePatternResolver resolver;

    public BuiltinTemplateLibrary() {
        this(new PathMatchingResourcePatternResolver(BuiltinTemplateLibrary.class.getClassLoader()));
    }

    /** 测试注入点：换成能返回固定 Resource 列表的实现，就不必真去扫 classpath。 */
    public BuiltinTemplateLibrary(ResourcePatternResolver resolver) {
        this.resolver = resolver == null
                ? new PathMatchingResourcePatternResolver(BuiltinTemplateLibrary.class.getClassLoader())
                : resolver;
    }

    /**
     * 播种结果。三个列表都是<b>文件名</b>（不是完整路径），便于直接打进日志与断言。
     *
     * @param copied  本次拷进数据目录的
     * @param skipped 数据目录里已存在、按「绝不覆盖」跳过的
     * @param failed  扫描到但写失败的
     */
    public record Result(List<String> copied, List<String> skipped, List<String> failed) {

        public static Result empty() {
            return new Result(List.of(), List.of(), List.of());
        }

        /** 本次播种是否一件都没干成（用于决定日志级别与是否值得打印）。 */
        public boolean nothingCopied() {
            return copied.isEmpty();
        }
    }

    /**
     * 把 {@code classpath*:<builtinDir>/*.json} 里数据目录缺的文件补出来。
     *
     * @param templateLibraryDir 数据目录下的模板库（{@code DataPaths.templateLibraryDir()}），
     *                           不存在会按需创建
     * @param builtinDir         jar 内置模板库的 classpath 目录；{@code null} / 空白 = 整个播种关掉
     */
    public Result seed(Path templateLibraryDir, String builtinDir) {
        if (builtinDir == null || builtinDir.isBlank()) {
            return Result.empty();
        }
        String pattern = ResourcePatternResolver.CLASSPATH_ALL_URL_PREFIX
                + stripSlashes(builtinDir) + "/*" + JSON_SUFFIX;
        Resource[] resources;
        try {
            resources = resolver.getResources(pattern);
        } catch (IOException error) {
            LOG.warn("[graph-builder] 内置模板库扫描失败，跳过播种（pattern={}）：{}", pattern, error.toString());
            return Result.empty();
        }

        List<String> copied = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Resource resource : resources) {
            String fileName = resource.getFilename();
            if (fileName == null || fileName.isBlank()) {
                continue;
            }
            Path target = templateLibraryDir.resolve(fileName);
            if (Files.exists(target)) {
                skipped.add(fileName);
                continue;
            }
            if (copy(resource, templateLibraryDir, fileName, target)) {
                copied.add(fileName);
            } else {
                failed.add(fileName);
            }
        }
        return new Result(copied, skipped, failed);
    }

    private boolean copy(Resource resource, Path libraryDir, String fileName, Path target) {
        Path temp = libraryDir.resolve(fileName + SEEDING_SUFFIX);
        try {
            Files.createDirectories(libraryDir);
            try (InputStream in = resource.getInputStream()) {
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException error) {
            LOG.warn("[graph-builder] 内置模板 {} 播种失败：{}", fileName, error.toString());
            deleteQuietly(temp);
            return false;
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 清不掉临时文件不影响正确性：下次播种会 REPLACE_EXISTING 覆盖它
        }
    }

    private static String stripSlashes(String dir) {
        String trimmed = dir.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
