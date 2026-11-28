package com.graphbuilder.server.spi;

import java.util.List;

/**
 * {@link DocumentTextExtractor} 的注册表：按扩展名找到能处理它的适配器。
 *
 * <p>存在这一层是为了让「一个适配器都没注册」成为<b>正常状态</b>而不是装配错误。
 * Spring 对 {@code List<T>} 构造参数在没有候选 Bean 时会直接抛
 * {@code NoSuchBeanDefinitionException}，而 docx/pdf 解析恰恰是可选能力——宿主没提供 POI/PDFBox
 * 时服务仍要能起来，只是 {@code POST /parse-document} 的二进制通道返回 501。
 * 于是配置类用 {@code ObjectProvider} 收口成这个不可变列表再注入，测试也能直接构造。
 */
public final class DocumentTextExtractors {

    private final List<DocumentTextExtractor> extractors;

    public DocumentTextExtractors(List<DocumentTextExtractor> extractors) {
        this.extractors = extractors == null ? List.of() : List.copyOf(extractors);
    }

    /** 是否有任何适配器（决定二进制通道是走解析还是走 501）。 */
    public boolean isEmpty() {
        return extractors.isEmpty();
    }

    /** 找到第一个声明支持该扩展名的适配器，找不到返回 null。 */
    public DocumentTextExtractor find(String extension) {
        for (DocumentTextExtractor extractor : extractors) {
            if (extractor.supports(extension)) {
                return extractor;
            }
        }
        return null;
    }
}
