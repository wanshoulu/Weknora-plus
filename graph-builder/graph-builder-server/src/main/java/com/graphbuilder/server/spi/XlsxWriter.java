package com.graphbuilder.server.spi;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 表格字节序列化 SPI：AOA（表头行 + 数据行）→ {@code .xlsx} 字节。
 *
 * <p>{@code SourceExcel.exportSourceModel} 只负责「导出什么列、什么顺序、什么值」，
 * 容器序列化留在这里，于是 core 不依赖任何表格库，导出逻辑能纯内存对拍
 * （见 {@code SourceExcelTest}：比的是读回后的 AOA，不是字节流）。
 *
 * <p>默认实现 {@code SimpleXlsxWriter} 只用 JDK 的 {@code java.util.zip} 与手写 OOXML，
 * 零第三方依赖；宿主若已有 Apache POI，注册自己的 {@code XlsxWriter} Bean 即可覆盖。
 */
public interface XlsxWriter {

    /** 单工作表 xlsx 的 MIME 类型（{@code POST /source-model/export} 的响应头用）。 */
    String CONTENT_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    /**
     * 写出一个单工作表工作簿。
     *
     * @param aoa       二维数组，首行是表头；单元格可以是字符串、数字或布尔
     * @param sheetName 工作表名，调用方已保证 ≤31 字符且非空
     */
    byte[] write(JsonNode aoa, String sheetName);
}
