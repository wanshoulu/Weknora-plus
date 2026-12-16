package com.graphbuilder.server.config;

import com.graphbuilder.server.adapter.PdfBoxTextExtractor;
import com.graphbuilder.server.adapter.PoiDocxTextExtractor;
import com.graphbuilder.server.adapter.PoiXlsxTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractors;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两个二进制解码配置的装配面：Bean 名、扩展名归属、宿主覆盖、以及依赖缺席时的整体退避。
 *
 * <p>这一层是 docs/04-integration-guide.md §4 对宿主的<b>书面承诺</b>，所以逐条钉住：
 * <ul>
 *   <li>三个 Bean 名（{@code xlsxTextExtractor} / {@code docxTextExtractor} / {@code pdfTextExtractor}）
 *       是宿主唯一的覆盖点，名字写错就等于覆盖不了；</li>
 *   <li>POI 与 PDFBox 都是 {@code <optional>true</optional>} 的编译依赖，宿主不引时服务必须
 *       照常启动，只是对应通道退化成 501——这条不能靠人工验证，{@link FilteredClassLoader}
 *       是唯一能在同一个 JVM 里模拟「类不存在」的办法；</li>
 *   <li>{@code @ConditionalOnClass} 的判断走 ASM 元数据，条件不成立时配置类<b>根本不会被加载</b>，
 *       所以它对 POI 类的 {@code import} 不会引发 {@code NoClassDefFoundError}。
 *       上面那条测试同时也是这条的证明：真被加载了就当场炸。</li>
 * </ul>
 */
@DisplayName("二进制解码适配器的条件装配")
class DocumentExtractorConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PoiDocumentExtractorConfiguration.class,
                    PdfBoxDocumentExtractorConfiguration.class, Collector.class);

    @Test
    @DisplayName("POI 与 PDFBox 都在类路径上：三个 Bean 按文档里的名字装配，扩展名归属正确")
    void registersAllThreeExtractors() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(DocumentTextExtractors.class);
            assertThat(context.getBean("xlsxTextExtractor")).isInstanceOf(PoiXlsxTextExtractor.class);
            assertThat(context.getBean("docxTextExtractor")).isInstanceOf(PoiDocxTextExtractor.class);
            assertThat(context.getBean("pdfTextExtractor")).isInstanceOf(PdfBoxTextExtractor.class);

            DocumentTextExtractors extractors = context.getBean(DocumentTextExtractors.class);
            assertThat(extractors.isEmpty()).isFalse();
            assertThat(extractors.find("xlsx")).isInstanceOf(PoiXlsxTextExtractor.class);
            // .xls 也归 POI，且 format 字段报 "xlsx"（Node 的原样行为）
            assertThat(extractors.find("xls")).isInstanceOf(PoiXlsxTextExtractor.class);
            assertThat(extractors.find("docx")).isInstanceOf(PoiDocxTextExtractor.class);
            assertThat(extractors.find("pdf")).isInstanceOf(PdfBoxTextExtractor.class);
            // 白名单之外的扩展名在派发前就被 400 拦下，适配器不该认领
            assertThat(extractors.find("pptx")).isNull();
            assertThat(extractors.find("txt")).isNull();
            assertThat(extractors.find("")).isNull();
        });
    }

    @Test
    @DisplayName("宿主注册同名 Bean 即可顶掉默认实现，无需排除配置类")
    void hostBeanWithTheSameNameWins() {
        DocumentTextExtractor hostXlsx = new DocumentTextExtractor() {
            @Override
            public boolean supports(String extension) {
                return "xlsx".equals(extension);
            }

            @Override
            public Extracted extract(byte[] content, String extension) {
                return Extracted.text("宿主自己的解析结果", "xlsx");
            }
        };
        runner.withBean("xlsxTextExtractor", DocumentTextExtractor.class, () -> hostXlsx)
                .run(context -> {
                    assertThat(context.getBean("xlsxTextExtractor")).isSameAs(hostXlsx);
                    assertThat(context.getBean(DocumentTextExtractors.class).find("xlsx")).isSameAs(hostXlsx);
                    // 只顶掉 xlsx，docx 与 pdf 仍是默认实现
                    assertThat(context.getBean("docxTextExtractor")).isInstanceOf(PoiDocxTextExtractor.class);
                    assertThat(context.getBean("pdfTextExtractor")).isInstanceOf(PdfBoxTextExtractor.class);
                });
    }

    @Test
    @DisplayName("宿主没引 POI：xlsx/xls/docx 两条通道整体退避，pdf 通道照常")
    void backsOffWithoutPoi() {
        runner.withClassLoader(new FilteredClassLoader(XSSFWorkbook.class))
                .run(context -> {
                    assertThat(context).doesNotHaveBean("xlsxTextExtractor");
                    assertThat(context).doesNotHaveBean("docxTextExtractor");
                    assertThat(context).hasBean("pdfTextExtractor");
                    DocumentTextExtractors extractors = context.getBean(DocumentTextExtractors.class);
                    assertThat(extractors.find("xlsx")).isNull();
                    assertThat(extractors.find("docx")).isNull();
                    assertThat(extractors.find("pdf")).isInstanceOf(PdfBoxTextExtractor.class);
                });
    }

    @Test
    @DisplayName("宿主没引 PDFBox：pdf 通道退避，POI 两条通道照常")
    void backsOffWithoutPdfBox() {
        runner.withClassLoader(new FilteredClassLoader(PDDocument.class))
                .run(context -> {
                    assertThat(context).doesNotHaveBean("pdfTextExtractor");
                    assertThat(context).hasBean("xlsxTextExtractor");
                    assertThat(context).hasBean("docxTextExtractor");
                    assertThat(context.getBean(DocumentTextExtractors.class).find("pdf")).isNull();
                });
    }

    @Test
    @DisplayName("两个库都不在：DocumentTextExtractors 收口成空集而不是装配失败")
    void backsOffWithoutEitherLibrary() {
        runner.withClassLoader(new FilteredClassLoader(XSSFWorkbook.class, PDDocument.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(DocumentTextExtractors.class).isEmpty()).isTrue();
                });
    }

    /**
     * 复刻 {@code GraphBuilderServerConfiguration#documentTextExtractors} 的收口方式。
     *
     * <p>不能直接 {@code @Import} 那个配置类：它带 {@code @ComponentScan}，会把整个 server 包
     * 扫进来，测的就不是「两个条件配置」了。这里只搬那一行 {@code ObjectProvider} 收口——
     * 它存在的理由是零候选时不炸，正好是上面最后一个用例要验证的。
     */
    @Configuration(proxyBeanMethods = false)
    static class Collector {

        @Bean
        DocumentTextExtractors documentTextExtractors(ObjectProvider<DocumentTextExtractor> extractors) {
            return new DocumentTextExtractors(extractors.orderedStream().toList());
        }
    }
}
