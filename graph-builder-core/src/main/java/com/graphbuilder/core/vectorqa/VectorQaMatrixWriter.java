package com.graphbuilder.core.vectorqa;

import com.graphbuilder.core.vectorqa.VectorQaDataset.Item;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * <b>相似度矩阵的流式写入方</b>，对应 Node {@code tools/vector-qa/checks.js} 的
 * {@code openMatrixWriter(file, items)}（:347–:369，<b>模块私有</b>）。
 *
 * <p>产物格式与 v0.1 的 {@code similarity_matrix.py} 逐字对齐，四条硬口径：
 * <ul>
 *   <li><b>UTF-8 BOM 只在文件开头出现一次</b>（{@code '﻿' + [...].join(',')}），
 *       之后每行都不再带；</li>
 *   <li><b>行尾一律 CRLF</b>，最后一行也有；</li>
 *   <li>前两行是表头：第一行「两个空单元格 + 每个条目的 <b>ID</b>」、
 *       第二行「两个空单元格 + 每个条目的<b>原文</b>」⇒ 前两列永远是「功能ID + 原文」；</li>
 *   <li>每个相似度是 {@code toFixed(6)}：<b>恒 6 位小数</b>，整数也补 {@code .000000}，
 *       {@code -0} 写成 {@code 0.000000}（<b>不带</b>负号）而 {@code -1e-9} 写成
 *       {@code -0.000000}（<b>带</b>负号）⇒ 必须走
 *       {@link com.graphbuilder.core.text.JsNumbers#toFixed}，用 {@code String.format} 会在
 *       中点上给出另一半（{@code 0.1234565} → {@code 0.123457}，V8 给 {@code 0.123456}）。</li>
 * </ul>
 *
 * <p><b>落盘是原子的</b>：一直往 {@code <file>.tmp} 写，{@link #close()} 才改名成正文件；
 * {@link #abort()} 关句柄并删掉 tmp ⇒ 正文件要么是完整的、要么根本不存在。
 * {@code runChecks} 主循环抛错时走 {@code abort}（Node 的 {@code catch} 分支）。
 *
 * <p>⚠ 每行都要转义（{@link VectorQaCsvExport#csvCell}）：ID 与原文里出现逗号、引号、
 * 换行、回车是常态（原文就是用户填的一句话）。
 */
public final class VectorQaMatrixWriter {

    /** BOM：只在文件开头写一次。 */
    private static final String BOM = "\uFEFF";
    private static final String EOL = "\r\n";
    private static final String SEPARATOR = ",";
    private static final String TMP_SUFFIX = ".tmp";
    private static final int DECIMALS = 6;

    private final Path file;
    private final Path tmp;
    private final FileChannel channel;
    private boolean finished;

    private VectorQaMatrixWriter(Path file, FileChannel channel) {
        this.file = file;
        this.tmp = file.resolveSibling(file.getFileName() + TMP_SUFFIX);
        this.channel = channel;
    }

    /**
     * 打开写入方并<b>立刻写下两行表头</b>（Node 侧 {@code openMatrixWriter} 就是这样：
     * 表头在返回之前就落盘了，所以哪怕一条数据行都没写、正文件也有两行）。
     *
     * @param items 全部条目，决定列数与两行表头的内容
     */
    public static VectorQaMatrixWriter open(Path file, List<Item> items) {
        Path tmp = file.resolveSibling(file.getFileName() + TMP_SUFFIX);
        try {
            FileChannel opened = FileChannel.open(tmp, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            VectorQaMatrixWriter writer = new VectorQaMatrixWriter(file, opened);
            // ⚠ `['', '', ...items].join(',')` 只有**两个**前导逗号（两个空单元格 ⇒ 一个分隔符
            //   在它们之间、一个在第二个空格与首列之间），循环里每列再自带一个分隔符
            StringBuilder ids = new StringBuilder(BOM).append(SEPARATOR);
            StringBuilder texts = new StringBuilder(SEPARATOR);
            for (Item item : items) {
                ids.append(SEPARATOR).append(VectorQaCsvExport.csvCell(item.id()));
                texts.append(SEPARATOR).append(VectorQaCsvExport.csvCell(item.text()));
            }
            writer.write(ids.append(EOL).toString());
            writer.write(texts.append(EOL).toString());
            return writer;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 写一行：「ID + 原文 + N 个 {@code toFixed(6)}」。
     *
     * @param simItem 该条目对<b>全部条目</b>的相似度（{@code runChecks} 主循环里刚算完的那份）
     */
    public void row(Item item, double[] simItem) {
        StringBuilder line = new StringBuilder(VectorQaCsvExport.csvCell(item.id()))
                .append(SEPARATOR).append(VectorQaCsvExport.csvCell(item.text()));
        for (double similarity : simItem) {
            line.append(SEPARATOR)
                    .append(com.graphbuilder.core.text.JsNumbers.toFixed(similarity, DECIMALS));
        }
        write(line.append(EOL).toString());
    }

    /** 关句柄 + 把 tmp <b>改名</b>成正文件（覆盖已存在的正文件）。 */
    public void close() {
        if (finished) {
            throw new IllegalStateException("矩阵写入方已经结束：" + file);
        }
        finished = true;
        try {
            channel.close();
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 关句柄 + 删掉 tmp，<b>不留</b>正文件。
     *
     * <p>⚠ 与 Node 一样是「尽力而为」：关句柄失败（已经关过）与删文件失败都<b>不抛</b>
     * （Node 是 {@code try { closeSync } catch {}} + {@code rmSync(force: true)}），
     * 因为这一支本身就在异常路径上，再抛会把真正的错因盖掉。
     */
    public void abort() {
        finished = true;
        try {
            channel.close();
        } catch (IOException ignored) {
            // Node 侧同样是空 catch
        }
        try {
            Files.deleteIfExists(tmp);
        } catch (IOException ignored) {
            // rmSync 的 force: true ⇒ 不存在也不报错
        }
    }

    /** 正文件路径（{@link #close()} 之后才存在）。 */
    public Path file() {
        return file;
    }

    private void write(String text) {
        if (finished) {
            throw new IllegalStateException("矩阵写入方已经结束：" + file);
        }
        try {
            channel.write(java.nio.ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
