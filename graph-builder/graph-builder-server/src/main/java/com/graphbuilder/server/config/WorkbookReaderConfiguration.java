package com.graphbuilder.server.config;

import com.graphbuilder.server.adapter.PoiWorkbookReader;
import com.graphbuilder.server.spi.WorkbookReader;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Apache POI 在类路径上时，为 vector-qa 的上传端点装上 {@code readWorkbook} 通道。
 *
 * <p>与 {@link PoiDocumentExtractorConfiguration} 同一套路，但<b>刻意分成两个配置类</b>：
 * 两者的 Bean 类型不同（{@code DocumentTextExtractor} 是 {@code List} 注入的多实现，
 * {@code WorkbookReader} 是单实现），覆盖点也不同——宿主可能只想换掉表格解析
 * 而保留 {@code /parse-document} 的三条二进制通道，反之亦然。
 *
 * <p>{@code poi-ooxml} 在本模块是 {@code <optional>true</optional>} 的编译依赖：打 fat jar 时自带，
 * 但宿主以 starter 方式引入时<b>不会</b>被传递过去。所以这里用 {@link ConditionalOnClass} 退避——
 * 宿主没引 POI 时本配置整体跳过，服务照常启动，只是 vector-qa 的上传能力缺席
 * （V7b 的端点用 {@code NotPorted.capability} 返回 501）。条件判断走 ASM 元数据，
 * 类不存在时本类根本不会被加载，不会因为 {@code import} 而炸。
 *
 * <p>Bean 名 {@code workbookReader} 是宿主的<b>覆盖点</b>：平台已有自己的表格服务时，
 * 注册同名 Bean 即可顶掉这里的默认实现（{@link ConditionalOnMissingBean} 按名字判定），
 * 无需排除整个配置类。
 *
 * @see WorkbookReader
 * @see PoiWorkbookReader
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(XSSFWorkbook.class)
public class WorkbookReaderConfiguration {

    @Bean(name = "workbookReader")
    @ConditionalOnMissingBean(name = "workbookReader")
    public WorkbookReader workbookReader() {
        return new PoiWorkbookReader();
    }
}
