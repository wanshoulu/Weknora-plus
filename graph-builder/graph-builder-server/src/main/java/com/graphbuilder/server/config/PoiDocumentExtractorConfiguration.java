package com.graphbuilder.server.config;

import com.graphbuilder.server.adapter.PoiDocxTextExtractor;
import com.graphbuilder.server.adapter.PoiXlsxTextExtractor;
import com.graphbuilder.server.spi.DocumentTextExtractor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Apache POI 在类路径上时，为 {@code /parse-document} 装上 xlsx / xls / docx 两条二进制通道。
 *
 * <p>{@code poi-ooxml} 在本模块是 {@code <optional>true</optional>} 的编译依赖：打 fat jar 时自带，
 * 但宿主以 starter 方式引入时<b>不会</b>被传递过去。所以这里用 {@link ConditionalOnClass} 退避——
 * 宿主没引 POI 时本配置整体跳过，服务照常启动，只是这两个扩展名的解码能力缺席
 * （{@code DocumentTextExtractors.find} 返回 null → 501 {@code ORG_GRAPH_NOT_PORTED}）。
 * 条件判断走 ASM 元数据，类不存在时本类根本不会被加载，不会因为 {@code import} 而炸。
 *
 * <p>两个 Bean 名（{@code xlsxTextExtractor} / {@code docxTextExtractor}）是宿主的<b>覆盖点</b>：
 * 平台已有自己的文档转换服务时，注册同名 Bean 即可顶掉这里的默认实现
 * （{@link ConditionalOnMissingBean} 按名字判定），无需排除整个配置类。
 *
 * @see PdfBoxDocumentExtractorConfiguration
 * @see DocumentTextExtractor
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(XSSFWorkbook.class)
public class PoiDocumentExtractorConfiguration {

    @Bean(name = "xlsxTextExtractor")
    @ConditionalOnMissingBean(name = "xlsxTextExtractor")
    public DocumentTextExtractor xlsxTextExtractor() {
        return new PoiXlsxTextExtractor();
    }

    @Bean(name = "docxTextExtractor")
    @ConditionalOnMissingBean(name = "docxTextExtractor")
    public DocumentTextExtractor docxTextExtractor() {
        return new PoiDocxTextExtractor();
    }
}
