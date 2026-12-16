package com.graphbuilder.core.vectorqa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.graphbuilder.core.json.JsObjectKeys;
import com.graphbuilder.core.json.Json;
import com.graphbuilder.core.text.JsNumbers;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 批次 V1a → V3b-1 的对拍夹具：装载 {@code parity/dump-vectorqa.js} 在 Node 版
 * {@code tools/vector-qa/store.js} / {@code texts.js} / {@code workbook.js} / {@code checks.js}
 * 上实跑产出的 golden。
 *
 * <p>A 段（存储层，V1a）：{@code ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5}，
 * 合计 89 例。D 段（文本抽取，V1b）：{@code config 68 / texts 45}，合计 113 例。
 * C 段（CSV 读入，V2a + V2b）：{@code csv 87 / workbook 22}，合计 109 例。
 * F 段（{@code checks.js} 数值核，V3a）：{@code maths 55}。
 * G0 段（{@code checks.js} 的等价 ID / 运行参数 / 排序判定，V3b-1）：
 * {@code equivalence 55 / runparams 56 / ranking 48}，合计 159 例。
 * I 段（{@code checks.js} 的可选文本体检 {@code textChecks}，V3b-2）：{@code textchecks 57}。
 * H 段（{@code checks.js} 的易混淆 ID 对与判定汇总，V3b-3）：{@code pairs 95}。
 * G 段（{@code checks.js} 的 {@code runChecks} / {@code openMatrixWriter} / {@code SEVERITIES}，
 * V3b-4）：{@code checks 32}。
 * K 段（{@code checks.js} 的 CSV 导出面 {@code toCsv} / 两个列定义表 / 四个文案函数，
 * V3b-5）：{@code csvexport 30}。
 * J 段（{@code evaluate.js} 的整文件 {@code parseTestset} / {@code runEvaluate} /
 * {@code rejectionSweep} / {@code DETAIL_COLUMNS}，V4）：{@code evaluate 53}。
 * E 段（{@code embed.js} 的分段向量化 / 断点续跑 / 维度校验 / 缓存一致性抽检，
 * V5）：{@code embed 79}。
 * 全表 871 例。
 *
 * <p>D 段是<b>纯函数</b>，没有时钟 / 随机源 / 数据根这三个接缝，难点全在 JS 的隐式转换上
 * （宽空白 trim、{@code String(number)} 的 ECMA 口径、字面量 {@code split}、真值判定、
 * 稳定排序），逐条口径见 {@link VectorQaConfig} 与 {@link VectorQaTexts} 的类注释。
 *
 * <p><b>全声明式</b>（沿用 3D-1a 起的口径）：每条用例把<b>入参</b>一起记在 {@code args} 里
 * （{@code JSON.stringify} 后的紧凑串），Java 侧把 {@code args} 解析出来喂给被测方法，
 * 不另备一份输入夹具 ⇒ 生成器改了用例，Java 侧不可能「照旧绿」。
 *
 * <p>确定性接缝（两侧一一对应）：
 * <ul>
 *   <li><b>时钟</b>：Node 把 {@code Date} 换成钉死在 {@link #FIXED_NOW} 的子类；Java 走
 *       {@link VectorQaStore} 的 {@code LongSupplier} 构造参数。注意 Node 的 {@code newId}
 *       与 {@code isExpired} 直接取 {@code Date.now()}，所以两侧用的是同一个
 *       {@link #FIXED_MILLIS}；</li>
 *   <li><b>随机源</b>：Node 把 {@code crypto.randomBytes} 钉成全 {@code 0xab}
 *       （⇒ ID 尾巴恒 {@code ababab}）；Java 走 {@link #fixedRandom()}。
 *       {@code cloneTask} 那<b>一</b>例两侧都换成「最后一个字节随调用次数异或」的
 *       {@link #tickingRandom()}，否则副本 ID 与原任务相同、副本目录会原地盖掉原任务；</li>
 *   <li><b>数据根</b>：Node 读 {@code VECTOR_QA_DATA_DIR}，Java 是构造参数
 *       （core 不碰环境变量，宿主在 server 侧把配置注进来）。golden 里所有路径都是
 *       <b>相对根目录的 posix 斜杠串</b>（{@link #rel}），跨机器可比。</li>
 * </ul>
 *
 * <p><b>异常比对口径</b>（{@link #assertThrows}）：Node 抛 {@code Error} 的都是本域文案
 * （{@code 非法任务 ID} / {@code 第 N 行向量维度 X ≠ D} / {@code 向量文件长度与索引不一致}），
 * <b>逐字比</b>；Node 抛 JS 内建错误（{@code SyntaxError} / {@code TypeError} / {@code RangeError}）
 * 的只比「抛了没有」——Java 侧是 {@link UncheckedIOException} 之类，文案天然不同，
 * 比 message 等于比两个运行库的措辞。
 *
 * <p><b>机械抽取串</b>（{@link #assertSources}）：A 段的 {@code newId} 格式、
 * {@code renameWithRetry} 的 transient 集合与默认尝试次数、两个正则、{@code TTL_MS}，
 * 加 D 段的 {@code INTENT_COLUMNS} / {@code INTENT_YES_VALUES} / {@code INTENT_VALUE_COUNTS_MAX} /
 * 行号偏移 / {@code texts.js} 的 {@code module.exports} 表面——这十一条在 Node 侧不可注入或
 * 不可观察，生成器改为直接从源码里把那一行抠出来存成字符串。Java 侧逐字比对这些串：
 * Node 一改实现，golden 变、这里就红，逼着人来同步（与 3D-2b 的 {@code concurrencyExpr} 同法）。
 *
 * <p>C 段把同一招用到了<b>第三方依赖</b>上：{@code readCsv} 的语义有八条落在
 * {@code node_modules/xlsx/xlsx.js} 里（{@code guess_sep} / {@code finish_cell} 的 raw 短路 /
 * {@code read_plaintext} / {@code parse_xlml} 的 opening 嗅探……），Node 侧一升级 xlsx
 * 这些串就变 ⇒ golden 变 ⇒ 这里红。这是「依赖升级导致对拍漂移」的唯一早期信号。
 *
 * <p>F 段（批次 V3a）拍的是 {@code checks.js} 的<b>数值核</b>：{@code buildDataset} 与九个纯数值函数。
 * 这一段有两条别的段没有的纪律：
 * <ul>
 *   <li><b>入参与产物的编码方向不同</b>。入参走 {@code jsnum}（保留 {@code -0} 的符号位，
 *       {@code NaN} / {@code Infinity} 也是可解回的字面量）⇒ Java 侧还原出<b>同一个 double</b>；
 *       产物走 {@code outnum} = JS 原生 {@code String()}，它把 {@code -0} 写成 {@code "0"}
 *       ⇒ 「产物里看不到 {@code -0}」<b>不是丢了信息，而是被钉住的行为</b>（红线 #7），
 *       Java 侧必须用 {@link JsNumbers#toString}——{@code Double.toString} 会写成 {@code "-0.0"}。</li>
 *   <li><b>向量行必须先过一遍真 float32</b>。生成器把每行塞进 {@code Float32Array}
 *       再记「float32 精确值」的字面量，Java 侧 {@code (float) Double.parseDouble(s)}
 *       因此拿回<b>逐位相同</b>的 float32。直接塞 JSON 数字是错的：{@code 0.1} 会被当成
 *       double {@code 0.1}，而 Node 那边是 float32 的 {@code 0.10000000149011612}
 *       ⇒ 归一化结果从第一位起就分叉（红线 #2）。</li>
 * </ul>
 * 另有三个 Node 侧的<b>模块私有</b>函数（{@code cosineOfRows} / {@code makeFineHistogram} /
 * {@code histogramIndex}）靠生成器的「追加导出副本」手法拍到（同批次 3B-2），
 * 机械抽取串因此从十九条涨到三十二条。F 段的 55 例由两个测试类分头对拍，
 * 覆盖守卫走 {@link #assertPrefixCovered}。
 *
 * <p>G0 段（批次 V3b-1）拍的是 {@code checks.js} 里「<b>不碰数据集</b>」的前置纯函数：
 * 等价 ID 四件套、运行参数归一化、以及排序判定的六个函数。它们是 G 段（{@code runChecks}）
 * 与 H 段（{@code buildPairs}）的全部前置，先钉死地基，后面出错时才不用怀疑这里。
 * 这一段有两条别的段没有的编码口径：
 * <ul>
 *   <li><b>入参里的 JS {@code undefined} 用哨兵串 {@value #UNDEF} 记</b>——{@code JSON.stringify}
 *       装不下 {@code undefined}（对象里整个键消失、数组里变 {@code null}），而
 *       {@code parseEquivalenceText} 的 {@code knownIds} 是<b>三态</b>
 *       （{@code undefined} / {@code null} 都假、<b>空集合为真</b>）⇒ 必须能分开记。
 *       {@link #revive} 把哨兵换回「缺这个键」。</li>
 *   <li><b>入参里的 {@code -0} 用哨兵串 {@value #NEG_ZERO} 记</b>——{@code JSON.stringify(-0)}
 *       给 {@code "0"}（ECMA 的 {@code SerializeJSONNumber} 走 {@code Number::toString}，
 *       而它把 {@code -0} 写成 {@code 0}），而 {@code numIn(-0, 0, 50, 5)} 会<b>原样返回 {@code -0}</b>
 *       ⇒ 不记符号位，{@code normalizeRunParamsNumNegativeZero} 这一例在 Java 侧压根复现不出来。
 *       产物侧一律走 {@link #jsNum}（{@code jsnum} 的 Java 对应），与 F 段产物用的
 *       {@link #outNum}（{@code outnum}，{@code -0} → {@code "0"}）<b>方向相反</b>，别抄错。</li>
 * </ul>
 * 机械抽取串因此从三十二条涨到四十五条（A 6 + D 5 + C 8 + F 13 + G0 13）。
 * G0 的三段各由一个测试类独占，覆盖守卫走 {@link #assertSectionSize} + {@link #assertSectionCovered}
 * 就够（F 段那种 {@link #assertPrefixCovered} 只在「一段被两个类分头拍」时才需要）。
 *
 * <p>I 段（批次 V3b-2）拍的是 {@code checks.js} 的 {@code textChecks}——§6.4 的「文本体检」面板：
 * 字段缺失、占位 / 过短 / 同名、条数分布、含 XX 占位符。它同样<b>不碰数据集</b>
 * （只读 {@code ds.records} 与 {@code params} 的两个键），但第一次把
 * <b>台账 #236 的整数样键陷阱落在用户数据上</b>：{@code summary.fieldMissing} 的键是<b>表格列名</b>、
 * {@code summary.textCountByKind} 的键是 {@code config.fields[].kind}，而电子表格里叫
 * {@code 0} / {@code 10} / {@code 2024} 的列完全可能 ⇒ Java 侧新增 {@code core/json/JsObjectKeys}。
 * 这一段只有一条编码纪律（比 G0 少）：<b>三处对象产物一律记成有序数组</b>
 * （{@code Object.entries} 的顺序就是 JS 的 own-property 顺序），
 * 因为 JSON 对象装不下「键序」这件事本身。机械抽取串因此涨到四十七条（+ {@code PLACEHOLDER_RE}
 * 与 {@code textChecks} 全函数体）。
 *
 * <p>H 段（批次 V3b-3）拍的是 {@code checks.js} 的 {@code buildPairs} 与
 * {@code summarizeJudged} / {@code byIdAccuracy} / {@code idTierOf} / {@code idTierLabel} /
 * {@code idHealth} / {@code wrongByRank} 七个函数加九个常量组。段名取 <b>H</b> 是照
 * {@code docs/05} §7.1 的规划（G 留给 {@code runChecks}、I 已被 {@code textChecks} 占用）。
 * 三条编码纪律：
 * <ul>
 *   <li><b>入参记投影</b>：{@code buildPairs} 只读留一法行的 12 个键、只读 items 的 3 个键
 *       ⇒ golden 里只记这些，Java 侧由 {@code VectorQaPairsTest} 本地的 {@code loo()} /
 *       {@code item()} 两个还原缝补齐其余键（与 I 段同一手法）。</li>
 *   <li><b>产物一律不编码</b>：直接把 Node 的原生产物交给 {@code JSON.stringify} ⇒ 数字走 JS
 *       字面量、{@code -0} 写成 {@code 0}、条件键（{@code topkHits}）真的<b>缺席</b>。
 *       这与 F 段把统计量编成字符串的做法<b>相反</b>，因为 H 段的产物是真的要进 API 响应的
 *       （{@code runChecks} 直接把它塞进 {@code details.pairs}）⇒ Java 侧一律走
 *       {@code toJson()} + {@code Json.jsNumber} 逐字对拍。</li>
 *   <li><b>两处 {@code throws} 用例</b>钉住 {@code buildPairs} 的前置条件
 *       （{@code kinds} / {@code otherKinds} 为 null 时 Node 抛 {@code TypeError}）；
 *       JS 内建错误的消息文本不跨语言 ⇒ 只比「抛了没有」。</li>
 * </ul>
 * 机械抽取串因此涨到六十三条（+ H 段的 16 条：9 个常量组 + 7 个函数全文）。
 * ⚠ H 段<b>没有</b>用到 {@code JsObjectKeys}：这一批所有「键来自用户数据」的容器在 Node 侧都是
 * {@code Map}（恒按插入序），唯一的普通对象 {@code idHealth().tiers} 键来自常量 {@code ID_TIERS}。
 *
 * <p>K 段（批次 V3b-5）拍的是 {@code checks.js} 的 <b>CSV 导出面</b>（{@code :975–:1026}，52 行）：
 * 两个列定义常量（{@code BY_ID_COLUMNS} <b>10</b> 列 / {@code DETAIL_COLUMNS} <b>11</b> 张表
 * <b>101</b> 列）、四个<b>未导出</b>的文案函数（{@code pct} / {@code directionText} /
 * {@code conflictText} / {@code evidenceText}，靠生成器的 {@code __private} 副本拍到，
 * 与 {@code openMatrixWriter} 同法）与 {@code toCsv}。这一段有两条别的段没有的编码口径：
 * <ul>
 *   <li><b>产物是字符串而不是 JSON 树</b>。{@code toCsv} 的返回值直接进 golden
 *       （BOM 与 CRLF 由 {@code JSON.stringify} 转义成字面量）⇒ 两侧比的是同一个串，
 *       少一层「编码错但语义对」的假绿面；</li>
 *   <li><b>值编码是 {@code [类型标签, 字面量]} 二元组</b>。{@code toCsv} / {@code pct} 的入参要覆盖
 *       {@code undefined} / {@code null} / {@code ''} / {@code 0} / {@code '0'} / {@code -0} /
 *       {@code NaN} / {@code ±Infinity} / 布尔，而这些两两之间都有一种编码撞车
 *       ⇒ 先记类型标签、数字再记 {@code jsnum} 字面量（{@link #jsNum}）。</li>
 * </ul>
 * K7 的十五例把 {@code runChecks} 的<b>真实产物</b>（{@code details.*} 十一张表）喂给 {@code toCsv}
 * ——⚠ <b>不手拼行对象</b>：getter 的入参形状必须与生产路径一致，手拼一份「看起来一样」的对象
 * 会让 getter 与真实产物分叉而对拍照旧绿。机械抽取串因此涨到七十四条（+ K 段的 7 条）。
 *
 * <p>J 段（批次 V4）拍的是 {@code evaluate.js} 的<b>整文件</b>（172 行）：{@code parseTestset} /
 * {@code runEvaluate} / {@code rejectionSweep} 三个导出函数、evaluate 自己的
 * {@code DETAIL_COLUMNS}（<b>3</b> 张表 / <b>35</b> 列）与两个<b>模块私有</b>常量
 * （{@code COLS} / {@code ID_SEP}，靠 {@code evaluate-with-private.js} 副本拍到）。
 * 这一段有五处独有的口径：① 同一个「行对象」有<b>两套键序</b>（负样本 17 键 / 正样本 21 键）；
 * ② {@code top1Score} 取的是 {@code top1.max} 而<b>不是</b> {@code top1.score}；
 * ③ {@code cands.sort((a, b) => b.s - a.s)} 是裸减法（红线 #6 同源）；
 * ④ 拒识阈值是<b>闭区间</b> {@code [floor(min*100), ceil(max*100)+1]}，且任一得分为 NaN 时
 * <b>整表为空</b>（Java 的 {@code (int) NaN} 是 0 ⇒ 必须显式判）；
 * ⑤ {@code f1} 的三元判据是 {@code precision} 的<b>真值</b> ⇒ {@code null} 与 {@code 0} 走同一条支，
 * 而 {@code rejectPrecision} 那一列分得开。
 * J4 的 {@code evaluateDetailDisplayProjection} 还把 {@code routes/vector-qa.js:794–:798} 的
 * <b>display 投影</b>提前钉住——那是 {@code BY_ID_COLUMNS.accuracy} 的 {@code pct} getter
 * <b>唯一可观测</b>的地方（台账 #256 的 N01 从这一批起由 ⓒ 转 RED）。
 *
 * <p>⚠ 52 → <b>53</b> 例是反向验证补的语料（台账 #259）：J1 补 5 例、J2 补 3 例
 * （{@code runEvaluateNoNegatives} / {@code runEvaluateWideLibraryVote} /
 * {@code runEvaluateMultiFieldLibraryMean}）、J3 补 1 例。既有 44 例<b>一字未改</b>，
 * 综合语料 C1 / EV1 / EV2 也一行未动——补的都是**新增**用例。
 * 机械抽取串因此涨到八十一条（+ J 段的 7 条）。
 *
 * <p>E 段（批次 V5）拍的是 {@code embed.js} 的<b>整文件</b>（134 行）：{@code SEGMENT_SIZE} /
 * {@code VectorQaError} / {@code segmentHash} / {@code segFile}（未导出，走 {@code __private} 副本）/
 * {@code embedAll} / {@code embedQueries}，共 <b>79</b> 例，分六组：E0 导出面与常量 5 例、
 * E2 {@code embedAll} 正常路径 8 例、E3 断点续跑 <b>18</b> 例、E4 错误与取消 17 例、
 * E5 一致性抽检 <b>14</b> 例、E6 {@code embedQueries} 17 例。
 * ⚠ <b>交付时是 73 例</b>（E3 13 / E5 13），反向验证第一轮跑出 17 条存活变异，
 * 其中 6 条是<b>语料缺口</b> ⇒ 补 6 例后全部转红（E3 **+5**：hash 大小写敏感 /
 * {@code model} 的 {@code ===} 不做隐式转换 / {@code vectors} 比段长<b>多</b>一条 /
 * {@code vectors} 是<b>键数正好等于段长</b>的对象 / {@code hitRows} 必须带段基址；
 * E5 **+1**：整值 {@code rounded} 在抛错文案里必须写成 {@code 1} 而不是 {@code 1.0}）。
 * <b>只加不改</b>：既有 73 例与既有 20 段一个字节都没动（已用子对象比对实证）。
 * 这一段有<b>三条别的段没有的纪律</b>：
 * <ul>
 *   <li><b>全生成器唯一的异步段</b>：{@code embedAll} / {@code embedQueries} 都是
 *       {@code async function}，而生成器是 CommonJS、没有顶层 await ⇒ 用例走 {@code arecord}
 *       （{@code record} 的 await 版），整个「计数与写出」尾巴住进一个 async IIFE。
 *       忘了 await 会记进一份 {@code {}} 的空产物（纪律 13 要防的正是这种静默空洞）；</li>
 *   <li><b>错误一律不逃出用例</b>：{@code VectorQaError} 的 {@code name} 恒是 {@code 'Error'}，
 *       走 {@code throws} 通道就只剩 message 可比，而这一段真正要钉的是 {@code code} /
 *       {@code statusCode} / {@code err.consistency} / <b>own-enumerable 键集</b> ⇒
 *       每条用例都返回 {@code {threw, value}} / {@code {threw, error}} 的投影；</li>
 *   <li><b>假服务是脚本式的</b>：{@code batches} 按调用次序给向量与 {@code stats} 回填，
 *       {@code calls} 日志一并进产物 ⇒ 「抽检只发一次」「断点命中零请求」这类<b>次数</b>契约
 *       也可对拍。断点文件在 args 里是 {@code seed: [{name, raw}]} 的<b>逐字节内容</b>，
 *       Java 侧原样落盘、<b>不重算</b> hash。</li>
 * </ul>
 * 机械抽取串因此涨到一百零九条（+ E 段的 28 条）。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.26（V3a 那轮见 §3.30、V3b-1 那轮见 §3.31、
 * V3b-2 那轮见 §3.32、V3b-3 那轮见 §3.33、V3b-4 那轮见 §3.34、V3b-5 那轮见 §3.35、
 * V4 那轮见 §3.36、V5 那轮见 §3.37）。
 */
public final class VectorQaGolden {

    /**
     * 二十二段的用例数（与 golden 自带的 {@code caseCounts} 双向守卫）。
     *
     * <p>⚠ 用 {@code Map.ofEntries} 而不是 {@code Map.of}：后者最多十个键值对，
     * 第十一段一到就编不过（而且报错长得像「找不到符号」，很容易误查成导入问题）。
     */
    public static final Map<String, Integer> CASE_COUNTS = Map.ofEntries(
            Map.entry("ids", 31), Map.entry("paths", 4), Map.entry("task", 22),
            Map.entry("ttl", 13), Map.entry("vectors", 7), Map.entry("jsonl", 7),
            Map.entry("atomic", 5), Map.entry("config", 68), Map.entry("texts", 45),
            Map.entry("csv", 87), Map.entry("workbook", 22), Map.entry("maths", 55),
            Map.entry("equivalence", 55), Map.entry("runparams", 56), Map.entry("ranking", 48),
            Map.entry("textchecks", 57), Map.entry("pairs", 95),
            Map.entry("checks", 32), Map.entry("csvexport", 30), Map.entry("evaluate", 53),
            Map.entry("embed", 79), Map.entry("worker", 52));

    /** 二十二段之和。 */
    public static final int TOTAL = 923;

    /** 生成器把 Node 的 {@code Date} 钉成的固定时刻。 */
    public static final String FIXED_NOW = "2026-11-11T01:02:03.456Z";

    /** {@link #FIXED_NOW} 的毫秒数（{@code Date.parse(FIXED_NOW)}）。 */
    public static final long FIXED_MILLIS = 1794358923456L;

    /** 钉死后的 {@code crypto.randomBytes} 每个字节的值。 */
    public static final byte RANDOM_BYTE = (byte) 0xab;

    /** Node 的 {@code TTL_MS}（7 天）。 */
    public static final long TTL_MS = 604800000L;

    /**
     * G0 段入参里的 JS {@code undefined} 哨兵（{@code JSON.stringify} 装不下 {@code undefined}）。
     *
     * <p>{@link #revive} 把它换回 {@link MissingNode}，也就是「这个键压根不存在」——
     * 与 {@code null} 在 JS 里<b>不是一回事</b>（{@code typeof undefined !== 'object'}、
     * {@code Number(undefined)} 是 NaN 而 {@code Number(null)} 是 0）。
     */
    public static final String UNDEF = "@undefined";

    /**
     * G0 段入参里的 {@code -0} 哨兵。
     *
     * <p>{@code JSON.stringify(-0)} 给 {@code "0"} ⇒ 入参侧的负零会被序列化吃掉，
     * 而 {@code numIn(-0, 0, 50, 5)} 会<b>原样返回 {@code -0}</b>（{@code -0 >= 0} 为真）。
     * {@link #revive} 把它换回 {@code DoubleNode(-0.0)}，Java 侧才拿得回同一个位模式。
     */
    public static final String NEG_ZERO = "@-0";

    // ── 机械抽取的 Node 源码串（逐字，含反引票与正则里的反斜杠）──

    public static final String NEW_ID_SOURCE =
            "return `${prefix}${Date.now()}-${crypto.randomBytes(3).toString('hex')}`;";
    public static final String RENAME_RETRY_SOURCE =
            "const transient = e.code === 'EPERM' || e.code === 'EBUSY' || e.code === 'EACCES';";
    public static final String RENAME_ATTEMPTS_SOURCE =
            "function renameWithRetry(from, to, attempts = 5) {";
    public static final String TASK_ID_RE_SOURCE =
            "const TASK_ID_RE = /^vq-\\d{13}-[0-9a-f]{6}$/;";
    public static final String SUB_ID_RE_SOURCE =
            "const SUB_ID_RE = /^(ts-)?\\d{13}-[0-9a-f]{6}$/;";
    public static final String TTL_SOURCE =
            "const TTL_MS = 7 * 24 * 60 * 60 * 1000;";

    // ── D 段（texts.js）的机械抽取串 ──

    /** 意图标记列的候选表：<b>顺序</b>就是选列优先级（不是表头顺序）。 */
    public static final String INTENT_COLUMNS_SOURCE =
            "const INTENT_COLUMNS = ['是否为意图', '是否意图'];";

    /** 「是意图」的取值表：<b>顺序</b>决定 {@code intentValues} 的输出序，且大小写敏感。 */
    public static final String INTENT_YES_VALUES_SOURCE =
            "const INTENT_YES_VALUES = ['是', 'Y', 'y', 'Yes', 'yes', 'YES', 'TRUE', 'true', '1'];";

    /** {@code valueCounts} 的截断上限；超过它时 {@code validateIntent} 会跳过「取值没出现」的告警。 */
    public static final String INTENT_VALUE_COUNTS_MAX_SOURCE =
            "const INTENT_VALUE_COUNTS_MAX = 20;";

    /** 行号偏移：表头算第 1 行。 */
    public static final String ROW_NUMBER_SOURCE = "const rowNumber = r + 2;";

    /**
     * {@code texts.js} 的 {@code module.exports} 表面。
     *
     * <p>钉它是为了钉住「<b>哪些函数是私有的</b>」：{@code suggestIntent} 与 {@code cellText}
     * 都<b>不在</b>这张表里，所以它们的口径只能经 {@code suggestConfig} / {@code splitCell}
     * 间接对拍（A 段的 {@code renameWithRetry} 同法）。Node 侧一旦把它们导出（或反过来
     * 少导出一个），golden 变、这里就红。
     */
    public static final String TEXTS_EXPORTS_SOURCE =
            "module.exports = {\n  DEFAULT_CONFIG,\n  suggestConfig,\n  normalizeConfig,\n"
                    + "  validateConfig,\n  validateIntent,\n  intentSummary,\n  withoutIds,\n"
                    + "  splitCell,\n  extractTexts,\n  buildPreview,\n  uniqueTexts,\n"
                    + "  queryWarnings,\n};";

    // ── C 段（workbook.js 的 CSV 通道 + SheetJS 内部）的机械抽取串 ──

    /** workbook.js 的导出面（4 个；readWorkbook 的 xlsx 通道要等 V2b） */
    public static final String WORKBOOK_EXPORTS_SOURCE =
            "module.exports = { readWorkbook, readCsv, summarizeSheets, getSheet };";

    /** readCsv 全文：BOM 剥离、raw:true 读、raw:false 取 AOA、name || 'csv' 回落、表头 trim */
    public static final String READ_CSV_SOURCE =
            "function readCsv(buffer) {\n" +
            "  let text = Buffer.isBuffer(buffer) ? buffer.toString('utf8') : String(buffer || '');\n" +
            "  if (text.charCodeAt(0) === 0xfeff) text = text.slice(1);\n" +
            "  const wb = XLSX.read(text, { type: 'string', raw: true });\n" +
            "  const name = wb.SheetNames[0];\n" +
            "  const aoa = name ? XLSX.utils.sheet_to_json(wb.Sheets[name], { header: 1, defval: '', raw: false }) : [];\n" +
            "  return { sheets: [{ name: name || 'csv', headers: (aoa[0] || []).map((v) => String(v).trim()), rows: aoa.slice(1) }] };\n" +
            "}\n";

    /** guess_sep 全文：四种分隔符的计数、权重表、升序排序后 pop() */
    public static final String GUESS_SEP_SOURCE =
            "function guess_sep(str) {\n" + "\t\tvar cnt = {}, instr = false, end = 0, cc = 0;\n" +
            "\t\tfor(;end < str.length;++end) {\n" +
            "\t\t\tif((cc=str.charCodeAt(end)) == 0x22) instr = !instr;\n" +
            "\t\t\telse if(!instr && cc in guess_seps) cnt[cc] = (cnt[cc]||0)+1;\n" + "\t\t}\n" + "\n" +
            "\t\tcc = [];\n" +
            "\t\tfor(end in cnt) if ( Object.prototype.hasOwnProperty.call(cnt, end) ) {\n" +
            "\t\t\tcc.push([ cnt[end], end ]);\n" + "\t\t}\n" + "\n" + "\t\tif ( !cc.length ) {\n" +
            "\t\t\tcnt = guess_sep_weights;\n" +
            "\t\t\tfor(end in cnt) if ( Object.prototype.hasOwnProperty.call(cnt, end) ) {\n" +
            "\t\t\t\tcc.push([ cnt[end], end ]);\n" + "\t\t\t}\n" + "\t\t}\n" + "\n" +
            "\t\tcc.sort(function(a, b) { return a[0] - b[0] || guess_sep_weights[a[1]] - guess_sep_weights[b[1]]; });\n" +
            "\n" + "\t\treturn guess_seps[cc.pop()[1]] || 0x2C;\n" + "\t}\n";

    /** finish_cell 里 raw:true 的短路：一律 t:'s'，类型识别整段跳过 */
    public static final String DSV_RAW_CELL_SOURCE =
            "else if(o.raw) { cell.t = 's'; cell.v = s; }";

    /** finish_cell 的引号剥离：首尾都是引号才剥，且 "" → " */
    public static final String DSV_QUOTE_STRIP_SOURCE =
            "\t\t\tif(s.charAt(0) == '\"' && s.charAt(s.length - 1) == '\"') s = s.slice(1,-1).replace(/\"\"/g,'\"');\n";

    /** 循环外补的那次 finish_cell 带条件 ⇒ 尾随换行不多出一行 */
    public static final String DSV_TAIL_CELL_SOURCE =
            "\t\tif(end - start > 0) finish_cell();\n";

    /** read_plaintext：跳前导 {@code \n \r} 与空格；撞到尖括号就从那里转 parse_xlml（前导空白丢掉） */
    public static final String READ_PLAINTEXT_SOURCE =
            "function read_plaintext(data, o) {\n" + "\tvar i = 0;\n" +
            "\tmain: while(i < data.length) switch(data.charCodeAt(i)) {\n" +
            "\t\tcase 0x0A: case 0x0D: case 0x20: ++i; break;\n" +
            "\t\tcase 0x3C: return parse_xlml(data.slice(i),o);\n" + "\t\tdefault: break main;\n" +
            "\t}\n" + "\treturn PRN.to_workbook(data, o);\n" + "}\n";

    /** parse_xlml 的 opening 嗅探：抹掉引号片段，比 > 与 ,/; 的位置，再判 HTML */
    public static final String XLML_SNIFF_SOURCE =
            "\tvar opening = str.slice(0, 1024).toLowerCase(), ishtml = false;\n" +
            "\topening = opening.replace(/\".*?\"/g, \"\");\n" +
            "\tif((opening.indexOf(\">\") & 1023) > Math.min((opening.indexOf(\",\") & 1023), (opening.indexOf(\";\")&1023))) { var _o = dup(opts); _o.type = \"string\"; return PRN.to_workbook(str, _o); }\n" +
            "\tif(opening.indexOf(\"<?xml\") == -1) [\"html\", \"table\", \"head\", \"meta\", \"script\", \"style\", \"div\"].forEach(function(tag) { if(opening.indexOf(\"<\" + tag) >= 0) ishtml = true; });\n" +
            "\tif(ishtml) return html_to_workbook(str, opts);\n";

    // ── F 段（checks.js 的数值核，批次 V3a）的机械抽取串 ──

    /** checks.js 的 {@code module.exports} 表面（32 个导出）——{@code checksExportsSurface} 那例数「哪些是公开导出」照的就是它 */
    public static final String CHECKS_EXPORTS_SOURCE =
            "module.exports = {\n" +
            "  AGGREGATES,\n" +
            "  STATUS_LABELS,\n" +
            "  TIERS,\n" +
            "  TIER_LABELS,\n" +
            "  BY_ID_COLUMNS,\n" +
            "  DETAIL_COLUMNS,\n" +
            "  buildDataset,\n" +
            "  cosineToRows,\n" +
            "  normalizeVector,\n" +
            "  quantile,\n" +
            "  describeSorted,\n" +
            "  describeValues,\n" +
            "  nearestCombos,\n" +
            "  rankIds,\n" +
            "  judge,\n" +
            "  equivalenceIndex,\n" +
            "  groupOf,\n" +
            "  suggestEquivalenceByName,\n" +
            "  parseEquivalenceText,\n" +
            "  round4,\n" +
            "  topList,\n" +
            "  normalizeRunParams,\n" +
            "  splittableColumns,\n" +
            "  runChecks,\n" +
            "  buildPairs,\n" +
            "  summarizeJudged,\n" +
            "  byIdAccuracy,\n" +
            "  idHealth,\n" +
            "  wrongByRank,\n" +
            "  textChecks,\n" +
            "  csvCell,\n" +
            "  toCsv,\n" +
            "};\n";

    /** 红线 #8 的分界值原文（{@code 30_000_000} 的数字分隔符是 JS 语法糖） */
    public static final String EXACT_PAIR_LIMIT_SOURCE =
            "const EXACT_PAIR_LIMIT = 30_000_000;";

    /** 页面分布图的分箱宽度原文；{@code HIST_BINS} 由它算出来，不写死 */
    public static final String HIST_BIN_SOURCE =
            "const HIST_BIN = 0.02;";

    /** buildDataset 全文——长度校验文案、{@code !(n > 0)} 判据、{@code rowOf} 的后者覆盖前者、{@code rec.name || ''} 四处口径都在这 24 行里 */
    public static final String BUILD_DATASET_SOURCE =
            "function buildDataset(extracted, vectors) {\n" +
            "  const { dim, texts, data } = vectors;\n" +
            "  const M = texts.length;\n" +
            "  if (!dim || data.length !== M * dim) throw new Error(`向量数据长度不一致：${data.length} ≠ ${M} × ${dim}`);\n" +
            "  const rowOf = new Map(texts.map((t, r) => [t, r]));\n" +
            "  const U = new Float64Array(M * dim);\n" +
            "  for (let r = 0; r < M; r++) {\n" +
            "    const o = r * dim;\n" +
            "    let n = 0;\n" +
            "    for (let d = 0; d < dim; d++) n += data[o + d] * data[o + d];\n" +
            "    n = Math.sqrt(n);\n" +
            "    if (!(n > 0)) throw new Error(`向量范数为 0：${texts[r]}`);\n" +
            "    for (let d = 0; d < dim; d++) U[o + d] = data[o + d] / n;\n" +
            "  }\n" +
            "  const items = [];\n" +
            "  extracted.ids.forEach((rec) => rec.texts.forEach((t) => {\n" +
            "    const row = rowOf.get(t.text);\n" +
            "    if (row === undefined) throw new Error(`文本缺少向量：${t.text}`);\n" +
            "    items.push({ idx: items.length, id: rec.id, name: rec.name || '', text: t.text, kind: t.kind, kinds: t.kinds, fields: t.fields, row });\n" +
            "  }));\n" +
            "  const names = new Map(extracted.ids.map((rec) => [rec.id, rec.name || '']));\n" +
            "  return { dim, M, U, items, records: extracted.ids, names };\n" +
            "}\n";

    /** cosineToRows 全文——夹取写在循环体内（红线 #4），返回值就是入参 {@code out} */
    public static final String COSINE_TO_ROWS_SOURCE =
            "function cosineToRows(ds, q, qOff, out) {\n" +
            "  const { U, dim, M } = ds;\n" +
            "  for (let x = 0; x < M; x++) {\n" +
            "    const o = x * dim;\n" +
            "    let s = 0;\n" +
            "    for (let d = 0; d < dim; d++) s += q[qOff + d] * U[o + d];\n" +
            "    out[x] = s > 1 ? 1 : (s < -1 ? -1 : s);\n" +
            "  }\n" +
            "  return out;\n" +
            "}\n";

    /** cosineOfRows 全文（Node 侧<b>模块私有</b>，靠生成器的「追加导出副本」拍到） */
    public static final String COSINE_OF_ROWS_SOURCE =
            "function cosineOfRows(ds, r1, r2) {\n" +
            "  const { U, dim } = ds;\n" +
            "  const a = r1 * dim, b = r2 * dim;\n" +
            "  let s = 0;\n" +
            "  for (let d = 0; d < dim; d++) s += U[a + d] * U[b + d];\n" +
            "  return s > 1 ? 1 : (s < -1 ? -1 : s);\n" +
            "}\n";

    /** normalizeVector 全文——文案<b>不带</b>出问题的文本，与 buildDataset 那条不同 */
    public static final String NORMALIZE_VECTOR_SOURCE =
            "function normalizeVector(vec) {\n" +
            "  let n = 0;\n" +
            "  for (let d = 0; d < vec.length; d++) n += vec[d] * vec[d];\n" +
            "  n = Math.sqrt(n);\n" +
            "  if (!(n > 0)) throw new Error('向量范数为 0');\n" +
            "  const out = new Float64Array(vec.length);\n" +
            "  for (let d = 0; d < vec.length; d++) out[d] = vec[d] / n;\n" +
            "  return out;\n" +
            "}\n";

    /** quantile 全文——numpy 默认的线性插值口径（红线 #5），{@code pos} 的浮点误差不许抹平 */
    public static final String QUANTILE_SOURCE =
            "function quantile(sorted, q) {\n" +
            "  const n = sorted.length;\n" +
            "  if (!n) return null;\n" +
            "  const pos = (n - 1) * q;\n" +
            "  const lo = Math.floor(pos);\n" +
            "  const hi = Math.ceil(pos);\n" +
            "  return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);\n" +
            "}\n";

    /** describeSorted 全文——空集是 {@code count: 0} 加七个 {@code null}，且没有 {@code approximate} 键 */
    public static final String DESCRIBE_SORTED_SOURCE =
            "function describeSorted(sorted) {\n" +
            "  const n = sorted.length;\n" +
            "  if (!n) return { count: 0, min: null, p5: null, p10: null, median: null, p95: null, max: null, mean: null };\n" +
            "  let sum = 0;\n" +
            "  for (let i = 0; i < n; i++) sum += sorted[i];\n" +
            "  return {\n" +
            "    count: n, min: sorted[0], p5: quantile(sorted, 0.05), p10: quantile(sorted, 0.10), median: quantile(sorted, 0.5),\n" +
            "    p95: quantile(sorted, 0.95), max: sorted[n - 1], mean: sum / n,\n" +
            "  };\n" +
            "}\n";

    /** describeValues 全文——先 {@code Float64Array.from(...).sort()} 躲开字典序（红线 #6） */
    public static final String DESCRIBE_VALUES_SOURCE =
            "function describeValues(values) {\n" +
            "  return describeSorted(Float64Array.from(values).sort());\n" +
            "}\n";

    /** makeFineHistogram 全文（Node 侧<b>模块私有</b>）——越界箱号被 TypedArray 静默丢弃，{@code at(q)} 回落 {@code return max}（红线 #8 的近似分支） */
    public static final String FINE_HISTOGRAM_SOURCE =
            "function makeFineHistogram() {\n" +
            "  const bins = new Float64Array(20001);\n" +
            "  let count = 0, sum = 0, min = Infinity, max = -Infinity;\n" +
            "  return {\n" +
            "    add(v) { bins[Math.round((v + 1) * 10000)]++; count++; sum += v; if (v < min) min = v; if (v > max) max = v; },\n" +
            "    describe() {\n" +
            "      if (!count) return describeSorted([]);\n" +
            "      const at = (q) => {\n" +
            "        const target = (count - 1) * q;\n" +
            "        let acc = 0;\n" +
            "        for (let b = 0; b < bins.length; b++) { acc += bins[b]; if (acc > target) return b / 10000 - 1; }\n" +
            "        return max;\n" +
            "      };\n" +
            "      return { count, min, p5: at(0.05), p10: at(0.10), median: at(0.5), p95: at(0.95), max, mean: sum / count, approximate: true };\n" +
            "    },\n" +
            "  };\n" +
            "}\n";

    /** histogramIndex 全文（Node 侧<b>模块私有</b>）——JS 的 {@code Math.min} / {@code Math.max} 对 NaN 不夹取（红线 #9） */
    public static final String HISTOGRAM_INDEX_SOURCE =
            "function histogramIndex(v) {\n" +
            "  const b = Math.floor((v + 1) / HIST_BIN);\n" +
            "  return Math.min(Math.max(b, 0), Math.round(2 / HIST_BIN) - 1);\n" +
            "}\n";

    /** round4 全文——{@code Math.round(v * 10000) / 10000}，{@code null} / {@code undefined} 原样返回 {@code null}（红线 #7） */
    public static final String ROUND4_SOURCE =
            "function round4(v) { return v === null || v === undefined ? null : Math.round(v * 10000) / 10000; }\n";

    // ── G0 段（checks.js 的等价 ID / 运行参数 / 排序判定，批次 V3b-1）的机械抽取串 ──

    /** 汇总方式的三个值与<b>顺序</b>：{@code normalizeRunParams} 用 {@code includes} 校验、
     * {@code compareFor} 用 {@code === 'vote'} 分支、前端下拉框按这个序渲染 */
    public static final String AGGREGATES_SOURCE =
            "const AGGREGATES = ['max', 'topkMean', 'vote'];";

    /** 四个判定状态的<b>中文文案</b>：前端直接渲染（红线：状态机字面量），键序即插入序 */
    public static final String STATUS_LABELS_SOURCE =
            "const STATUS_LABELS = { correct: '正确', wrong: '误判', indistinguishable: '无法区分', not_evaluable: '无法评测' };";

    /** nearestCombos 全文——{@code kinds.length > 1} 才追加「各类型→仅同类型」那一段，且<b>不去重</b> */
    public static final String NEAREST_COMBOS_SOURCE =
            "function nearestCombos(kinds) {\n" +
            "  const combos = [{ key: 'all>all', label: '全部 → 全部', query: null, candidates: null }];\n" +
            "  kinds.forEach((k) => combos.push({ key: `${k}>all`, label: `${k} → 全部`, query: k, candidates: null }));\n" +
            "  if (kinds.length > 1) kinds.forEach((k) => combos.push({ key: `${k}>${k}`, label: `${k} → 仅${k}`, query: k, candidates: k }));\n" +
            "  return combos;\n" +
            "}\n";

    /** rankIds 全文——⚠ {@code max} / {@code maxJ} 只在 {@code if (!e)} 建条目那一刻写下，之后再也不更新；
     * 排序兜底是 {@code a.id < b.id} 的 <b>UTF-16 码元序</b>（不是 localeCompare） */
    public static final String RANK_IDS_SOURCE =
            "function rankIds(sorted, items, aggregate, aggregateK) {\n" +
            "  const per = new Map();\n" +
            "  sorted.forEach(({ j, s }, pos) => {\n" +
            "    const id = items[j].id;\n" +
            "    let e = per.get(id);\n" +
            "    if (!e) { e = { id, max: s, maxJ: j, sum: 0, n: 0, votes: 0 }; per.set(id, e); }\n" +
            "    if (e.n < aggregateK) { e.sum += s; e.n++; }\n" +
            "    if (pos < aggregateK) e.votes++;\n" +
            "  });\n" +
            "  const list = [...per.values()].map((e) => ({\n" +
            "    id: e.id,\n" +
            "    score: aggregate === 'max' ? e.max : aggregate === 'topkMean' ? e.sum / e.n : e.votes / aggregateK,\n" +
            "    max: e.max,\n" +
            "    maxJ: e.maxJ,\n" +
            "  }));\n" +
            "  const cmp = compareFor(aggregate);\n" +
            "  list.sort((a, b) => cmp(b, a) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));\n" +
            "  return list;\n" +
            "}\n";

    /** compareFor 全文（Node 侧<b>模块私有</b>）——⚠ vote 模式的 {@code ||} 对 0、-0、NaN <b>都</b>短路 */
    public static final String COMPARE_FOR_SOURCE =
            "function compareFor(aggregate) {\n" +
            "  if (aggregate === 'vote') return (a, b) => (a.score - b.score) || (a.max - b.max);\n" +
            "  return (a, b) => a.score - b.score;\n" +
            "}\n";

    /** judge 全文——四种状态给的键一样多但值不同；{@code c > 0} / {@code c === 0} 三分支里
     * {@code -0 === 0} 为真（判「无法区分」）而 NaN 两个都假（落到「误判」） */
    public static final String JUDGE_SOURCE =
            "function judge(ranked, group, aggregate) {\n" +
            "  const cmp = compareFor(aggregate);\n" +
            "  const correct = ranked.find((e) => group.has(e.id)) || null;\n" +
            "  const bestOther = ranked.find((e) => !group.has(e.id)) || null;\n" +
            "  if (!correct) return { status: 'not_evaluable', rank: null, correct: null, bestOther, margin: null };\n" +
            "  let rank = 1;\n" +
            "  ranked.forEach((e) => { if (!group.has(e.id) && cmp(e, correct) > 0) rank++; });\n" +
            "  if (!bestOther) return { status: 'correct', rank, correct, bestOther: null, margin: null };\n" +
            "  const c = cmp(correct, bestOther);\n" +
            "  return {\n" +
            "    status: c > 0 ? 'correct' : c === 0 ? 'indistinguishable' : 'wrong',\n" +
            "    rank,\n" +
            "    correct,\n" +
            "    bestOther,\n" +
            "    margin: correct.score - bestOther.score,\n" +
            "  };\n" +
            "}\n";

    /** topList 全文——⚠ {@code slice(0, k)} 在 {@code k} 为负时是「去掉末尾 |k| 条」，越界不补也不抛 */
    public static final String TOPLIST_SOURCE =
            "function topList(ranked, k, items, names) {\n" +
            "  return ranked.slice(0, k).map((e) => ({ id: e.id, name: names.get(e.id) || '', score: round4(e.score), text: items[e.maxJ].text }));\n" +
            "}\n";

    /** equivalenceIndex 全文——同组成员<b>共享同一个 Set 对象</b>，成员序与 Map 键序是两个不同的序 */
    public static final String EQUIVALENCE_INDEX_SOURCE =
            "function equivalenceIndex(groups) {\n" +
            "  const map = new Map();\n" +
            "  (groups || []).forEach((g) => {\n" +
            "    const set = new Set(g);\n" +
            "    g.forEach((id) => {\n" +
            "      const prev = map.get(id);\n" +
            "      if (prev) prev.forEach((x) => set.add(x));\n" +
            "    });\n" +
            "    set.forEach((id) => map.set(id, set));\n" +
            "  });\n" +
            "  return map;\n" +
            "}\n";

    /** groupOf 全文——未命中给 {@code new Set([id])}；{@code eqIndex} 为 null 时 Node 抛 TypeError */
    public static final String GROUP_OF_SOURCE =
            "function groupOf(eqIndex, id) {\n" +
            "  return eqIndex.get(id) || new Set([id]);\n" +
            "}\n";

    /** parseEquivalenceText 全文——行分隔 {@code /\r?\n/}（单独 {@code \r} 不算换行）、
     * 组内分隔 {@code [；;，,、\s]+}（JS 宽空白集）、未知 ID 汇总成<b>一条</b>告警追加在最后 */
    public static final String PARSE_EQUIVALENCE_TEXT_SOURCE =
            "function parseEquivalenceText(text, knownIds) {\n" +
            "  const groups = [];\n" +
            "  const warnings = [];\n" +
            "  const unknown = new Set();\n" +
            "  String(text || '').split(/\\r?\\n/).forEach((line, n) => {\n" +
            "    const ids = [...new Set(line.split(/[；;，,、\\s]+/).map((s) => s.trim()).filter(Boolean))];\n" +
            "    if (!ids.length) return;\n" +
            "    if (ids.length < 2) { warnings.push(`第 ${n + 1} 行只有 1 个 ID，已忽略`); return; }\n" +
            "    if (knownIds) ids.filter((id) => !knownIds.has(id)).forEach((id) => unknown.add(id));\n" +
            "    groups.push(ids);\n" +
            "  });\n" +
            "  if (unknown.size) warnings.push(`${unknown.size} 个 ID 不在任务中：` + [...unknown].slice(0, 20).join('、') + (unknown.size > 20 ? ' …' : ''));\n" +
            "  return { groups, warnings };\n" +
            "}\n";

    /** suggestEquivalenceByName 全文——{@code String(r.name || '').trim()}，{@code sameName} 数的是<b>组</b>不是 ID */
    public static final String SUGGEST_EQUIVALENCE_BY_NAME_SOURCE =
            "function suggestEquivalenceByName(records, excludedIds) {\n" +
            "  const excluded = new Set(excludedIds || []);\n" +
            "  const byName = new Map();\n" +
            "  records.forEach((r) => {\n" +
            "    const name = String(r.name || '').trim();\n" +
            "    if (!name) return;\n" +
            "    if (!byName.has(name)) byName.set(name, []);\n" +
            "    byName.get(name).push(r.id);\n" +
            "  });\n" +
            "  const groups = [];\n" +
            "  let sameName = 0, skipped = 0, droppedIds = 0;\n" +
            "  byName.forEach((ids, name) => {\n" +
            "    if (ids.length < 2) return;\n" +
            "    sameName++;\n" +
            "    const kept = ids.filter((id) => !excluded.has(id));\n" +
            "    droppedIds += ids.length - kept.length;\n" +
            "    if (kept.length < 2) skipped++;\n" +
            "    else groups.push({ name, ids: kept });\n" +
            "  });\n" +
            "  return { groups, sameName, skipped, droppedIds };\n" +
            "}\n";

    /** normalizeRunParams 全文——15 个键的<b>顺序</b>、{@code intIn} 与 {@code numIn} 对空值的相反处理、
     * {@code pick} 的「配置序」过滤、四条错误文案与它们的先后（{@code type === 'evaluate'} 在第二条之后就早退） */
    public static final String NORMALIZE_RUN_PARAMS_SOURCE =
            "function normalizeRunParams(raw, config, type = 'check') {\n" +
            "  const p = raw && typeof raw === 'object' ? raw : {};\n" +
            "  const columns = config.fields.map((f) => f.column);\n" +
            "  const intIn = (v, lo, hi, dflt) => {\n" +
            "    const n = Number(v);\n" +
            "    return Number.isInteger(n) && n >= lo && n <= hi ? n : dflt;\n" +
            "  };\n" +
            "  const numIn = (v, lo, hi, dflt) => {\n" +
            "    const n = v === null || v === '' || typeof v === 'boolean' ? NaN : Number(v);\n" +
            "    return Number.isFinite(n) && n >= lo && n <= hi ? n : dflt;\n" +
            "  };\n" +
            "  const pick = (v, dflt) => {\n" +
            "    if (!Array.isArray(v)) return dflt;\n" +
            "    return columns.filter((c) => v.includes(c));\n" +
            "  };\n" +
            "  const splittable = splittableColumns(config);\n" +
            "  const params = {\n" +
            "    aggregate: AGGREGATES.includes(p.aggregate) ? p.aggregate : 'max',\n" +
            "    aggregateK: intIn(p.aggregateK, 1, 50, 3),\n" +
            "    topK: intIn(p.topK, 1, 50, 5),\n" +
            "    libraryFields: pick(p.libraryFields, config.fields.filter((f) => f.inLibrary).map((f) => f.column)),\n" +
            "    // 缺省取「作查询」且配置了分隔符的字段（旧配置可能有不带分隔符的作查询字段）\n" +
            "    queryFields: pick(p.queryFields, config.fields.filter((f) => f.asQuery && splittable.includes(f.column)).map((f) => f.column)),\n" +
            "    useEquivalence: !!p.useEquivalence,\n" +
            "    // 排除非意图节点：只有配置了意图标记列时才有意义，缺省开启\n" +
            "    excludeNonIntent: !!config.intentColumn && p.excludeNonIntent !== false,\n" +
            "    minQueries: p.minQueries === null || p.minQueries === undefined || p.minQueries === '' ? null : intIn(p.minQueries, 1, 1000, null),\n" +
            "    minTextLength: intIn(p.minTextLength, 0, 1000, 8),\n" +
            "    thinFields: pick(p.thinFields, config.fields.filter((f) => !f.asQuery).map((f) => f.column)),\n" +
            "    pairWrongRatePct: numIn(p.pairWrongRatePct, 1, 100, 50), // 一方误判比例达到此百分比 → 必须处理\n" +
            "    pairLowMarginPct: numIn(p.pairLowMarginPct, 0, 50, 5), // 领先幅度落在全部判对查询的最低此百分比 → 酌情处理；0 不划分\n" +
            "    idLowAccuracyPct: numIn(p.idLowAccuracyPct, 1, 100, 50), // 留一法按 ID：准确率不为 0 但低于此百分比 → 准确率偏低\n" +
            "    outlierStrongGap: numIn(p.outlierStrongGap, 0, 2, 0.1), // 离群文本差值达到此值 → 明显\n" +
            "    outlierMediumGap: numIn(p.outlierMediumGap, 0, 2, 0.05), // 达到此值 → 较明显，其余为轻微\n" +
            "  };\n" +
            "  const errors = [];\n" +
            "  if (!params.libraryFields.length) errors.push('候选库至少勾选 1 个字段');\n" +
            "  if (type === 'evaluate') return { params, errors };\n" +
            "  if (params.outlierMediumGap > params.outlierStrongGap) errors.push('离群文本分级：「较明显」的差值不能大于「明显」的差值');\n" +
            "  const unsplittable = params.queryFields.filter((c) => !splittable.includes(c));\n" +
            "  if (!splittable.length) errors.push('没有配置分隔符的字段，无法做列内留一法：请「复制为新任务」并为作查询的字段配置分隔符');\n" +
            "  else if (unsplittable.length) errors.push(`查询字段须配置分隔符（留一法在列内比较，一格要能拆出多条文本）：${unsplittable.join('、')}`);\n" +
            "  else if (!params.queryFields.length) errors.push('查询至少勾选 1 个字段');\n" +
            "  return { params, errors };\n" +
            "}\n";

    /** splittableColumns 全文——判据是 {@code f.separators && f.separators.length}，顺序恒为字段序 */
    public static final String SPLITTABLE_COLUMNS_SOURCE =
            "function splittableColumns(config) {\n" +
            "  return config.fields.filter((f) => f.separators && f.separators.length).map((f) => f.column);\n" +
            "}\n";

    /**
     * {@code PLACEHOLDER_RE} 那一行原文（含行尾注释）。
     *
     * <p>⚠ 比的是<b>整行</b>而不是正则文本：字符类里的四个字符（{@code X} / {@code x} /
     * 全角 {@code Ｘ} U+FF38 / 全角 {@code ｘ} U+FF58）少一个，Java 侧
     * {@link VectorQaTextChecks#PLACEHOLDER_PATTERN} 就与 Node 分叉，而 57 例语料里
     * 只有 {@code placeholderFourCharacterFormsAllMatch} 那一例照得到全角两个 ⇒
     * 机械抽取串是这条口径的<b>主</b>防线，语料只是副防线。
     */
    public static final String PLACEHOLDER_RE_SOURCE =
            "const PLACEHOLDER_RE = /[XxＸｘ]{2,}/; // v0.2 Q4：XX / XXX 等占位符\n";
    /** {@code textChecks} 全文——I 段 57 例的行为本体，改了实现这里就红。 */
    public static final String TEXT_CHECKS_SOURCE =
            "function textChecks(ds, config, params) {\n" +
            "  const records = ds.records;\n" +
            "  const fieldMissing = [];\n" +
            "  const missingSummary = {};\n" +
            "  config.fields.forEach((f) => {\n" +
            "    let missing = 0, missingWithContent = 0;\n" +
            "    records.forEach((rec) => {\n" +
            "      if ((rec.fieldCounts || {})[f.column]) return;\n" +
            "      missing++;\n" +
            "      const otherTexts = rec.texts.length;\n" +
            "      if (otherTexts) missingWithContent++;\n" +
            "      fieldMissing.push({ column: f.column, kind: f.kind, id: rec.id, name: rec.name || '', otherTexts });\n" +
            "    });\n" +
            "    missingSummary[f.column] = { missing, missingWithContent };\n" +
            "  });\n" +
            "\n" +
            "  const thinSet = new Set(params.thinFields);\n" +
            "  const kindOf = new Map(config.fields.map((f) => [f.column, f.kind]));\n" +
            "  const thin = [];\n" +
            "  records.forEach((rec) => {\n" +
            "    (rec.placeholders || []).forEach((p) => {\n" +
            "      thin.push({ id: rec.id, name: rec.name || '', column: p.column, kind: kindOf.get(p.column) || '', text: p.value, reason: 'placeholder', reasonLabel: '占位词（未向量化）' });\n" +
            "    });\n" +
            "    rec.texts.forEach((t) => {\n" +
            "      const col = t.fields.find((c) => thinSet.has(c));\n" +
            "      if (!col) return;\n" +
            "      if (rec.name && t.text === rec.name) {\n" +
            "        thin.push({ id: rec.id, name: rec.name, column: col, kind: t.kind, text: t.text, reason: 'same_as_name', reasonLabel: '与功能名称相同' });\n" +
            "      } else if (t.text.length < params.minTextLength) {\n" +
            "        thin.push({ id: rec.id, name: rec.name || '', column: col, kind: t.kind, text: t.text, reason: 'short', reasonLabel: `少于 ${params.minTextLength} 字` });\n" +
            "      }\n" +
            "    });\n" +
            "  });\n" +
            "\n" +
            "  const placeholder = [];\n" +
            "  records.forEach((rec) => rec.texts.forEach((t) => {\n" +
            "    if (PLACEHOLDER_RE.test(t.text)) placeholder.push({ id: rec.id, name: rec.name || '', kind: t.kind, text: t.text });\n" +
            "  }));\n" +
            "\n" +
            "  const histogram = (counter) => {\n" +
            "    const h = {};\n" +
            "    records.forEach((rec) => { const n = counter(rec); h[n] = (h[n] || 0) + 1; });\n" +
            "    return h;\n" +
            "  };\n" +
            "  const kinds = [];\n" +
            "  config.fields.forEach((f) => { if (!kinds.includes(f.kind)) kinds.push(f.kind); });\n" +
            "  const byKind = {};\n" +
            "  kinds.forEach((k) => { byKind[k] = histogram((rec) => rec.texts.filter((t) => t.kinds.includes(k)).length); });\n" +
            "\n" +
            "  return {\n" +
            "    summary: {\n" +
            "      fieldMissing: missingSummary,\n" +
            "      thin: {\n" +
            "        count: thin.length,\n" +
            "        placeholder: thin.filter((r) => r.reason === 'placeholder').length,\n" +
            "        sameAsName: thin.filter((r) => r.reason === 'same_as_name').length,\n" +
            "        short: thin.filter((r) => r.reason === 'short').length,\n" +
            "        fields: params.thinFields,\n" +
            "        minTextLength: params.minTextLength,\n" +
            "      },\n" +
            "      placeholderXX: {\n" +
            "        rows: placeholder.length,\n" +
            "        texts: new Set(placeholder.map((r) => r.text)).size,\n" +
            "        ids: new Set(placeholder.map((r) => r.id)).size,\n" +
            "      },\n" +
            "      textCountHistogram: histogram((rec) => rec.texts.length),\n" +
            "      textCountByKind: byKind,\n" +
            "    },\n" +
            "    fieldMissing,\n" +
            "    thin,\n" +
            "    placeholder,\n" +
            "  };\n" +
            "}\n";

    /** {@code TIERS} 那一行——顺序就是 {@code _sort[0]}（{@code TIERS.indexOf(tier)}）。 */
    public static final String TIERS_SOURCE =
            "const TIERS = ['must', 'suggest', 'optional'];\n";

    /** {@code TIER_LABELS} 那一行——三个中文文案由前端渲染。 */
    public static final String TIER_LABELS_SOURCE =
            "const TIER_LABELS = { must: '必须处理', suggest: '建议处理', optional: '酌情处理' };\n";

    /** {@code DIAGNOSES} 全对象——⚠ 键序即优先级，且 {@code label} / {@code action} 都是文案契约。 */
    public static final String DIAGNOSES_SOURCE =
            "const DIAGNOSES = { // 按优先级排列，每对只取第一个命中的\n" +
            "  identical: { label: '完全相同文本', action: '只保留在一个 ID 下或改写' },\n" +
            "  indistinguishable: { label: '无法区分', action: '两边得分相同：检查是否为几乎相同的说法，只保留在一个 ID 下或改写' },\n" +
            "  mutual: { label: '双向混淆', action: '核对两个 ID 是否同义，同义则合并' },\n" +
            "  oneWay: { label: '单向混淆', action: '查看被误判的文本：可能挂错 ID，或对方文本过宽' },\n" +
            "  lowMargin: { label: '区分度偏低', action: '补充有区分度的说法' },\n" +
            "};\n";

    /** {@code EVIDENCE_TYPES} 那一行——证据的展示顺序（排序第一关键字）。 */
    public static final String EVIDENCE_TYPES_SOURCE =
            "const EVIDENCE_TYPES = ['identical', 'indistinguishable', 'wrong', 'lowMargin']; // 证据的展示顺序\n";

    /** {@code EVIDENCE_LABELS} 那一行——四个证据类型文案。 */
    public static final String EVIDENCE_LABELS_SOURCE =
            "const EVIDENCE_LABELS = { identical: '完全相同', indistinguishable: '无法区分', wrong: '误判', lowMargin: '领先幅度偏低' };\n";

    /** {@code MAX_EVIDENCE} 那一行——{@code evidence} 的截断长度。 */
    public static final String MAX_EVIDENCE_SOURCE =
            "const MAX_EVIDENCE = 10;\n";

    /** {@code SHARED_TEXT_MIN_IDS} 那一行——共用文本单独列出的门槛（{@code >=}）。 */
    public static final String SHARED_TEXT_MIN_IDS_SOURCE =
            "const SHARED_TEXT_MIN_IDS = 3; // 被这么多个 ID 共用的文本单独列出，不展开成 ID 对\n";

    /** {@code ID_TIERS} 那一行——顺序就是 {@code idHealth().tiers} 的键序。 */
    public static final String ID_TIERS_SOURCE =
            "const ID_TIERS = ['zero', 'low', 'partial', 'full', 'none'];\n";

    /** {@code MAX_CONFUSED_WITH} 那一行——「主要被认成」的截断长度。 */
    public static final String MAX_CONFUSED_WITH_SOURCE =
            "const MAX_CONFUSED_WITH = 3;\n";

    /** {@code buildPairs} 全文——H 段 40 例的行为本体，改了实现这里就红。 */
    public static final String BUILD_PAIRS_SOURCE =
            "function buildPairs(looRows, items, participating, eqIndex, names, params) {\n" +
            "  // 跨 ID 相同文本：text → Map(id → 该 ID 下这条文本所在的类型)\n" +
            "  const textIds = new Map();\n" +
            "  items.forEach((it, j) => {\n" +
            "    if (!participating[j]) return;\n" +
            "    if (!textIds.has(it.text)) textIds.set(it.text, new Map());\n" +
            "    textIds.get(it.text).set(it.id, it.kinds);\n" +
            "  });\n" +
            "  const sharedRows = [];\n" +
            "  const sharedTexts = new Set();\n" +
            "  const identical = [];\n" +
            "  textIds.forEach((kindsById, text) => {\n" +
            "    const ids = [...kindsById.keys()];\n" +
            "    if (ids.length < 2 || ids.every((id) => groupOf(eqIndex, ids[0]).has(id))) return;\n" +
            "    if (ids.length >= SHARED_TEXT_MIN_IDS) {\n" +
            "      sharedTexts.add(text);\n" +
            "      const kinds = [];\n" +
            "      kindsById.forEach((ks) => ks.forEach((k) => { if (!kinds.includes(k)) kinds.push(k); }));\n" +
            "      sharedRows.push({ text, idCount: ids.length, ids, names: ids.map((id) => names.get(id) || ''), kinds });\n" +
            "    } else {\n" +
            "      identical.push({ text, ids, kinds: ids.map((id) => kindsById.get(id)) });\n" +
            "    }\n" +
            "  });\n" +
            "  sharedRows.sort((a, b) => b.idCount - a.idCount || (a.text < b.text ? -1 : a.text > b.text ? 1 : 0));\n" +
            "\n" +
            "  // 领先幅度阈值：全部判对查询（有其他 ID 候选）的领先幅度的低分位\n" +
            "  const correctMargins = Float64Array.from(looRows.filter((r) => r.status === 'correct' && r.margin !== null).map((r) => r.margin)).sort();\n" +
            "  const lowMarginMax = params.pairLowMarginPct > 0 ? quantile(correctMargins, params.pairLowMarginPct / 100) : null;\n" +
            "  const evaluatedOf = new Map();\n" +
            "  looRows.forEach((r) => { if (r.status !== 'not_evaluable') evaluatedOf.set(r.id, (evaluatedOf.get(r.id) || 0) + 1); });\n" +
            "\n" +
            "  const pairMap = new Map();\n" +
            "  const pairOf = (x, y) => {\n" +
            "    const ids = x < y ? [x, y] : [y, x];\n" +
            "    const key = JSON.stringify(ids);\n" +
            "    if (!pairMap.has(key)) {\n" +
            "      pairMap.set(key, { ids, dir: ids.map(() => ({ wrong: 0, indistinguishable: 0, lowMargin: 0 })), identical: [], evidence: [] });\n" +
            "    }\n" +
            "    return pairMap.get(key);\n" +
            "  };\n" +
            "  identical.forEach((e) => pairOf(e.ids[0], e.ids[1]).identical.push(e));\n" +
            "  looRows.forEach((r) => {\n" +
            "    if (!r.bestOtherId || sharedTexts.has(r.text)) return;\n" +
            "    let type = null;\n" +
            "    if (r.status === 'wrong' || r.status === 'indistinguishable') type = r.status;\n" +
            "    else if (r.status === 'correct' && lowMarginMax !== null && r.margin !== null && r.margin <= lowMarginMax) type = 'lowMargin';\n" +
            "    if (!type) return;\n" +
            "    const p = pairOf(r.id, r.bestOtherId);\n" +
            "    p.dir[p.ids[0] === r.id ? 0 : 1][type]++;\n" +
            "    if (r.text === r.bestOtherText) return; // 与对方的相同文本已作为「完全相同」列出\n" +
            "    p.evidence.push({\n" +
            "      type, column: r.column, from: r.id, text: r.text, kinds: r.kinds, ownText: r.correctText, ownScore: r.correctScore,\n" +
            "      otherText: r.bestOtherText, otherKinds: r.bestOtherKinds, otherScore: r.bestOtherScore, margin: r.margin,\n" +
            "    });\n" +
            "  });\n" +
            "\n" +
            "  const wrongRate = params.pairWrongRatePct / 100;\n" +
            "  const rows = [];\n" +
            "  pairMap.forEach((p) => {\n" +
            "    const d = p.ids.map((id, k) => {\n" +
            "      const x = p.dir[k];\n" +
            "      const evaluated = evaluatedOf.get(id) || 0;\n" +
            "      const problems = x.wrong + x.indistinguishable;\n" +
            "      return { ...x, evaluated, problems, rate: evaluated ? problems / evaluated : 0, lowRate: evaluated ? x.lowMargin / evaluated : 0 };\n" +
            "    });\n" +
            "    // A 为问题更重的一方：问题比例、问题条数、领先幅度偏低的比例、条数依次比较\n" +
            "    const heavier = (x, y) => (y.rate - x.rate) || (y.problems - x.problems) || (y.lowRate - x.lowRate) || (y.lowMargin - x.lowMargin);\n" +
            "    const [ia, ib] = heavier(d[0], d[1]) > 0 ? [1, 0] : [0, 1];\n" +
            "    const aId = p.ids[ia], bId = p.ids[ib];\n" +
            "    const da = d[ia], db = d[ib];\n" +
            "\n" +
            "    const indistinguishable = da.indistinguishable + db.indistinguishable;\n" +
            "    const mutual = da.wrong > 0 && db.wrong > 0;\n" +
            "    const wrong = da.wrong + db.wrong;\n" +
            "    const diagnosis = p.identical.length ? 'identical' : indistinguishable ? 'indistinguishable' : mutual ? 'mutual' : wrong ? 'oneWay' : 'lowMargin';\n" +
            "    let tier = 'optional';\n" +
            "    if (p.identical.length || indistinguishable || mutual || [da, db].some((x) => x.problems && x.rate >= wrongRate)) tier = 'must';\n" +
            "    else if (wrong) tier = 'suggest';\n" +
            "\n" +
            "    // 证据统一成「A / B」视角；完全相同的文本一律从 A 侧列出，不属于某个查询列（column 为 null）\n" +
            "    const evidence = [\n" +
            "      ...p.identical.map((e) => {\n" +
            "        const ka = e.kinds[e.ids.indexOf(aId)], kb = e.kinds[e.ids.indexOf(bId)];\n" +
            "        return { type: 'identical', column: null, from: 'A', text: e.text, kinds: ka, ownText: null, ownScore: null, otherText: e.text, otherKinds: kb, otherScore: 1, margin: null };\n" +
            "      }),\n" +
            "      ...p.evidence.map((e) => ({ ...e, from: e.from === aId ? 'A' : 'B' })),\n" +
            "    ].map((e) => ({ ...e, typeLabel: EVIDENCE_LABELS[e.type] }));\n" +
            "    evidence.sort((x, y) => EVIDENCE_TYPES.indexOf(x.type) - EVIDENCE_TYPES.indexOf(y.type)\n" +
            "      || ((x.margin === null ? -Infinity : x.margin) - (y.margin === null ? -Infinity : y.margin))\n" +
            "      || (x.text < y.text ? -1 : x.text > y.text ? 1 : 0));\n" +
            "\n" +
            "    // 冲突列：有问题的证据（相同 / 无法区分 / 误判）中 A 侧类型 ↔ B 侧类型的组合，没有时看领先幅度偏低的\n" +
            "    const problemEvidence = evidence.filter((e) => e.type !== 'lowMargin');\n" +
            "    const conflictMap = new Map();\n" +
            "    (problemEvidence.length ? problemEvidence : evidence).forEach((e) => {\n" +
            "      const [ka, kb] = e.from === 'A' ? [e.kinds, e.otherKinds] : [e.otherKinds, e.kinds];\n" +
            "      const key = JSON.stringify([ka.join('/'), kb.join('/')]);\n" +
            "      const c = conflictMap.get(key) || { a: ka.join('/'), b: kb.join('/'), count: 0 };\n" +
            "      c.count++;\n" +
            "      conflictMap.set(key, c);\n" +
            "    });\n" +
            "\n" +
            "    rows.push({\n" +
            "      tier, tierLabel: TIER_LABELS[tier],\n" +
            "      diagnosis, diagnosisLabel: DIAGNOSES[diagnosis].label, action: DIAGNOSES[diagnosis].action,\n" +
            "      aId, aName: names.get(aId) || '', aPairs: 0, bId, bName: names.get(bId) || '', bPairs: 0,\n" +
            "      ab: { evaluated: da.evaluated, wrong: da.wrong, indistinguishable: da.indistinguishable, lowMargin: da.lowMargin },\n" +
            "      ba: { evaluated: db.evaluated, wrong: db.wrong, indistinguishable: db.indistinguishable, lowMargin: db.lowMargin },\n" +
            "      identical: p.identical.length,\n" +
            "      maxRate: round4(da.rate),\n" +
            "      conflict: [...conflictMap.values()].sort((x, y) => y.count - x.count),\n" +
            "      evidenceTotal: evidence.length,\n" +
            "      evidence: evidence.slice(0, MAX_EVIDENCE),\n" +
            "      _sort: [TIERS.indexOf(tier), -da.rate, -(p.identical.length + da.problems + db.problems), -da.lowRate, -(da.lowMargin + db.lowMargin)],\n" +
            "    });\n" +
            "  });\n" +
            "  rows.sort((x, y) => {\n" +
            "    for (let k = 0; k < x._sort.length; k++) if (x._sort[k] !== y._sort[k]) return x._sort[k] - y._sort[k];\n" +
            "    return x.aId < y.aId ? -1 : x.aId > y.aId ? 1 : x.bId < y.bId ? -1 : x.bId > y.bId ? 1 : 0;\n" +
            "  });\n" +
            "  const pairCount = new Map();\n" +
            "  rows.forEach((r) => [r.aId, r.bId].forEach((id) => pairCount.set(id, (pairCount.get(id) || 0) + 1)));\n" +
            "  rows.forEach((r) => { delete r._sort; r.aPairs = pairCount.get(r.aId); r.bPairs = pairCount.get(r.bId); });\n" +
            "\n" +
            "  const sharedIds = new Set();\n" +
            "  sharedRows.forEach((r) => r.ids.forEach((id) => sharedIds.add(id)));\n" +
            "  const involved = new Set([...pairCount.keys(), ...sharedIds]);\n" +
            "  const count = (tier) => rows.filter((r) => r.tier === tier).length;\n" +
            "  return {\n" +
            "    rows,\n" +
            "    sharedRows,\n" +
            "    summary: {\n" +
            "      total: rows.length, must: count('must'), suggest: count('suggest'), optional: count('optional'),\n" +
            "      involvedIds: involved.size, sharedTexts: sharedRows.length, sharedTextIds: sharedIds.size,\n" +
            "      wrongRatePct: params.pairWrongRatePct, lowMarginPct: params.pairLowMarginPct, lowMarginMax: round4(lowMarginMax),\n" +
            "    },\n" +
            "  };\n" +
            "}\n";

    /** {@code summarizeJudged} 全文——⚠ 三个比率是裸除法、不过 round4。 */
    public static final String SUMMARIZE_JUDGED_SOURCE =
            "function summarizeJudged(rows, topK) {\n" +
            "  const evaluated = rows.filter((r) => r.status !== 'not_evaluable');\n" +
            "  const count = (s) => rows.filter((r) => r.status === s).length;\n" +
            "  const margins = evaluated.filter((r) => r.margin !== null).map((r) => r.margin);\n" +
            "  const topkHits = evaluated.filter((r) => r.rank !== null && r.rank <= topK).length;\n" +
            "  const correct = count('correct');\n" +
            "  return {\n" +
            "    queries: rows.length,\n" +
            "    evaluated: evaluated.length,\n" +
            "    notEvaluable: count('not_evaluable'),\n" +
            "    correct,\n" +
            "    wrong: count('wrong'),\n" +
            "    indistinguishable: count('indistinguishable'),\n" +
            "    accuracy: evaluated.length ? correct / evaluated.length : null,\n" +
            "    indistinguishableRate: evaluated.length ? count('indistinguishable') / evaluated.length : null,\n" +
            "    topK,\n" +
            "    topkRecall: evaluated.length ? topkHits / evaluated.length : null,\n" +
            "    margin: describeValues(margins),\n" +
            "  };\n" +
            "}\n";

    /** {@code byIdAccuracy} 全文——⚠ {@code ...(topK ? {topkHits} : {})} 的条件键在这一行。 */
    public static final String BY_ID_ACCURACY_SOURCE =
            "function byIdAccuracy(rows, names, idsOf, topK) {\n" +
            "  const map = new Map();\n" +
            "  rows.forEach((r) => idsOf(r).forEach((id) => {\n" +
            "    if (!map.has(id)) map.set(id, { id, name: names.get(id) || '', queries: 0, evaluated: 0, correct: 0, wrong: 0, indistinguishable: 0, notEvaluable: 0, topkHits: 0, marginSum: 0, marginN: 0 });\n" +
            "    const e = map.get(id);\n" +
            "    e.queries++;\n" +
            "    if (r.status === 'not_evaluable') { e.notEvaluable++; return; }\n" +
            "    e.evaluated++;\n" +
            "    e[r.status === 'correct' ? 'correct' : r.status === 'wrong' ? 'wrong' : 'indistinguishable']++;\n" +
            "    if (topK && r.rank !== null && r.rank <= topK) e.topkHits++;\n" +
            "    if (r.margin !== null) { e.marginSum += r.margin; e.marginN++; }\n" +
            "  }));\n" +
            "  return [...map.values()].map((e) => ({\n" +
            "    id: e.id, name: e.name, queries: e.queries, evaluated: e.evaluated, correct: e.correct, wrong: e.wrong,\n" +
            "    indistinguishable: e.indistinguishable, notEvaluable: e.notEvaluable,\n" +
            "    accuracy: e.evaluated ? round4(e.correct / e.evaluated) : null,\n" +
            "    ...(topK ? { topkHits: e.topkHits } : {}),\n" +
            "    meanMargin: e.marginN ? round4(e.marginSum / e.marginN) : null,\n" +
            "  })).sort((a, b) => (a.accuracy === null) - (b.accuracy === null) || (a.accuracy - b.accuracy) || (a.id < b.id ? -1 : 1));\n" +
            "}\n";

    /** {@code idTierOf} 全文——四个判据的先后顺序是契约。 */
    public static final String ID_TIER_OF_SOURCE =
            "function idTierOf(r, lowPct) {\n" +
            "  if (!r.evaluated) return 'none';\n" +
            "  if (!r.correct) return 'zero';\n" +
            "  if (r.correct === r.evaluated) return 'full';\n" +
            "  return r.correct / r.evaluated < lowPct / 100 ? 'low' : 'partial';\n" +
            "}\n";

    /** {@code idTierLabel} 全文——{@code low} 那一支是模板串。 */
    public static final String ID_TIER_LABEL_SOURCE =
            "function idTierLabel(tier, lowPct) {\n" +
            "  return { zero: '全错', low: `准确率低于 ${lowPct}%`, partial: '部分错', full: '全对', none: '无法评测' }[tier];\n" +
            "}\n";

    /** {@code idHealth} 全文——⚠ 调 {@code byIdAccuracy} 时少一个实参在这一行。 */
    public static final String ID_HEALTH_SOURCE =
            "function idHealth(rows, names, lowPct) {\n" +
            "  const confused = new Map();\n" +
            "  rows.forEach((r) => {\n" +
            "    if ((r.status !== 'wrong' && r.status !== 'indistinguishable') || r.bestOtherId === null) return;\n" +
            "    if (!confused.has(r.id)) confused.set(r.id, new Map());\n" +
            "    const m = confused.get(r.id);\n" +
            "    m.set(r.bestOtherId, (m.get(r.bestOtherId) || 0) + 1);\n" +
            "  });\n" +
            "  const nullLast = (a, b) => (a === null) - (b === null) || (a === null ? 0 : a - b);\n" +
            "  const out = byIdAccuracy(rows, names, (r) => [r.id]).map((r) => {\n" +
            "    const tier = idTierOf(r, lowPct);\n" +
            "    const confusedWith = [...(confused.get(r.id) || new Map())]\n" +
            "      .sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : 1))\n" +
            "      .slice(0, MAX_CONFUSED_WITH)\n" +
            "      .map(([id, count]) => ({ id, name: names.get(id) || '', count }));\n" +
            "    return { ...r, tier, tierLabel: idTierLabel(tier, lowPct), confusedWith };\n" +
            "  }).sort((a, b) => nullLast(a.accuracy, b.accuracy) || nullLast(a.meanMargin, b.meanMargin) || (a.id < b.id ? -1 : 1));\n" +
            "  const tiers = Object.fromEntries(ID_TIERS.map((t) => [t, out.filter((r) => r.tier === t).length]));\n" +
            "  return { rows: out, tiers: { ...tiers, lowAccuracyPct: lowPct } };\n" +
            "}\n";

    /** {@code wrongByRank} 全文——⚠ {@code Math.max(2, topK)} 在这一行。 */
    public static final String WRONG_BY_RANK_SOURCE =
            "function wrongByRank(rows, topK) {\n" +
            "  const wrong = rows.filter((r) => r.status === 'wrong' && r.rank !== null);\n" +
            "  return {\n" +
            "    second: wrong.filter((r) => r.rank === 2).length,\n" +
            "    withinTopK: wrong.filter((r) => r.rank >= 3 && r.rank <= topK).length,\n" +
            "    beyondTopK: wrong.filter((r) => r.rank > Math.max(2, topK)).length,\n" +
            "  };\n" +
            "}\n";

    // ── G 段（checks.js 的 runChecks / openMatrixWriter / SEVERITIES，批次 V3b-4）的机械抽取串 ──

    /**
     * {@code runChecks} 全文（**288 行**，:371–:658）——十项明细的唯一实现。
     *
     * <p>⚠ 三处一眼看漏的口径都在这里面：{@code s > intraMedian} 在 {@code median} 为
     * {@code null} 时比的是 {@code s > 0}（JS 把 null 折成 0）、{@code kindOf.get(column) || column}
     * 对**空串** kind 也退回列名、离群分级用的是 {@code round4} **之后**的 gap。
     */
    public static final String RUN_CHECKS_SOURCE =
            "function runChecks(ds, config, params, opts = {}) {\n" +
            "  const { items, names, records } = ds;\n" +
            "  const N = items.length;\n" +
            "  const kinds = [];\n" +
            "  config.fields.forEach((f) => { if (!kinds.includes(f.kind)) kinds.push(f.kind); });\n" +
            "  const librarySet = new Set(params.libraryFields);\n" +
            "  const querySet = new Set(params.queryFields);\n" +
            "  const isLibrary = items.map((it) => it.fields.some((c) => librarySet.has(c)));\n" +
            "  const isQuery = items.map((it) => it.fields.some((c) => querySet.has(c)));\n" +
            "  // 列内留一法：每个查询字段的查询与候选都是该列的文本\n" +
            "  const kindOf = new Map(config.fields.map((f) => [f.column, f.kind]));\n" +
            "  const queryColumns = params.queryFields.map((column) => ({\n" +
            "    column, kind: kindOf.get(column) || column, idx: items.filter((it) => it.fields.includes(column)).map((it) => it.idx),\n" +
            "  }));\n" +
            "  const eqIndex = equivalenceIndex(params.useEquivalence ? opts.equivalenceGroups : []);\n" +
            "  const aggregate = params.aggregate;\n" +
            "  const aggregateK = params.aggregateK;\n" +
            "  const topK = params.topK;\n" +
            "\n" +
            "  // ── 分布：先算同 ID 内两两（量小），得到中位数后主循环里直接计数跨 ID 高于它的对数 ──\n" +
            "  const byId = new Map();\n" +
            "  items.forEach((it) => { if (!byId.has(it.id)) byId.set(it.id, []); byId.get(it.id).push(it.idx); });\n" +
            "  const intraVals = [];\n" +
            "  byId.forEach((idxs) => {\n" +
            "    for (let a = 0; a < idxs.length; a++) {\n" +
            "      for (let b = a + 1; b < idxs.length; b++) intraVals.push(cosineOfRows(ds, items[idxs[a]].row, items[idxs[b]].row));\n" +
            "    }\n" +
            "  });\n" +
            "  const intraSorted = Float64Array.from(intraVals).sort();\n" +
            "  const intraStats = describeSorted(intraSorted);\n" +
            "  const intraMedian = intraStats.median;\n" +
            "  const interCount = N * (N - 1) / 2 - intraSorted.length;\n" +
            "  const exact = interCount <= EXACT_PAIR_LIMIT;\n" +
            "  const interVals = exact ? new Float64Array(interCount) : null;\n" +
            "  const interFine = exact ? null : makeFineHistogram();\n" +
            "  let interN = 0, interAboveIntraMedian = 0;\n" +
            "  const histBins = Math.round(2 / HIST_BIN);\n" +
            "  const histIntra = new Array(histBins).fill(0);\n" +
            "  const histInter = new Array(histBins).fill(0);\n" +
            "  intraSorted.forEach((v) => { histIntra[histogramIndex(v)]++; });\n" +
            "\n" +
            "  // ── 最近邻组合 ──\n" +
            "  const combos = nearestCombos(kinds).map((c) => ({ ...c, evaluated: 0, misses: 0, ties: 0, missQueryIds: new Set(), missInvolvedIds: new Set() }));\n" +
            "  const nearestRows = [];\n" +
            "  const outlierRows = [];\n" +
            "\n" +
            "  // ── 留一法 ──\n" +
            "  const looRows = [];\n" +
            "\n" +
            "  const matrix = opts.matrixFile ? openMatrixWriter(opts.matrixFile, items) : null;\n" +
            "  const rowSims = new Float64Array(ds.M);\n" +
            "  const simItem = new Float64Array(N);\n" +
            "  try {\n" +
            "    for (let i = 0; i < N; i++) {\n" +
            "      const it = items[i];\n" +
            "      cosineToRows(ds, ds.U, it.row * ds.dim, rowSims);\n" +
            "      for (let j = 0; j < N; j++) simItem[j] = rowSims[items[j].row];\n" +
            "      if (matrix) matrix.row(it, simItem);\n" +
            "\n" +
            "      // 分布（只取 j > i，避免重复）\n" +
            "      for (let j = i + 1; j < N; j++) {\n" +
            "        if (items[j].id === it.id) continue;\n" +
            "        const s = simItem[j];\n" +
            "        if (exact) interVals[interN++] = s; else { interFine.add(s); interN++; }\n" +
            "        if (s > intraMedian) interAboveIntraMedian++;\n" +
            "        histInter[histogramIndex(s)]++;\n" +
            "      }\n" +
            "\n" +
            "      // 最近邻（排除自身与其他 ID 中的相同文本）\n" +
            "      const mine = combos.filter((c) => c.query === null || it.kinds.includes(c.query));\n" +
            "      if (mine.length) {\n" +
            "        const best = mine.map(() => ({ same: -Infinity, sameJ: -1, other: -Infinity, otherJ: -1 }));\n" +
            "        for (let j = 0; j < N; j++) {\n" +
            "          if (j === i) continue;\n" +
            "          const other = items[j];\n" +
            "          const sameId = other.id === it.id;\n" +
            "          if (!sameId && other.text === it.text) continue;\n" +
            "          const s = simItem[j];\n" +
            "          for (let c = 0; c < mine.length; c++) {\n" +
            "            if (mine[c].candidates !== null && !other.kinds.includes(mine[c].candidates)) continue;\n" +
            "            const b = best[c];\n" +
            "            if (sameId) { if (s > b.same) { b.same = s; b.sameJ = j; } } else if (s > b.other) { b.other = s; b.otherJ = j; }\n" +
            "          }\n" +
            "        }\n" +
            "        mine.forEach((c, k) => {\n" +
            "          const b = best[k];\n" +
            "          if (b.sameJ < 0) return; // 本 ID 没有其他候选：不参与统计\n" +
            "          c.evaluated++;\n" +
            "          if (b.otherJ < 0 || b.other < b.same) return;\n" +
            "          const tie = b.other === b.same;\n" +
            "          if (tie) c.ties++; else { c.misses++; c.missQueryIds.add(it.id); c.missInvolvedIds.add(it.id); c.missInvolvedIds.add(items[b.otherJ].id); }\n" +
            "          const row = {\n" +
            "            combo: c.key, comboLabel: c.label, status: tie ? 'tie' : 'miss',\n" +
            "            id: it.id, name: it.name, kind: it.kind, text: it.text,\n" +
            "            bestSameText: items[b.sameJ].text, bestSameScore: round4(b.same),\n" +
            "            nnId: items[b.otherJ].id, nnName: items[b.otherJ].name, nnText: items[b.otherJ].text, nnScore: round4(b.other),\n" +
            "            gap: round4(b.other - b.same),\n" +
            "          };\n" +
            "          nearestRows.push(row);\n" +
            "          if (c.key === 'all>all' && !tie) {\n" +
            "            outlierRows.push({\n" +
            "              id: it.id, name: it.name, kind: it.kind, text: it.text,\n" +
            "              bestSameText: row.bestSameText, bestSameScore: row.bestSameScore,\n" +
            "              bestOtherId: row.nnId, bestOtherName: row.nnName, bestOtherText: row.nnText, bestOtherScore: row.nnScore,\n" +
            "              gap: row.gap,\n" +
            "            });\n" +
            "          }\n" +
            "        });\n" +
            "      }\n" +
            "\n" +
            "      // 留一法（列内）：同一条文本出现在多个查询字段时，每列各算一次。\n" +
            "      // 等价 ID 中与查询完全相同的文本一并留出：否则查询会命中自己在等价 ID 中的副本（余弦 1）而被判对，准确率虚高\n" +
            "      queryColumns.forEach((col) => {\n" +
            "        if (!it.fields.includes(col.column)) return;\n" +
            "        const group = groupOf(eqIndex, it.id);\n" +
            "        const cands = [];\n" +
            "        let copies = 0;\n" +
            "        for (const j of col.idx) {\n" +
            "          if (j === i) continue;\n" +
            "          if (items[j].text === it.text && group.has(items[j].id)) { copies++; continue; }\n" +
            "          cands.push({ j, s: simItem[j] });\n" +
            "        }\n" +
            "        cands.sort((a, b) => b.s - a.s);\n" +
            "        const ranked = rankIds(cands, items, aggregate, aggregateK);\n" +
            "        const v = judge(ranked, group, aggregate);\n" +
            "        looRows.push({\n" +
            "          column: col.column, id: it.id, name: it.name, kind: col.kind, kinds: it.kinds, text: it.text,\n" +
            "          status: v.status, statusLabel: STATUS_LABELS[v.status], rank: v.rank,\n" +
            "          correctId: v.correct ? v.correct.id : null,\n" +
            "          correctScore: v.correct ? round4(v.correct.score) : null,\n" +
            "          correctText: v.correct ? items[v.correct.maxJ].text : null,\n" +
            "          correctKinds: v.correct ? items[v.correct.maxJ].kinds : null,\n" +
            "          bestOtherId: v.bestOther ? v.bestOther.id : null,\n" +
            "          bestOtherName: v.bestOther ? names.get(v.bestOther.id) || '' : null,\n" +
            "          bestOtherScore: v.bestOther ? round4(v.bestOther.score) : null,\n" +
            "          bestOtherText: v.bestOther ? items[v.bestOther.maxJ].text : null,\n" +
            "          bestOtherKinds: v.bestOther ? items[v.bestOther.maxJ].kinds : null,\n" +
            "          margin: round4(v.margin),\n" +
            "          topk: topList(ranked, topK, items, names),\n" +
            "          equivalentCopies: copies,\n" +
            "        });\n" +
            "      });\n" +
            "      if (opts.onProgress) opts.onProgress(i + 1, N);\n" +
            "    }\n" +
            "    if (matrix) matrix.close();\n" +
            "  } catch (e) {\n" +
            "    if (matrix) matrix.abort();\n" +
            "    throw e;\n" +
            "  }\n" +
            "\n" +
            "  // ── 汇总：分布 ──\n" +
            "  const interStats = exact ? describeSorted(interVals.sort()) : interFine.describe();\n" +
            "  const distribution = {\n" +
            "    intra: intraStats,\n" +
            "    inter: interStats,\n" +
            "    interAboveIntraMedian,\n" +
            "    method: exact ? 'exact' : 'histogram-1e-4',\n" +
            "    histogram: { binWidth: HIST_BIN, from: -1, intra: histIntra, inter: histInter },\n" +
            "  };\n" +
            "\n" +
            "  // ── 汇总：最近邻 ──\n" +
            "  const nearest = combos.map((c) => ({\n" +
            "    key: c.key, label: c.label, evaluated: c.evaluated, misses: c.misses, ties: c.ties,\n" +
            "    rate: c.evaluated ? c.misses / c.evaluated : null,\n" +
            "    missQueryIds: c.missQueryIds.size, missInvolvedIds: c.missInvolvedIds.size,\n" +
            "  }));\n" +
            "  outlierRows.sort((a, b) => b.gap - a.gap);\n" +
            "  // 离群文本按差值分级，并标出以它为查询时留一法是否也判错（不在任何查询列中，或留一法无法评测，为 null）\n" +
            "  const looQueried = new Set();\n" +
            "  const looMissed = new Set();\n" +
            "  looRows.forEach((r) => {\n" +
            "    if (r.status === 'not_evaluable') return;\n" +
            "    const key = r.id + '\\u0000' + r.text;\n" +
            "    looQueried.add(key);\n" +
            "    if (r.status === 'wrong' || r.status === 'indistinguishable') looMissed.add(key);\n" +
            "  });\n" +
            "  outlierRows.forEach((r) => {\n" +
            "    r.severity = r.gap >= params.outlierStrongGap ? 'strong' : r.gap >= params.outlierMediumGap ? 'medium' : 'mild';\n" +
            "    r.severityLabel = SEVERITY_LABELS[r.severity];\n" +
            "    const key = r.id + '\\u0000' + r.text;\n" +
            "    r.looWrong = looQueried.has(key) ? looMissed.has(key) : null;\n" +
            "  });\n" +
            "\n" +
            "  // ── 重复文本 ──\n" +
            "  const textIds = new Map();\n" +
            "  items.forEach((it) => {\n" +
            "    if (!textIds.has(it.text)) textIds.set(it.text, { ids: [], kinds: [] });\n" +
            "    const e = textIds.get(it.text);\n" +
            "    if (!e.ids.includes(it.id)) e.ids.push(it.id);\n" +
            "    it.kinds.forEach((k) => { if (!e.kinds.includes(k)) e.kinds.push(k); });\n" +
            "  });\n" +
            "  const duplicateRows = [];\n" +
            "  const dupIds = new Set();\n" +
            "  textIds.forEach((e, text) => {\n" +
            "    if (e.ids.length < 2) return;\n" +
            "    e.ids.forEach((id) => dupIds.add(id));\n" +
            "    duplicateRows.push({ text, idCount: e.ids.length, ids: e.ids, names: e.ids.map((id) => names.get(id) || ''), kinds: e.kinds });\n" +
            "  });\n" +
            "  duplicateRows.sort((a, b) => b.idCount - a.idCount);\n" +
            "\n" +
            "  // ── 留一法汇总（每个查询字段一份）/ 按 ID / 覆盖不足 ──\n" +
            "  // 覆盖按查询字段统计：本列 0 条 → 本列检索不到该 ID；1 条 → 无法做列内留一法\n" +
            "  const looById = [];\n" +
            "  const coverageRows = [];\n" +
            "  const looColumns = queryColumns.map((col) => {\n" +
            "    const rows = looRows.filter((r) => r.column === col.column);\n" +
            "    const health = idHealth(rows, names, params.idLowAccuracyPct);\n" +
            "    looById.push(...health.rows.map((r) => ({ column: col.column, ...r })));\n" +
            "    const inColumn = new Map();\n" +
            "    col.idx.forEach((j) => inColumn.set(items[j].id, (inColumn.get(items[j].id) || 0) + 1));\n" +
            "    const notEvalById = new Map();\n" +
            "    rows.forEach((r) => { if (r.status === 'not_evaluable') notEvalById.set(r.id, (notEvalById.get(r.id) || 0) + 1); });\n" +
            "    const counts = { no_query: 0, single_query: 0, below_min: 0, ok: 0 };\n" +
            "    records.forEach((rec) => {\n" +
            "      const own = byId.get(rec.id) || [];\n" +
            "      const queryCount = inColumn.get(rec.id) || 0;\n" +
            "      let category = 'ok';\n" +
            "      if (queryCount === 0) category = 'no_query';\n" +
            "      else if (queryCount === 1) category = 'single_query';\n" +
            "      else if (params.minQueries && queryCount < params.minQueries) category = 'below_min';\n" +
            "      counts[category]++;\n" +
            "      coverageRows.push({\n" +
            "        column: col.column, id: rec.id, name: rec.name || '', textCount: own.length, libraryCount: own.filter((j) => isLibrary[j]).length,\n" +
            "        queryCount, looNotEvaluable: notEvalById.get(rec.id) || 0, category,\n" +
            "      });\n" +
            "    });\n" +
            "    return {\n" +
            "      column: col.column,\n" +
            "      kind: col.kind,\n" +
            "      ...summarizeJudged(rows, topK),\n" +
            "      // 在等价 ID 中有完全相同文本（已一并留出）的查询数；早于这一口径的运行没有此项\n" +
            "      equivalentCopies: rows.filter((r) => r.equivalentCopies > 0).length,\n" +
            "      idTiers: health.tiers,\n" +
            "      wrongByRank: wrongByRank(rows, topK),\n" +
            "      coverage: {\n" +
            "        ids: records.length, noQuery: counts.no_query, singleQuery: counts.single_query,\n" +
            "        belowMin: params.minQueries ? counts.below_min : null, minQueries: params.minQueries, notEvaluableIds: notEvalById.size,\n" +
            "      },\n" +
            "    };\n" +
            "  });\n" +
            "\n" +
            "  // ── 易混淆 ID 对：留一法结果（各查询字段合并）+ 参与本次运行的文本（候选库或查询字段）中的跨 ID 相同文本 ──\n" +
            "  const participating = items.map((_, j) => isLibrary[j] || isQuery[j]);\n" +
            "  const pairs = buildPairs(looRows, items, participating, eqIndex, names, params);\n" +
            "\n" +
            "  // ── 可选文本检查（§6.4） ──\n" +
            "  const text = textChecks(ds, config, params);\n" +
            "\n" +
            "  const summary = {\n" +
            "    scale: {\n" +
            "      // 去重文本数按本次参与的条目算（排除非意图节点时少于向量文件的行数）\n" +
            "      items: N, uniqueTexts: new Set(items.map((it) => it.row)).size, dim: ds.dim, ids: records.length,\n" +
            "      idsWithContent: byId.size, libraryItems: isLibrary.filter(Boolean).length, queryItems: isQuery.filter(Boolean).length,\n" +
            "    },\n" +
            "    distribution,\n" +
            "    nearest,\n" +
            "    duplicates: { texts: duplicateRows.length, ids: dupIds.size },\n" +
            "    // 早于列内留一法的运行是跨列的单份 loo 与 coverage，读取方据此区分\n" +
            "    looColumns,\n" +
            "    pairs: { ids: records.length, ...pairs.summary },\n" +
            "    outliers: {\n" +
            "      count: outlierRows.length,\n" +
            "      evaluated: combos[0].evaluated,\n" +
            "      ...Object.fromEntries(SEVERITIES.map((s) => [s, outlierRows.filter((r) => r.severity === s).length])),\n" +
            "      strongGap: params.outlierStrongGap,\n" +
            "      mediumGap: params.outlierMediumGap,\n" +
            "      inLooWrong: outlierRows.filter((r) => r.looWrong === true).length,\n" +
            "    },\n" +
            "    text: text.summary,\n" +
            "  };\n" +
            "  return {\n" +
            "    summary,\n" +
            "    details: {\n" +
            "      nearest: nearestRows,\n" +
            "      duplicates: duplicateRows,\n" +
            "      // 按查询字段分段，导出全部时同一列的结果相邻\n" +
            "      loo: queryColumns.flatMap((col) => looRows.filter((r) => r.column === col.column)),\n" +
            "      looById,\n" +
            "      pairs: pairs.rows,\n" +
            "      sharedTexts: pairs.sharedRows,\n" +
            "      outliers: outlierRows,\n" +
            "      coverage: coverageRows,\n" +
            "      fieldMissing: text.fieldMissing,\n" +
            "      thinTexts: text.thin,\n" +
            "      placeholderTexts: text.placeholder,\n" +
            "    },\n" +
            "  };\n" +
            "}\n";

    /** {@code openMatrixWriter} 全文（Node 侧**模块私有** ⇒ 生成器走 {@code __private} 补丁）。 */
    public static final String OPEN_MATRIX_WRITER_SOURCE =
            "function openMatrixWriter(file, items) {\n" +
            "  const tmp = file + '.tmp';\n" +
            "  const fd = fs.openSync(tmp, 'w');\n" +
            "  fs.writeSync(fd, '\\uFEFF' + ['', '', ...items.map((it) => csvCell(it.id))].join(',') + '\\r\\n');\n" +
            "  fs.writeSync(fd, ['', '', ...items.map((it) => csvCell(it.text))].join(',') + '\\r\\n');\n" +
            "  return {\n" +
            "    row(item, simItem) {\n" +
            "      const parts = [csvCell(item.id), csvCell(item.text)];\n" +
            "      for (let j = 0; j < simItem.length; j++) parts.push(simItem[j].toFixed(6));\n" +
            "      fs.writeSync(fd, parts.join(',') + '\\r\\n');\n" +
            "    },\n" +
            "    close() { fs.closeSync(fd); fs.renameSync(tmp, file); },\n" +
            "    abort() { try { fs.closeSync(fd); } catch { /* 已关闭 */ } fs.rmSync(tmp, { force: true }); },\n" +
            "  };\n" +
            "}\n";

    /** 离群三档的**顺序**就是 {@code summary.outliers} 里三个计数键的键序。 */
    public static final String SEVERITIES_SOURCE =
            "const SEVERITIES = ['strong', 'medium', 'mild'];";

    /** 三档的中文文案：前端直接渲染（红线：状态机字面量）。 */
    public static final String SEVERITY_LABELS_SOURCE =
            "const SEVERITY_LABELS = { strong: '明显', medium: '较明显', mild: '轻微' };";

    // ── K 段（checks.js 的 CSV 导出面 :975–:1026，批次 V3b-5）的机械抽取串 ──

    /** {@code pct}：{@code null} 与 {@code undefined} 折成<b>空串</b>，非空值<b>原样</b>返回（红线 #11 的另一半）。 */
    public static final String PCT_SOURCE =
            "const pct = (v) => (v === null || v === undefined ? '' : v);";

    /** {@code directionText}：三个片段的推入顺序恒为 误判 → 无法区分 → 领先幅度偏低，顿号连接，全 0 走 {@code 无} 支。 */
    public static final String DIRECTION_TEXT_SOURCE =
            "function directionText(d) {\n" +
            "  const parts = [];\n" +
            "  if (d.wrong) parts.push(`误判 ${d.wrong}`);\n" +
            "  if (d.indistinguishable) parts.push(`无法区分 ${d.indistinguishable}`);\n" +
            "  if (d.lowMargin) parts.push(`领先幅度偏低 ${d.lowMargin}`);\n" +
            "  return `${parts.length ? parts.join('、') : '无'} / 共 ${d.evaluated} 条查询`;\n" +
            "}\n";

    /** {@code conflictText}：⚠ <b>长度 1 走另一条分支</b>（{@code a ↔ b}，不带 {@code （N 组）}），长度 0 是空串。 */
    public static final String CONFLICT_TEXT_SOURCE =
            "function conflictText(conflict) {\n" +
            "  if (conflict.length === 1) return `${conflict[0].a} ↔ ${conflict[0].b}`;\n" +
            "  return conflict.map((c) => `${c.a} ↔ ${c.b}（${c.count} 组）`).join('；');\n" +
            "}\n";

    /** {@code evidenceText}：{@code identical} 与其余<b>两种格式</b>；{@code e.from === 'A'} 决定 own/other 翻面；{@code e.column} 是<b>真值</b>判断。 */
    public static final String EVIDENCE_TEXT_SOURCE =
            "function evidenceText(e, pair) {\n" +
            "  const [own, other] = e.from === 'A' ? [pair.aId, pair.bId] : [pair.bId, pair.aId];\n" +
            "  if (e.type === 'identical') return `[完全相同] 「${e.text}」（${own}：${e.kinds.join('/')}；${other}：${e.otherKinds.join('/')}）`;\n" +
            "  return `[${e.typeLabel}${e.column ? `·${e.column}` : ''}] ${own}「${e.text}」→ ${other}「${e.otherText}」（${e.ownScore} vs ${e.otherScore}）`;\n" +
            "}\n";

    /** {@code BY_ID_COLUMNS}：<b>10</b> 列，只有 {@code accuracy} 带 getter；{@code evaluate.js:167} 的 {@code oosById} 也 {@code concat} 它（V4 直接复用）。 */
    public static final String BY_ID_COLUMNS_SOURCE =
            "const BY_ID_COLUMNS = [['id', '功能ID'], ['name', '功能名称'], ['queries', '查询数'], ['evaluated', '参与评测'], ['correct', '正确'], ['wrong', '误判'],\n" +
            "  ['indistinguishable', '无法区分'], ['notEvaluable', '无法评测'], ['accuracy', '准确率', (r) => pct(r.accuracy)], ['meanMargin', '平均领先幅度']];\n";

    /** {@code DETAIL_COLUMNS}：<b>11</b> 张表 / <b>101</b> 列的完整字面量。键序 = 前端导出下拉序，列序 = CSV 列序 ⇒ 整块都是契约。 */
    public static final String DETAIL_COLUMNS_SOURCE =
            "const DETAIL_COLUMNS = {\n" +
            "  nearest: [['comboLabel', '组合'], ['status', '类型', (r) => (r.status === 'tie' ? '并列' : '误判')], ['id', '功能ID'], ['name', '功能名称'], ['kind', '类型'], ['text', '文本'],\n" +
            "    ['bestSameScore', '本ID最高分'], ['bestSameText', '本ID最相似文本'], ['nnId', '最近邻ID'], ['nnName', '最近邻名称'], ['nnScore', '最近邻得分'], ['nnText', '最近邻文本'], ['gap', '差值']],\n" +
            "  duplicates: [['text', '文本'], ['idCount', 'ID数'], ['ids', '功能ID', (r) => r.ids.join('；')], ['names', '功能名称', (r) => r.names.join('；')], ['kinds', '类型', (r) => r.kinds.join('；')]],\n" +
            "  loo: [['column', '查询列'], ['id', '功能ID'], ['name', '功能名称'], ['kind', '类型'], ['text', '查询'], ['statusLabel', '结果'], ['rank', '正确ID名次'],\n" +
            "    ['correctId', '正确ID'], ['correctScore', '正确ID得分'], ['correctText', '正确ID最相似文本'], ['bestOtherId', '其他ID最高'], ['bestOtherName', '其他ID名称'],\n" +
            "    ['bestOtherScore', '其他ID得分'], ['bestOtherText', '其他ID最相似文本'], ['margin', '领先幅度'], ['topk', '前k名', (r) => r.topk.map((t) => `${t.id}:${t.score}`).join('；')]],\n" +
            "  looById: [['column', '查询列'], ...BY_ID_COLUMNS, ['tierLabel', '体检'],\n" +
            "    ['confusedWith', '主要被认成', (r) => (r.confusedWith || []).map((c) => `${c.id} ${c.name}×${c.count}`).join('；')]],\n" +
            "  pairs: [['tierLabel', '级别'], ['diagnosisLabel', '诊断'], ['aId', 'ID A'], ['aName', 'A名称'], ['aPairs', 'A涉及对数'], ['bId', 'ID B'], ['bName', 'B名称'], ['bPairs', 'B涉及对数'],\n" +
            "    ['ab', 'A→B', (r) => directionText(r.ab)], ['ba', 'B→A', (r) => directionText(r.ba)], ['identical', '完全相同文本数'], ['maxRate', '出错比例（较高一方）', (r) => pct(r.maxRate)],\n" +
            "    ['conflict', '冲突列', (r) => conflictText(r.conflict)], ['action', '建议动作'], ['evidence', '冲突文本（前 3 组）', (r) => r.evidence.slice(0, 3).map((e) => evidenceText(e, r)).join('；')]],\n" +
            "  sharedTexts: [['text', '文本'], ['idCount', 'ID数'], ['ids', '功能ID', (r) => r.ids.join('；')], ['names', '功能名称', (r) => r.names.join('；')], ['kinds', '类型', (r) => r.kinds.join('；')]],\n" +
            "  outliers: [['severityLabel', '程度'], ['id', '功能ID'], ['name', '功能名称'], ['kind', '类型'], ['text', '文本'], ['bestSameScore', '本ID最高分'], ['bestSameText', '本ID最相似文本'],\n" +
            "    ['bestOtherId', '其他ID'], ['bestOtherName', '其他ID名称'], ['bestOtherScore', '其他ID最高分'], ['bestOtherText', '其他ID最相似文本'], ['gap', '差值'],\n" +
            "    ['looWrong', '留一法也误判', (r) => (r.looWrong === undefined || r.looWrong === null ? null : r.looWrong ? '是' : '否')]],\n" +
            "  coverage: [['column', '查询列'], ['id', '功能ID'], ['name', '功能名称'], ['textCount', '文本数'], ['libraryCount', '候选库文本数'], ['queryCount', '本列文本数'], ['looNotEvaluable', '留一法无法评测'],\n" +
            "    ['category', '结论', (r) => ({ no_query: '本列 0 条：本列检索不到', single_query: '本列 1 条：无法做列内留一法', below_min: '本列少于 N 条', ok: '' }[r.category])]],\n" +
            "  fieldMissing: [['column', '字段'], ['id', '功能ID'], ['name', '功能名称'], ['otherTexts', '其他字段文本数']],\n" +
            "  thinTexts: [['id', '功能ID'], ['name', '功能名称'], ['column', '字段'], ['text', '文本'], ['reasonLabel', '原因']],\n" +
            "  placeholderTexts: [['id', '功能ID'], ['name', '功能名称'], ['kind', '类型'], ['text', '文本']],\n" +
            "};\n";

    /** {@code toCsv}：BOM 一次 + 行尾恒 CRLF（<b>最后一行也有</b>）+ {@code get ? get(r) : r[key]}。 */
    public static final String TO_CSV_SOURCE =
            "function toCsv(rows, columns) {\n" +
            "  const lines = [columns.map((c) => csvCell(c[1])).join(',')];\n" +
            "  rows.forEach((r) => lines.push(columns.map(([key, , get]) => csvCell(get ? get(r) : r[key])).join(',')));\n" +
            "  return '\\uFEFF' + lines.join('\\r\\n') + '\\r\\n';\n" +
            "}\n";

    // ── J 段（批次 V4）：evaluate.js 的七条机械抽取串 ──

    /** {@code evaluate.js} 的 {@code module.exports}：<b>四个全导出</b>，而 {@code COLS} / {@code ID_SEP} 是模块私有。 */
    public static final String EVALUATE_EXPORTS_SOURCE =
            "module.exports = { parseTestset, runEvaluate, rejectionSweep, DETAIL_COLUMNS };\n";

    /** {@code COLS}：三个列名字面量，键序 query → expected → note（就是缺列错误文案里的顺序）。 */
    public static final String COLS_SOURCE =
            "const COLS = { query: 'query', expected: 'expected_ids', note: 'note' };\n";

    /** {@code ID_SEP = /[；;]/}：⚠ 字符类里<b>自己就含一个分号</b>，生成器的抽取正则必须按整行取（{@code [^;]+;} 会在字符类中间截断成半句）。 */
    public static final String ID_SEP_SOURCE =
            "const ID_SEP = /[；;]/;\n";

    /** {@code parseTestset} 全函数体：早退支的四键、表头归一、空 query 跳过、期望 ID 去重、未知 ID 告警的 20 个截断、{@code stats} 五键。 */
    public static final String PARSE_TESTSET_SOURCE =
            "function parseTestset(workbook, knownIds) {\n" +
            "  const norm = (h) => String(h || '').trim().toLowerCase();\n" +
            "  const sheet = workbook.sheets.find((s) => s.headers.some((h) => norm(h) === COLS.query));\n" +
            "  if (!sheet) return { ok: false, errors: ['测试集缺少 query 列（列名须为 query、expected_ids、note）'], warnings: [], rows: [] };\n" +
            "  const idx = (name) => sheet.headers.findIndex((h) => norm(h) === name);\n" +
            "  const qi = idx(COLS.query), ei = idx(COLS.expected), ni = idx(COLS.note);\n" +
            "  const errors = [];\n" +
            "  const warnings = [];\n" +
            "  if (ei < 0) warnings.push('测试集没有 expected_ids 列，全部按负样本处理');\n" +
            "  const rows = [];\n" +
            "  const unknown = new Map();\n" +
            "  let skipped = 0;\n" +
            "  sheet.rows.forEach((row, r) => {\n" +
            "    const query = String(row[qi] === undefined || row[qi] === null ? '' : row[qi]).trim();\n" +
            "    if (!query) { if (row.some((v) => String(v).trim() !== '')) skipped++; return; }\n" +
            "    const expectedIds = ei < 0 ? [] : [...new Set(String(row[ei] === undefined || row[ei] === null ? '' : row[ei]).split(ID_SEP).map((s) => s.trim()).filter(Boolean))];\n" +
            "    expectedIds.filter((id) => !knownIds.has(id)).forEach((id) => unknown.set(id, (unknown.get(id) || 0) + 1));\n" +
            "    rows.push({ rowNumber: r + 2, query, expectedIds, note: ni < 0 ? '' : String(row[ni] === undefined || row[ni] === null ? '' : row[ni]).trim() });\n" +
            "  });\n" +
            "  if (!rows.length) errors.push('测试集没有有效的 query');\n" +
            "  if (skipped) warnings.push(`${skipped} 行 query 为空，已跳过`);\n" +
            "  if (unknown.size) {\n" +
            "    warnings.push(`${unknown.size} 个期望 ID 不在任务中：` + [...unknown.keys()].slice(0, 20).join('、') + (unknown.size > 20 ? ' …' : '') + '（只含这些 ID 的样本记为无法评测）');\n" +
            "  }\n" +
            "  const positives = rows.filter((r) => r.expectedIds.length).length;\n" +
            "  return {\n" +
            "    ok: errors.length === 0,\n" +
            "    errors,\n" +
            "    warnings,\n" +
            "    sheet: sheet.name,\n" +
            "    rows,\n" +
            "    stats: { rows: rows.length, positives, negatives: rows.length - positives, uniqueQueries: new Set(rows.map((r) => r.query)).size, unknownIds: [...unknown.keys()] },\n" +
            "  };\n" +
            "}\n";

    /** {@code runEvaluate} 全函数体：两个 {@code rows.push} 的<b>两套键序</b>、{@code top1Score} 取 {@code top1.max}、裸减法比较器、{@code summary} 十九键。 */
    public static final String RUN_EVALUATE_SOURCE =
            "function runEvaluate(ds, params, testset, queryVectors, opts = {}) {\n" +
            "  const { items, names } = ds;\n" +
            "  const librarySet = new Set(params.libraryFields);\n" +
            "  const libraryIdx = items.filter((it) => it.fields.some((c) => librarySet.has(c))).map((it) => it.idx);\n" +
            "  const libraryIds = new Set(libraryIdx.map((j) => items[j].id));\n" +
            "  const eqIndex = C.equivalenceIndex(params.useEquivalence ? opts.equivalenceGroups : []);\n" +
            "  const excluded = new Set(opts.excludedIds || []);\n" +
            "  const rowSims = new Float64Array(ds.M);\n" +
            "  const rows = [];\n" +
            "  testset.rows.forEach((t, n) => {\n" +
            "    const vec = queryVectors[n];\n" +
            "    if (!vec || vec.length !== ds.dim) throw new Error(`第 ${t.rowNumber} 行查询向量维度不一致`);\n" +
            "    C.cosineToRows(ds, C.normalizeVector(vec), 0, rowSims);\n" +
            "    const cands = libraryIdx.map((j) => ({ j, s: rowSims[items[j].row] })).sort((a, b) => b.s - a.s);\n" +
            "    const ranked = C.rankIds(cands, items, params.aggregate, params.aggregateK);\n" +
            "    const top1 = ranked[0] || null;\n" +
            "    const base = {\n" +
            "      rowNumber: t.rowNumber, query: t.query, expectedIds: t.expectedIds, note: t.note,\n" +
            "      top1Id: top1 ? top1.id : null, top1Name: top1 ? names.get(top1.id) || '' : null,\n" +
            "      top1Score: top1 ? C.round4(top1.max) : null,\n" +
            "      topk: C.topList(ranked, params.topK, items, names),\n" +
            "    };\n" +
            "    if (!t.expectedIds.length) {\n" +
            "      rows.push({ ...base, negative: true, status: 'negative', statusLabel: '负样本', rank: null, correctId: null, correctScore: null, bestOtherId: null, bestOtherScore: null, margin: null });\n" +
            "    } else {\n" +
            "      const group = new Set();\n" +
            "      t.expectedIds.forEach((id) => C.groupOf(eqIndex, id).forEach((x) => group.add(x)));\n" +
            "      const evaluable = [...group].some((id) => libraryIds.has(id));\n" +
            "      const excludedExpected = !evaluable && [...group].some((id) => excluded.has(id));\n" +
            "      const v = evaluable ? C.judge(ranked, group, params.aggregate) : { status: 'not_evaluable', rank: null, correct: null, bestOther: null, margin: null };\n" +
            "      rows.push({\n" +
            "        ...base, negative: false, status: v.status, statusLabel: excludedExpected ? '无法评测（期望为非意图节点）' : C.STATUS_LABELS[v.status], rank: v.rank,\n" +
            "        excludedExpected,\n" +
            "        correctId: v.correct ? v.correct.id : null, correctScore: v.correct ? C.round4(v.correct.score) : null,\n" +
            "        correctText: v.correct ? items[v.correct.maxJ].text : null,\n" +
            "        bestOtherId: v.bestOther ? v.bestOther.id : null, bestOtherName: v.bestOther ? names.get(v.bestOther.id) || '' : null,\n" +
            "        bestOtherScore: v.bestOther ? C.round4(v.bestOther.score) : null,\n" +
            "        bestOtherText: v.bestOther ? items[v.bestOther.maxJ].text : null,\n" +
            "        margin: C.round4(v.margin),\n" +
            "      });\n" +
            "    }\n" +
            "    if (opts.onProgress) opts.onProgress(n + 1, testset.rows.length);\n" +
            "  });\n" +
            "\n" +
            "  const positives = rows.filter((r) => !r.negative);\n" +
            "  const negatives = rows.filter((r) => r.negative);\n" +
            "  const judged = C.summarizeJudged(positives, params.topK);\n" +
            "  const byId = C.byIdAccuracy(positives, names, (r) => r.expectedIds.filter((id) => !excluded.has(id)), params.topK);\n" +
            "  const reject = negatives.length ? rejectionSweep(positives, negatives) : [];\n" +
            "  const best = reject.length ? reject.reduce((a, b) => (b.f1 > a.f1 ? b : a)) : null;\n" +
            "  return {\n" +
            "    summary: {\n" +
            "      rows: rows.length,\n" +
            "      positives: positives.length,\n" +
            "      negatives: negatives.length,\n" +
            "      ...judged,\n" +
            "      excludedExpected: positives.filter((r) => r.excludedExpected).length,\n" +
            "      negativeTop1: negatives.length ? C.describeValues(negatives.map((r) => r.top1Score)) : null,\n" +
            "      positiveTop1: positives.length ? C.describeValues(positives.filter((r) => r.top1Score !== null).map((r) => r.top1Score)) : null,\n" +
            "      rejection: negatives.length ? { thresholds: reject.length, bestF1: best } : null,\n" +
            "      rejectScore: '第一名 ID 的最高余弦',\n" +
            "    },\n" +
            "    details: { oos: rows, oosById: byId, oosReject: reject },\n" +
            "  };\n" +
            "}\n";

    /** {@code rejectionSweep} 全函数体：闭区间端点、{@code precision} 的 {@code null} 与 {@code 0} 两支、{@code || 1} 兜底。 */
    public static final String REJECTION_SWEEP_SOURCE =
            "function rejectionSweep(positives, negatives) {\n" +
            "  const scores = [...positives, ...negatives].map((r) => r.top1Score).filter((s) => s !== null);\n" +
            "  if (!scores.length) return [];\n" +
            "  const lo = Math.floor(Math.min(...scores) * 100);\n" +
            "  const hi = Math.ceil(Math.max(...scores) * 100) + 1;\n" +
            "  const evaluable = positives.filter((r) => r.status !== 'not_evaluable');\n" +
            "  const out = [];\n" +
            "  for (let k = lo; k <= hi; k++) {\n" +
            "    const t = k / 100;\n" +
            "    const negRejected = negatives.filter((r) => r.top1Score < t).length;\n" +
            "    const posRejected = evaluable.filter((r) => r.top1Score < t).length;\n" +
            "    const posAcceptedCorrect = evaluable.filter((r) => r.top1Score >= t && r.status === 'correct').length;\n" +
            "    const rejected = negRejected + posRejected;\n" +
            "    const recall = negRejected / negatives.length;\n" +
            "    const precision = rejected ? negRejected / rejected : null;\n" +
            "    out.push({\n" +
            "      threshold: t,\n" +
            "      rejected,\n" +
            "      negRejected,\n" +
            "      posRejected,\n" +
            "      rejectRecall: C.round4(recall),\n" +
            "      rejectPrecision: precision === null ? null : C.round4(precision),\n" +
            "      posAcceptedCorrect,\n" +
            "      posAccuracy: evaluable.length ? C.round4(posAcceptedCorrect / evaluable.length) : null,\n" +
            "      f1: precision ? C.round4((2 * precision * recall) / (precision + recall || 1)) : 0,\n" +
            "    });\n" +
            "  }\n" +
            "  return out;\n" +
            "}\n";

    /** evaluate 的 {@code DETAIL_COLUMNS}：<b>3</b> 张表 / <b>35</b> 列，{@code oosById} 是 {@code C.BY_ID_COLUMNS.concat([...])}。 */
    public static final String EVALUATE_DETAIL_COLUMNS_SOURCE =
            "const DETAIL_COLUMNS = {\n" +
            "  oos: [['rowNumber', '行号'], ['query', '查询'], ['expectedIds', '期望ID', (r) => r.expectedIds.join('；')], ['note', '备注'], ['statusLabel', '结果'],\n" +
            "    ['rank', '期望ID名次'], ['top1Id', '第一名ID'], ['top1Name', '第一名名称'], ['top1Score', '第一名最高余弦'], ['correctId', '命中的期望ID'], ['correctScore', '期望ID得分'],\n" +
            "    ['bestOtherId', '其他ID最高'], ['bestOtherScore', '其他ID得分'], ['margin', '领先幅度'], ['topk', '前k名', (r) => r.topk.map((t) => `${t.id}:${t.score}`).join('；')]],\n" +
            "  oosById: C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']]),\n" +
            "  oosReject: [['threshold', '阈值'], ['rejected', '拒识数'], ['negRejected', '拒识的负样本'], ['posRejected', '拒识的正样本'], ['rejectRecall', '拒识召回率'],\n" +
            "    ['rejectPrecision', '拒识准确率'], ['posAcceptedCorrect', '未拒识且正确'], ['posAccuracy', '正样本端到端准确率'], ['f1', 'F1']],\n" +
            "};\n";

    // ── E 段（批次 V5）：embed.js 的二十八条机械抽取串 ──
    // ⚠ 两条 `*CountSource` 记的是**出现次数**（`VECTOR_QA_EMBEDDING_DISABLED` 与
    //   `'VECTOR_QA_CANCELLED', '已取消', 409` 在源码里各写了两遍，embedAll / embedQueries
    //   各一份、不共用常量）⇒ Node 侧收敛成一处就会红。
    public static final String EMBED_EXPORTS_SOURCE =
            "module.exports = { SEGMENT_SIZE, VectorQaError, segmentHash, embedAll, embedQueries };\n";

    public static final String EMBED_SEGMENT_SIZE_SOURCE =
            "const SEGMENT_SIZE = 100;";

    public static final String EMBED_ERROR_CLASS_SOURCE =
            "class VectorQaError extends Error {\n  constructor(code, message, statusCode = 400) {\n"
            + "    super(message);\n    this.code = code;\n    this.statusCode = statusCode;\n  }\n}\n";

    public static final String EMBED_SEGMENT_HASH_SOURCE =
            "function segmentHash(model, texts) {\n"
            + "  return crypto.createHash('sha256').update(model + '\\u0000' + texts.join('\\u0001')).digest('hex');\n"
            + "}\n";

    public static final String EMBED_SEG_FILE_SOURCE =
            ""
            + "function segFile(partialDir, k) { return path.join(partialDir, `seg-${String(k).padStart(4, '0')}.json`); }\n";

    public static final String EMBED_ALL_SIGNATURE_SOURCE =
            ""
            + "async function embedAll({ texts, partialDir, service, segmentSize = SEGMENT_SIZE, onProgress, shouldCancel }) {\n";

    public static final String EMBED_DISABLED_SOURCE =
            ""
            + "if (!status.enabled) throw new VectorQaError('VECTOR_QA_EMBEDDING_DISABLED', 'graph-builder 的 embedding 未启用，请按 graph-builder 的方式配置向量模型 Key');\n";

    public static final String EMBED_CANCELLED_SOURCE =
            "const cancelled = () => (typeof shouldCancel === 'function' && shouldCancel());\n";

    public static final String EMBED_CHECK_CANCEL_SOURCE =
            ""
            + "const checkCancel = () => { if (cancelled()) throw new VectorQaError('VECTOR_QA_CANCELLED', '已取消', 409); };\n";

    public static final String EMBED_SEGMENT_LOOP_SOURCE =
            ""
            + "for (let i = 0; i < texts.length; i += segmentSize) segments.push(texts.slice(i, i + segmentSize));\n";

    public static final String EMBED_REPORT_SOURCE =
            ""
            + "if (onProgress) onProgress({ done, total: texts.length, cacheHits, fetched, segments: segments.length, segmentsDone, resumedSegments });\n";

    public static final String EMBED_RESUME_GUARD_SOURCE =
            ""
            + "if (!(saved && saved.hash === hash && saved.model === model && Array.isArray(saved.vectors) && saved.vectors.length === seg.length)) {\n";

    public static final String EMBED_FETCH_SOURCE =
            "const vectors = await service.embedTexts(seg, { cache: 'read', stats });";

    public static final String EMBED_FAILED_GUARD_SOURCE =
            ""
            + "if (vectors.some((v) => !Array.isArray(v) || !v.length)) throw new VectorQaError('VECTOR_QA_EMBED_FAILED', `第 ${k + 1} 段有文本未返回向量`, 500);\n";

    public static final String EMBED_SAVED_SHAPE_SOURCE =
            ""
            + "saved = { hash, model, texts: seg, vectors, hitIndexes: stats.hitIndexes || [], cacheHits: stats.cacheHits || 0, fetched: stats.fetched || 0, at: new Date().toISOString() };\n";

    public static final String EMBED_ROWS_FILL_SOURCE =
            "saved.vectors.forEach((v, i) => { rows[k * segmentSize + i] = v; });";

    public static final String EMBED_HIT_ROWS_SOURCE =
            "(saved.hitIndexes || []).forEach((i) => hitRows.push(k * segmentSize + i));";

    public static final String EMBED_DIM_GUARD_SOURCE =
            "const dims = new Set(rows.map((v) => v.length));\n"
            + "  const actualDim = rows.length ? rows[0].length : 0;\n"
            + "  if (dims.size > 1 || (rows.length && actualDim !== status.dim)) {\n"
            + "    throw new VectorQaError('VECTOR_QA_DIM_MISMATCH', `向量维度不一致：实际 ${[...dims].join('/')}，配置 ${status.dim}`);\n"
            + "  }\n";

    public static final String EMBED_CONSISTENCY_SOURCE =
            ""
            + "consistency = { text: texts[r], ok: !!v.ok, similarity: v.similarity, rounded: v.rounded, reason: v.reason || null };\n";

    public static final String EMBED_INCONSISTENT_SOURCE =
            ""
            + "const err = new VectorQaError('VECTOR_QA_CACHE_INCONSISTENT', `缓存与当前模型不一致（抽检「${texts[r]}」余弦 ${v.rounded}${v.reason ? '，' + v.reason : ''}）`, 500);\n"
            + "      err.consistency = consistency;\n      throw err;\n";

    public static final String EMBED_META_SOURCE =
            "meta: {\n      provider: status.provider, model, configuredDim: status.dim, actualDim,\n"
            + "      uniqueTexts: texts.length, cacheHits, fetched, segments: segments.length, resumedSegments, consistency,\n"
            + "    },\n";

    public static final String EMBED_QUERIES_SIGNATURE_SOURCE =
            "async function embedQueries({ texts, service, expectedDim, shouldCancel }) {\n";

    public static final String EMBED_QUERIES_DIM_GUARD_SOURCE =
            "if (status.model && expectedDim && status.dim !== expectedDim) {\n"
            + "    throw new VectorQaError('VECTOR_QA_DIM_MISMATCH', `当前配置维度 ${status.dim} 与任务向量维度 ${expectedDim} 不一致`);\n"
            + "  }\n";

    public static final String EMBED_QUERIES_LOOP_SOURCE =
            "for (let i = 0; i < texts.length; i += SEGMENT_SIZE) {\n"
            + "    if (typeof shouldCancel === 'function' && shouldCancel()) throw new VectorQaError('VECTOR_QA_CANCELLED', '已取消', 409);\n"
            + "    const stats = {};\n"
            + "    const vectors = await service.embedTexts(texts.slice(i, i + SEGMENT_SIZE), { cache: 'read', stats });\n"
            + "    vectors.forEach((v) => rows.push(v));\n    cacheHits += stats.cacheHits || 0;\n"
            + "    fetched += stats.fetched || 0;\n  }\n";

    public static final String EMBED_QUERIES_ROWS_GUARD_SOURCE =
            "if (rows.some((v) => !Array.isArray(v) || v.length !== expectedDim)) {\n"
            + "    throw new VectorQaError('VECTOR_QA_DIM_MISMATCH', `查询向量维度与任务向量维度 ${expectedDim} 不一致`);\n"
            + "  }\n";

    public static final String EMBED_QUERIES_RETURN_SOURCE =
            ""
            + "return { rows, meta: { model: status.model, provider: status.provider, cacheHits, fetched } };\n";

    public static final String EMBED_DISABLED_COUNT_SOURCE =
            "2";

    public static final String EMBED_CANCELLED_COUNT_SOURCE =
            "2";

    // ── M 段（批次 V6：worker.js 整文件）的 32 条机械抽取串 ──
    //   ⚠ 生成器用**逐字字面量**匹配（extractVerbatim 先整体转义再匹配），
    //   所以这里每个常量的值就是 worker.js 里那段源码本身，一个字符都不能差。

    public static final String WORKER_REQUIRE_MAIN_SOURCE =
            "if (require.main === module) {";

    public static final String WORKER_ARGV_SOURCE =
            "const [dir, runId] = process.argv.slice(2);";

    public static final String WORKER_SEND_GUARD_SOURCE =
            "if (typeof process.send === 'function' && process.connected) process.send(msg);";

    public static final String WORKER_RUN_MISSING_SOURCE =
            "if (!run) throw new Error('运行记录不存在');";

    public static final String WORKER_INCOMPLETE_SOURCE =
            "if (!task || !extracted || !vectors) throw new Error('任务数据不完整（缺少 task.json / texts.json "
            + "/ 向量文件）');";

    public static final String WORKER_GROUPS_SOURCE =
            "const groups = equivalence ? equivalence.groups : [];";

    public static final String WORKER_RUNNING_SOURCE =
            "run.status = 'running';\n"
            + "  run.startedAt = new Date().toISOString();\n"
            + "  run.pid = process.pid;\n"
            + "  store.writeJsonAtomic(runFile, run);";

    public static final String WORKER_EXCLUDED_SOURCE =
            "const excluded = new Set(run.intent ? run.intent.excludedIds : []);";

    public static final String WORKER_DATASET_SOURCE =
            "const ds = C.buildDataset(T.withoutIds(extracted, excluded), vectors);";

    public static final String WORKER_LAST_SENT_SOURCE =
            "let lastSent = 0;";

    public static final String WORKER_NOW_SOURCE =
            "const now = Date.now();";

    public static final String WORKER_THROTTLE_SOURCE =
            "if (done === total || now - lastSent > 500) { lastSent = now; send({ type: 'progress', "
            + "done, total }); }";

    public static final String WORKER_EVALUATE_BRANCH_SOURCE =
            "if (run.type === 'evaluate') {";

    public static final String WORKER_TESTSET_READ_SOURCE =
            "const ts = store.readJsonSafe(store.files.testset(dir, run.testsetId));";

    public static final String WORKER_TESTSET_GUARD_SOURCE =
            "if (!ts || !Array.isArray(ts.vectors)) throw new Error('测试集不存在或尚未向量化');";

    public static final String WORKER_RUN_EVALUATE_SOURCE =
            "result = E.runEvaluate(ds, run.params, { rows: ts.rows }, ts.vectors, { "
            + "equivalenceGroups: groups, excludedIds: excluded, onProgress });";

    public static final String WORKER_MATRIX_COMMENT_SOURCE =
            "// 矩阵是任务级文件，只由未排除任何 ID 的运行生成";

    public static final String WORKER_MATRIX_TRI_STATE_SOURCE =
            "matrixFile: fs.existsSync(matrixFile) || excluded.size ? null : matrixFile,";

    public static final String WORKER_RUN_CHECKS_SOURCE =
            "result = C.runChecks(ds, task.config, run.params, {";

    public static final String WORKER_MKDIR_SOURCE =
            "fs.mkdirSync(detailDir, { recursive: true });";

    public static final String WORKER_DETAIL_LOOP_SOURCE =
            "Object.entries(result.details).forEach(([check, rows]) => {\n"
            + "    store.writeJsonl(store.files.runDetail(dir, runId, check), rows);\n"
            + "    detailCounts[check] = rows.length;\n"
            + "  });";

    public static final String WORKER_DONE_SOURCE =
            "run.status = 'done';\n"
            + "  run.summary = result.summary;\n"
            + "  run.detailCounts = detailCounts;\n"
            + "  run.finishedAt = new Date().toISOString();\n"
            + "  run.error = null;\n"
            + "  delete run.pid;\n"
            + "  store.writeJsonAtomic(runFile, run);";

    public static final String WORKER_DISCONNECT_SOURCE =
            "process.on('disconnect', () => process.exit(2)); // 父进程退出 → 不留孤儿进程";

    public static final String WORKER_USAGE_GUARD_SOURCE =
            "if (!dir || !store.validSubId(runId)) throw new Error('用法：node "
            + "tools/vector-qa/worker.js <任务目录> <运行ID>');";

    public static final String WORKER_DONE_EXIT_SOURCE =
            "send({ type: 'done' });\n"
            + "    process.exit(0);";

    public static final String WORKER_FAILED_GUARD_SOURCE =
            "const run = store.readJsonSafe(runFile);\n"
            + "      if (run) {";

    public static final String WORKER_FAILED_SOURCE =
            "run.status = 'failed';\n"
            + "        run.error = e.message;\n"
            + "        run.finishedAt = new Date().toISOString();\n"
            + "        delete run.pid;\n"
            + "        store.writeJsonAtomic(runFile, run);";

    public static final String WORKER_INNER_CATCH_SOURCE =
            "} catch { /* 写失败状态也失败时，由父进程按退出码标记 */ }";

    public static final String WORKER_ERROR_EXIT_SOURCE =
            "send({ type: 'error', message: e.message });\n"
            + "    console.error(e.stack || e.message);\n"
            + "    process.exit(1);";

    public static final String WORKER_EXPORTS_SOURCE =
            "module.exports = { main };";

    public static final String WORKER_PID_SOURCE =
            "run.pid = process.pid;";

    public static final String WORKER_DETAIL_COUNTS_INIT_SOURCE =
            "const detailCounts = {};";

    /**
     * Java 侧对应的两个正则。
     *
     * <p>⚠ 收尾写 {@code \\z} 而不是照抄 Node 的 {@code $}：Java 的 {@code $} 在非
     * {@code MULTILINE} 下还认「末尾换行之前」，JS 无 {@code m} 标志的 {@code $} 只认串尾。
     * {@code validTaskId} 走 {@code matches()}（要求吃满整串），两种写法<b>当前等价</b>；
     * 分家的是 {@code find()}——{@code $} 版会让 {@code "vq-…-89f23f\n"} 命中。这两个正则是
     * {@link VectorQaStore#taskDir} 防路径穿越的唯一防线，所以按更严的 {@code \\z} 写死，
     * {@code VectorQaIdsTest} 两种口径都钉（台账 #174 同类的 JS/Java 正则语义差）。
     */
    public static final String JAVA_TASK_ID_PATTERN = "^vq-\\d{13}-[0-9a-f]{6}\\z";
    public static final String JAVA_SUB_ID_PATTERN = "^(ts-)?\\d{13}-[0-9a-f]{6}\\z";

    /** Node 抛的是本域 {@code Error}（文案逐字比）还是 JS 内建错误（只比抛没抛）。 */
    private static final String DOMAIN_ERROR = "Error";

    private static final String RESOURCE = "/parity/vectorqa-golden.json";

    private static final Map<String, Set<String>> COVERED = new LinkedHashMap<>();

    private static JsonNode golden;

    private VectorQaGolden() {
    }

    private static JsonNode loadGolden() {
        if (golden == null) {
            try (InputStream stream = VectorQaGolden.class.getResourceAsStream(RESOURCE)) {
                assertThat(stream)
                        .as("%s 应由 parity/dump-vectorqa.js 生成并提交到 test resources", RESOURCE)
                        .isNotNull();
                golden = Json.mapper().readTree(stream);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        return golden;
    }

    public static JsonNode root() {
        return loadGolden();
    }

    public static JsonNode section(String name) {
        JsonNode node = loadGolden().path(name);
        assertThat(node.isObject()).as("golden.%s 应是对象", name).isTrue();
        return node;
    }

    /** 一条用例的完整记录（{@code args} + {@code result} 或 {@code throws}）。 */
    public static JsonNode record(String section, String name) {
        JsonNode node = section(section).path(name);
        assertThat(node.isObject()).as("golden.%s.%s 应存在", section, name).isTrue();
        return node;
    }

    public static List<String> names(String section) {
        List<String> names = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 用例的入参（{@code args} 串解析后的节点）。 */
    public static JsonNode args(String section, String name) {
        JsonNode raw = record(section, name).get("args");
        assertThat(raw).as("golden.%s.%s 缺 args 字段", section, name).isNotNull();
        return Json.read(raw.asText());
    }

    /** 用例的期望产物（{@code JSON.stringify} 后的紧凑串）。 */
    public static String expected(String section, String name) {
        JsonNode result = record(section, name).get("result");
        assertThat(result).as("golden.%s.%s 缺 result 字段（是 throws 用例？）", section, name).isNotNull();
        assertThat(record(section, name).has("throws"))
                .as("golden.%s.%s 是 throws 用例，请用 assertThrows", section, name)
                .isFalse();
        return result.asText();
    }

    /** 用例的期望异常（{@code {name, message}}）。 */
    public static JsonNode throwSpec(String section, String name) {
        JsonNode spec = record(section, name).get("throws");
        assertThat(spec).as("golden.%s.%s 缺 throws 字段（是 result 用例？）", section, name).isNotNull();
        return spec;
    }

    // ── 断言入口 ──

    /** 产物逐字全比（两侧时钟都是钉死的，不需要归一），并把该用例记进覆盖表。 */
    public static void assertCase(String section, String name, JsonNode actual) {
        assertThat(Json.write(actual))
                .as("golden.%s.%s：产物逐字对拍", section, name)
                .isEqualTo(expected(section, name));
        markCovered(section, name);
    }

    /**
     * 按 {@link #DOMAIN_ERROR} 的口径断言异常：本域文案逐字比，JS 内建错误只比「抛了没有」。
     */
    public static void assertThrows(String section, String name, ThrowingCallable body) {
        JsonNode spec = throwSpec(section, name);
        String jsName = spec.path("name").asText();
        Throwable thrown = catchThrowable(body);
        assertThat(thrown)
                .as("golden.%s.%s 应抛（Node: %s: %s）", section, name, jsName, spec.path("message").asText())
                .isNotNull();
        if (DOMAIN_ERROR.equals(jsName)) {
            assertThat(messageOf(thrown))
                    .as("golden.%s.%s 的域内文案逐字相同", section, name)
                    .isEqualTo(spec.path("message").asText());
        }
        markCovered(section, name);
    }

    /** 顶层的机械抽取串（<b>纯字符串</b>，不是 JSON，不能用 {@link #args} 那套解析）。 */
    public static String compact(String key) {
        JsonNode node = loadGolden().path(key);
        assertThat(node.isTextual()).as("golden.%s 应是字符串", key).isTrue();
        return node.asText();
    }

    /** 顶层的裸标量（{@code fixedMillis} / {@code randomByte} / {@code ttlMs}）。 */
    public static long scalar(String key) {
        JsonNode node = loadGolden().path(key);
        assertThat(node.isNumber()).as("golden.%s 应是数字", key).isTrue();
        return node.asLong();
    }

    /**
     * 一百四十一条机械抽取串（A 段 6 条 + D 段 5 条 + C 段 8 条 + F 段 13 条 + G0 段 13 条
     * + I 段 2 条 + H 段 16 条 + G 段 4 条 + K 段 7 条 + J 段 7 条 + E 段 28 条
     * + **M 段 32 条**）
     * + 三个裸标量 + Java 侧的对应实现，一次钉完。
     *
     * <p>这一段是「Node 改了实现而 golden 照旧绿」的唯一防线：串不匹配就红，
     * 红了必须<b>同时</b>改 golden 与 Java，不能只改一边。
     */
    public static void assertSources() {
        assertThat(compact("newIdSource")).isEqualTo(NEW_ID_SOURCE);
        assertThat(compact("renameRetrySource")).isEqualTo(RENAME_RETRY_SOURCE);
        assertThat(compact("renameAttemptsSource")).isEqualTo(RENAME_ATTEMPTS_SOURCE);
        assertThat(compact("taskIdReSource")).isEqualTo(TASK_ID_RE_SOURCE);
        assertThat(compact("subIdReSource")).isEqualTo(SUB_ID_RE_SOURCE);
        assertThat(compact("ttlSource")).isEqualTo(TTL_SOURCE);
        assertThat(compact("intentColumnsSource")).isEqualTo(INTENT_COLUMNS_SOURCE);
        assertThat(compact("intentYesValuesSource")).isEqualTo(INTENT_YES_VALUES_SOURCE);
        assertThat(compact("intentValueCountsMaxSource")).isEqualTo(INTENT_VALUE_COUNTS_MAX_SOURCE);
        assertThat(compact("rowNumberSource")).isEqualTo(ROW_NUMBER_SOURCE);
        assertThat(compact("textsExportsSource")).isEqualTo(TEXTS_EXPORTS_SOURCE);
        assertThat(compact("workbookExportsSource")).isEqualTo(WORKBOOK_EXPORTS_SOURCE);
        assertThat(compact("readCsvSource")).isEqualTo(READ_CSV_SOURCE);
        assertThat(compact("guessSepSource")).isEqualTo(GUESS_SEP_SOURCE);
        assertThat(compact("dsvRawCellSource")).isEqualTo(DSV_RAW_CELL_SOURCE);
        assertThat(compact("dsvQuoteStripSource")).isEqualTo(DSV_QUOTE_STRIP_SOURCE);
        assertThat(compact("dsvTailCellSource")).isEqualTo(DSV_TAIL_CELL_SOURCE);
        assertThat(compact("readPlaintextSource")).isEqualTo(READ_PLAINTEXT_SOURCE);
        assertThat(compact("xlmlSniffSource")).isEqualTo(XLML_SNIFF_SOURCE);
        assertThat(compact("checksExportsSource")).isEqualTo(CHECKS_EXPORTS_SOURCE);
        assertThat(compact("exactPairLimitSource")).isEqualTo(EXACT_PAIR_LIMIT_SOURCE);
        assertThat(compact("histBinSource")).isEqualTo(HIST_BIN_SOURCE);
        assertThat(compact("buildDatasetSource")).isEqualTo(BUILD_DATASET_SOURCE);
        assertThat(compact("cosineToRowsSource")).isEqualTo(COSINE_TO_ROWS_SOURCE);
        assertThat(compact("cosineOfRowsSource")).isEqualTo(COSINE_OF_ROWS_SOURCE);
        assertThat(compact("normalizeVectorSource")).isEqualTo(NORMALIZE_VECTOR_SOURCE);
        assertThat(compact("quantileSource")).isEqualTo(QUANTILE_SOURCE);
        assertThat(compact("describeSortedSource")).isEqualTo(DESCRIBE_SORTED_SOURCE);
        assertThat(compact("describeValuesSource")).isEqualTo(DESCRIBE_VALUES_SOURCE);
        assertThat(compact("fineHistogramSource")).isEqualTo(FINE_HISTOGRAM_SOURCE);
        assertThat(compact("histogramIndexSource")).isEqualTo(HISTOGRAM_INDEX_SOURCE);
        assertThat(compact("round4Source")).isEqualTo(ROUND4_SOURCE);
        assertThat(compact("aggregatesSource")).isEqualTo(AGGREGATES_SOURCE);
        assertThat(compact("statusLabelsSource")).isEqualTo(STATUS_LABELS_SOURCE);
        assertThat(compact("nearestCombosSource")).isEqualTo(NEAREST_COMBOS_SOURCE);
        assertThat(compact("rankIdsSource")).isEqualTo(RANK_IDS_SOURCE);
        assertThat(compact("compareForSource")).isEqualTo(COMPARE_FOR_SOURCE);
        assertThat(compact("judgeSource")).isEqualTo(JUDGE_SOURCE);
        assertThat(compact("topListSource")).isEqualTo(TOPLIST_SOURCE);
        assertThat(compact("equivalenceIndexSource")).isEqualTo(EQUIVALENCE_INDEX_SOURCE);
        assertThat(compact("groupOfSource")).isEqualTo(GROUP_OF_SOURCE);
        assertThat(compact("parseEquivalenceTextSource")).isEqualTo(PARSE_EQUIVALENCE_TEXT_SOURCE);
        assertThat(compact("suggestEquivalenceByNameSource")).isEqualTo(SUGGEST_EQUIVALENCE_BY_NAME_SOURCE);
        assertThat(compact("normalizeRunParamsSource")).isEqualTo(NORMALIZE_RUN_PARAMS_SOURCE);
        assertThat(compact("splittableColumnsSource")).isEqualTo(SPLITTABLE_COLUMNS_SOURCE);
        assertThat(compact("placeholderReSource")).isEqualTo(PLACEHOLDER_RE_SOURCE);
        assertThat(compact("textChecksSource")).isEqualTo(TEXT_CHECKS_SOURCE);
        assertThat(compact("tiersSource")).isEqualTo(TIERS_SOURCE);
        assertThat(compact("tierLabelsSource")).isEqualTo(TIER_LABELS_SOURCE);
        assertThat(compact("diagnosesSource")).isEqualTo(DIAGNOSES_SOURCE);
        assertThat(compact("evidenceTypesSource")).isEqualTo(EVIDENCE_TYPES_SOURCE);
        assertThat(compact("evidenceLabelsSource")).isEqualTo(EVIDENCE_LABELS_SOURCE);
        assertThat(compact("maxEvidenceSource")).isEqualTo(MAX_EVIDENCE_SOURCE);
        assertThat(compact("sharedTextMinIdsSource")).isEqualTo(SHARED_TEXT_MIN_IDS_SOURCE);
        assertThat(compact("idTiersSource")).isEqualTo(ID_TIERS_SOURCE);
        assertThat(compact("maxConfusedWithSource")).isEqualTo(MAX_CONFUSED_WITH_SOURCE);
        assertThat(compact("buildPairsSource")).isEqualTo(BUILD_PAIRS_SOURCE);
        assertThat(compact("summarizeJudgedSource")).isEqualTo(SUMMARIZE_JUDGED_SOURCE);
        assertThat(compact("byIdAccuracySource")).isEqualTo(BY_ID_ACCURACY_SOURCE);
        assertThat(compact("idTierOfSource")).isEqualTo(ID_TIER_OF_SOURCE);
        assertThat(compact("idTierLabelSource")).isEqualTo(ID_TIER_LABEL_SOURCE);
        assertThat(compact("idHealthSource")).isEqualTo(ID_HEALTH_SOURCE);
        assertThat(compact("wrongByRankSource")).isEqualTo(WRONG_BY_RANK_SOURCE);
        assertThat(compact("runChecksSource")).isEqualTo(RUN_CHECKS_SOURCE);
        assertThat(compact("openMatrixWriterSource")).isEqualTo(OPEN_MATRIX_WRITER_SOURCE);
        assertThat(compact("severitiesSource")).isEqualTo(SEVERITIES_SOURCE);
        assertThat(compact("severityLabelsSource")).isEqualTo(SEVERITY_LABELS_SOURCE);
        assertThat(compact("pctSource")).isEqualTo(PCT_SOURCE);
        assertThat(compact("directionTextSource")).isEqualTo(DIRECTION_TEXT_SOURCE);
        assertThat(compact("conflictTextSource")).isEqualTo(CONFLICT_TEXT_SOURCE);
        assertThat(compact("evidenceTextSource")).isEqualTo(EVIDENCE_TEXT_SOURCE);
        assertThat(compact("byIdColumnsSource")).isEqualTo(BY_ID_COLUMNS_SOURCE);
        assertThat(compact("detailColumnsSource")).isEqualTo(DETAIL_COLUMNS_SOURCE);
        assertThat(compact("toCsvSource")).isEqualTo(TO_CSV_SOURCE);
        assertThat(compact("evaluateExportsSource")).isEqualTo(EVALUATE_EXPORTS_SOURCE);
        assertThat(compact("colsSource")).isEqualTo(COLS_SOURCE);
        assertThat(compact("idSepSource")).isEqualTo(ID_SEP_SOURCE);
        assertThat(compact("parseTestsetSource")).isEqualTo(PARSE_TESTSET_SOURCE);
        assertThat(compact("runEvaluateSource")).isEqualTo(RUN_EVALUATE_SOURCE);
        assertThat(compact("rejectionSweepSource")).isEqualTo(REJECTION_SWEEP_SOURCE);
        assertThat(compact("evaluateDetailColumnsSource")).isEqualTo(EVALUATE_DETAIL_COLUMNS_SOURCE);
        // E 段（embed.js，批次 V5）：二十六条源码表达式 + 两条「出现次数」
        assertThat(compact("embedExportsSource")).isEqualTo(EMBED_EXPORTS_SOURCE);
        assertThat(compact("embedSegmentSizeSource")).isEqualTo(EMBED_SEGMENT_SIZE_SOURCE);
        assertThat(compact("embedErrorClassSource")).isEqualTo(EMBED_ERROR_CLASS_SOURCE);
        assertThat(compact("embedSegmentHashSource")).isEqualTo(EMBED_SEGMENT_HASH_SOURCE);
        assertThat(compact("embedSegFileSource")).isEqualTo(EMBED_SEG_FILE_SOURCE);
        assertThat(compact("embedAllSignatureSource")).isEqualTo(EMBED_ALL_SIGNATURE_SOURCE);
        assertThat(compact("embedDisabledSource")).isEqualTo(EMBED_DISABLED_SOURCE);
        assertThat(compact("embedCancelledSource")).isEqualTo(EMBED_CANCELLED_SOURCE);
        assertThat(compact("embedCheckCancelSource")).isEqualTo(EMBED_CHECK_CANCEL_SOURCE);
        assertThat(compact("embedSegmentLoopSource")).isEqualTo(EMBED_SEGMENT_LOOP_SOURCE);
        assertThat(compact("embedReportSource")).isEqualTo(EMBED_REPORT_SOURCE);
        assertThat(compact("embedResumeGuardSource")).isEqualTo(EMBED_RESUME_GUARD_SOURCE);
        assertThat(compact("embedFetchSource")).isEqualTo(EMBED_FETCH_SOURCE);
        assertThat(compact("embedFailedGuardSource")).isEqualTo(EMBED_FAILED_GUARD_SOURCE);
        assertThat(compact("embedSavedShapeSource")).isEqualTo(EMBED_SAVED_SHAPE_SOURCE);
        assertThat(compact("embedRowsFillSource")).isEqualTo(EMBED_ROWS_FILL_SOURCE);
        assertThat(compact("embedHitRowsSource")).isEqualTo(EMBED_HIT_ROWS_SOURCE);
        assertThat(compact("embedDimGuardSource")).isEqualTo(EMBED_DIM_GUARD_SOURCE);
        assertThat(compact("embedConsistencySource")).isEqualTo(EMBED_CONSISTENCY_SOURCE);
        assertThat(compact("embedInconsistentSource")).isEqualTo(EMBED_INCONSISTENT_SOURCE);
        assertThat(compact("embedMetaSource")).isEqualTo(EMBED_META_SOURCE);
        assertThat(compact("embedQueriesSignatureSource")).isEqualTo(EMBED_QUERIES_SIGNATURE_SOURCE);
        assertThat(compact("embedQueriesDimGuardSource")).isEqualTo(EMBED_QUERIES_DIM_GUARD_SOURCE);
        assertThat(compact("embedQueriesLoopSource")).isEqualTo(EMBED_QUERIES_LOOP_SOURCE);
        assertThat(compact("embedQueriesRowsGuardSource")).isEqualTo(EMBED_QUERIES_ROWS_GUARD_SOURCE);
        assertThat(compact("embedQueriesReturnSource")).isEqualTo(EMBED_QUERIES_RETURN_SOURCE);
        assertThat(compact("embedDisabledCountSource")).isEqualTo(EMBED_DISABLED_COUNT_SOURCE);
        assertThat(compact("embedCancelledCountSource")).isEqualTo(EMBED_CANCELLED_COUNT_SOURCE);
        assertThat(compact("workerRequireMainSource")).isEqualTo(WORKER_REQUIRE_MAIN_SOURCE);
        assertThat(compact("workerArgvSource")).isEqualTo(WORKER_ARGV_SOURCE);
        assertThat(compact("workerSendGuardSource")).isEqualTo(WORKER_SEND_GUARD_SOURCE);
        assertThat(compact("workerRunMissingSource")).isEqualTo(WORKER_RUN_MISSING_SOURCE);
        assertThat(compact("workerIncompleteSource")).isEqualTo(WORKER_INCOMPLETE_SOURCE);
        assertThat(compact("workerGroupsSource")).isEqualTo(WORKER_GROUPS_SOURCE);
        assertThat(compact("workerRunningSource")).isEqualTo(WORKER_RUNNING_SOURCE);
        assertThat(compact("workerExcludedSource")).isEqualTo(WORKER_EXCLUDED_SOURCE);
        assertThat(compact("workerDatasetSource")).isEqualTo(WORKER_DATASET_SOURCE);
        assertThat(compact("workerLastSentSource")).isEqualTo(WORKER_LAST_SENT_SOURCE);
        assertThat(compact("workerNowSource")).isEqualTo(WORKER_NOW_SOURCE);
        assertThat(compact("workerThrottleSource")).isEqualTo(WORKER_THROTTLE_SOURCE);
        assertThat(compact("workerEvaluateBranchSource")).isEqualTo(WORKER_EVALUATE_BRANCH_SOURCE);
        assertThat(compact("workerTestsetReadSource")).isEqualTo(WORKER_TESTSET_READ_SOURCE);
        assertThat(compact("workerTestsetGuardSource")).isEqualTo(WORKER_TESTSET_GUARD_SOURCE);
        assertThat(compact("workerRunEvaluateSource")).isEqualTo(WORKER_RUN_EVALUATE_SOURCE);
        assertThat(compact("workerMatrixCommentSource")).isEqualTo(WORKER_MATRIX_COMMENT_SOURCE);
        assertThat(compact("workerMatrixTriStateSource")).isEqualTo(WORKER_MATRIX_TRI_STATE_SOURCE);
        assertThat(compact("workerRunChecksSource")).isEqualTo(WORKER_RUN_CHECKS_SOURCE);
        assertThat(compact("workerMkdirSource")).isEqualTo(WORKER_MKDIR_SOURCE);
        assertThat(compact("workerDetailLoopSource")).isEqualTo(WORKER_DETAIL_LOOP_SOURCE);
        assertThat(compact("workerDoneSource")).isEqualTo(WORKER_DONE_SOURCE);
        assertThat(compact("workerDisconnectSource")).isEqualTo(WORKER_DISCONNECT_SOURCE);
        assertThat(compact("workerUsageGuardSource")).isEqualTo(WORKER_USAGE_GUARD_SOURCE);
        assertThat(compact("workerDoneExitSource")).isEqualTo(WORKER_DONE_EXIT_SOURCE);
        assertThat(compact("workerFailedGuardSource")).isEqualTo(WORKER_FAILED_GUARD_SOURCE);
        assertThat(compact("workerFailedSource")).isEqualTo(WORKER_FAILED_SOURCE);
        assertThat(compact("workerInnerCatchSource")).isEqualTo(WORKER_INNER_CATCH_SOURCE);
        assertThat(compact("workerErrorExitSource")).isEqualTo(WORKER_ERROR_EXIT_SOURCE);
        assertThat(compact("workerExportsSource")).isEqualTo(WORKER_EXPORTS_SOURCE);
        assertThat(compact("workerPidSource")).isEqualTo(WORKER_PID_SOURCE);
        assertThat(compact("workerDetailCountsInitSource")).isEqualTo(WORKER_DETAIL_COUNTS_INIT_SOURCE);
        assertThat(loadGolden().path("fixedNow").asText()).isEqualTo(FIXED_NOW);
        assertThat(scalar("fixedMillis")).isEqualTo(FIXED_MILLIS);
        assertThat(scalar("randomByte")).isEqualTo(RANDOM_BYTE & 0xFF);
        assertThat(scalar("ttlMs")).isEqualTo(TTL_MS);
        // Java 侧的对应量
        assertThat(VectorQaIds.TASK_ID.pattern()).isEqualTo(JAVA_TASK_ID_PATTERN);
        assertThat(VectorQaIds.SUB_ID.pattern()).isEqualTo(JAVA_SUB_ID_PATTERN);
        assertThat(VectorQaIds.RANDOM_BYTES).as("newId 的随机字节数 = crypto.randomBytes(3)").isEqualTo(3);
        assertThat(VectorQaStore.TTL_MS).isEqualTo(TTL_MS);
        assertThat(VectorQaStore.RENAME_ATTEMPTS).as("renameWithRetry 的 attempts 默认值").isEqualTo(5);
        assertThat(VectorQaConfig.INTENT_COLUMNS).containsExactly("是否为意图", "是否意图");
        assertThat(VectorQaConfig.INTENT_YES_VALUES)
                .containsExactly("是", "Y", "y", "Yes", "yes", "YES", "TRUE", "true", "1");
        assertThat(VectorQaConfig.INTENT_VALUE_COUNTS_MAX).isEqualTo(20);
        assertThat(VectorQaTexts.ROW_NUMBER_OFFSET).as("表头算第 1 行 ⇒ 数据行号 = 下标 + 2").isEqualTo(2);
        assertThat(VectorQaTexts.REASON_EMPTY_ID).isEqualTo("ID 为空");
        assertThat(VectorQaCsv.SNIFF_LIMIT).as("guessSep 与 opening 嗅探的窗口宽度").isEqualTo(1024);
        assertThat(VectorQaCsv.DEFAULT_SHEET_NAME).isEqualTo("Sheet1");
        assertThat(VectorQaCsv.HTML_NO_TABLE_MESSAGE).isEqualTo("Invalid HTML: could not find <table>");
        // ⚠ 顺序就是结果：JS 对象整数键升序遍历 ⇒ 9, 44, 59, 124；权重与之同序配对
        assertThat(VectorQaCsv.SEPARATOR_CODES).containsExactly(0x09, 0x2C, 0x3B, 0x7C);
        assertThat(VectorQaCsv.SEPARATOR_WEIGHTS).containsExactly(2, 3, 1, 0);
        assertThat(VectorQaCsv.HTML_TAGS)
                .containsExactly("html", "table", "head", "meta", "script", "style", "div");
        assertThat(VectorQaMaths.EXACT_PAIR_LIMIT).as("精确 / 近似分位数的分界").isEqualTo(30_000_000L);
        assertThat(VectorQaMaths.HIST_BIN).isEqualTo(0.02d);
        assertThat(VectorQaMaths.HIST_BINS).as("HIST_BINS 由 HIST_BIN 算出，不是写死的 100").isEqualTo(100);
        assertThat(VectorQaMaths.FINE_BINS).isEqualTo(20001);
        assertThat(VectorQaMaths.FINE_SCALE).isEqualTo(10000);
        assertThat(VectorQaChecks.AGGREGATES).containsExactly("max", "topkMean", "vote");
        // ⚠ 键序即插入序：前端按这个序渲染状态图例
        assertThat(VectorQaChecks.STATUS_LABELS.keySet())
                .containsExactly("correct", "wrong", "indistinguishable", "not_evaluable");
        assertThat(VectorQaChecks.STATUS_LABELS.values())
                .containsExactly("正确", "误判", "无法区分", "无法评测");
        assertThat(VectorQaEquivalence.UNKNOWN_IDS_SHOWN).as("未知 ID 告警最多列 20 个").isEqualTo(20);
        assertThat(VectorQaEquivalence.UNKNOWN_IDS_MORE).as("超出时的后缀，前面带一个空格").isEqualTo(" …");
        assertThat(VectorQaRunParams.PARAM_KEYS).as("15 个参数键的顺序就是契约").hasSize(15);
        assertThat(VectorQaRunParams.ERROR_NO_LIBRARY_FIELDS).isEqualTo("候选库至少勾选 1 个字段");
        assertThat(VectorQaRunParams.ERROR_OUTLIER_GAP_ORDER)
                .isEqualTo("离群文本分级：「较明显」的差值不能大于「明显」的差值");
        assertThat(VectorQaRunParams.ERROR_NO_SPLITTABLE).isEqualTo(
                "没有配置分隔符的字段，无法做列内留一法：请「复制为新任务」并为作查询的字段配置分隔符");
        assertThat(VectorQaRunParams.ERROR_UNSPLITTABLE_QUERY_PREFIX)
                .isEqualTo("查询字段须配置分隔符（留一法在列内比较，一格要能拆出多条文本）：");
        assertThat(VectorQaRunParams.ERROR_NO_QUERY_FIELDS).isEqualTo("查询至少勾选 1 个字段");
        // ⚠ 比的是**整行原文里含不含这段正则**，不是比两个正则相等：Node 那行还带行尾注释，
        // 而字符类里的全角 Ｘ(U+FF38) / ｘ(U+FF58) 少一个，语料只有 placeholderFourCharacterFormsAllMatch
        // 一例照得到 ⇒ 这条机械抽取串是该口径的**主**防线
        assertThat(PLACEHOLDER_RE_SOURCE)
                .as("Node 的 PLACEHOLDER_RE 那一行必须原样包含 Java 侧的正则文本")
                .contains("/" + VectorQaTextChecks.PLACEHOLDER_PATTERN + "/");
        assertThat(TEXT_CHECKS_SOURCE)
                .as("textChecks 全函数体必须原样包含三处口径的关键写法")
                .contains("if ((rec.fieldCounts || {})[f.column]) return;")
                .contains("const col = t.fields.find((c) => thinSet.has(c));")
                .contains("if (PLACEHOLDER_RE.test(t.text))");
        assertThat(VectorQaTextChecks.REASON_PLACEHOLDER).isEqualTo("placeholder");
        assertThat(VectorQaTextChecks.REASON_SAME_AS_NAME).isEqualTo("same_as_name");
        assertThat(VectorQaTextChecks.REASON_SHORT).isEqualTo("short");
        assertThat(VectorQaTextChecks.LABEL_PLACEHOLDER).isEqualTo("占位词（未向量化）");
        assertThat(VectorQaTextChecks.LABEL_SAME_AS_NAME).isEqualTo("与功能名称相同");
        assertThat(VectorQaTextChecks.shortLabel(8)).as("`少于 ${minTextLength} 字` 的 Java 拼法")
                .isEqualTo("少于 8 字");
        assertThat(JsObjectKeys.MAX_ARRAY_INDEX).as("2^32 - 2：4294967295 不是数组索引")
                .isEqualTo(4_294_967_294L);
        // ⚠ TIERS 的**顺序**就是 `_sort[0]`（TIERS.indexOf(tier)）⇒ 换序会直接改掉 ID 对的排序
        assertThat(VectorQaPairs.TIERS).containsExactly("must", "suggest", "optional");
        assertThat(VectorQaPairs.TIER_LABELS.keySet()).containsExactlyElementsOf(VectorQaPairs.TIERS);
        assertThat(VectorQaPairs.TIER_LABELS.values())
                .containsExactly("必须处理", "建议处理", "酌情处理");
        // ⚠ DIAGNOSES 的键序即优先级（Node 注释：每对只取第一个命中的）
        assertThat(VectorQaPairs.DIAGNOSES.keySet()).containsExactly(
                "identical", "indistinguishable", "mutual", "oneWay", "lowMargin");
        assertThat(VectorQaPairs.DIAGNOSES.get("identical").label()).isEqualTo("完全相同文本");
        assertThat(VectorQaPairs.DIAGNOSES.get("lowMargin").action()).isEqualTo("补充有区分度的说法");
        assertThat(VectorQaPairs.EVIDENCE_TYPES)
                .containsExactly("identical", "indistinguishable", "wrong", "lowMargin");
        assertThat(VectorQaPairs.EVIDENCE_LABELS.keySet())
                .containsExactlyElementsOf(VectorQaPairs.EVIDENCE_TYPES);
        assertThat(VectorQaPairs.EVIDENCE_LABELS.values())
                .containsExactly("完全相同", "无法区分", "误判", "领先幅度偏低");
        assertThat(VectorQaPairs.MAX_EVIDENCE).as("evidence 的截断长度，evidenceTotal 不截").isEqualTo(10);
        assertThat(VectorQaPairs.SHARED_TEXT_MIN_IDS).as("共用文本单独列出的门槛（>= 不是 >）").isEqualTo(3);
        // ⚠ ID_TIERS 与 TIERS 是两套完全不同的分级，顺序就是 idHealth().tiers 的键序
        assertThat(VectorQaPairs.ID_TIERS).containsExactly("zero", "low", "partial", "full", "none");
        assertThat(VectorQaPairs.MAX_CONFUSED_WITH).isEqualTo(3);
        assertThat(VectorQaPairs.TIER_LABEL_LOW_PREFIX).isEqualTo("准确率低于 ");
        assertThat(VectorQaPairs.TIER_LABEL_LOW_SUFFIX).isEqualTo("%");
        // ⚠ 机械抽取串必须原样包含三处最容易写错的口径
        assertThat(BUILD_PAIRS_SOURCE)
                .as("buildPairs 全函数体必须原样包含四处口径的关键写法")
                .contains("if (ids.length < 2 || ids.every((id) => groupOf(eqIndex, ids[0]).has(id))) return;")
                .contains("if (ids.length >= SHARED_TEXT_MIN_IDS) {")
                .contains("const [ia, ib] = heavier(d[0], d[1]) > 0 ? [1, 0] : [0, 1];")
                .contains("if (r.text === r.bestOtherText) return;")
                .contains("rows.forEach((r) => { delete r._sort;");
        assertThat(SUMMARIZE_JUDGED_SOURCE)
                .as("summarizeJudged 的三个比率是裸除法，且 topkHits **没有** topK 真值前置")
                .contains("accuracy: evaluated.length ? correct / evaluated.length : null,")
                .contains("const topkHits = evaluated.filter((r) => r.rank !== null && r.rank <= topK).length;");
        assertThat(BY_ID_ACCURACY_SOURCE)
                .as("byIdAccuracy 的条件键与真值前置都在这一行")
                .contains("if (topK && r.rank !== null && r.rank <= topK) e.topkHits++;")
                .contains("...(topK ? { topkHits: e.topkHits } : {}),")
                .contains("accuracy: e.evaluated ? round4(e.correct / e.evaluated) : null,");
        assertThat(ID_HEALTH_SOURCE)
                .as("idHealth 调 byIdAccuracy 时**少一个实参** ⇒ 产物永远没有 topkHits 键")
                .contains("const out = byIdAccuracy(rows, names, (r) => [r.id]).map((r) => {")
                .contains("if ((r.status !== 'wrong' && r.status !== 'indistinguishable') || r.bestOtherId === null) return;")
                .contains("const tiers = Object.fromEntries(ID_TIERS.map((t) => [t, out.filter((r) => r.tier === t).length]));");
        assertThat(WRONG_BY_RANK_SOURCE)
                .as("wrongByRank 的 beyondTopK 门槛是 Math.max(2, topK)")
                .contains("beyondTopK: wrong.filter((r) => r.rank > Math.max(2, topK)).length,");
        assertThat(ID_TIER_LABEL_SOURCE)
                .as("idTierLabel 的 low 那一支是模板串")
                .contains("low: `准确率低于 ${lowPct}%`");
    }

    // ── 确定性接缝 ──

    /** 钉死的随机源：恒 {@code ab ab ab} ⇒ ID 尾巴恒 {@code ababab}。 */
    public static Supplier<byte[]> fixedRandom() {
        return () -> new byte[]{RANDOM_BYTE, RANDOM_BYTE, RANDOM_BYTE};
    }

    /**
     * 会「走表」的随机源：最后一个字节按调用次数与 {@code 0xab} 异或
     * （第 1 次 ⇒ {@code ababaa}）。与生成器的 {@code withTickingRandom} 逐字对应，
     * 只给 {@code cloneTask} 那例用——固定随机源会让副本 ID 与原任务撞车。
     */
    public static Supplier<byte[]> tickingRandom() {
        AtomicInteger tick = new AtomicInteger();
        return () -> {
            byte[] bytes = {RANDOM_BYTE, RANDOM_BYTE, RANDOM_BYTE};
            bytes[bytes.length - 1] = (byte) (RANDOM_BYTE ^ (tick.incrementAndGet() & 0xff));
            return bytes;
        };
    }

    /** 时钟钉在 {@link #FIXED_MILLIS}、随机源钉死的 store（对拍用）。 */
    public static VectorQaStore store(Path root) {
        return new VectorQaStore(root, () -> FIXED_MILLIS, fixedRandom());
    }

    /** 同上，但随机源会走表（{@code cloneTask} 那例）。 */
    public static VectorQaStore tickingStore(Path root) {
        return new VectorQaStore(root, () -> FIXED_MILLIS, tickingRandom());
    }

    /**
     * 相对根目录的 posix 斜杠串，对应生成器的 {@code rel()}。
     *
     * <p>golden 里所有路径都是这个形式 ⇒ 与机器、与临时目录的具体位置都无关。
     */
    public static String rel(Path root, Path target) {
        if (root.equals(target)) {
            return "";
        }
        return root.relativize(target).toString().replace('\\', '/');
    }

    /**
     * 行里的一个分量：{@code args} 里数值一律 JSON 可往返，而 {@code -0} / {@code NaN} /
     * {@code Infinity} 经 {@code JSON.stringify} 会分别变成 {@code 0} / {@code null} /
     * {@code null}（f32 的符号位与 NaN 都会丢），所以生成器把这三个写成<b>字符串</b>。
     * JS 的 {@code Number(str)} 与 {@code Double.parseDouble(str)} 对这三个串给出同一个 double。
     */
    public static double component(JsonNode value) {
        return value.isTextual() ? Double.parseDouble(value.asText()) : value.doubleValue();
    }

    /** {@code args.rows} → {@code List<double[]>}（{@code null} 行原样保留，用来钉维度校验的文案）。 */
    public static List<double[]> rows(JsonNode args) {
        List<double[]> rows = new ArrayList<>();
        JsonNode node = args.path("rows");
        if (!node.isArray()) {
            return rows;
        }
        for (JsonNode row : node) {
            if (!row.isArray()) {
                rows.add(null);
                continue;
            }
            double[] vector = new double[row.size()];
            for (int index = 0; index < vector.length; index++) {
                vector[index] = component(row.get(index));
            }
            rows.add(vector);
        }
        return rows;
    }

    /** {@code args.texts} → {@code List<String>}（缺失时是空表，不是 null）。 */
    public static List<String> texts(JsonNode args) {
        List<String> texts = new ArrayList<>();
        args.path("texts").forEach(item -> texts.add(item.asText()));
        return texts;
    }

    // ── 建任务的公共夹具（对应生成器里的 createIn）──

    /**
     * {@code task.createTaskWritesCompactJson} 的 args —— 也就是生成器 {@code createIn} 的
     * 那四个默认值（{@code fileName} / {@code contentBase64} / {@code sheets} /
     * {@code suggestedConfig}）。
     *
     * <p>只从这里取默认值，是为了不在 Java 侧再抄一份假 xlsx 与工作表：默认值一变，
     * 那条 golden 用例的产物就变、逐字对拍立刻红。
     */
    public static JsonNode createDefaults() {
        return args("task", "createTaskWritesCompactJson");
    }

    /**
     * 在 {@code root} 下建一个任务，对应生成器的 {@code createIn(dir, overrides)}。
     *
     * <p>合并口径与 Node 的 {@code Object.assign({fileName, buffer, sheets, suggestedConfig},
     * overrides)} 逐字对应：<b>只有这四样</b>有默认值，{@code name} / {@code now} /
     * {@code config} 一律以 {@code overrides} 为准（缺就是缺，不从默认里捡）——
     * 否则 {@code cloneTask} 那例的任务名会被默认值顶掉，副本名也就跟着错。
     *
     * <p>⚠ Node 的 {@code createTask} 只往 {@code dataRoot()} 写，所以生成器是「先建在真实根下、
     * 再 {@code renameSync} 搬进沙箱」；Java 的根是构造参数，直接建在沙箱里即可，
     * 两边的<b>可观察产物</b>（task.json 文本、目录清单、sha256）完全一致。
     */
    public static ObjectNode createIn(Path root, JsonNode overrides) {
        JsonNode base = createDefaults();
        String fileName = text(overrides, "fileName", base.path("fileName").asText());
        byte[] buffer = Base64.getDecoder()
                .decode(text(overrides, "contentBase64", base.path("contentBase64").asText()));
        JsonNode sheets = overrides.has("sheets") ? overrides.get("sheets") : base.get("sheets");
        JsonNode suggested = overrides.has("suggestedConfig")
                ? overrides.get("suggestedConfig") : base.get("suggestedConfig");
        String name = overrides.path("name").isTextual() ? overrides.path("name").asText() : null;
        Long now = overrides.has("now") ? overrides.get("now").asLong() : null;
        return store(root).createTask(new VectorQaStore.NewTask(
                fileName, buffer, sheets, suggested, name, overrides.get("config"), now));
    }

    /** {@code overrides[field]}，缺失或为 JSON null 时回落成 {@code fallback}。 */
    public static String text(JsonNode overrides, String field, String fallback) {
        JsonNode value = overrides.path(field);
        return value.isTextual() ? value.asText() : fallback;
    }

    /** {@code fs.readdirSync(dir).sort()} 的等价物（数组，跨平台可比）。 */
    public static ArrayNode sortedListing(Path dir) {
        List<String> names = new ArrayList<>();
        try (Stream<Path> entries = Files.list(dir)) {
            entries.forEach(entry -> names.add(entry.getFileName().toString()));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        Collections.sort(names);
        ArrayNode out = Json.arr();
        names.forEach(out::add);
        return out;
    }

    /** {@code Object.keys(node)}：键序本身就是要对拍的产物之一。 */
    public static ArrayNode keyOrder(JsonNode node) {
        ArrayNode out = Json.arr();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    private static String messageOf(Throwable thrown) {
        Throwable cursor = thrown;
        while (cursor.getMessage() == null && cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor.getMessage();
    }

    // ── D 段（texts.js）的入参还原 ──

    /**
     * {@code args.sheets} → 表清单。JSON {@code null} ⇒ Java {@code null}
     * （Node 的 {@code suggestConfig(null)} 走 {@code (sheets || [])}）。
     */
    public static List<VectorQaSheet> sheets(JsonNode args) {
        JsonNode node = args.get("sheets");
        if (node == null || node.isNull()) {
            return null;
        }
        List<VectorQaSheet> out = new ArrayList<>();
        node.forEach(item -> out.add(VectorQaSheet.fromJson(item)));
        return out;
    }

    /** {@code args.sheet} → 单张表；JSON {@code null} ⇒ {@code null}（{@code getSheet} 没找到的情形）。 */
    public static VectorQaSheet sheet(JsonNode args) {
        return VectorQaSheet.fromJson(args.get("sheet"));
    }

    /**
     * {@code args[field]} 先过一遍 {@link VectorQaConfig#normalize} 再喂给被测方法。
     *
     * <p>这不是偷懒：路由层（{@code routes/vector-qa.js} 的 {@code putConfig} /
     * {@code putIntent}）就是「先归一化、再校验」，所以 golden 的 {@code args.config}
     * 记的是<b>原始</b>入参，两侧都归一化一次 ⇒ 归一化本身的偏差也会在这一步暴露。
     */
    public static VectorQaConfig normalized(JsonNode args, String field) {
        return VectorQaConfig.normalize(args.get(field));
    }

    /** {@code args.sheet} + {@code args.config} → 抽取结果（D2 段大多数用例的第一步）。 */
    public static VectorQaTexts.Extracted extracted(JsonNode args) {
        return VectorQaTexts.extractTexts(sheet(args), normalized(args, "config"));
    }

    /** {@code args.separators}：JSON {@code null} ⇒ Java {@code null}（{@code separators || []} 两支都要能走）。 */
    public static List<String> separators(JsonNode args) {
        return stringListOrNull(args.get("separators"));
    }

    /** {@code args.drop}：JSON {@code null} ⇒ Java {@code null}（Node 的 {@code new Set(ids || [])}）。 */
    public static List<String> drop(JsonNode args) {
        return stringListOrNull(args.get("drop"));
    }

    private static List<String> stringListOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    /**
     * {@code args.value}：{@code omitValue:true} 时还原成 JS 的 {@code undefined}
     * （JSON 装不下 {@code undefined}，纪律见 docs/05 §7.1 的纪律 7）。
     */
    public static JsonNode value(JsonNode args) {
        if (args.path("omitValue").asBoolean(false)) {
            return MissingNode.getInstance();
        }
        JsonNode node = args.get("value");
        return node == null ? MissingNode.getInstance() : node;
    }

    /** {@code List<String>} → JSON 字符串数组（对拍产物用）。 */
    public static ArrayNode strings(List<String> values) {
        ArrayNode out = Json.arr();
        values.forEach(out::add);
        return out;
    }

    // ── C 段（workbook.js 的 CSV 通道）的入参还原 ──

    /**
     * {@code args.text} → CSV 原文（走 Node 的 {@code String(buffer || '')} 那一支）。
     *
     * @return 原文；这条用例不是文本通道时返回 {@code null}
     */
    public static String csvText(JsonNode args) {
        JsonNode node = args.get("text");
        return node == null || node.isNull() ? null : node.asText();
    }

    /** {@code args.bytes} → UTF-8 字节（走 Node 的 {@code Buffer.isBuffer} 那一支）。 */
    public static byte[] csvBytes(JsonNode args) {
        JsonNode node = args.get("bytes");
        if (node == null || node.isNull()) {
            return null;
        }
        byte[] out = new byte[node.size()];
        for (int index = 0; index < node.size(); index += 1) {
            out[index] = (byte) node.get(index).intValue();
        }
        return out;
    }

    /**
     * {@code args.nonString} → Java 侧的等价入参。
     *
     * <p>Node 的 {@code String(buffer || '')} 把所有假值都折成空串，所以 {@code 'null'} 与
     * {@code 'zero'} 在 Java 侧都还原成 {@code null}（{@link VectorQaCsv#readCsvText} 再折成空串）。
     * 数字 / 数组 / 对象的强转是 Node 侧的死代码（路由永远传 Buffer），按纪律 8 不进 golden。
     */
    public static String csvNonString(JsonNode args) {
        JsonNode node = args.get("nonString");
        if (node == null || node.isNull()) {
            return null;
        }
        String kind = node.asText();
        assertThat(kind).as("golden 只钉假值两支").isIn("null", "zero");
        return null;
    }

    /**
     * {@code args} → 工作簿，把 Node 的三种「坏 workbook」分开还原：
     * {@code {workbook: null}} ⇒ Java {@code null}（Node 读 {@code .sheets} 抛 TypeError）；
     * {@code {workbook: {}}} ⇒ {@code sheets} 为 {@code null} 的工作簿（Node 读到 {@code undefined}）；
     * {@code {sheets: [...]}} ⇒ 正常表清单。
     */
    public static VectorQaWorkbook csvWorkbook(JsonNode args) {
        JsonNode workbook = args.get("workbook");
        if (workbook != null && workbook.isNull()) {
            return null;
        }
        if (workbook != null) {
            return new VectorQaWorkbook(workbook.has("sheets") ? sheets(workbook) : null);
        }
        return new VectorQaWorkbook(sheets(args));
    }

    /** {@code args.query} → {@code getSheet} 的表名；JSON {@code null} ⇒ JS 的 {@code undefined}。 */
    public static String csvQuery(JsonNode args) {
        JsonNode node = args.get("query");
        return node == null || node.isNull() ? null : node.asText();
    }

    // ── F 段（checks.js 的数值核）的入参还原与产物编码 ──

    /**
     * {@code args.rows} → {@code List<float[]>}。
     *
     * <p>⚠ 生成器记的是<b>「float32 精确值」的 double 字面量</b>（每行先真的过一遍
     * {@code Float32Array}），所以这里必须再 {@code (float)} 窄化一次才能拿回<b>逐位相同</b>的
     * float32（红线 #2，理由见类注释）。
     */
    public static List<float[]> floatRows(JsonNode args) {
        List<float[]> rows = new ArrayList<>();
        for (JsonNode row : args.path("rows")) {
            float[] vector = new float[row.size()];
            for (int index = 0; index < vector.length; index++) {
                vector[index] = (float) component(row.get(index));
            }
            rows.add(vector);
        }
        return rows;
    }

    /**
     * {@code args.dim} + {@code args.texts} + {@code args.rows} → 去重向量集，
     * 对应 Node 侧 {@code buildDataset} 的第二个入参 {@code {dim, texts, data}}
     * （{@code data} 是各行按<b>行主序</b>拼起来的 {@code Float32Array}）。
     */
    public static VectorQaVectors.Vectors vectors(JsonNode args) {
        List<float[]> rows = floatRows(args);
        int total = rows.stream().mapToInt(row -> row.length).sum();
        float[] data = new float[total];
        int at = 0;
        for (float[] row : rows) {
            for (float value : row) {
                data[at++] = value;
            }
        }
        return new VectorQaVectors.Vectors(args.path("dim").asInt(), texts(args), data);
    }

    /**
     * {@code args.ids} → 抽取结果的 {@code ids} 那一半。
     *
     * <p>F 段不走 {@code sheet} + {@code config}（那是 D 段的 {@link #extracted}），生成器直接记
     * 成品记录。{@code rowNumber} / {@code fieldCounts} / {@code placeholders} 三样
     * {@code buildDataset} 读不到，给中性值即可；{@code name} 缺失时还原成 Java 的 {@code null}
     * （对应 JS 的 {@code undefined}，{@code rec.name || ''} 两支同果）。
     */
    public static VectorQaTexts.Extracted datasetExtracted(JsonNode args) {
        List<VectorQaTexts.IdRecord> ids = new ArrayList<>();
        for (JsonNode record : args.path("ids")) {
            List<VectorQaTexts.TextItem> items = new ArrayList<>();
            for (JsonNode item : record.path("texts")) {
                items.add(new VectorQaTexts.TextItem(item.path("text").asText(), item.path("kind").asText(),
                        stringList(item.path("kinds")), stringList(item.path("fields"))));
            }
            ids.add(new VectorQaTexts.IdRecord(record.path("id").asText(),
                    record.has("name") ? record.path("name").asText() : null,
                    0, items, Map.of(), List.of()));
        }
        return new VectorQaTexts.Extracted(ids, List.of(), 0);
    }

    /** {@code args} → 数据集，等价于 Node 的 {@code buildDataset({ids}, {dim, texts, data})}。 */
    public static VectorQaDataset dataset(JsonNode args) {
        return VectorQaDataset.build(datasetExtracted(args), vectors(args));
    }

    /**
     * {@code args.values} → {@code double[]}（{@code -0} / {@code NaN} / {@code Infinity} 都能还原）。
     *
     * <p>⚠ 只给「元素必是数值字面量」的用例用；{@code round4Table} 的 {@code values} 里有
     * JSON {@code null} 与字符串 {@code "undefined"}，那一例在测试里单独走。
     */
    public static double[] values(JsonNode args) {
        JsonNode node = args.path("values");
        double[] out = new double[node.size()];
        for (int index = 0; index < out.length; index++) {
            JsonNode item = node.get(index);
            assertThat(item.isNull()).as("golden.maths 的 values[%d] 不该是 JSON null", index).isFalse();
            out[index] = component(item);
        }
        return out;
    }

    /** {@code args.qs} → 分位点清单。 */
    public static List<Double> quantiles(JsonNode args) {
        List<Double> qs = new ArrayList<>();
        args.path("qs").forEach(item -> qs.add(item.doubleValue()));
        return qs;
    }

    /**
     * 生成器的 {@code outNums(values)}：每个值走 {@link JsNumbers#toString}，
     * 于是 {@code -0} 写成 {@code "0"}、{@code NaN} 写成 {@code "NaN"}。
     */
    public static ArrayNode numStrings(double[] values) {
        ArrayNode out = Json.arr();
        for (double value : values) {
            out.add(JsNumbers.toString(value));
        }
        return out;
    }

    /**
     * 生成器的 {@code outnum(value)} 单值版：{@code null} → JSON {@code null}
     * （{@code quantile} 的空集那一支、{@code round4} 的 {@code null} 入参那一支）。
     */
    public static JsonNode outNum(Double value) {
        return value == null ? NullNode.getInstance() : TextNode.valueOf(JsNumbers.toString(value.doubleValue()));
    }

    /**
     * 生成器的 {@code describeToJson(stats)}：八个键<b>全部</b>编码成字符串
     * （{@code count} 也过 {@code outnum}，所以是 {@code "0"} 而不是 {@code 0}），
     * {@code approximate} 只在非 null 时出现（键的<b>存在性</b>也是产物）。
     *
     * <p>⚠ 与 {@link VectorQaMaths.Stats#toJson()} 是<b>两种形状</b>：后者是 API 产物
     * （JSON 数字，{@code NaN} / {@code Infinity} 折成 {@code null}），前者是对拍产物
     * （JS 字面量串，{@code NaN} 写成 {@code "NaN"}）。两者的<b>键序</b>必须一致，
     * 所以 {@code describeSortedKeyOrder} 那例直接拿 {@code toJson()} 的键序去比。
     */
    public static ObjectNode statsNode(VectorQaMaths.Stats stats) {
        ObjectNode out = Json.obj();
        out.put("count", JsNumbers.toString(stats.count()));
        statNumber(out, "min", stats.min());
        statNumber(out, "p5", stats.p5());
        statNumber(out, "p10", stats.p10());
        statNumber(out, "median", stats.median());
        statNumber(out, "p95", stats.p95());
        statNumber(out, "max", stats.max());
        statNumber(out, "mean", stats.mean());
        if (stats.approximate() != null) {
            out.put("approximate", stats.approximate().booleanValue());
        }
        return out;
    }

    private static void statNumber(ObjectNode target, String field, Double value) {
        target.set(field, value == null ? NullNode.getInstance()
                : TextNode.valueOf(JsNumbers.toString(value.doubleValue())));
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.forEach(item -> out.add(item.asText()));
        return out;
    }

    /** {@code Object.is(value, -0)}：Java 侧只能靠位模式判（{@code -0.0 == 0.0} 是真的）。 */
    public static boolean isNegativeZero(double value) {
        return Double.doubleToRawLongBits(value) == Double.doubleToRawLongBits(-0.0d);
    }

    // ── G0 段（V3b-1）的编解码 ──

    /**
     * 把入参里的两个哨兵换回 JS 的原值：{@link #UNDEF} → 「这个键不存在」
     * （{@link MissingNode}）、{@link #NEG_ZERO} → {@code -0.0}；其余原样返回。
     *
     * <p>⚠ {@code -0.0} 必须用 {@code DoubleNode}：Jackson 的 {@code IntNode(0)} /
     * {@code LongNode(0)} 都记不住符号位，而 {@code Double.doubleToRawLongBits(-0.0)}
     * 与 {@code 0.0} 不同 ⇒ 只有 double 这条路能把「负零」带进被测代码。
     */
    public static JsonNode revive(JsonNode value) {
        if (value == null || value.isMissingNode()) {
            return MissingNode.getInstance();
        }
        if (value.isTextual()) {
            if (UNDEF.equals(value.textValue())) {
                return MissingNode.getInstance();
            }
            if (NEG_ZERO.equals(value.textValue())) {
                return DoubleNode.valueOf(-0.0d);
            }
            return value;
        }
        // ⚠ 必须**递归**：哨兵记在 `raw` 这种嵌套对象里（`{"outlierMediumGap":"@-0"}），
        // 只还原顶层的话被测代码拿到的是字面量串 "@-0"，`Number("@-0")` 是 NaN ⇒ 恒回落默认值
        if (value.isObject()) {
            ObjectNode out = Json.obj();
            value.fields().forEachRemaining(entry -> out.set(entry.getKey(), revive(entry.getValue())));
            return out;
        }
        if (value.isArray()) {
            ArrayNode out = Json.arr();
            value.forEach(item -> out.add(revive(item)));
            return out;
        }
        return value;
    }

    /** 取一个入参键并过 {@link #revive}；键不存在时给 {@link MissingNode}（= JS 的 {@code undefined}）。 */
    public static JsonNode revivedArg(JsonNode args, String key) {
        return revive(args.get(key));
    }

    /**
     * 生成器的 {@code jsnum(value)}：{@code Object.is(v, -0) ? '-0' : String(v)}。
     *
     * <p>⚠ 与 {@link #outNum} 的 {@code outnum} <b>方向相反</b>——那个是产物口径，
     * {@code -0} 写成 {@code "0"}；这个是<b>保符号位</b>的口径，G0 段的
     * {@code score} / {@code max} / {@code margin} 与 {@code normalizeRunParams} 的
     * 五个数值参数全走它。用错一个，{@code judgeIndistinguishableNegativeZeroMargin}
     * 就退化成 {@code judgeIndistinguishable}。
     */
    public static String jsNum(double value) {
        return isNegativeZero(value) ? "-0" : JsNumbers.toString(value);
    }

    /** {@code maybeNum(value)}：{@code null} 保持 {@code null}，其余走 {@link #jsNum}。 */
    public static JsonNode maybeNum(Double value) {
        return value == null ? NullNode.getInstance() : TextNode.valueOf(jsNum(value.doubleValue()));
    }

    /** 入参里的 jsnum 串 → double（{@code "NaN"} / {@code "-0"} / {@code "Infinity"} 都能还原）。 */
    public static double parseJsNum(JsonNode value) {
        assertThat(value).as("jsnum 串不应缺").isNotNull();
        if (value.isNull() || value.isMissingNode()) {
            return Double.NaN;
        }
        if (value.isNumber()) {
            return value.doubleValue();
        }
        String text = value.asText();
        if ("NaN".equals(text)) {
            return Double.NaN;
        }
        if ("Infinity".equals(text)) {
            return Double.POSITIVE_INFINITY;
        }
        if ("-Infinity".equals(text)) {
            return Double.NEGATIVE_INFINITY;
        }
        if ("-0".equals(text)) {
            return -0.0d;
        }
        return Double.parseDouble(text);
    }

    /**
     * {@code rankIds} / {@code topList} 的 {@code items} 入参：{@code [[id, text], …]}。
     *
     * <p>只填 {@code id} 与 {@code text} 两把键（被测函数只读这两个），
     * 其余按 {@code idx = 下标}、{@code row = 0}、三个列表给空表填平。
     */
    public static List<VectorQaDataset.Item> rankItems(JsonNode args) {
        JsonNode raw = args.path("items");
        List<VectorQaDataset.Item> items = new ArrayList<>();
        int index = 0;
        for (JsonNode pair : raw) {
            items.add(new VectorQaDataset.Item(index, pair.path(0).asText(), "", pair.path(1).asText(),
                    "", List.of(), List.of(), 0));
            index += 1;
        }
        return items;
    }

    /** {@code rankIds} 的 {@code sorted} 入参：{@code [[j, s], …]}，{@code s} 是 jsnum 串。 */
    public static List<VectorQaChecks.Scored> scored(JsonNode args) {
        List<VectorQaChecks.Scored> sorted = new ArrayList<>();
        for (JsonNode pair : args.path("sorted")) {
            sorted.add(new VectorQaChecks.Scored(pair.path(0).asInt(), parseJsNum(pair.path(1))));
        }
        return sorted;
    }

    /** {@code judge} / {@code topList} 的 {@code ranked} 入参：四键对象数组。 */
    public static List<VectorQaChecks.Ranked> ranked(JsonNode args) {
        List<VectorQaChecks.Ranked> ranked = new ArrayList<>();
        for (JsonNode entry : args.path("ranked")) {
            ranked.add(new VectorQaChecks.Ranked(entry.path("id").asText(),
                    parseJsNum(entry.path("score")), parseJsNum(entry.path("max")),
                    entry.path("maxJ").asInt()));
        }
        return ranked;
    }

    /** {@code topList} 的 {@code names} 入参：{@code [[id, name], …]} → 保序 Map。 */
    public static Map<String, String> nameMap(JsonNode args) {
        Map<String, String> names = new LinkedHashMap<>();
        for (JsonNode pair : args.path("names")) {
            names.put(pair.path(0).asText(), pair.path(1).asText());
        }
        return names;
    }

    /** {@code judge} 的 {@code group} 入参：ID 数组 → 保序 Set。 */
    public static Set<String> group(JsonNode args) {
        Set<String> group = new LinkedHashSet<>();
        for (JsonNode id : args.path("group")) {
            group.add(id.asText());
        }
        return group;
    }

    /**
     * {@code normalizeRunParams} / {@code splittableColumns} 的 {@code config} 入参。
     *
     * <p>⚠ Node 是鸭子类型：{@code config.fields} 不存在就 {@code TypeError}
     * （语料里那四条 {@code splittableColumns*Throws} 钉的就是「传了个裸字段数组」）。
     * Java 侧 {@link VectorQaConfig#normalize} 对非对象入参<b>宽容</b>（当空配置），
     * 会把那四条从「抛」变成「空表」⇒ 这里<b>先</b>按 Node 的口径卡一道形状，
     * 形状不对就抛，让 {@link #assertThrows} 拍到同一件事。
     */
    public static VectorQaConfig runParamsConfig(JsonNode args) {
        JsonNode config = args.get("config");
        if (config == null || !config.isObject() || !config.path("fields").isArray()) {
            throw new IllegalArgumentException("config.fields 不是数组（Node 侧是 TypeError）");
        }
        return VectorQaConfig.normalize(config);
    }

    /**
     * {@code equivalenceIndex} 的 {@code groups} 入参。
     *
     * <p>{@code "@undefined"} / {@code null} → Java 的 {@code null}（Node 的 {@code (groups || [])}）；
     * 组不是数组（语料里那条字符串组）时抛——Node 那边是
     * {@code TypeError: g.forEach is not a function}，钉的是「Java 不能宽容地接受字符串组」。
     */
    public static List<List<String>> equivalenceGroups(JsonNode args) {
        JsonNode groups = revivedArg(args, "groups");
        if (groups.isNull() || groups.isMissingNode()) {
            return null;
        }
        if (!groups.isArray()) {
            throw new IllegalArgumentException("groups 不是数组（Node 侧是 TypeError）");
        }
        List<List<String>> out = new ArrayList<>();
        for (JsonNode group : groups) {
            if (!group.isArray()) {
                throw new IllegalArgumentException("组不是数组：g.forEach is not a function");
            }
            List<String> ids = new ArrayList<>();
            group.forEach(id -> ids.add(id.asText()));
            out.add(ids);
        }
        return out;
    }

    /**
     * {@code groupOf} 的 {@code entries} 入参：{@code [[id, [成员…]]]} → 保序 Map。
     *
     * <p>⚠ {@code null} 原样返回 {@code null}：Node 那边 {@code eqIndex.get} 抛 TypeError，
     * Java 这边 {@code eqIndex.get} 抛 NPE，{@link #assertThrows} 只比「抛了没有」。
     */
    public static Map<String, Set<String>> equivalenceEntries(JsonNode args) {
        JsonNode entries = args.get("entries");
        if (entries == null || entries.isNull() || entries.isMissingNode()) {
            return null;
        }
        Map<String, Set<String>> index = new LinkedHashMap<>();
        for (JsonNode entry : entries) {
            Set<String> members = new LinkedHashSet<>();
            entry.path(1).forEach(member -> members.add(member.asText()));
            index.put(entry.path(0).asText(), members);
        }
        return index;
    }

    /** {@code parseEquivalenceText} 的 {@code knownIds} 入参：<b>三态</b>（缺键 / null / 集合）。 */
    public static Set<String> knownIds(JsonNode args) {
        JsonNode node = revivedArg(args, "knownIds");
        if (node.isNull() || node.isMissingNode()) {
            return null;
        }
        Set<String> ids = new LinkedHashSet<>();
        node.forEach(id -> ids.add(id.asText()));
        return ids;
    }

    /**
     * {@code parseEquivalenceText} 的 {@code text} 入参。
     *
     * <p>哨兵 {@link #UNDEF} 换回 {@link MissingNode}（= 没传），其余原样——
     * 语料里特意有 {@code 0} / {@code false} / {@code null} / {@code ""} 四种假值，
     * 钉的是 {@code String(text || '')} 把它们<b>一律</b>折成空串。
     */
    public static JsonNode equivalenceText(JsonNode args) {
        return revivedArg(args, "text");
    }

    // ── 守卫 ──

    /** 段守卫：键数既要与 golden 的 {@code caseCounts} 一致，也要与夹具写死的一致。 */
    public static void assertSectionSize(String section) {
        assertThat(section(section).size())
                .as("golden.%s 的用例数应与 caseCounts 一致", section)
                .isEqualTo((int) loadGolden().path("caseCounts").path(section).asDouble())
                .isEqualTo(CASE_COUNTS.get(section));
    }

    /** 全局守卫：{@code caseCounts.total} 必须等于二十一段之和，且与夹具写死的总数一致。 */
    public static void assertTotal() {
        int sum = CASE_COUNTS.values().stream().mapToInt(Integer::intValue).sum();
        assertThat((int) loadGolden().path("caseCounts").path("total").asDouble())
                .as("golden.caseCounts.total 应是二十一段之和")
                .isEqualTo(sum)
                .isEqualTo(TOTAL);
        assertThat(loadGolden().path("generator").asText()).isEqualTo("dump-vectorqa.js");
        assertThat(loadGolden().path("phase").asText()).isEqualTo("V1");
    }

    public static void markCovered(String section, String name) {
        COVERED.computeIfAbsent(section, key -> new LinkedHashSet<>()).add(name);
    }

    /**
     * 覆盖守卫（双向）：golden 的每个键都必须被断言过，Java 侧也不能断言 golden 里没有的名字。
     * 新增 golden 用例而忘了对拍会红；删掉一个断言也会红。
     */
    public static void assertSectionCovered(String... sections) {
        for (String section : sections) {
            Set<String> seen = COVERED.getOrDefault(section, Set.of());
            List<String> missing = new ArrayList<>();
            section(section).fieldNames().forEachRemaining(name -> {
                if (!seen.contains(name)) {
                    missing.add(name);
                }
            });
            assertThat(missing).as("golden.%s 里有未对拍的用例", section).isEmpty();
            List<String> unknown = new ArrayList<>();
            seen.forEach(name -> {
                if (!section(section).has(name)) {
                    unknown.add(name);
                }
            });
            assertThat(unknown).as("Java 侧断言了 golden.%s 里不存在的用例", section).isEmpty();
        }
    }

    /**
     * 覆盖守卫（按前缀）：F 段的 55 例由两个测试类分头对拍（{@code VectorQaDatasetTest} 拿
     * {@code buildDataset*} 13 条、{@code VectorQaMathsTest} 拿其余 42 条），而 JUnit
     * <b>不保证类间执行顺序</b>，所以每个类只守卫<b>自己那一半</b>：两个 {@code @AfterAll}
     * 合起来才等于「F 段全覆盖」，任一侧漏拍都会红（同 server 侧
     * {@code QualityToolsRoutes.assertPrefixCovered} 的口径）。
     *
     * @param expected 这些前缀在 golden 里应当命中的用例数（写死，多一个少一个都红）
     */
    public static void assertPrefixCovered(String section, int expected, String... prefixes) {
        Set<String> seen = COVERED.getOrDefault(section, Set.of());
        List<String> total = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        section(section).fieldNames().forEachRemaining(name -> {
            if (!startsWithAny(name, prefixes)) {
                return;
            }
            total.add(name);
            if (!seen.contains(name)) {
                missing.add(name);
            }
        });
        String label = String.join(" / ", prefixes) + "*";
        assertThat(total).as("golden.%s 里 %s 的用例数", section, label).hasSize(expected);
        assertThat(missing).as("golden.%s 里 %s 有未对拍的用例", section, label).isEmpty();
        List<String> unknown = new ArrayList<>();
        seen.forEach(name -> {
            if (startsWithAny(name, prefixes) && !section(section).has(name)) {
                unknown.add(name);
            }
        });
        assertThat(unknown).as("Java 侧断言了 golden.%s 里不存在的用例", section, label).isEmpty();
    }

    private static boolean startsWithAny(String name, String... prefixes) {
        for (String prefix : prefixes) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
