package com.graphbuilder.server.config;

import com.graphbuilder.server.adapter.PdfBoxTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * PDFBox 在类路径上时，为 {@code /parse-document} 装上 pdf 通道。
 *
 * <p>退避与覆盖机制同 {@link PoiDocumentExtractorConfiguration}：{@code pdfbox} 是
 * {@code <optional>true</optional>} 的编译依赖，宿主没引时本配置整体跳过；
 * 注册名为 {@code pdfTextExtractor} 的 Bean 可以顶掉默认实现。
 *
 * <p>注意这条通道与 Node 版存在<b>刻意登记的偏离</b>：Node 侧的 {@code pdf-parse} 已升到 2.x
 * 而路由仍按 1.x 调用，任何 pdf 都恒返回 500。Java 侧按设计意图正常返回 200。
 * 详见 {@link PdfBoxTextExtractor} 与 docs/03-parity-testing.md §7。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(PDDocument.class)
public class PdfBoxDocumentExtractorConfiguration {

    @Bean(name = "pdfTextExtractor")
    @ConditionalOnMissingBean(name = "pdfTextExtractor")
    public DocumentTextExtractor pdfTextExtractor() {
        return new PdfBoxTextExtractor();
    }
}
