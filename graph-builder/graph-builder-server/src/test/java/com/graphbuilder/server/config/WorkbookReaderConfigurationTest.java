package com.graphbuilder.server.config;

import com.graphbuilder.core.vectorqa.VectorQaSheet;
import com.graphbuilder.core.vectorqa.VectorQaWorkbook;
import com.graphbuilder.server.adapter.PoiWorkbookReader;
import com.graphbuilder.server.spi.WorkbookReader;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code WorkbookReader}（vector-qa 的 xlsx 解码 SPI）的条件装配面。
 *
 * <p>与 {@link DocumentExtractorConfigurationTest} 同一套三条承诺，逐条钉住：
 * <ul>
 *   <li>Bean 名 {@code workbookReader} 是宿主<b>唯一</b>的覆盖点，名字写错就等于覆盖不了；</li>
 *   <li>POI 是 {@code <optional>true</optional>} 的编译依赖，宿主不引时服务必须照常启动，
 *       只是 vector-qa 的上传通道退化成 501（V7b 落地）。这条不能靠人工验证，
 *       {@link FilteredClassLoader} 是唯一能在同一个 JVM 里模拟「类不存在」的办法；</li>
 *   <li>{@code @ConditionalOnClass} 的判断走 ASM 元数据，条件不成立时配置类<b>根本不会被加载</b>，
 *       所以它对 POI 类的 {@code import} 不会引发 {@code NoClassDefFoundError}——
 *       上一条测试同时就是这条的证明：真被加载了就当场炸。</li>
 * </ul>
 *
 * <p>⚠ 刻意<b>不</b>把这个 Bean 塞进 {@code PoiDocumentExtractorConfiguration}：两者的 Bean 类型
 * 与注入方式都不同（那边是 {@code List<DocumentTextExtractor>} 多实现，这边是单实现），
 * 宿主可能只想换掉其中一个。分成两个配置类，退避与覆盖才互不牵连。
 */
@DisplayName("WorkbookReader（vector-qa 上传通道）的条件装配")
class WorkbookReaderConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(WorkbookReaderConfiguration.class);

    @Test
    @DisplayName("POI 在类路径上：按文档里的 Bean 名装配 PoiWorkbookReader")
    void registersDefaultReader() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(WorkbookReader.class);
            assertThat(context.getBean("workbookReader")).isInstanceOf(PoiWorkbookReader.class);
        });
    }

    @Test
    @DisplayName("宿主注册同名 Bean 即可顶掉默认实现，无需排除配置类")
    void hostBeanWithTheSameNameWins() {
        WorkbookReader host = content -> new VectorQaWorkbook(List.of(
                VectorQaSheet.of("宿主自己的解析结果", List.of("a"), List.of())));
        runner.withBean("workbookReader", WorkbookReader.class, () -> host)
                .run(context -> {
                    assertThat(context.getBean("workbookReader")).isSameAs(host);
                    assertThat(context).hasSingleBean(WorkbookReader.class);
                });
    }

    @Test
    @DisplayName("宿主没引 POI：整体退避，上下文照常启动（上传通道届时走 501）")
    void backsOffWithoutPoi() {
        runner.withClassLoader(new FilteredClassLoader(XSSFWorkbook.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean("workbookReader");
                    assertThat(context).doesNotHaveBean(WorkbookReader.class);
                });
    }
}
