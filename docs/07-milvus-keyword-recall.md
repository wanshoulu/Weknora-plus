# 07 — Milvus 关键词词表 Collection 设计与实现方案

| 项 | 值 |
| --- | --- |
| 文档版本 | **3.6（✅ 已落地，替换 v0.1 / v2.0 ~ v2.3 / v3.0 ~ v3.5）** |
| 编制日期 | 2026-11-20 |
| 适用代码版本 | 仓库 HEAD `8668a62 add software design doc` |
| Milvus 服务端基线 | **2.6.0**（用户确认）；✅ `MilvusClient.java:29` 注释已按 U-8 订正为 **2.6.0**，并补两条实测口径（向量 `dim` **下限 2**、`max_length` 按 **UTF-8 字节**） |
| 文档状态 | ✅ **已落地（U-1 ~ U-20 全部关闭；批次 0 ~ 5 全部完成）** —— 代码 / 单测 / 真库联调全部交付：**47 个新单测**（`LexiconRowsTest` 19 + `MilvusLexiconStoreTest` 20 + `GraphDeployerLexiconTest` 8）全绿、**8 个真 Milvus 2.6.0 联调测试**（`MilvusLexiconStoreLiveTest`，覆盖 A3 ~ A14）全绿、A16 探针复跑 **34 PASS / 0 FAIL / 9 INFO**（§10.3 / §10.5）、既有 golden **0 diff**（§10.2）。⚠ 本版把落地过程中的 **12 处实现级取舍**回填进正文（见下方 v3.6 变更说明），其中 3 处改了 v3.5 的口径：占位向量线格式 **`[0,0,0,0]`**（整数字面量）、upsert 缺省批 **100**（不是 500）、**跳过时不写 `lexicon` 摘要键** |
| 主要读者 | 架构评审、后端开发、测试、运维、检索侧（`mobilebank_service_finder`）owner |
| 前置阅读 | `docs/06-software-design.md` §6.6（部署流程）、§7（数据存储设计） |

> **v3.0 变更说明**
> 用户已拍板采用「**独立词表 collection**」方案（原 v2.3 §14.11 的方案 E），因此本版：
> ① **删除**全部备选方案与其论证章节 —— BM25 / 全文检索、把关键词做成第 3 类素材、
>    在主 collection `graph_scene_text` 上加 `kw_terms` + `kw_sets`、只修检索侧读 HugeGraph；
> ② **删除**只服务于那些方案的章节（七缺口逐条论证、`kw_bigrams` 派生字段、归一化口径之争、
>    既存缺陷 D1 / D2、`reconcileScalars` 兜底路径、U-1 ~ U-12 未决项）；
> ③ **新增硬约束**：⚠ **Milvus 写入的内容不依赖 HugeGraph** —— 词表行的全部字段都从
>    **建图进程内存**（原始文档 + `TreeRows` 产物）派生，**全程不向 HugeGraph 发任何请求**，
>    且接线点放在**与图后端无关**的编排层 ⇒ 图后端是 neo4j 时词表照写（§2.4）。
>
> **v3.1 变更说明（2026-11-20）**：用户确认 **U-1 ~ U-5 全部按建议采纳**，五项已从「未决」改为「**已定稿**」，
> 并把决定回填到正文（§3.1 命名 / §3.2 字段表 / §3.4 占位向量 / §3.5 空数组 / §3.6 `desc` 字段名 / §5.3 失败处理）：
> **`dim=1`**、**`rp_*` 缺席恒写 `[]`（不设 nullable）**、**字段名用 `desc`**、
> **词表同步失败 ⇒ 该 target 部署 `failed`**、**collection 名派生 `<collection>_lexicon`**。
> ⚠ U-1 / U-2 / U-3 各带一条**联调回退**（A1 / A2 / 保留字冲突），回退动作已写进 §9.2 的 RK-1 / RK-2 与 §10.3。
> 剩余待拍板：**U-6 ~ U-9**（§12）。
>
> **v3.2 变更说明（2026-11-20）**：用户确认 **U-6 ~ U-9**，其中 **U-6 改为「报错」并扩展到全部字段**：
> ⚠ **关键词 / 关键词组等任何字段超过长度或容量上限时一律抛错，不截断、不丢弃、不 warn 后继续**（§3.5），
> 新增 2 个错误码 `MILVUS_LEXICON_VALUE_TOO_LONG` / `MILVUS_LEXICON_ARRAY_TOO_LARGE`，
> 校验发生在 **`LexiconRows.build` 阶段（发任何写请求之前）** ⇒ 失败时库里**保持上一版词表不变**。
> **U-7 定「独立恒同步」**、**U-8 定「改注释」**、**U-9 确认「检索侧未排期」**（⇒ 衍生 **U-10**：是否先建后用）。
> 新增 **U-10 ~ U-13** 四项待拍板（§12）。
>
> **v3.3 变更说明（2026-11-20）**：用户确认 **U-10 ~ U-14 全部按建议采纳**：
> **先建后用**（建图侧照常开发上线，上线前与检索侧对齐 §7.3 契约）、**长度上限沿用主 collection 既有值**
> （批次 2 后用 A13 干跑校正）、**`rp_*` 重复元素不去重**（保「与图库逐字相同」）、
> **资产删除不清理词表行**（与主 collection 同命运）、⚠ **词表追加 `menu` + `sd_intent_type` 两个字段**。
> ⇒ **schema 从 13 个字段变为 15 个**（14 标量 + 1 占位向量），已同步 §3.2 / §3.6 / §4.2 / §6.2 / §7.1 / §7.2 / §7.3 / §10.1。
> ⚠ 另新增 **U-15 ~ U-19**：错误码登记、前端是否渲染 `lexicon` 段、golden 重刷方式、
>   **A13 干跑所需的真实生产文档由谁提供**、是否存在「同 Milvus + 同 `graphId` + 不同内容」的双跑形态。
>
> **v3.4 变更说明（2026-11-20）**：用户确认 **U-15 ~ U-19 全部按建议采纳**（U-15 三个新错误码登记进
> `docs/02-api-contract.md`、U-16 `lexicon` 摘要段**本期前端不渲染**、U-17 golden 新段**手工/脚本改**且既有 11 段须 0 diff、
> **U-18 真实生产文档 = `/lqh/code/temp/手机银行全景功能场景图谱源表-(95)-图谱基线表-20261117.xlsx`（内容多，可用部分数据验证）**、
> U-19「同 Milvus + 同 `graphId` + 不同内容」的双跑形态**不存在** ⇒ 不需要额外隔离键）。
> 据此**已用该真实源表跑完 A13「只校验不写」干跑**（结果见 §10.4），六条结论：
> ① ✅ **全部字段零超限**，且每项上限都有**数量级余量** ⇒ **U-11「沿用主 collection 既有上限」被实测证实，schema 定稿、无需放宽**；
> ② ✅ 词表行数 **≤1827 行**（意图行 1827 / 全表 2142）⇒ **远小于单窗口 16384，一页取完**，§7.3 的估算值改为实测值；
> ③ ⚠ **撤销 `sd_intent_type`**：实测它与 `scene_type` **逐字同值**（同出自 `inferSceneType(功能名称)`）⇒ **零信息量**，
>    **schema 从 15 个字段改回 14 个**（13 标量 + 1 占位向量），只保留 U-14 追加的 `menu` —— 🔴 这是本版**唯一需要用户点头**的改动（**U-20**）；
> ④ ⚠ **订正 `scene_type` 的值域**：v3.3 写的 `LEAF` / `CATEGORY` / `DOMAIN` 是 `document.nodes[].type`（`TreeRows.java:58`），
>    场景的 `scene_type` 实际是 **`QUERY` / `CANCEL` / `CHANGE` / `DO` / `ASK`（`executionModeOf` 另提 `HELP`），缺省 `QUERY`**（`IdTreeMapper.java:1369`）；
> ⑤ ⚠ **`desc` 换源**：从 `node.properties.description`（**依赖模板声明**，`DEFAULT_DECLARED`（`IdTreeMapper.java:69`）**不含** `description` ⇒ 可能恒为空）
>    改为 **`row.props.sd_description`**（`buildScene` **无条件写**，`IdTreeMapper.java:1439`，且**同源同值**）⇒ 顺带不再需要为 `desc` 扫 `document.nodes`；
> ⑥ 另查出两处**数据/口径事实**（不是设计缺陷）：**`scene_index` 当前恒为 0**（1 功能 1 隐式场景，`IdTreeMapper.java:672`
>    ⇒ §9.4 的顺序隐患当前不触发，字段为未来多场景保留）、**`rp_negative_examples` 源表整列为空** ⇒ 负例「一票否决」当前不生效（§9.2 RK-10）。
>
> **v3.5 变更说明（2026-11-20，✅ 定稿）**：用户确认 **U-20 撤销 `sd_intent_type`**（schema 定为 **14 个字段**）与
> **U-15 三个错误码登记进 `docs/02-api-contract.md`**（已登记，见该文档 §5 末尾的「Milvus 关键词词表」小节）⇒ **U-1 ~ U-20 全部关闭**。
> ⚠ **批次 0 已在真 Milvus 2.6.0 上执行完毕**（本地 standalone，`scripts/milvus-standalone.sh` + `scripts/milvus-lexicon-probe.py`，
> 结果 **33 PASS / 0 FAIL / 9 INFO**，明细见 §10.5），四条硬结论直接改了正文：
> ① 🔴 **A1 的 `dim=1` 被 2.6.0 拒绝** —— 服务端原文 `invalid dimension: 1. should be in range 2 ~ 32768`
>    ⇒ **官方 `limitations` 页「未给下限」是文档缺口，实测下限 = 2**；按 RK-1 的既定回退采用 **`dim=4`**（常量 `[0,0,0,0]`），
>    已同步 §3.2 / §3.4 / §3.6 / §7.2 / §7.4 / §9.2 / §12 U-1；
> ② ✅ **A2 通过** —— 四个 `rp_*` 写**空数组 `[]`** 可正常 upsert、可读回 ⇒ **U-2 主选值成立，不需要 `nullable` 回退**（RK-2 解除）；
>    ✅ **U-3 也通过** —— 字段名 **`desc` 无保留字冲突**（建成 `VarChar(65535)`），不需要改名 `description`；
> ③ 🔴 **`max_length` 的单位是 UTF-8 字节，不是字符** —— 300 个汉字（900 字节）写 `title`（上限 512）被拒，
>    服务端原文 `length of varchar field title exceeds max length, … length: 900, max length: 512`
>    ⇒ **§3.5 的 `requireFit` 必须按 `getBytes(UTF_8).length` 校验**（不是 `String.length()`），
>    A13 的上限结论已**按字节重算**（仍**零超限**，§10.4）；
> ④ 🔴 **REST `entities/query` 对 Array 字段返回嵌套 proto-JSON** —— 非空是 `{"Data":{"StringData":{"data":[…]}}}`、
>    **空数组是 `{"Data":null}`** ⇒ **建图侧 `readAll` 与检索侧装配都必须 unwrap**，已写进 §7.3 消费契约（新增单测 L17）。
> 另附实测：`count(*)`+`Strong`、`offset` 翻页、**pk 游标翻页**、`entities/delete` 按 filter 删（`pruneStale` 依赖）全部可用；
> **漏字段 upsert 不报错、静默写默认值**（⇒ §6.2「必须带全部 14 个字段」的前提被证实）；
> **对占位向量发 `search` 不报错、返回 distance 全 0 的伪结果**（⇒ RK-3 的「禁止 ANN」必须写进契约）。
> ⚠ 顺带查出**既存缺陷（不在本方案范围内、不修）**：主 collection 的 `MilvusStore.clip`（`MilvusStore.java:829`）与
>    `required`（`:835`）也按**字符数**判断，而服务端按**字节** ⇒ 长中文文本存在「本地校验通过、服务端拒绝」的风险（§9.2 RK-12）。

> **v3.6 变更说明（2026-11-20，✅ 已落地）**：用户授权「批次 0 之后的全部批次一次做完、待定项按建议自行拍板」⇒
> **批次 1 ~ 5 全部完成**。落地清单：`MilvusClient.buildLexiconCollectionSchema`（§7.1 ④）、`LexiconRows`（§7.1 ①）、
> `MilvusLexiconStore`（§7.1 ②）、`VectorStores.resolveLexiconStore`（§7.1 ③）、`GraphDeployer.syncLexicon`（§7.1 ⑤）。
> 验证：**47 个新单测**全绿、**8 个真 Milvus 2.6.0 联调测试**（A3 ~ A14）全绿、**A16 探针复跑 34 PASS / 0 FAIL / 9 INFO**
> （比批次 0 多出的 1 项 = 「Java 建表载荷与探针载荷的 14 字段 / `indexParams` / `params` 全等」）、既有 golden **0 diff**。
> ⚠ 落地过程中有 **12 处实现级取舍**，已全部回填正文：
> ① **`dim=4` 定稿**（常量 `LexiconRows.DEFAULT_PLACEHOLDER_DIM`；2.6.0 拒绝 `dim=1`、实测下限 2）；
> ② 🔴 **跳过时不写 `lexicon` 摘要键**（连 `{skipped:"provider"}` 也不写）—— `resolveLexiconStore` 在 `provider != "milvus"`
>    **或**宿主自定义了 `milvus` 实现时返回 `null`。理由：`DeployerGolden.java:353` 与 `DeployerRoutes.java:831` 都注册了
>    `FakeVectorStore("milvus")`，多写一个键会让 deploy golden 大批用例逐字节 diff，而生成器已不在仓内（U-17）。
>    ⚠ `{skipped:"no-document"}` **仍会写**（只在真 milvus 下可达，golden 不涉及）⇒ §5.2 步骤 0 / §5.3 / §10.1 L11 已改；
> ③ **golden 用新文件** `graph-builder-core/src/test/resources/parity/milvus-lexicon-golden.json`
>    （`lexiconSchema` 3 例 + `lexiconEntity` 18 例），既有 `vectorstore-golden.json` **一字未改** ——
>    往它加顶层段必须同时改 `caseCounts`（它本身就是 11 段之一），与 U-17「既有 11 段 0 diff」冲突 ⇒ §8.4 已改；
> ④ **`requireFit` 按 UTF-8 字节**，文案同时给字符数与字节数，错误 body = `{pk, field, chars, bytes, max}`；
> ⑤ **`build` / `toEntity` 签名扩参**（`nodeProperties`、`cypherIdByDocId`、`int dim`）⇒ §7.1 换成最终签名；
> ⑥ 🔴 **upsert 缺省批 = 100（不是 v3.5 写的 500），上限钳 500**，且 `fromTarget` **刻意不转发**
>    `target.vector.upsertBatch` / `pruneBatch` —— `HugeGraphBackend.java:812` 的既定运维结论是「写死 500 在远端 Milvus 上必超时」，
>    而词表行比 SceneText 更重（14 字段含 4 个数组）⇒ §5.2 步骤 4 与 §7.4 已改；
> ⑦ **新增第 3 个复用错误码 `MILVUS_ENTITY_INVALID`**（词表行不是对象 / 缺 `sceneId`）⇒ §3.5 / §9.3 已补；
> ⑧ **多加一个测试文件** `MilvusLexiconStoreLiveTest`（8 例，默认跳过、需 `MILVUS_LIVE_URL`）——
>    让 A3 ~ A14 成为**可重复的自动化验收**，而不是一次性手工操作 ⇒ §8.1 新增文件 4 → **8**；
> ⑨ 🔴 **`placeholder_vector` 的线格式是 `[0,0,0,0]`（整数字面量），不是浮点字面量** —— `Json.putNumber` 对整值不加小数点
>    （与 Node `JSON.stringify(0)` 同口径，golden 逐字节比对必须一致）⇒ 全文已统一为整数字面量；
> ⑩ **服务端路径下词表名恒为派生名、`dim` 恒为 4**：`DeployTargets.hugeGraphTarget()` 不下发 `lexiconCollection` / `lexiconDim`，
>    `deployEnv()` 也不含任何 `MILVUS_*` ⇒ 两个覆盖口只对**自建 target / env 的宿主**生效；⚠ **刻意不改 server 配置类**
>    （改它会动 `/deploy-targets` 的 golden）⇒ §7.4 已写明；
> ⑪ **`sync` 的步骤顺序保持文档口径**：ensure → build + 校验 → upsert → prune → count
>    （首次部署遇脏数据会先建出**空** collection，但**不改动已存在的数据**）；
> ⑫ **探针默认 `MILVUS_LEXICON_DIM` 从 1 改为 4**（批次 0 时为验 `dim=1` 才默认 1），并新增 `probe_java_schema()`
>    （step `[2b]`，`SCHEMA_JSON=<file>` 时对拍 Java 载荷）⇒ A16 可重复执行。
> ✅ **本版没有引入任何新的未决项**：**U-20 已由用户同意撤销 `sd_intent_type`**（schema 定 **14 字段**），
> U-15 的三个错误码已登记进 `docs/02-api-contract.md` §5。⚠ 检索侧改造**仍未排期**（U-9）⇒ 本方案是「**先建后用**」（U-10）。

## 目录

- [1. 文档说明](#1-文档说明)
- [2. 总体方案](#2-总体方案)
- [3. Collection 设计](#3-collection-设计)
- [4. 数据来源与字段映射](#4-数据来源与字段映射)
- [5. 业务处理流程](#5-业务处理流程)
- [6. 增量同步方案](#6-增量同步方案)
- [7. 接口设计](#7-接口设计)
- [8. 模块改动清单](#8-模块改动清单)
- [9. 兼容性与风险](#9-兼容性与风险)
- [10. 测试与验收](#10-测试与验收)
- [11. 工作量与批次](#11-工作量与批次)
- [12. 未决项](#12-未决项)
- [13. 附录](#13-附录)

---

## 1. 文档说明

### 1.1 目标

在既有 **HugeGraph + Milvus** 存储方案之上，**新建一个独立的 Milvus collection 承载「关键词词表」**，
把图库里已有的**关键词**（`rp_recall_terms`）、**关键词组**（`rp_recall_term_sets`）、
**别名**（`rp_aliases`）与**负例**（`rp_negative_examples`）以**原文直通**的方式写进 Milvus，
使检索软件能够**只从 Milvus 全量拉取词表**，完成关键词（词法）召回。

### 1.2 范围

| 做 | 不做 |
| --- | --- |
| 新建 collection `<collection>_lexicon`（Scene 粒度，一行一个场景） | ❌ 不改主 collection `graph_scene_text` 的 schema（一个字段都不加） |
| 建图侧在部署流程里**全量 upsert + prune** 该 collection | ❌ 不让 Milvus 做任何关键词**匹配 / 过滤 / 打分** |
| 提供检索侧「全量拉词表」的消费契约与 REST 载荷 | ❌ 不做关键词抽取、分词、大小写/全半角归一化（**原文直通**） |
| 幂等增量同步（无需 embedding 回填、无需标量对账） | ❌ 不做存量数据迁移（**上线时 drop 重建**，见 §9.1） |
| 词表同步结果的自校验与显式报错 | ❌ 不改 `VectorStore` SPI、不改既有部署阶段名（`DeployStepPlan`） |

### 1.3 一句话职责划分

- **Milvus 词表 collection**：**词表分发器**（存 + 全量取），不承担匹配。
- **检索侧**：全量拉词表进内存 → 归一化 → 判档 → IDF 加权 → 排序（**与它今天用 Neo4j 时完全一样**）。
- **HugeGraph**：仍是图结构与关系的权威来源；⚠ **词表写入路径不读它**（§2.4）。

---

## 2. 总体方案

### 2.1 数据流

```
原始文档 document（内存 JSON）
   │
   ├─ TreeRows.buildTreeRows(document, graphId)     → prebuilt.tree（含 cypherIdByDocId）
   ├─ TreeRows.buildSceneRows(document, graphId)    → prebuilt.sceneMeta.rows[]（含 props.rp_*）
   │
   ├─→ HugeGraphBackend  → HugeGraph（FunctionNode / Scene / SceneText 顶点 + 边）
   ├─→ MilvusStore       → Milvus collection `graph_scene_text`（SceneText 粒度，稠密向量，**本方案不动**）
   └─→ LexiconRows + MilvusLexiconStore → Milvus collection `<collection>_lexicon`（**本方案新增**）
                                            ⚠ 输入只有上面两个内存产物，**不读 HugeGraph**
```

### 2.2 为什么是「独立 collection + 全量拉取」，而不是让 Milvus 做匹配

检索侧的判档算子是 `mn.contains(kw)` —— **常量（用户 query）⊇ 字段值（关键词）**；
而 Milvus 的标量算子（`array_contains` / `_any` / `_all`、`LIKE`、`INVERTED`）**方向全部相反**
（都是「字段 ⊇ 常量」），且**不支持嵌套数组** ⇒ 无法表达「一个关键词组里的每个词都命中」。
再加上判档还需要**跨意图的全局统计**（IDF、词组唯一性）与**多档打分排序**：

| 档 | 判据 | 分值 |
| --- | --- | --- |
| `alias_exact` | 归一化后 query 与某个别名**完全相等** | 110 |
| `termset_all` | 某个关键词组的**每个词**都出现在 query 里（词数 ≥4 / =3 / =2） | 100 / 98 / 96 |
| `term` | 某个关键词出现在 query 里 | 90 |
| `substring` | 标题或别名是 query 的子串 | 75 |
| 负例 | 命中 `negative_examples` ⇒ **一票否决** | — |

⇒ **判档必然留在应用侧**。因此 Milvus 的正确角色是**把词表完整、原样、可增量地送出去**，
本方案据此设计：**不使用任何 Milvus 匹配算子**，只用 `query` 做全量投影读取。

### 2.3 与既有设计的一致性

检索侧既有设计文档 `intent-engine-java/docs/hugegraph-milvus-adaptation.md` §3.1 写的是
「**HugeGraph 只做数据源，判档逻辑复用适配层统一实现**」。本方案把「数据源」从 HugeGraph 换成 Milvus，
**判档逻辑一字不改** ⇒ 与既有架构方向一致，只是多了一个可选的数据源。

### 2.4 ⚠ 硬约束：Milvus 写入不依赖 HugeGraph

| # | 规定 | 落点 |
| --- | --- | --- |
| **R1** | 词表行的**每一个字段**都来自**建图进程内存**：原始 `document` + `TreeRows.buildSceneRows` 的 `rows[]` + `TreeRows.buildTreeRows` 的 `cypherIdByDocId`。**禁止**从 HugeGraph 查回顶点再写 Milvus | `LexiconRows`（§4.1） |
| **R2** | 接线点在**与图后端无关**的编排层 `GraphDeployer.deployDocumentToTarget`（`graph-builder-core/src/main/java/com/graphbuilder/core/deploy/GraphDeployer.java:229`），**不在** `HugeGraphBackend` 里 ⇒ 图后端是 `neo4j` 时词表照写 | §5.1 |
| **R3** | 词表同步**不依赖** `steps.vectors` / `steps.sceneMeta`：`prebuilt.sceneMeta` 缺席时自行调用 `TreeRows.buildSceneRows(document, graphId)` 兜底 ⇒ 纯图结构部署也能收敛 | §6.4 |
| **R4** | 词表 collection 的连接信息复用 `target.vector.*`（url / token / user / password / dbName），**不新增**任何 HugeGraph 相关配置 | §7.4 |

⚠ **推论**：词表 collection 的内容**可能与 HugeGraph 的 Scene 顶点不完全一致**（词表更全，见 §4.4）。
这是**预期行为**，不是缺陷 —— 二者同源（都来自 `document`），但 Scene 顶点只对「有素材的场景」建。

### 2.5 明确不做的事

| 不做 | 原因 |
| --- | --- |
| 给主 collection `graph_scene_text` 加 `kw_terms` / `kw_sets` | 已否决：Milvus 算子方向相反 + 不支持嵌套数组，加了也无法用于召回（§2.2） |
| BM25 / `TEXT_MATCH` / NGRAM 全文检索 | 2.6.0 **无 NGRAM**（需 2.6.2+）、内置 analyzer 只有 `standard` / `english` / `chinese`(jieba)，**无字符级 n-gram**；且 analyzer 建表后**永久不可改** |
| 派生字段 `kw_bigrams` | 只有「让 Milvus 做粗筛」才需要；本方案不做粗筛 |
| 关键词归一化（小写、去标点、NFKC） | 归一化是**检索侧**的职责（`Normalization.java:8`）；建图侧存原文才能保证「与图库逐字相同」 |
| 存量数据迁移 / AddField 自愈 / 版本能力探测 | **一次性 drop 重建**（§9.1） |
| 标量对账（`reconcileScalars`）与 embedding 回填 | 占位向量是**常量**、词表行**每轮全量可得** ⇒ 全量 upsert 天然收敛（§6.3） |
| 新增部署阶段名 | `DeployStepPlan` 的键序即前端渲染契约；复用 `vectors` 阶段发事件 + 摘要新增 `lexicon` 段（§5.4） |

---

## 3. Collection 设计

### 3.1 命名

| 项 | 值 |
| --- | --- |
| 默认名 | **`<主 collection 名>_lexicon`**，即 `target.vector.collection` + `_lexicon`；主 collection 缺省为 `graph_scene_text` ⇒ 默认 **`graph_scene_text_lexicon`** |
| 覆盖方式 | `target.vector.lexiconCollection`，或环境变量 `MILVUS_LEXICON_COLLECTION`（优先级：显式值 > 环境变量 > 派生名） |
| 多图谱隔离 | 与主 collection 同策略：**共用一个 collection**，靠 `graph_id`（partition key）隔离 |
| 数据库 | 复用 `target.vector.dbName` / `MILVUS_DB` |

✅ **U-5 已确认**：用**派生命名**（守住「零新增必填配置」，不配任何东西也能跑），同时保留 `target.vector.lexiconCollection` / `MILVUS_LEXICON_COLLECTION` 作为**可选覆盖口**。

### 3.2 字段表（13 个标量 + 1 个占位向量 = **14 个字段**，官方上限 64）

⚠ **v3.4 修订**：**撤销** U-14 追加的 `sd_intent_type` —— A13 实测它与 `scene_type` **逐字同值**：
`buildScene`（`graph-builder-core/src/main/java/com/graphbuilder/core/projection/IdTreeMapper.java:1429`）
用同一个 `inferSceneType(record.name)` 的结果**同时**写 `scene.scene_type` 与 `semantic_definition.intentType`
（golden 里也能看到 `"scene_type":"QUERY"` 与 `"intentType":"QUERY"` 成对出现）⇒ 该字段**零信息量**，只保留 `menu`。
🔴 这动了 schema，需用户点头（§12 **U-20**）；若要保留，加回 1 行 `VarChar(512)` 即可（成本 = 1 个字段位 + 每行 ≤512 字节）。

| # | 字段 | 类型 | 约束 | 含义 / 来源 |
| --- | --- | --- | --- | --- |
| 1 | `pk` | `VarChar(200)` | **主键**，`autoID=false` | `GraphIds.sceneNodeId(graphId, leafKey, sceneIndex)`（`graph-builder-core/src/main/java/com/graphbuilder/core/backend/GraphIds.java:39`）；与 HugeGraph Scene 顶点的 `biz_id` **同值** ⇒ 确定性主键、upsert 幂等；**实测推算 max ≈57**（graphId 40 + `:scene:` + funcId 8 + `:0`） |
| 2 | `graph_id` | `VarChar(128)` | **partition key** | 部署入参 `graphId` 原值（与主 collection 同口径，**不做** `safeGraphId`）；`query` 的 `filter` **必须带** |
| 3 | `leaf_ref` | `VarChar(200)` | 非空 | 场景承载节点的**顶点 id**，= 检索侧词表的**合并键**；解析规则见 §4.3；**实测推算 max ≈54** |
| 4 | `scene_index` | `Int32` | 非空 | 场景在承载节点 `scenes[]` 里的序号；⚠ 供检索侧**显式排序**（修 §9.4 的顺序不确定性）；⚠ **实测当前恒为 0**（「1 功能 1 隐式场景」，`IdTreeMapper.java:672`）⇒ 字段为未来多场景保留 |
| 5 | `title` | `VarChar(512)` | 非空 | 承载节点标题（`buildSceneRows` 已定死口径：`properties.title` 优先，缺省用节点 id）；**实测 max 23** |
| 6 | `func_id` | `VarChar(64)` | 可空串 | 承载节点的 `properties.func_id`；**空串**表示没有功能号（检索侧据此回落用 `leaf_ref`）；**实测 max 8**（源表「功能ID」恒 8 位） |
| 7 | `menu` | `VarChar(1024)` | 可空串 | ⚠ **U-14 新增（保留）**：承载节点的 `properties.menu`（菜单路径），与主 collection 的 `menu` **同值同长度**；供检索侧 Python 菜单线使用，Java `IntentLexicon` 可不消费；**实测 max 57** |
| 8 | `scene_type` | `VarChar(64)` | 非空 | 场景类型 = `inferSceneType(功能名称)` 的结果：**`QUERY` / `CANCEL` / `CHANGE` / `DO` / `ASK`**（`executionModeOf` 另提 `HELP`），**缺省 `QUERY`**（`IdTreeMapper.java:1369` + 规则表 `:61`）；⚠ **v3.4 订正值域**：v3.3 误写成 `LEAF` / `CATEGORY` / `DOMAIN`，那是 `document.nodes[].type`（`TreeRows.java:58`）；排查与灰度用，检索侧可不消费；**实测 max 6** |
| 9 | `desc` | `VarChar(65535)` | 可空串 | ⚠ **v3.4 换源**：取 **`row.props.sd_description`**（`TreeRows.java:72`，来自场景块 `semantic_definition.description`），**不再取 `node.properties.description`** —— 后者只在模板 `declared.contains("description")` 时才写（`IdTreeMapper.java:664`），而 `DEFAULT_DECLARED`（`:69`）**不含** `description` ⇒ 可能恒为空；`sd_description` 则由 `buildScene` **无条件写入**（`IdTreeMapper.java:1439`）且**同源同值**（都是源表「业务功能说明/描述」列）⇒ 仍与 Neo4j 路 `FunctionNode.description` 同口径；缺席写**空串**；**实测 max 320** |
| 10 | `rp_aliases` | `Array<VarChar(512)>` | `max_capacity=512`，**恒写数组**（缺席写 `[]`）；⚠ **超限报错**（§3.5） | 别名 → 检索侧 `utterances`（`alias_exact` 110 档、`substring` 75 档依赖它）；**实测：1782 行非空 / 3188 个元素 / 单行最多 13 个（v1 图另有单场景 140 个）/ 最长元素 62** |
| 11 | `rp_recall_terms` | `Array<VarChar(512)>` | 同上 | **关键词** → `recallTerms`（`term` 90 档）；**实测：1157 行非空 / 11816 个元素 / 单行最多 12 个 / 最长元素 4** |
| 12 | `rp_recall_term_sets` | `Array<VarChar(512)>` | 同上 | **关键词组** → `termSets`；⚠ 每个元素是**一个完整词组原文**（如 `"药店、定点"`），拆分由检索侧做；**实测：1157 行非空 / 4284 个元素 / 单行最多 4 个 / 最长元素 14** |
| 13 | `rp_negative_examples` | `Array<VarChar(512)>` | 同上 | 负例 → `negativeExamples`（**一票否决**）；⚠ Neo4j 路从未下发过它，本方案补齐；⚠ **实测：源表 2142 行该列全为空 ⇒ 当前恒写 `[]`**（数据侧缺口，见 §9.2 RK-10） |
| 14 | `placeholder_vector` | `FloatVector(dim=4)` | **恒为常量 `[0, 0, 0, 0]`** | ⚠ **v3.5 实测修正**：2.6.0 **拒绝 `dim=1`**（下限 2）⇒ 按 RK-1 回退到 **`dim=4`**；见 §3.4；⚠ **禁止用于 ANN**（实测发 `search` 会返回 distance 全 0 的伪结果） |

⚠ **字段名与图库属性同名（`rp_*`）**：这样「Milvus 里的关键词与 HugeGraph 逐字相同」在**字段名层面也成立**，
跨库对账脚本可直接按键名比对。
⚠ **`pk` 长度取 200 而不是主 collection 的 160**：`sceneNodeId` 比 `sceneTextId` 短，
但 `leafKey` 可能是文档节点 id（长度不受控），取 200 与 `scene_id` 对齐更安全。
✅ **U-11 已确认，且已被 A13 实测证实**：上限**沿用主 collection 的既有值**（`graph_id` 128 / `title` 512 / `func_id` 64 / `menu` 1024 /
`scene_type` 64 / 数组元素 512 / 容量 512）⇒ 同源同值，跨库对账最省事；
✅ **A13 干跑已用真实生产源表跑完（§10.4）：全部字段零超限，且每项上限都有数量级余量 ⇒ 上限无需放宽、schema 就此定稿**。
⚠ **v3.5：上面每个 `max_length` 的单位都是 UTF-8 字节**（批次 0 实测，§10.5）⇒ §10.4 已**按字节重算**：
`title` 69/512、`func_id` 8/64、`menu` 165/1024、`desc` **901**/65535、数组元素最长 `rp_aliases` **183**/512 ⇒ **仍然零超限**。
⚠ 唯一注意点：源表「业务功能ID」列 max 108 字符（10 行 > 64，是 URL / 跳转参数），但它映射到 `capability` → `eb_*`、
**不进词表** ⇒ `func_id` 的 64 上限**安全**（`func_id` 只来自「功能ID」列，恒 8 位）。

### 3.3 索引

| 字段 | 索引 | 说明 |
| --- | --- | --- |
| `placeholder_vector` | `FLAT` + `L2`，`indexName=placeholder_idx` | ⚠ **必须建**：Milvus 要求向量字段有索引才能 `load`；`FLAT` 无训练、无参数、最省 |
| 标量字段 | **不建** | 唯一读法是「按 `graph_id` 全量拉取」，`graph_id` 是 **partition key** ⇒ 分区裁剪已足够；不建 INVERTED 可省建表时间与内存 |
| collection 参数 | `params: { numPartitions: 16 }` | 与主 collection 同值 |

### 3.4 占位向量字段（唯一硬约束）

⚠ Milvus 2.6.x 官方 schema 文档原文：

> A collection schema has a primary key, **at least one vector field**, and several scalar fields.

⇒ **不存在「纯标量 collection」**，词表 collection **必须带一个向量字段**。取值约定：

| 项 | 取值 | 理由 |
| --- | --- | --- |
| 类型 | `FloatVector` | 与主 collection 同类型 ⇒ 建表 / upsert 的载荷构造可复用 |
| 维度 | ✅ **`dim=4`（v3.5 实测修正）** | 🔴 **A1 实测：2.6.0 拒绝 `dim=1`**，服务端原文 `invalid dimension: 1. should be in range 2 ~ 32768` ⇒ **实测下限是 2**（官方 `limitations` 页只写上限、**未给下限**，是文档缺口）。按 RK-1 的既定回退取 **`dim=4`**（比下限 2 留一倍余量，且是 U-1 里预先批过的值）；`MILVUS_LEXICON_DIM` 仍是**免改代码**的覆盖口 |
| 索引 | `FLAT` + `L2` | 永不参与 ANN，用最省的 |
| 值 | ✅ **常量 `[0, 0, 0, 0]`**（`dim=4`） | ⚠ **本方案最重要的简化**：常量 ⇒ **不需要 embedding 调用、不需要增量回填**（§6.3）。🔴 **v3.6 口径**：线格式是**整数字面量** `[0,0,0,0]`（`Json.putNumber` 对整值不加小数点，与 Node `JSON.stringify` 同口径），**不是**浮点写法 —— golden 逐字节比对，两种写法不等价 |
| 是否出现在 `outputFields` | **否** | 读写两端都不投影它 |

⚠ **必须写进消费契约**：「`placeholder_vector` 恒为常量，**禁止对它发 `search`**」——
否则会得到**所有行距离相同的伪结果**且**不报错**（§9.3）。
✅ **v3.5 已实测证实**：对该字段发 `entities/search` **返回 200 / code=0**、命中 3 行且 `distance` **全为 0** ⇒ 契约里那句「禁止」是**唯一防线**（RK-3）。
✅ **A1 其余项全部实测通过**（`dim=4` + `FLAT`/`L2`/`indexName=placeholder_idx` + `graph_id` partition key + `numPartitions=16` +
`enableDynamicField=false` + 14 个字段名集合 + `load` → `LoadStateLoaded`/`loadProgress=100`），明细见 §10.5。

### 3.5 长度校验与超限处置（⚠ 一律报错，不截断）

✅ **U-6 已确认并扩展**：关键词、关键词组等**任何字段**超过长度 / 容量上限时**一律抛错**，
**不截断、不丢弃、不「warn 后继续」**。

| 情况 | 处置 | 错误码 |
| --- | --- | --- |
| 标量超 `max_length`（`pk` / `graph_id` / `leaf_ref` / `title` / `func_id` / `menu` / `scene_type` / `desc`） | **抛错**，整批不写 | `MILVUS_LEXICON_VALUE_TOO_LONG`（**新增**） |
| 数组元素超 `max_length=512`（四个 `rp_*`） | **抛错**，整批不写 | `MILVUS_LEXICON_VALUE_TOO_LONG`（**新增**） |
| 数组元素个数超 `max_capacity=512`（四个 `rp_*`） | **抛错**，整批不写 | `MILVUS_LEXICON_ARRAY_TOO_LARGE`（**新增**） |
| 写完后 `count` ≠ 期望行数 | **抛错** | `MILVUS_LEXICON_MISMATCH`（**新增**） |
| ⚠ **v3.6 新增**：词表行不是对象，或行上**缺 `sceneId`**（⇒ `pk` 为空） | **抛错**，整批不写 | `MILVUS_ENTITY_INVALID`（**复用既有码**，不是新增） |
| `rp_*` 在文档里缺席 | ✅ 写**空数组 `[]`**，不写 `null`、**不设 `nullable`**（U-2） | — |
| `rp_*` 元素的空白 | **不处理**（`buildSceneRows` 已 trim 并丢空串，`TreeRows.java:517`）⇒ 原文直通 | — |

⚠ **v3.5 实测修正：`max_length` 的单位是 UTF-8 字节，不是字符**（批次 0，§10.5）。服务端原文：
`length of varchar field title exceeds max length, row number: 0, length: 900, max length: 512: invalid parameter`
（300 个汉字 = 900 字节 ⇒ 被拒）；数组元素同样按字节（513 个汉字 = 1539 字节 ⇒
`length of Array array field "rp_recall_terms" exceeds max length, … length: 1539, max length: 512`）。
⇒ **`requireFit` 必须按 `value.getBytes(StandardCharsets.UTF_8).length` 与上限比较**，
错误文案里同时给出**字符数与字节数**（运维排查时两者都要看）。
⚠ `max_capacity=512` 是**元素个数**，与字节无关（v4+ 实测 12 个 / 4 个 / 13 个均远未触及）。
⚠ **2026-11-25 由 128 提到 512**：v1 图存在单场景 **140 条别名**（LLM 生成未收敛），128 会直接拒部署
（`pk=…:scene:02000004:0 field=rp_aliases 个数=140 上限=128`）；既有 collection 需 **drop 重建**
（`MilvusLexiconStore.ensure` 读到旧表 `max_capacity` 不足会以 `MILVUS_SCHEMA_MISMATCH` 显式报错，
不做静默重建——同 collection 可能还有其他 `graph_id` 的行）。

**校验时机**：在 `LexiconRows.build` 里完成，即**发任何写请求之前**。
⇒ 错误信息可以带上 `pk` / 字段名 / 实际长度 / 上限，且**不留下「写了一半」的中间态**；
失败时 Milvus 里**保持上一版词表不变**（§5.3）。

⚠ **与主 collection 的口径差异（有意为之）**：`MilvusStore.toEntity`（`graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusStore.java:753`）
对**展示字段截断**（`clip`，`:829`）、只对 `pk` / `graph_id` 这类身份字段抛错；**本方案全字段抛错**。理由：

1. 静默截断关键词会造成**漏召回且无人察觉** —— 比一次部署失败更贵；
2. 词表值来自**受控的文档与建图提示词**，超限属于**数据质量缺陷**，应当在部署时暴露给内容 owner，
   而不是被存储层悄悄抹平。

⚠ **服务端也在强制同一套上限**（实测 `code=1100 … invalid parameter`）⇒ build 阶段的校验**不是唯一防线**，
但**仍然必要**：服务端文案只给 `row number` / `array index`（**没有 pk、没有业务字段名**），且失败发生在**写请求中途**
⇒ 可能留下半成品。build 阶段校验能给全 `pk` + 字段名 + 实际/上限，并保证**发请求之前就失败**（§5.3）。

⚠ **代价（必须知晓）**：**一条脏数据会让该 target 的整个部署 `failed`**（U-4 已定「不静默」）。
处置 = 修文档 → 重新部署；因为 pk 确定性 + 每轮全量 upsert，**重跑是安全的**（§6.2）。
✅ 上限取值**已由 A13「只校验不写」干跑用真实生产源表定稿**（§10.4）：**零超限**、每项都有数量级余量 ⇒ **无需放宽**（§12 U-11 已关闭）。

### 3.6 建表 REST 载荷

`POST /v2/vectordb/collections/create`

```json
{
  "collectionName": "graph_scene_text_lexicon",
  "schema": {
    "autoID": false,
    "enableDynamicField": false,
    "fields": [
      { "fieldName": "pk",          "dataType": "VarChar", "isPrimary": true,
        "elementTypeParams": { "max_length": "200" } },
      { "fieldName": "graph_id",    "dataType": "VarChar", "isPartitionKey": true,
        "elementTypeParams": { "max_length": "128" } },
      { "fieldName": "leaf_ref",    "dataType": "VarChar", "elementTypeParams": { "max_length": "200" } },
      { "fieldName": "scene_index", "dataType": "Int32" },
      { "fieldName": "title",       "dataType": "VarChar", "elementTypeParams": { "max_length": "512" } },
      { "fieldName": "func_id",     "dataType": "VarChar", "elementTypeParams": { "max_length": "64" } },
      { "fieldName": "menu",        "dataType": "VarChar", "elementTypeParams": { "max_length": "1024" } },
      { "fieldName": "scene_type",  "dataType": "VarChar", "elementTypeParams": { "max_length": "64" } },
      { "fieldName": "desc",        "dataType": "VarChar", "elementTypeParams": { "max_length": "65535" } },
      { "fieldName": "rp_aliases",  "dataType": "Array", "elementDataType": "VarChar",
        "elementTypeParams": { "max_capacity": "512", "max_length": "512" } },
      { "fieldName": "rp_recall_terms", "dataType": "Array", "elementDataType": "VarChar",
        "elementTypeParams": { "max_capacity": "512", "max_length": "512" } },
      { "fieldName": "rp_recall_term_sets", "dataType": "Array", "elementDataType": "VarChar",
        "elementTypeParams": { "max_capacity": "512", "max_length": "512" } },
      { "fieldName": "rp_negative_examples", "dataType": "Array", "elementDataType": "VarChar",
        "elementTypeParams": { "max_capacity": "512", "max_length": "512" } },
      { "fieldName": "placeholder_vector", "dataType": "FloatVector",
        "elementTypeParams": { "dim": "4" } }
    ]
  },
  "indexParams": [
    { "metricType": "L2", "fieldName": "placeholder_vector", "indexName": "placeholder_idx",
      "params": { "index_type": "FLAT" } }
  ],
  "params": { "numPartitions": 16 }
}
```

⚠ 载荷形态**逐字对齐**既有 `MilvusClient.buildCollectionSchema`（`graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusClient.java:745`）：
`max_length` 与 `dim` 都是**字符串**、`autoID=false`、`enableDynamicField=false`、索引随建表**一次提交**。
⚠ 建表用 `elementDataType`；只有 `collections/fields/add` 才用 `elementType`（**本方案不用 AddField**）。
✅ **U-3 已确认，且批次 0 实测通过**：字段名用 **`desc`**（与检索侧 `IntentLexicon.desc` 同名，装配时零转换）；
**2.6.0 建表未报保留字冲突**，`describeCollection` 回来就是 `desc VarChar(65535)` ⇒ **不需要**回退改名 `description`。
⚠ 上面这份载荷**已逐字实测通过**（§10.5，`dim` 改为 `4`）：建表 → describe → load → upsert → query → delete → drop 全链路可用。

---

## 4. 数据来源与字段映射

### 4.1 数据源（全部内存，零 HugeGraph 请求）

| 输入 | 来源 | 提供什么 |
| --- | --- | --- |
| `document` | 部署入参（`GraphDeployer.deployGraph` 已解析好，`GraphDeployer.java:532`） | 承载节点的 `properties.func_id` / `properties.menu`；⚠ **v3.4**：`desc` 改从 `row.props.sd_description` 取，**不再依赖节点属性是否被模板声明** |
| `prebuilt.sceneMeta.rows[]` | `TreeRows.buildSceneRows(document, graphId)`（`GraphDeployer.java:403`；实现见 `graph-builder-core/src/main/java/com/graphbuilder/core/backend/TreeRows.java:423`） | `sceneId` / `leafKey` / `sceneIndex` / `docNodeId` / `sceneType` / `title` / `props.rp_*` / ⚠ **v3.4 新增依赖** `props.sd_description`（`TreeRows.java:72`） |
| `prebuilt.tree.cypherIdByDocId` | `TreeRows.buildTreeRows(...)`（`GraphDeployer.java:336`；写入 tree JSON 见 `TreeRows.java:147`） | `docNodeId → 顶点 id`，用于解析 `leaf_ref` |

⚠ **`prebuilt.sceneMeta` 缺席时的兜底**（R3）：自行调用 `TreeRows.buildSceneRows(document, graphId)`。
`prebuilt.tree` 缺席时 `leaf_ref` 回落到 `GraphIds.leafNodeId(graphId, leafKey)`（§4.3）。

⚠ **不使用的输入**：`vectorRows`（需要 embedding）、`HugeGraphBackend.buildHugeGraphRows` 的产物、
任何 HugeGraph REST 调用 ⇒ **词表同步可以在向量化失败/跳过时照常完成**。

### 4.2 逐字段映射

新类 `LexiconRows.build(document, graphId, sceneMetaRows, cypherIdByDocId)` → `ArrayNode`，
每行键序固定如下（**键序即 upsert 实体的键序**）：

| Milvus 字段 | 表达式 | 备注 |
| --- | --- | --- |
| `pk` | `row.sceneId` | 已由 `buildSceneRows` 用 `GraphIds.sceneNodeId` 生成（`TreeRows.java:463`） |
| `graph_id` | `graphId` | 原值 |
| `leaf_ref` | `cypherIdByDocId[row.docNodeId]` ?? `GraphIds.leafNodeId(graphId, row.leafKey)` | §4.3 |
| `scene_index` | `row.sceneIndex` | `TreeRows.java:457` |
| `title` | `requireFit(row.title, 512)` | `buildSceneRows` 已定死口径（`TreeRows.java:500`）；⚠ 超限抛错（§3.5）；**实测 max 23** |
| `func_id` | `requireFit(orEmpty(node.properties.func_id), 64)` | `node` = `document.nodes` 中 `id == row.docNodeId` 的那个（写入见 `IdTreeMapper.java:651`）；**实测 max 8** |
| `menu` | `requireFit(orEmpty(node.properties.menu), 1024)` | ⚠ **U-14 新增（保留）**；与 `FunctionNode.menu` 同源（`IdTreeMapper.java:654`、`HugeGraphBackend.java:347`）；**实测 max 57** |
| `scene_type` | `requireFit(row.sceneType, 64)` | ⚠ **v3.4 订正**：值域 = `QUERY` / `CANCEL` / `CHANGE` / `DO` / `ASK`（`executionModeOf` 另提 `HELP`），缺省 `QUERY`（`IdTreeMapper.java:1369`）；**实测 max 6** |
| `desc` | `requireFit(orEmpty(row.props.sd_description), 65535)` | ⚠ **v3.4 换源**：`semantic_definition.description` → `sd_description`（`TreeRows.java:72`），由 `buildScene` **无条件写**（`IdTreeMapper.java:1439`）⇒ 不受模板 `declared` 影响；与 `FunctionNode.description` **同源同值**（`HugeGraphBackend.java:352`）；缺席 → **空串**；**实测 max 320** |
| `rp_aliases` | `stringArray(row.props.rp_aliases)` | 缺席 → `[]`；⚠ 元素 >512 或个数 >512 **抛错**（§3.5） |
| `rp_recall_terms` | `stringArray(row.props.rp_recall_terms)` | 同上 |
| `rp_recall_term_sets` | `stringArray(row.props.rp_recall_term_sets)` | 同上；⚠ **元素不拆分**，原样保留词组串 |
| `rp_negative_examples` | `stringArray(row.props.rp_negative_examples)` | 同上 |
| `placeholder_vector` | 常量 `[0, 0, 0, 0]` | §3.4 |

⚠ `document.nodes` 需先建成 `Map<docNodeId, properties>` 一次（O(N)），避免逐行扫描；
⚠ **v3.4 后只有 `func_id` / `menu` 两个字段需要这张表**（`desc` 已改从 `row.props` 取；`title` / `scene_type` / `scene_index` / 四个 `rp_*` 本来就在 `row` 上）。
⚠ `requireFit(value, max)` = 「**`utf8Length(value) <= max`** 则原样返回，否则抛 `MILVUS_LEXICON_VALUE_TOO_LONG`」。
⚠ **v3.5 实测：`max` 的单位是 UTF-8 字节**（§3.5 / §10.5）⇒ `utf8Length(value) = value.getBytes(StandardCharsets.UTF_8).length`，
**不是** `value.length()`；错误文案同时给出**字符数与字节数**。
`stringArray(node)` = 「缺席 → `[]`；逐元素 `requireFit(512)`（按字节）；**元素个数** > 512 抛 `MILVUS_LEXICON_ARRAY_TOO_LARGE`」。
⚠ **`leaf_ref` 与 `pk` 同样过 `requireFit(200)`**（`leafKey` 可能是文档节点 id，长度不受控）。
⚠ **`rp_*` 一律不去重、不排序、不合并**（✅ U-12）—— 元素顺序与文档 `retrieval_profile` 里的原始顺序一致，
保证「与 HugeGraph 逐字相同」，跨库对账脚本才能成立；重复元素原样保留（对 IDF 的影响属检索侧既有行为）。
⇒ **本方案不使用 `MilvusStore.clip`**（截断），与主 collection 的口径差异见 §3.5。

### 4.3 `leaf_ref` 解析规则

必须与图库 Scene 顶点的 `leaf_ref` **完全一致**，否则检索侧无法用它跨库关联。
既有规则在 `TreeRows.buildVectorRowsWithAnchors`（`TreeRows.java:327`）：

```
anchorId = cypherIdByDocId[material.leafId] 非空 ? cypherIdByDocId[material.leafId]
                                                : GraphIds.leafNodeId(graphId, leafKey)
```

本方案对 Scene 行套用**同一条规则**，把 `material.leafId` 换成 `row.docNodeId`
（二者同义：都是「场景挂在哪个文档节点上」）。
`cypherIdByDocId` 本身的构造见 `TreeRows.java:191`：LEAF 节点 → `leafNodeId(graphId, leafKeyOf(node))`，
非 LEAF → `treeNodeId(graphId, node.id)`。

### 4.4 ⚠ 与 HugeGraph Scene 顶点的差异（词表更全）

| 维度 | HugeGraph `Scene` 顶点 | Milvus 词表行 |
| --- | --- | --- |
| 生成条件 | **只对出现在 `vectorRows` 里的 sceneId 生成**（`HugeGraphBackend.java:220`）⇒ 零素材的场景**没有顶点** | 对 `sceneMeta.rows[]` 的**每一行**生成 ⇒ **零素材场景也有词表行** |
| 后果 | 「有 `rp_recall_terms` 但 `userGoal`/`description`/`aliases` 全空」的场景**在图库里查不到** | 该场景**能被词法召回** |

⇒ **这是有意的增强，不是不一致**：词法召回本来就不需要向量素材。
⚠ 但**闭合校验不能拿「Scene 顶点数」当词表行的期望值**，期望值 = `sceneMeta.rows.length`（§5.2 步骤 6）。

### 4.5 确定性主键与幂等

`pk = graphId + ":scene:" + leafKey + ":" + sceneIndex`（`GraphIds.java:39`）
⇒ **同一份文档重复部署得到同一批 pk** ⇒ `upsert` 幂等、`pruneStale` 可差分。
这是 §6 增量方案成立的唯一前提。

---

## 5. 业务处理流程

### 5.1 部署时序（接线点）

```
GraphDeployer.deployGraph
  ├─ 解析 document / 收集素材 / 向量化
  ├─ prebuilt.tree       = TreeRows.buildTreeRows(...)          (GraphDeployer.java:336)
  ├─ prebuilt.sceneMeta  = TreeRows.buildSceneRows(...)         (GraphDeployer.java:403)
  └─ 逐 target：
       GraphDeployer.deployDocumentToTarget(request, emit)      (GraphDeployer.java:229)
         ├─ backend  = backends.resolveBackend(target)
         ├─ store    = vectorStores.resolveVectorStore(target)  (GraphDeployer.java:232)
         ├─ summary  = backend.deployDocument(request)          (GraphDeployer.java:254)  ← 图 + 主 collection
         └─ ★ 新增：lexicon = syncLexicon(target, request, store 配置, emit)
              └─ summary.set("lexicon", lexicon)                ← 加法，不动既有键序
```

⚠ **顺序**：词表同步放在 `backend.deployDocument` **成功返回之后**。
图库部署失败（抛异常）⇒ **不写词表**，避免「图库是旧版、词表是新版」的错配。
⚠ **R2**：这一步在 `GraphDeployer` 里，**不在** `HugeGraphBackend` 里 ⇒ 与图后端无关。

### 5.2 同步算法（`MilvusLexiconStore.sync`）

| 步骤 | 动作 | 失败处置 |
| --- | --- | --- |
| 0 | **门禁**（在 `GraphDeployer.syncLexicon` 里）：`VectorStores.resolveLexiconStore(target)` 返回 `null` ⇒ **直接 return，摘要里不写 `lexicon` 键**。⚠ **v3.6 修正**：返回 `null` 的条件是 `provider != "milvus"` **或**宿主自定义了 `milvus` 实现（`customStores.containsKey("milvus")`）；**不再写 `{skipped:"provider"}`**（会让 deploy golden 大批用例逐字节 diff，见 v3.6 ②） | — |
| 1 | **ensure**：`listCollections` 里没有该 collection ⇒ `createCollection`（§3.6 载荷）；有 ⇒ `describeCollection` 校验**字段名集合** / `graph_id` 的 **partition key** 标记 / 占位向量 **`dim`**。⚠ **并发建表容错**：`createCollection` 抛错后**再 `listCollections` 一次**，若已存在则视为成功（`created` 仍按首次判定） | ⚠ **v3.6：三个校验各自一个错误码，全部复用既有码**（与 `MilvusStore.ensure` 同口径）：字段不符 ⇒ `MILVUS_SCHEMA_MISMATCH`（body 带 `missing[]`，文案含「drop 后重新部署自动建表」）；`graph_id` 不是 partition key ⇒ `MILVUS_PARTITION_KEY_MISSING`；`dim` 不一致 ⇒ `MILVUS_DIM_MISMATCH`（body 带 `actualDim` / `targetDim`）。**不自愈**（不做 AddField，§9.1） |
| 2 | **load**：`ensureLoaded(collection)`（`MilvusClient.java:214`，内部 `loadCollection` + 轮询 `getLoadState`） | 超时 ⇒ 抛错 |
| 3 | **build + 校验**：`LexiconRows.build(document, graphId, sceneMetaRows, cypherIdByDocId, dim)`（§4.2，⚠ v3.6 末位多一个 `dim`）；⚠ 在此完成 §3.5 的**全部长度 / 容量校验**，**超限直接抛错、一个写请求都不发** | ① `document` 与 `prebuilt.sceneMeta` 都缺席 ⇒ 返回 `{provider, collection, skipped:"no-document"}`，**不写不删**（⚠ 这是**唯一**会写 `skipped` 的分支）；② 超长 / 超容量 ⇒ 抛 `MILVUS_LEXICON_VALUE_TOO_LONG` / `MILVUS_LEXICON_ARRAY_TOO_LARGE`；③ 行不是对象 / 缺 `sceneId` ⇒ 抛 `MILVUS_ENTITY_INVALID`（v3.6） |
| 4 | **upsert**：按批大小分批 `upsertRows`。🔴 **v3.6 修正：缺省批 = `100`，上限钳 `500`**（`DEFAULT_UPSERT_BATCH` / `UPSERT_BATCH_CAP`），且 `fromTarget` **不转发** `target.vector.upsertBatch`（理由见 v3.6 ⑥；⚠ env `MILVUS_UPSERT_BATCH` **仍然生效**，与主链路同一个变量）；408（`MV_HTTP_408`，或文案含 `408`/`timeout`/`deadline`）时**批大小减半、用更小的批重试同一起点**，减半时透 `{downshift:<新批>}` 给进度回调；批减到 1 仍失败 ⇒ 原样上抛 | 抛错 ⇒ 该 target 部署 **failed**（§5.3） |
| 5 | **prune**：`listPks(collection, graphId, pageSize)`（`pageSize` 缺省 **500**）取现存 pk 全集，减去本轮期望 pk 全集，差集按 `pruneBatch`（缺省 **500**）分批 `deleteByPks` | 同上 |
| 6 | **自校验**：`count(collection, "graph_id == \"<graphId>\"")` 必须 **== 期望行数**，否则抛 `MILVUS_LEXICON_MISMATCH`（**新增错误码**） | 抛错 ⇒ 该 target 部署 **failed** |

⚠ 步骤 6 是本 collection 的**闭合校验等价物**：不接进 `DeployClosure`（避免动既有 golden），
但在同步内部**硬失败**，绝不静默。

### 5.3 失败处理

| 情况 | 处置 | 理由 |
| --- | --- | --- |
| 词表同步抛错 | ✅ **该 target 的部署结果标记 `failed`**，异常原样上抛（**不 catch 成 warn**）—— **U-4 已确认** | 词表是本方案的核心产物；静默吞掉正是既有缺陷 D1 的成因，不重犯 |
| ⚠ **字段超长 / 数组超容量**（§3.5） | 在 **build 阶段**抛 `MILVUS_LEXICON_VALUE_TOO_LONG` / `MILVUS_LEXICON_ARRAY_TOO_LARGE`；**一个写请求都不发** ⇒ Milvus 里**保持上一版词表不变**；错误信息带 `pk` / 字段名 / 实际长度 / 上限 | **U-6 已确认「报错」**：静默截断会造成**漏召回且无人察觉**，比部署失败更贵 |
| 图后端部署失败 | **不执行**词表同步 | 避免版本错配（§5.1） |
| `provider != milvus`，**或**宿主自定义了 `milvus` 实现 | 🔴 **v3.6 修正：跳过，且摘要里完全不写 `lexicon` 键**（`resolveLexiconStore` 返回 `null` ⇒ `syncLexicon` 直接 return） | 没配 Milvus 就没有可写的地方；⚠ **不写 `{skipped:"provider"}`** 是为了守住既有 deploy golden 的键序契约（v3.6 ②）—— 跳过是**常态**，多一个键就要重刷大批 golden |
| 无 `document` 且无 `prebuilt.sceneMeta` | **跳过**，摘要写 `lexicon.skipped="no-document"`；⚠ **不 prune** | 宁可不更新，也不能把词表清空 |

### 5.4 进度与摘要

- **进度事件**：复用既有 `vectors` 阶段（`onProgress("vectors", {...})`），事件体加
  `{ "provider": "milvus-lexicon", "done": n, "total": n }`。
  ⚠ **不新增阶段名** —— `DeployStepPlan.DEPLOY_STEP_PLAN` 的键序即前端渲染契约
  （`graph-builder-server/src/main/java/com/graphbuilder/server/service/DeployStepPlan.java:76`），
  未知阶段会被追加到末尾、打乱进度条顺序。
- **摘要**：部署结果新增 `lexicon` 段（**加法**）：

```json
{
  "lexicon": {
    "provider": "milvus-lexicon",
    "collection": "graph_scene_text_lexicon",
    "created": false,
    "dim": 4,
    "expected": 1827,
    "upserted": 1827,
    "batches": 19,
    "effectiveBatch": 100,
    "pruned": 7,
    "examined": 1834,
    "remaining": 1827
  }
}
```

⚠ **v3.6：键序即实现的实际输出顺序**（`MilvusLexiconStore.sync`），共 **11 个键**：
`provider, collection, created, dim, expected, upserted, batches, effectiveBatch, pruned, examined, remaining`。
- `created` = 本轮是否**新建**了 collection；`dim` = ensure 后实际使用的占位向量维度；
- `effectiveBatch` = **减半后**的批大小（未发生 408 时 == 缺省 100）；`batches` = 实际发出的 upsert 批数；
- `examined` = prune 时从库里读回的 pk 总数，`pruned` = 其中被删掉的陈旧行数；
- `remaining` = `count(graph_id == <graphId>)` 的结果，**必须 == `expected`**，否则抛 `MILVUS_LEXICON_MISMATCH`（§5.2 步骤 6）。
- ⚠ **跳过分支的键形态**：`provider != milvus` ⇒ **整个 `lexicon` 键都不存在**；
  无文档 ⇒ `{"provider":"milvus-lexicon","collection":"…","skipped":"no-document"}`（只有 3 个键）。

- **运维文案**：中文，与既有部署文案同风格（例如「同步关键词词表」「清理陈旧词表行」）。

---

## 6. 增量同步方案

### 6.1 结论：全量 upsert + prune 就是增量方案

`prebuilt.sceneMeta` 由 `TreeRows.buildSceneRows(document, graphId)` **每轮从整份文档重建**
（`GraphDeployer.java:403`）⇒ **词表行每轮都是全量可得的**。因此：

| 环节 | 做法 |
| --- | --- |
| 新增场景 | 新 pk ⇒ `upsert` 直接插入 |
| 修改关键词 | 同 pk ⇒ `upsert` **整行覆盖**（Milvus 的 upsert = delete + insert） |
| 删除场景 | pk 不在期望集合里 ⇒ `pruneStale` 删除 |
| 重命名/移动 | `leafKey` 变 ⇒ pk 变 ⇒ 旧行走 prune、新行走 upsert |

⚠ **不需要**「本轮变了哪些行」的差分信息 ⇒ **不依赖** `GraphDeployDiff` 的 diff 结果。

### 6.2 幂等性

- `pk` 由 `(graphId, leafKey, sceneIndex)` 唯一确定（§4.5）⇒ 同一文档重复部署 N 次，结果与 1 次相同。
- `upsert` 是整行覆盖 ⇒ 不存在「部分字段残留旧值」。
- `pruneStale` 只删「库里有、期望里没有」的 ⇒ 重复执行无副作用。
- ⚠ **前提**：`upsert` 的实体必须**带全部 14 个字段**（含 `placeholder_vector`）。
  Milvus 的 upsert 是**整行替换**，漏字段会把该字段写成默认值。
  ✅ **v3.5 已实测证实**：漏掉 `menu` 的 upsert **返回 200 / `code=0`（不报错）**、读回 `menu == ""`
  ⇒ 漏字段是**静默**的，只能在写入侧保证（`LexiconRows.toEntity` 恒产出全部 14 个键 + 单测 L1 逐字比键序）。

### 6.3 为什么不需要回填 / 对账 / hash 变更

| 主 collection `graph_scene_text` 的难题 | 词表 collection 为什么没有 |
| --- | --- |
| 增量下「只重算变更行的 embedding」⇒ 未变更行缺 embedding，需要 `readEmbeddings` **回填**旧向量才能 upsert | 占位向量是**常量** ⇒ 每行都能就地构造，**永远不缺向量** |
| `rp_*` 不进 `metaHash` / `contentHash`（`GraphDeployDiff.java:167` 只含 leafTitle/menu/sceneType）⇒ 关键词变了 diff 发现不了，只能靠 `reconcileScalars` 全量逐 pk 比对兜底 | **每轮全量 upsert** ⇒ 关键词变化**必然**被写入，**不需要 diff 发现它** |
| 标量对账要读回全库标量再比对（一次额外全量读） | 省掉这次读：**写全量比读全量再比对更便宜** |

⇒ ⚠ **不动** `ContentHash.HASH_VERSION`、不动 `metaHash` / `contentHash` 口径、不动 `DeployManifest`。

### 6.4 边界场景

| 场景 | 行为 |
| --- | --- |
| `steps.vectors=false`（纯图结构部署） | **照常同步**（R3：自行 `buildSceneRows` 兜底）⇒ 词表不会因为「这轮不重算向量」而 stale |
| `steps.sceneMeta=false`（显式关掉） | 同上，**照常同步**（词表不共用这个开关；⚠ 若要联动见 §12 U-7） |
| 向量化失败（embedding 服务不可用） | `backend.deployDocument` 先失败 ⇒ **不执行**词表同步（§5.3） |
| 图后端 = `neo4j` 但 `target.vector.provider=milvus` | **照常同步**（R2：接线点与图后端无关） |
| 图后端 = `neo4j` 且 `provider=neo4j-native` | **跳过**（没有 Milvus 可写） |
| 同一 graphId 并发部署 | 与主 collection 同风险等级（既有部署本就不允许并发同一 graphId），本方案不额外加锁 |
| collection 不存在 | 步骤 1 自动创建（**首次部署即建表**，无需人工介入） |
| collection 存在但 schema 不符（例如手工改过） | 抛 `MILVUS_SCHEMA_MISMATCH`，**不自愈**（P1：drop 重建，§9.1） |

### 6.5 上线重建流程（一次性）

```
1. 停止部署入口
2. milvus> drop collection graph_scene_text_lexicon      # 若已存在（首次上线可跳过）
3. 上新代码
4. 触发一次全量部署 → 步骤 1 自动建表 → 全量 upsert → prune（空）→ 自校验通过
5. 抽查：query 一行，逐字段与文档原文比对（§10.3）
```

⚠ 主 collection `graph_scene_text` **不需要 drop**（本方案一个字段都没改）。

---

## 7. 接口设计

### 7.1 新增内部 API

⚠ **v3.6：以下是落地后的最终签名**（与源码逐字一致）；v3.5 的草案签名（`build` 四参 / `toEntity` 两参）已作废。

**① `LexiconRows`（新类，`core/backend` 包，零 Spring 依赖，`LexiconRows.java:37`，305 行）**

```java
public final class LexiconRows {
    // ── 常量（建表、校验、投影共用同一份，§3.2 的 schema 是唯一真源）──
    public static final Map<String, Integer> LEXICON_MAX_LENGTH;        // 8 个标量字段的 max_length（单位 = UTF-8 字节）
    public static final List<String> LEXICON_ARRAY_FIELDS;              // 四个 rp_*
    public static final int ARRAY_ELEMENT_MAX_LENGTH = 512;             // 数组元素上限（字节）
    public static final int ARRAY_MAX_CAPACITY = 512;                   // 数组元素个数上限（2026-11-25：128 → 512）
    public static final String PLACEHOLDER_VECTOR_FIELD = "placeholder_vector";
    public static final String PLACEHOLDER_INDEX_NAME = "placeholder_idx";
    public static final String PLACEHOLDER_METRIC = "L2";
    public static final String PLACEHOLDER_INDEX_TYPE = "FLAT";
    public static final int DEFAULT_PLACEHOLDER_DIM = 4;                // 🔴 2.6.0 拒绝 dim=1，实测下限 2
    public static final List<String> LEXICON_SCHEMA_FIELDS;             // 建表字段序（13 个，不含向量）
    public static final List<String> LEXICON_ENTITY_FIELDS;             // 实体键序（14 个）—— 键序即契约，L1 逐字比对
    public static final List<String> LEXICON_FIELDS;                    // 读取投影（12 个）= outputFields 顺序
    public static final String COLLECTION_SUFFIX = "_lexicon";          // U-5 派生命名

    /** 全量构建实体数组；⚠ 返回前完成 §3.5 的全部长度 / 容量校验（抛错时调用方一个写请求都还没发）。 */
    public static ArrayNode build(JsonNode document, String graphId, JsonNode sceneMetaRows,
                                  Map<String, String> cypherIdByDocId, int dim);

    /** 单行 → 实体（键序固定为 LEXICON_ENTITY_FIELDS，恒产出全部 14 个键）。 */
    public static ObjectNode toEntity(String graphId, JsonNode row, JsonNode nodeProperties,
                                      Map<String, String> cypherIdByDocId, int dim);

    /** leaf_ref 解析（§4.3）：cypherIdByDocId[docNodeId] 优先，缺席回落 GraphIds.leafNodeId。 */
    public static String leafRef(String graphId, JsonNode row, Map<String, String> cypherIdByDocId);

    /** 🔴 按 UTF-8 字节判长；超限抛 MILVUS_LEXICON_VALUE_TOO_LONG（body = {pk, field, chars, bytes, max}）。 */
    public static String requireFit(String value, String field, String pk, int max);

    /** 数组字段归一：非数组 → []；逐元素按字节校验；个数 > 512 → MILVUS_LEXICON_ARRAY_TOO_LARGE。 */
    public static ArrayNode stringArray(JsonNode value, String field, String pk);

    public static int utf8Length(String value);
    public static ArrayNode placeholderVector(int dim);                 // 整数字面量 [0,0,0,0]
}
```

⚠ **`build` / `toEntity` 为什么比 v3.5 草案多两个参数**：`nodeProperties` 是 `document.nodes` 里
`id == row.docNodeId` 的那个节点的 `properties`（`func_id` / `menu` 的唯一来源，§4.2），
由 `build` 内部一次性建成 `Map` 后逐行下发（O(N)，不逐行扫文档）；`dim` 必须与 collection 的实际 schema 一致
（`ensure` 之后才知道），所以由 `MilvusLexiconStore.sync` 传入而不是取常量。

**② `MilvusLexiconStore`（新类，`core/vector` 包，`MilvusLexiconStore.java:38`，722 行）**

```java
public final class MilvusLexiconStore implements AutoCloseable {
    public static final String PROVIDER = "milvus-lexicon";
    public static final double PAGE_LIMIT_MAX = 16_000d;   // 单页 limit（与 MilvusStore 同口径）
    public static final double MAX_WINDOW = 16_384d;       // offset 翻页的单窗口上限
    public static final int PAGE_GUARD = 20_000;           // 翻页硬闸，防死循环

    public static MilvusLexiconStore create(JsonNode options, Map<String, String> env, HttpTransport transport,
                                            LongSupplier clock, LongConsumer sleeper);
    public static MilvusLexiconStore fromTarget(JsonNode target, Map<String, String> env, HttpTransport transport,
                                                LongSupplier clock, LongConsumer sleeper);
    public static String deriveCollection(String baseCollection);   // <base>_lexicon

    public String dbName();  public String collection();  public double dim();  public MilvusClient client();

    /** args: {dim}；返回 {provider, collection, created, dim, loadState, polls}。 */
    public ObjectNode ensure(ObjectNode args);

    /** args: {graphId(必填), document, sceneMetaRows, cypherIdByDocId, batch, pruneBatch, pageSize, dim}。
     *  返回 §5.4 的 11 键摘要；无输入时返回 {provider, collection, skipped:"no-document"}。 */
    public ObjectNode sync(ObjectNode args, VectorProgress progress);

    /** 删除「库里有、本轮期望里没有」的陈旧行；返回 {deleted, examined, batches}。 */
    public ObjectNode pruneStale(String graphId, Set<String> expectedPks, JsonNode opts);

    public double count(ObjectNode args);          // count(graph_id == <graphId>)，强制 Strong
    public ArrayNode listPks(ObjectNode args);     // pk 游标翻页（不靠 offset，绕开 16384 窗口）
    /** ⚠ Array 字段回来是嵌套 proto-JSON，内部已 unwrap 成纯数组（§7.3）；检索侧须同构实现。 */
    public ArrayNode readAll(ObjectNode args);     // 全量拉词表，翻页透明

    public static ObjectNode rowOf(JsonNode row);        // 原始行 → 12 键投影行（标量不动、数组 unwrap）
    public static ArrayNode unwrapArray(JsonNode value); // 三形态归一：{Data:{StringData:{data:[]}}} / {Data:null} / 已是纯数组

    public void close();
}
```

⚠ **不实现 `VectorStore` SPI**（`graph-builder-core/src/main/java/com/graphbuilder/core/backend/VectorStore.java:27`）：
它没有向量语义（不做 ANN、不做 embedding），塞进 SPI 会污染 `external()` / `capabilities()` 的既有含义。
⚠ **`MilvusStore` 一个字都没改**（§8.3）：翻页常量按同口径**私有复制**了一份，只复用了它的
`public static fieldDim(...)`（解析 describe 回来的向量维度）。

**③ `VectorStores.resolveLexiconStore`（加法，`VectorStores.java:137`）**

```java
/** 返回 null ⇒ 调用方跳过、且不在摘要里写 lexicon 键（v3.6 ②）。 */
public MilvusLexiconStore resolveLexiconStore(JsonNode target);
```

两种情况返回 `null`：① `provider != "milvus"`（含缺省 `neo4j-native`）；② 宿主为 `milvus` 注册了**自定义**向量存储
（那个实现指向的未必是 Milvus，词表不能盲写；与 `resolveVectorStore` 的「自定义优先」同口径）。
与 `resolveVectorStore` 一样**每次调用都新建实例** ⇒ 调用方用完即 `close()`（`GraphDeployer.syncLexicon` 用 `finally` 保证）。

**④ `MilvusClient.buildLexiconCollectionSchema`（加法，`MilvusClient.java:819`；⚠ 不改既有 `buildCollectionSchema:745`）**

```java
public static ObjectNode buildLexiconCollectionSchema(JsonNode options);
// options: {collectionName, dim(默认 4), numPartitions(默认 16)}
// 另加两个私有辅助：lengthParam(field)（MilvusClient.java:900）、arrayField(name, maxCapacity, maxLength)（:912）
```

⚠ **不参数化既有 `buildCollectionSchema`（`MilvusClient.java:745`）**：它硬编码 11 个 SceneText 字段，
是主链路的冻结契约（golden 逐字节比对）。**新增方法**比改造它风险低得多。
✅ 同批把 `MilvusClient.java:29` 的版本注释从 3.0.3 订正为 **2.6.0**（U-8），并补两条实测口径（`dim` 下限 2、`max_length` 按字节）。

**⑤ `GraphDeployer`（接线，`GraphDeployer.java:231` 的 `deployDocumentToTarget` + `:277` 的私有 `syncLexicon`）**

```java
// deployDocumentToTarget 末尾（:259）：
ObjectNode summary = backend.deployDocument(request);   // 图 + 主 collection
syncLexicon(opts, target, summary, onProgress);         // ★ 新增（失败原样上抛 ⇒ 该 target failed）
return summary;
```

`syncLexicon`（约 43 行）做五件事：门禁（`resolveLexiconStore` 为 `null` ⇒ 直接 return）→
取 `graphId` / `document` / `prebuilt.sceneMeta.rows`（⚠ **R3**：缺席时自行 `TreeRows.buildSceneRows`）/
`prebuilt.tree.cypherIdByDocId` → 组 `args` → 把 `VectorProgress` 适配成既有 `vectors` 阶段的 `DeployProgress`
（事件体 `{provider:"milvus-lexicon", done, total}`，§5.4）→ `summary.set("lexicon", store.sync(args, progress))`，
`finally` 里 `store.close()`。⚠ **R2**：接线点在编排层 ⇒ 图后端是 neo4j 时词表照写（单测 L13）。

### 7.2 REST 载荷样例

**① upsert** —— `POST /v2/vectordb/entities/upsert`

```json
{
  "collectionName": "graph_scene_text_lexicon",
  "data": [
    {
      "pk": "g_123:scene:F001:0",
      "graph_id": "g_123",
      "leaf_ref": "g_123:leaf:F001",
      "scene_index": 0,
      "title": "退款管理",
      "func_id": "F001",
      "menu": "转账汇款/跨行转账",
      "scene_type": "QUERY",
      "desc": "支持用户查询与发起退款",
      "rp_aliases": ["退款", "退钱"],
      "rp_recall_terms": ["退款进度", "到账时间"],
      "rp_recall_term_sets": ["退款 失败", "药店、定点"],
      "rp_negative_examples": ["充值"],
      "placeholder_vector": [0, 0, 0, 0]
    }
  ]
}
```

⚠ `rp_recall_term_sets` 的元素**原样保留词组串**（`"药店、定点"` 不拆）——
拆分是检索侧的事（`split("[、,，]")`）。✅ 该样例已**逐字实测**过（§10.5）：upsert 成功、读回 unwrap 后与写入值**逐字相同**。

**② 全量拉词表（检索侧主用）** —— `POST /v2/vectordb/entities/query`

```json
{
  "collectionName": "graph_scene_text_lexicon",
  "filter": "graph_id == \"g_123\"",
  "outputFields": ["pk","leaf_ref","scene_index","title","func_id","menu","scene_type","desc",
                   "rp_aliases","rp_recall_terms","rp_recall_term_sets","rp_negative_examples"],
  "limit": 1000,
  "offset": 0,
  "consistencyLevel": "Strong"
}
```

**③ 翻页（超过单窗口时）** —— 同 ②，把 `offset` 换成 **pk 游标**：

```json
{ "filter": "graph_id == \"g_123\" and pk > \"g_123:scene:F001:0\"", "limit": 1000, "offset": 0 }
```

**④ 计数（自校验用）** —— `POST /v2/vectordb/entities/query` 的 count 形态，
复用 `MilvusClient.count(collection, filter)`（`MilvusClient.java:288`）。

**⑤ 删除陈旧行** —— `POST /v2/vectordb/entities/delete`，复用
`MilvusClient.deleteByPks(collection, pks, batchSize)`（`MilvusClient.java:369`）。

### 7.3 检索侧消费契约

**拉取参数（必须照抄，与本仓 `MilvusStore.readScalars`（`MilvusStore.java:533`）同口径）**

| 参数 | 值 |
| --- | --- |
| `filter` | `graph_id == "<graphId>"`（⚠ **必带**，`graph_id` 是 partition key） |
| `limit` | ≤ **16000**（`MilvusStore.java:51`） |
| 翻页 | `offset` 累加；当 `offset + limit > 16384`（`MilvusStore.java:54`）时改用 **pk 游标**并把 `offset` 归零 |
| 翻页保护 | ≤ **20000** 次（`MilvusStore.java:57`） |
| `consistencyLevel` | **`Strong`** |
| 前置 | collection 必须已 `load`（建图侧 `ensure` 已做；检索侧无需重复） |
| ⚠ 禁止 | 对 `placeholder_vector` 发 `search`（§3.4）；✅ v3.5 实测：发了**不报错**、返回 `distance` 全 0 的伪结果 |
| 🔴 **Array 字段的返回形态** | **不是纯数组**，是嵌套 proto-JSON：非空 `{"Data":{"StringData":{"data":[…]}}}`、**空数组 `{"Data":null}`** ⇒ **必须 unwrap**（v3.5 实测，见下） |

🔴 **v3.5 实测（消费侧必须实现，否则四个 `rp_*` 一个都读不出来）**：Milvus 2.6.0 的 REST `entities/query`
对 `Array` 字段返回的是**内部 proto-JSON 形态**，不是纯 JSON 数组：

```json
{ "rp_recall_term_sets": { "Data": { "StringData": { "data": ["药店、定点", "医保 定点 药店"] } } },
  "rp_negative_examples": { "Data": null } }
```

⇒ 消费侧（检索侧的 Python / Java，以及本仓 `MilvusLexiconStore.readAll`）都必须按同一套规则 unwrap：
**不是对象 → 原样用；`Data` 为 `null` → `[]`；否则取 `Data.StringData.data`**
（并兼容 `LongData` / `JsonData` / `FloatData`，以防将来换元素类型；也兼容未来版本直接返回纯数组）。
⚠ **标量字段不受影响**（实测 `func_id` / `menu` / `desc` 的空串就是 `""`，`scene_index` 就是整数 `0`）。
⚠ 主 collection `graph_scene_text` **没有 Array 字段** ⇒ 既有代码里**没有**可复用的 unwrap 逻辑，这是**新增**处理（单测 L17）。

**字段 → `IntentLexicon` 装配（与 Neo4j 路逐列同构，判档逻辑一字不改）**

| Milvus 字段 | `IntentLexicon` | 装配方式 |
| --- | --- | --- |
| `func_id` / `leaf_ref` | `id` | `id = func_id.isEmpty() ? leafId(leaf_ref) : func_id`（与 `LexiconLoader.java:41` 同式） |
| `title` | `title` | ⚠ **先按 `scene_index` 升序排序**，同一 `id` 取首条（修 §9.4） |
| `desc` | `desc` | 直接赋值 |
| `func_id` | `funcId` | 直接赋值 |
| `menu` | ⚠ **`IntentLexicon` 里没有对应字段** | **可不消费**；供 Python 菜单线（`menu_search_api`）使用（U-14） |
| `scene_type` | ⚠ **`IntentLexicon` 里没有对应字段** | **可不消费**；排查 / 灰度用（值域见 §3.2；⚠ v3.4 已撤销与之同值的 `sd_intent_type`） |
| `rp_aliases` | `utterances` | **先 unwrap**（见上），再逐元素 `addUtterance`（累加） |
| `rp_recall_terms` | `recallTerms` | 逐元素 `addRecallTerm`（累加） |
| `rp_recall_term_sets` | `termSets` | 逐元素 `split("[、,，]")` 后 `addTermSet`（⚠ **先拆再归一化**，顺序不可颠倒：归一化会删掉 `、`） |
| `rp_negative_examples` | `negativeExamples` | 逐元素 `addNegativeExample`（⚠ **Neo4j 路从未调用过它**，接 Milvus 后负例一票否决才真正生效） |

装配完成后仍按既有顺序执行 `annotateGroupUniqueness` → `annotateTermWeights`（IDF）。

**规模与性能**

- 行数 = **场景数**。✅ **已用真实生产源表实测（A13，§10.4）：≤1827 行** —— 源表 2142 行，其中「是否为意图 = 是」**1827 行**，
  而 `buildScene` 是「**1 功能 1 隐式场景**」（`IdTreeMapper.java:672`）⇒ 场景数 = 意图行数。
- 对照主 collection：同源产出的 SceneText 推算 **5015 条**（`title_description` 1827 + `alias` 3188）
  ⇒ 词表行 / SceneText ≈ **0.36**，与 v3.3 的「1/3 ~ 1/4」估算吻合。
- ⇒ **1827 ≪ 单窗口 16384 ⇒ 一页取完**；上面的翻页逻辑只是**保险**（源表规模涨到 ~9 倍才会触发）。
- 载荷上限 **64MB**、单 collection **≤64 字段**、单库 **≤65536 collections**（官方 `limitations`）⇒ 均不构成障碍。
- 检索侧缓存策略**不变**（`LexiconCache` 现为 TTL 30s + SWR）。

### 7.4 配置

⚠ **v3.6：以下是落地后的实际取值链**（`MilvusLexiconStore.create` / `fromTarget`），
每一项都是「**显式值 > 环境变量 > 默认值**」，与 `MilvusStore.create` 同口径。

| 配置 | 必填 | 默认 | 说明 |
| --- | --- | --- | --- |
| `target.vector.lexiconCollection` / `MILVUS_LEXICON_COLLECTION` | 否 | `<baseCollection>_lexicon` | 词表 collection 名（✅ U-5：派生为默认，本项只是覆盖口）；`deriveCollection` 对空 base 回落 `graph_scene_text` |
| `target.vector.lexiconDim` / `MILVUS_LEXICON_DIM` | 否 | **`4`** | 占位向量维度（🔴 2.6.0 拒绝 `dim=1`、下限 2 ⇒ 采 U-1 的既定回退值 `4`）；⚠ 改它就得 drop 词表 collection 重建（`ensure` 会抛 `MILVUS_DIM_MISMATCH`） |
| `target.vector.collection` / `MILVUS_COLLECTION` | 否 | `graph_scene_text` | **主 collection 名**，只用来派生词表名（R4：词表不读主 collection 的任何数据） |
| `target.vector.numPartitions` | 否 | `16` | partition key 的分区数（**只从 target 取，无 env 覆盖口**） |
| 🔴 `MILVUS_UPSERT_BATCH` | 否 | **`100`**（上限钳 `500`） | ⚠ **v3.6：`fromTarget` 刻意不转发 `target.vector.upsertBatch`** —— 生产部署目标上那个值是 500，而主链路实际用的是 env 的缺省 100（`HugeGraphBackend.java:812` 的 `clampBatch(envInt("MILVUS_UPSERT_BATCH", 100d), 500d)`）；词表行比 SceneText 更重（14 字段含 4 个数组）⇒ **跟 100 不跟 500**。`sync` 的 `args.batch` 可再覆盖（同样钳 500） |
| `MILVUS_PRUNE_BATCH` | 否 | `500` | prune 的删除批大小；同样**不从 target 转发**，`args.pruneBatch` 可覆盖 |
| 连接项 `url` / `token` / `user` / `password` / `dbName` | — | — | **全部复用** `target.vector.*` 与既有 `MILVUS_*`（含 `MILVUS_SSH_*` 隧道，因为复用同一个 `MilvusClient`），**零新增** |

⚠ **零新增必填配置**：什么都不配也能跑（派生名 + `dim=4` + 批 100）。
✅ `config/config.yml.example:172` 与 `:174` 已追加两行注释（`#MILVUS_LEXICON_COLLECTION` / `#MILVUS_LEXICON_DIM: 4`）。

🔴 **v3.6 重要事实：服务端部署路径上，这两个覆盖口是「够不着」的。**
`DeployTargets.hugeGraphTarget()` 不下发 `lexiconCollection` / `lexiconDim`，`deployEnv()` 也不含任何 `MILVUS_*`
⇒ **生产路径恒用派生名 `<MILVUS_COLLECTION 或 graph_scene_text>_lexicon` + `dim=4`**；
覆盖口只对**自建 target / 自带 env 的宿主**（例如直接调 `GraphDeployer` 的嵌入式用法）生效。
⚠ **刻意不改 server 的配置类**：改它会动 `/deploy-targets` 端点的 golden（U-17「既有段 0 diff」）。
若将来要让运维在界面上改词表名，正确做法是**单独排期**加一对配置项 + 重刷那段 golden，而不是顺手塞进本方案。

---

## 8. 模块改动清单

### 8.1 新增文件（✅ v3.6：**10 个** = 2 个主代码 + 2 个联调脚本 + 5 个测试类 / 夹具 + 1 个 golden）

| 文件 | 内容 |
| --- | --- |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/LexiconRows.java` | ✅ **已交付（305 行，类在 `:37`）**：§4.2 的行构建与实体映射；13 个 `public static final` 常量（§7.1 ①）；⚠ `requireFit:192` 按 **UTF-8 字节**（§3.5）；`stringArray:218`（非数组→`[]`、逐元素校验、超容量抛错）；`leafRef:173`；`placeholderVector:246`（整数字面量） |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusLexiconStore.java` | ✅ **已交付（722 行，类在 `:38`）**：§5.2 的 `ensure:207` / `sync:300` / `pruneStale:420` / `count:444` / `listPks:449` / `readAll:468` / `close:585`，静态 `rowOf:515` / `unwrapArray:550`；⚠ **不使用 `MilvusStore.clip`**（超限一律抛错，§3.5）；⚠ 翻页常量按同口径**私有复制**（`MilvusStore` 禁改），只复用它的 `public static fieldDim` |
| `scripts/milvus-standalone.sh` | ✅ **批次 0 已交付**：本地拉起 Milvus **2.6.0** standalone（单容器 + 内嵌 etcd + 本地存储）供 §10.3 联调；子命令 `up` / `status` / `logs` / `down` / `probe`。⚠ 内嵌 etcd 必须带 `DEPLOY_MODE=STANDALONE`，否则 2.6.0 启动即 panic（`embedded etcd can not be used under distributed mode`） |
| `scripts/milvus-lexicon-probe.py` | ✅ **批次 0 已交付、批次 1 已增强（569 行）**：A1 / A2 探针（python3 标准库，零依赖）。按 §3.6 的载荷建表 → describe 校验 14 个字段 / partition key / dim / 数组参数 → load → upsert（含空数组与顿号词组原文）→ query 读回比对 → `count(*)` / offset 翻页 / pk 游标翻页 / delete → 长度单位实测 → 自动 drop。**只用独立探针 collection，绝不触碰 `graph_scene_text`**。⚠ **v3.6 两处改动**：① 默认 `MILVUS_LEXICON_DIM` 从 1 改为 **4**（批次 0 时为验 `dim=1` 才默认 1）；② 新增 `probe_java_schema()`（step `[2b]`，设 `SCHEMA_JSON=<file>` 时把 Java 构造的建表载荷与探针载荷对拍）⇒ **A16 可重复执行** |
| ⚠ **另外 6 个是测试产物**（5 个测试类 / 夹具 + 1 个 golden 文件），清单见 **§8.4** | — |

### 8.2 修改文件（✅ v3.6：**7 个** = 3 个 Java + 1 个配置样例 + 3 处文档）

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusClient.java` | ✅ 新增 `buildLexiconCollectionSchema:819`（§7.1 ④）+ 两个私有辅助 `lengthParam:900` / `arrayField:912`；✅ `:29` 的版本注释 **3.0.3 → 2.6.0** 并补两条实测口径（U-8）；⚠ **不改** `buildCollectionSchema:745` | 纯加法 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/VectorStores.java` | ✅ 新增 `resolveLexiconStore:137`（§7.1 ③），复用已有的 `transport` / `env` / `clock` / `sleeper` | 纯加法 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/deploy/GraphDeployer.java:231` | ✅ `deployDocumentToTarget` 末尾插一行 `syncLexicon(...)`（`:259`）+ 新增私有 `syncLexicon:277`（约 43 行），摘要加 `lexicon` 段 | 加法 + 1 处插桩 |
| `config/config.yml.example:172` | ✅ 追加 2 行可选配置注释（`#MILVUS_LEXICON_COLLECTION` / `#MILVUS_LEXICON_DIM: 4`） | 纯加法 |
| `docs/02-api-contract.md` §5 | ✅ 登记 3 个新错误码（U-15）；⚠ 明写它们是**内部码**，对外仍是 `500 + ORG_GRAPH_ERROR`，网关 / 前端**不要**据此分流 | 纯加法 |
| `docs/06-software-design.md:1366` | ✅ 指向本文的版本号 v3.4 → **v3.6（已落地）** | 文档 |
| `README.md` | ✅ scripts 清单补 `milvus-standalone.sh` / `milvus-lexicon-probe.py`、docs/07 的描述改 v3.6、行数统计重算 | 文档 |

### 8.3 ⚠ 明确不改的文件

| 文件 | 为什么不改 |
| --- | --- |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusStore.java` | 主 collection 的逻辑一个字都不动；只**复用**它的翻页常量口径（`:51` / `:54` / `:57`）。⚠ **不复用 `clip`（`:829`）** —— 本方案超限一律抛错（§3.5） |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/VectorStore.java` | SPI 不扩（§7.1 ②） |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/HugeGraphBackend.java` | ⚠ **R2**：接线点不在这里 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/TreeRows.java` | 词表所需字段（含 `docNodeId`）**已经全部在 `buildSceneRows` 的行上**，无需补 `funcId` ⇒ 不动它就不会扰动既有 golden |
| `graph-builder-core/src/main/java/com/graphbuilder/core/deploy/GraphDeployDiff.java` / `ContentHash.java` / `DeployManifest.java` / `DeployClosure.java` | §6.3：不碰 hash 与闭合口径 |
| `graph-builder-server/src/main/java/com/graphbuilder/server/service/DeployStepPlan.java` | §5.4：不新增阶段名 |
| 检索侧仓 `/lqh/code/mobilebank_service_finder` | **本方案不改它**；改造点见 §7.3，由检索侧排期 |

### 8.4 测试文件

| 文件 | 改动 | 用例数 |
| --- | --- | --- |
| `graph-builder-core/src/test/java/com/graphbuilder/core/backend/LexiconRowsTest.java`（新，447 行） | 字段映射与键序、`leaf_ref` 两条路径、空数组、**超限 / 超容量抛错（L5 / L5b / L5c）**、`pk` 幂等、`menu` / `desc` / `scene_type` 口径、常量自洽 | **19** ✅ |
| `graph-builder-core/src/test/java/com/graphbuilder/core/vector/MilvusLexiconStoreTest.java`（新，848 行） | 建表载荷 golden、`ensure` 四类校验 + 并发建表、`sync` 全量 / prune / count 不符 / **超长零写请求** / 408 减半 / `skipped` / `graphId` 必填 / 批钳制、`readAll` unwrap + 翻页、`unwrapArray` 三形态、L11 门禁、命名与配置优先级 | **20** ✅ |
| `graph-builder-core/src/test/java/com/graphbuilder/core/deploy/GraphDeployerLexiconTest.java`（新，407 行） | L13（R2：neo4j 后端照写）、L14（R3：`sceneMeta=false`）、L11（**无 `lexicon` 键 + 零 HTTP**）、宿主自定义 `milvus` 让路、§5.4 进度 `phase="vectors"`、U-4 失败 ⇒ target `failed`、§5.1 图后端失败不写词表、§3.5 超长 ⇒ 部署 `failed` | **8** ✅ |
| `graph-builder-core/src/test/java/com/graphbuilder/core/vector/MilvusLexiconStoreLiveTest.java`（新，487 行） | ⚠ **v3.6 新增（v3.5 计划里没有）**：真 Milvus 2.6.0 联调 A3 ~ A14 的**自动化版本**（8 例）。默认跳过，需 `MILVUS_LIVE_URL`；用独立 collection `graph_scene_text_lexicon_livetest` + `graphId=live/lexicon-it/org-graph-v1`，跑完自动 drop（`MILVUS_LIVE_KEEP=1` 保留）；自带私有 `JdkTransport`，**不污染任何既有测试** | **8** ✅ |
| `graph-builder-core/src/test/java/com/graphbuilder/core/vector/LexiconGolden.java`（新，174 行） | golden 夹具：`assertCase` / `outcome` / `markCovered` / `assertSectionCovered` / `flushDump`；⚠ `-DlexiconGoldenDump=<path>` 可**合并式重算**（自动更新 `caseCounts`）。⚠ 用它的测试类必须在自己的 `@AfterAll` 里调 `flushDump()` | 夹具 |
| 🔴 `graph-builder-core/src/test/resources/parity/milvus-lexicon-golden.json`（**新文件**，769 行） | ⚠ **v3.6 改口径**：词表 golden **另起一个文件**，`caseCounts = {lexiconSchema: 3, lexiconEntity: 18}`。理由：往 `vectorstore-golden.json` 加顶层段**必须同时改它的 `caseCounts`**（`caseCounts` 本身就是 11 段之一），与 U-17「既有 11 段 0 diff」直接冲突 ⇒ **既有 `vectorstore-golden.json` 一字未改**（§10.2 已复核） | 21 例 |

---

## 9. 兼容性与风险

### 9.1 上线前置条件

⚠ **首次上线不需要 drop 主 collection**（本方案没改它）。
若词表 collection 曾被手工建过 / schema 不符 ⇒ `drop collection graph_scene_text_lexicon` 后重新部署（自动建表）。

### 9.2 风险表

| # | 风险 | 影响 | 缓解 |
| --- | --- | --- | --- |
| RK-1 | 占位向量 `dim=1` 被 2.6.0 拒绝 | 建表失败 | 🔴 **已实测发生（批次 0）**：服务端原文 `invalid dimension: 1. should be in range 2 ~ 32768` ⇒ **实测下限是 2**（官方文档只写上限）。已按 U-1 的既定回退**定稿 `dim=4`**（常量 `[0,0,0,0]`），§3.2 / §3.4 / §3.6 / §7.2 / §7.4 已同步；`MILVUS_LEXICON_DIM` 仍是免改代码的覆盖口。**风险已关闭** |
| RK-2 | 空数组 `[]` 被 2.6.0 拒绝 | upsert 失败 | ✅ **已实测通过（批次 0）**：四个 `rp_*` 全写 `[]` 的 upsert 返回 `code=0`、读回 unwrap 后就是 `[]` ⇒ **U-2 主选值成立，不需要 `nullable` 回退**，§7.3 也不需要「可能缺席」那句话。**风险已关闭** |
| RK-3 | 有人对 `placeholder_vector` 发 `search` | 得到全 0 距离的伪结果且**不报错** | ✅ **已实测证实（批次 0）**：`entities/search` 返回 **200 / `code=0`**、命中 3 行、`distance` **全为 0** ⇒ 服务端**不会**替我们拦住。契约明写禁止（§3.4 / §7.3）；字段名自带 `placeholder` 语义 |
| RK-4 | ⚠ **一条超长 / 超容量的脏数据打红整个部署**（U-6 定「报错」的直接后果） | 部署成功率下降；上线初期可能频繁踩雷 | **有意选择**：漏召回比部署失败更贵（§3.5）。缓解：① 校验在 build 阶段 ⇒ **库里不留半成品**；② 错误信息带 `pk`/字段/长度，可秒定位；③ 幂等 ⇒ 修完文档**直接重跑**；④ 上线前先跑 §12 U-11 的「只校验不写」干跑，把超限分布摸清楚 |
| RK-5 | 词表行多于 Scene 顶点（§4.4） | 闭合校验若拿 Scene 顶点数当期望值会**误报** | 期望值一律取 `sceneMeta.rows.length`（§5.2 步骤 6） |
| RK-6 | 词表同步失败把部署打红 | 部署成功率下降 | 这是**有意选择**（§5.3）：宁可显式失败，不重犯 D1 的静默吞错 |
| RK-7 | 关键词**质量**（写得进 ≠ 查得准） | 召回准确率 | 本方案只保证「写得进、查得到、增量不丢」；质量由建图提示词与人工审核负责 |
| RK-8 | ⚠ **检索侧已确认未排期**（U-9） | 词表 collection 建好后**暂时没有调用方** | 见 §12 **U-10**：建议「**先建后用**」——数据先备好（幂等、无调用方也不产生副作用），但**上线前必须与检索侧对齐 §7.3 契约**，避免将来字段返工 |
| RK-9 | 资产删除不清理外部存储（`OrgGraphService.deleteAsset:918` 的既有注释明写「Neo4j 已部署图不可归因到资产，不自动删」） | 词表行**残留**（与主 collection **同命运**） | 沿用既有行为，词表**不特殊处理**；需清理时由运维按 `graph_id` 手工 delete（§12 U-13） |
| RK-10 | ⚠ **v3.4 实测新发现**：真实源表「业务功能的负例问法」列 **2142 行全为空** ⇒ `rp_negative_examples` 当前**恒写 `[]`** | 检索侧的「**负例一票否决**」（`LexicalMatcher.java:33`、`LexicalService.java:57`）**当前不生效** ⇒ 易混淆功能之间无法靠负例互斥 | **数据侧缺口，不是本方案的设计缺陷**：字段与通路都已就位，**源表一填即自动生效**（每轮全量 upsert，零代码改动）。⚠ 已在 §10.4 ④ 报告；源表另有「易混淆功能的功能ID / 菜单路径 / 说明」三列（各 **52 行非空**，映射到 `confused*`、**不进词表**），可作为负例的候选来源，由内容 owner 决定是否回填 |
| RK-11 | ⚠ **v3.4 实测下调**：RK-4「一条脏数据打红整个部署」的实际触发概率 | — | A13 用真实源表实测**零超限**且每项上限有**数量级余量**（§10.4，v3.5 已按**字节**重算，结论不变）⇒ RK-4 由「上线初期可能频繁踩雷」下调为**低概率**；硬失败策略**不变** |
| RK-12 | 🔴 **v3.5 实测新发现**：`max_length` 的单位是 **UTF-8 字节**，而仓内既有代码按**字符数**判断 | 中文长文本会「**本地校验通过、服务端拒绝**」，报错发生在写请求中途 ⇒ 可能留半成品 | **本方案已按字节实现**（§3.5 的 `requireFit`、单测 L15 / L16）。⚠ **既存缺陷（不在本方案范围、本轮不修，仅报告）**：主 collection 的 `MilvusStore.clip`（`graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusStore.java:829`）与 `required`（`:835`）都用 `text.length()`（字符数）⇒ 例如 `leaf_title` 截到 512 **个汉字 = 1536 字节** > 服务端 512 字节上限、`text` 截到 65535 字符 ≈ 196KB 字节 > 65535 字节上限 ⇒ 长中文场景下主链路可能被服务端拒。建议单独排期修（改成按字节截断 / 校验） |
| RK-13 | 🔴 **v3.5 实测新发现**：REST `query` 对 Array 字段返回**嵌套 proto-JSON**（`{"Data":{"StringData":{"data":[…]}}}`，空数组是 `{"Data":null}`） | 消费侧若按「纯数组」解析，四个 `rp_*` **全部读不出来**（且**不报错**） | 已写进 §7.3 消费契约（unwrap 规则）+ 本仓 `readAll` 实现要求 + 单测 L17；⚠ 主 collection 没有 Array 字段 ⇒ **既有代码里没有可复用的 unwrap**，是新增处理 |

### 9.3 兼容性

| 维度 | 结论 |
| --- | --- |
| 主 collection `graph_scene_text` | **零影响**（schema / 数据 / 读写路径全不动） |
| 既有 REST 端点 | **零新增**（只用 `collections/create`、`collections/describe`、`collections/load`、`entities/upsert`、`entities/query`、`entities/delete`、`collections/list`，全是本仓已封装好的） |
| 既有错误码 | 复用 `MILVUS_SCHEMA_MISMATCH` / `MILVUS_GRAPH_ID_REQUIRED` / ⚠ **v3.6 起也复用 `MILVUS_ENTITY_INVALID`**（词表行不是对象 / 缺 `sceneId`，§3.5）；⚠ **新增 3 个**：`MILVUS_LEXICON_VALUE_TOO_LONG`、`MILVUS_LEXICON_ARRAY_TOO_LARGE`（§3.5）、`MILVUS_LEXICON_MISMATCH`（§5.2 步骤 6） |
| 部署阶段名 | **零新增**（§5.4） |
| 部署摘要 | **加法**：新增 `lexicon` 段 |
| `VectorStore` SPI | **零改动** |
| Neo4j 后端 | **零影响**（`provider != milvus` 直接跳过） |

### 9.4 ⚠ 顺带修掉的既存不确定性（需检索侧配合）

检索侧 `LexiconLoader` 用 `computeIfAbsent` 按 `leaf_ref` 合并多条场景，`title` 取**第一条**，
而 Neo4j 的 `MATCH` **没有 `ORDER BY`** ⇒ **同一 `leaf_ref` 挂多个场景时 `title` 今天就是不可复现的**；
换 Milvus 后 `query` 的返回顺序**同样不保证**。
本方案已下发 `scene_index` 字段 ⇒ **检索侧按 `scene_index` 升序排序后再合并**即可确定化（§7.3）。

⚠ **v3.4 实测补充**：真实源表下 `buildScene` 是「**1 功能 1 隐式场景**」（`IdTreeMapper.java:672`）⇒ **`scene_index` 当前恒为 0**、
同一 `leaf_ref` **只会有一行** ⇒ 该隐患**当前不触发**。字段仍**保留**：一旦将来允许「一个功能挂多个显式场景」，
排序键必须**已经在 schema 里**（建表后加字段要 drop 重建）。

### 9.5 ⚠ 顺带发现的检索侧缺陷（与本方案无关，但必须先修）

检索侧的 HugeGraph 词法路 `lex_hg`
（`/lqh/code/mobilebank_service_finder/service-finder-agent/external-connectors/intent-search/hugegraph_backend.py:246`）
读的是 **`SceneText`** 顶点、靠 `text_kind` **反推**词表
（`alias`→utterances、`recall_term`→recall_terms、`recall_term_set`→recall_term_sets、`negative_example`→negative_examples），
**从不读 `rp_*`**。而本建图仓的 `SceneMaterials` **只产 2 类素材**：`title_description` 与 `alias`
（`graph-builder-core/src/main/java/com/graphbuilder/core/source/SceneMaterials.java:125`、`:126`；
`recallTermSets` **明确不参与向量化**）⇒ **不存在 `recall_term` / `recall_term_set` / `negative_example` 的 SceneText 行**。

⇒ ⚠ **`lex_hg` 打到本建图仓产出的图谱上，只能拿到 `alias`，关键词 / 词组 / 负例全为空 —— 词法路今天已处于退化状态。**
本方案（词表 collection）**正好修掉它**：检索侧改读 Milvus 词表即可拿到全部四类字段。
⚠ 但在检索侧改造完成前，**不要**用「换 Milvus 后召回变化」来评判本方案。

---

## 10. 测试与验收

### 10.1 单元测试（新增）

| 用例 | 断言 |
| --- | --- |
| L1 字段映射 | 一行文档 → 词表行的 **14 个字段**值与键序**逐字**匹配；⚠ **不做任何截断**（原文直通） |
| L1b **不去重**（U-12） | `rp_recall_terms` 里有重复元素 ⇒ **原样保留**，元素个数与顺序与文档一致 |
| L1c **`menu`（U-14 保留字段）** | `menu` 取自文档节点 `properties.menu`；缺席 ⇒ **空串**（不是 null）；⚠ 同时断言**不产出** `sd_intent_type` 键（v3.4 已撤销，U-20） |
| L1d **`desc` 换源（v3.4）** | `desc` 取自 `row.props.sd_description`；⚠ 构造「节点属性**没有** `description`、但场景块**有** `semantic_definition.description`」的文档 ⇒ `desc` 仍等于该值（证明不受模板 `declared` 影响，`IdTreeMapper.java:69` / `:664`）；两者都缺 ⇒ **空串** |
| L1e **`scene_type` 值域（v3.4）** | 断言取自 `row.sceneType`（`QUERY` / `CANCEL` / `CHANGE` / `DO` / `ASK`），⚠ **不是** `document.nodes[].type`（`LEAF` / `CATEGORY` / `DOMAIN`） |
| L2 `leaf_ref` 解析 | `cypherIdByDocId` 命中 / 未命中（回落 `leafNodeId`）两条路径 |
| L3 缺席字段 | `props` 里没有 `rp_recall_terms` ⇒ 写 `[]`，**不写 null、不抛错** |
| L4 词组不拆 | `"药店、定点"` 原样进数组，**元素个数 = 1** |
| L5 **超长抛错** | 标量 / 数组元素 >`max_length` ⇒ 抛 `MILVUS_LEXICON_VALUE_TOO_LONG`，错误信息含 `pk` + 字段名 + 实际长度 + 上限；⚠ **断言未发出任何写请求** |
| L5b **超容量抛错** | `rp_*` 元素个数 >512 ⇒ 抛 `MILVUS_LEXICON_ARRAY_TOO_LARGE`；同样**断言零写请求** |
| L5c **边界值** | 长度**恰好等于**上限 ⇒ **通过**（`<=`，不是 `<`）；上限 +1 ⇒ 抛错 |
| L6 幂等 | 同一文档构建两次 ⇒ pk 集合与实体**完全相同** |
| L7 建表载荷 | `buildLexiconCollectionSchema` 输出与 golden 逐字节相同（`max_length` / `dim` 是**字符串**） |
| L8 schema 校验 | collection 已存在但少一个字段 ⇒ 抛 `MILVUS_SCHEMA_MISMATCH` |
| L9 prune 差分 | 库里有 3 个 pk、期望 2 个 ⇒ 只删差集那 1 个 |
| L10 自校验 | `count != expected` ⇒ 抛 `MILVUS_LEXICON_MISMATCH` |
| L11 门禁（⚠ **v3.6 改口径**） | `provider=neo4j-native` ⇒ `resolveLexiconStore` 返回 `null`、`syncLexicon` 直接 return ⇒ 断言摘要里**没有 `lexicon` 键**，且**零 HTTP 请求**（`FakeTransport` 计数为 0）。⚠ 不再断言 `skipped="provider"`（v3.6 ②：跳过时不写键） |
| L12 408 减半 | 首批 500 返回 408 ⇒ 批大小减半重试成功 |
| L13 R2 | 图后端 = neo4j + `provider=milvus` ⇒ 词表**照写** |
| L14 R3 | `prebuilt.sceneMeta` 缺席 ⇒ 自行 `buildSceneRows`，结果与在场时**一致** |
| L15 **`requireFit` 按字节（v3.5）** | 长度判定用 **UTF-8 字节数**（`getBytes(UTF_8).length`），**不是** `String.length()`；错误文案同时含**字符数与字节数** |
| L16 **字节边界（v3.5，对拍 §10.5 实测）** | `title`：170 个汉字（510 字节）**通过**、171 个汉字（513 字节）**抛错**、512 个 ASCII **通过**、513 个 ASCII **抛错** |
| L17 **`readAll` unwrap Array（v3.5）** | 三种输入都归一成纯数组：`{"Data":{"StringData":{"data":["a"]}}}` → `["a"]`；`{"Data":null}` → `[]`；已经是纯数组 → 原样（兼容未来版本）。⚠ 标量字段**不经过** unwrap |

✅ **v3.6 落地情况：L1 ~ L17 全部实现，共 47 个单测全绿**（不是 17 个 —— 部分用例拆成了多条断言方法）。分布：

| 测试类 | 覆盖的用例 | 数量 |
| --- | --- | --- |
| `LexiconRowsTest` | L1 / L1b / L1c / L1d / L1e / L2 / L3 / L4 / L5 / L5b / L5c / L6 / L15 / L16 + 常量自洽（`LEXICON_*` 三份字段表与 `LEXICON_MAX_LENGTH` 互相一致、`LEXICON_ENTITY_FIELDS` 与 golden 键序一致） | **19** |
| `MilvusLexiconStoreTest` | L7 / L8 / L9 / L10 / L12 / L17 + `ensure` 的**并发建表**容错 + `sync` 的 `graphId` 必填 / 批钳制 / 超长**零写请求** + `readAll` 翻页 + 命名与配置优先级（`MILVUS_LEXICON_COLLECTION` > 派生名） | **20** |
| `GraphDeployerLexiconTest` | L11 / L13 / L14 + §5.4 进度事件（`phase="vectors"`、事件体 `{provider,done,total}`）+ U-4（词表失败 ⇒ target `failed`）+ §5.1（图后端失败 ⇒ 不写词表）+ §3.5（超长 ⇒ 部署 `failed`）+ 宿主自定义 `milvus` 时让路 | **8** |

### 10.2 回归

- ✅ **既有 golden 全部 0 diff**：`vectorstore-golden.json`（11 段）**一字未改**（v3.6 ③：词表 golden 另起
  `milvus-lexicon-golden.json`），`deploy-golden.json` / `deployer-golden.json` / `graphbackend-golden.json` 同样 0 diff。
- ✅ `MilvusStoreTest` / `IncrementalClosureHardeningTest` 全绿（本方案不改它们覆盖的代码）。
- ⚠ **全量 `mvn -B -o test` 只剩 2 个既存失败**：`NodeParityTest.deployDiffMatchesNode` 与
  `NodeParityTest.sourceModelDigestsMatchNode`。✅ **已在 HEAD `8668a62` 的 pristine worktree 上复现同样 2 个失败**
  （`git worktree add /tmp/gbj-base HEAD` + `-Dgraphbuilder.parity.dataDir=/lqh/code/temp/graph-builder/data`）
  ⇒ **与本方案无关**：成因是冻结的 Node golden 早于 `8cf4455` / `b0fab15`
  （那两笔提交给 `deployDiff.summary.vectors` 新增了 `textChanged` / `metaChanged` / `pending` / `rewriteAll` / `rewriteReason`）。
  ⚠ 不在本任务范围内，**未修**（§9.5 同口径：既存缺陷只报告）。
- ⚠ **词表 golden 的重算方式**（U-17 定「手工 / 脚本改」）：
  `mvn -B -o -pl graph-builder-core test -Dtest=LexiconRowsTest,MilvusLexiconStoreTest -DlexiconGoldenDump=graph-builder-core/src/test/resources/parity/milvus-lexicon-golden.json`
  —— 给了 `-DlexiconGoldenDump` 就**只记录不比对**，`@AfterAll` 时把全量写回该路径；
  `LexiconGolden` 是**合并式写入**（只覆盖跑到的用例、自动重算 `caseCounts`），不会把没跑到的段冲掉。
  ⚠ 两个用到它的测试类（`LexiconRowsTest:41` / `MilvusLexiconStoreTest:60`）都必须在自己的 `@AfterAll` 里调 `flushDump()`。

### 10.3 联调验收清单（真 Milvus 2.6.0）

✅ **v3.6：A1 ~ A17 全部完成**（A17 是落地时**计划外补的一项**）。A3 ~ A11 / A14 / A17 由**自动化真库测试**
`MilvusLexiconStoreLiveTest`（8 例）覆盖，可随时代码级复跑；A1 / A2 / A15 / A16 由探针脚本覆盖（§10.5）；
A12 / A13 见各自的说明。

复跑命令（需本地 Milvus 2.6.0，`./scripts/milvus-standalone.sh up`）：

```bash
MILVUS_LIVE_URL=http://localhost:19530 mvn -B -o -pl graph-builder-core test \
  -Dtest=MilvusLexiconStoreLiveTest -Dsurefire.failIfNoSpecifiedTests=false
```

| # | 项 | 通过标准 | ✅ 结果 |
| --- | --- | --- | --- |
| A1 | **占位向量建表** | 🔴 **`dim=1` 被拒**（`invalid dimension: 1. should be in range 2 ~ 32768` ⇒ **实测下限 2**）；按 RK-1 回退 **`dim=4` 建表成功** | ✅ 批次 0 探针 + `MilvusLexiconStoreLiveTest.fullSyncCreatesAndFills`（真服务端 describe 回来的 schema 就是 §3.2 那 **14 个字段**） |
| A2 | **空数组 `[]` upsert** | 四个 `rp_*` 全写 `[]` ⇒ `code=0`，读回 unwrap 后 == `[]` ⇒ **不需要 `nullable` 回退**（U-2 定稿） | ✅ 批次 0 探针；⚠ 顺带实测出 **Array 字段读回是嵌套 proto-JSON**（⇒ §7.3 unwrap 契约） |
| A3 | 全量部署 | 摘要 `lexicon.expected == upserted == remaining`，`pruned == 0` | ✅ `fullSyncCreatesAndFills`（首次同步自动建表、Java 载荷被真服务端接受） |
| A4 | **行数实测** | 真库行数 == `sceneMeta.rows.length`（不是 Scene 顶点数，§4.4）；上界 = **1827**（§10.4） | ✅ `fullSyncCreatesAndFills`（真库 `count` == 行数）；⚠ 1827 这个规模由 **A13 ⑤ 的真实 Java 路径干跑**证实（真库测试用的是小样本夹具，不灌 1827 行） |
| A5 | 增量：改一个关键词 | 只该行变化，`remaining` 不变 | ✅ `incrementalKeywordChange`（同 pk 整行覆盖、旧值不残留） |
| A6 | 增量：删一个场景 | `pruned == 1`，`remaining == expected` | ✅ `incrementalSceneRemoved` |
| A7 | 增量：加一个场景 | `expected` +1，`upsert` 覆盖全量 | ✅ `incrementalSceneAdded` |
| A8 | 重复部署同一文档 | 第二次 `pruned == 0`、`remaining` 不变（幂等） | ✅ `repeatedDeployIsIdempotent` |
| A9 | 零素材场景 | 词表**有**该行，图库**无**对应 Scene 顶点（§4.4 预期行为） | ✅ `readAllReturnsVerbatimLexicon` |
| A10 | 原文直通 | `rp_*` 与文档原文**逐字相同**（未归一化、未去重、词组未拆） | ✅ `readAllReturnsVerbatimLexicon`（含顿号词组 `"药店、定点"` 原样读回） |
| A11 | 全量拉取 | 按 §7.3 参数取回，行数 == `remaining`，Array 已 unwrap | ✅ `readAllReturnsVerbatimLexicon` |
| A12 | `neo4j-native` 目标 | **摘要里没有 `lexicon` 键**、**未创建** collection | ✅ 由单测 **L11**（`GraphDeployerLexiconTest`）覆盖：`resolveLexiconStore` 返回 `null` ⇒ 断言**无 `lexicon` 键 + 零 HTTP 请求**。⚠ v3.6 改口径：**不再断言 `skipped="provider"`**（v3.6 ②）；本项不需要真库（门禁在发出任何请求之前就生效） |
| A13 | **超限干跑**（U-11 的输入） | 用 U-18 指定的真实生产源表跑完，全部字段零超限 ⇒ §3.2 上限**无需放宽、schema 定稿** | ✅ **两条通道都跑完**：脚本复算（① ~ ④）+ 🔴 **v3.6 新增：真实 Java 代码路径**（⑤，`scripts/A13LexiconDryRun.java`，1827 实体零抛错、逐项与脚本吻合） |
| A14 | 超限报错 | 人造一条 **513 字节**的关键词 ⇒ 抛 `MILVUS_LEXICON_VALUE_TOO_LONG`，且**库里行数不变**（无半成品） | ✅ `overlongKeywordLeavesStoreUntouched`（真库上验证「抛错前后 `count` 不变」） |
| A15 | **长度单位实测** | 🔴 结论 = **UTF-8 字节**：300 汉字（900 字节）写 `title`（上限 512）被拒、170 汉字（510 字节）通过、512 ASCII 通过、513 ASCII 被拒 | ✅ 批次 0 探针（§10.5）⇒ §3.5 的 `requireFit` 按字节实现，单测 L15 / L16 |
| A16 | **探针复跑（批次 1 之后）** | `buildLexiconCollectionSchema` 落地后跑 `scripts/milvus-standalone.sh probe`，确认 **Java 构造的载荷与探针载荷等价** | ✅ **34 PASS / 0 FAIL / 9 INFO**（比批次 0 多的 1 个 PASS = 新增「A16 Java 载荷对拍：14 字段 / `indexParams` / `params` 与探针载荷**全等**」）。复跑方式见下方 |
| ⚠ **A17（v3.6 新增）** | **多 `graphId` 隔离** | 同一 collection 里两个 `graphId` 互不干扰：`count` / `readAll` / `pruneStale` 都只作用于自己的 `graph_id`（partition key） | ✅ `isolatesGraphIds` —— 计划外补的一项：§3.1 声称「多图谱隔离靠 `graph_id`」，但 v3.5 的清单里没有对应的验收项 |

**A16 复跑方式**（Java 载荷导出 → 与探针对拍）：

```bash
mvn -B -o -q -pl graph-builder-core dependency:build-classpath -Dmdep.outputFile=/tmp/gbj-cp.txt
# 用任意 scratch main 调 MilvusClient.buildLexiconCollectionSchema({collectionName, dim:4}) 并 Json.write 到文件
SCHEMA_JSON=/tmp/lexicon-schema.json ./scripts/milvus-standalone.sh probe
```

⚠ 探针的 `probe_java_schema()`（step `[2b]`）只在设了 `SCHEMA_JSON` 时执行；未设时探针仍跑其余 33 项。
`scripts/milvus-lexicon-probe.py` 的默认 `MILVUS_LEXICON_DIM` 已从 1 改为 **4**（v3.6 ⑫）。

### 10.4 ✅ A13 干跑实测结果（真实生产源表，2026-11-20）

**数据源**（✅ U-18 指定）：`/lqh/code/temp/手机银行全景功能场景图谱源表-(95)-图谱基线表-20261117.xlsx`
—— 单 sheet **「功能树」**、**2143 × 26**（表头 1 行 + **2142 数据行**），其中「是否为意图 = 是」**1827 行**（= 词表行数的上界）。

**复算口径照抄代码**：列名映射取 `SourceModel.java:54`（`funcId`←功能ID、`name`←功能名称、`path`←功能菜单路径、
`description`←业务功能说明/描述、`keywords`←业务功能的关键词、`termSets`←业务功能的关键词组、`aliases`←业务功能的关联问题、
`negatives`←业务功能的负例问法、`intentFlag`←是否为意图、`level`←功能层级）；
四个 `rp_*` 列一律按 **`SEMICOLON_SPLIT = [;；]`** 拆分（`SourceModel.java:80`、`:550`）⇒ **逗号 / 顿号留在元素内部**
（实测 **4684 / 19288** 个元素内部含 `、` 或 `,`，涉及 **1214 / 1827** 行；词组列 **1151 行**用全角 `；` 分组、组内用 `、`）
⇒ **只能按 `[;；]` 拆，绝不能按逗号拆**，本方案与代码口径一致。

⚠ 「业务功能的词组」只是 `SourceModel.java:60` 的**兜底默认列名**；`IdTreeMapper.java:88` 的 `TERM_SETS_ALIASES`
**优先命中「业务功能的关键词组」**，本源表用的正是这一列 ⇒ 词组读的是**正确的列**（不是 bug）。

**① 标量字段：实测长度 vs 上限（统计范围 = 1827 意图行）**

⚠ **v3.5：上限的单位是 UTF-8 字节**（批次 0 实测，§10.5）⇒ 下表同时给出**字符数**与**字节数**，判定以**字节**为准。

| 字段 | 来源列 / 表达式 | 上限（字节） | 实测 max 字符 | **实测 max 字节** | 超限条数 | 余量（按字节） |
| --- | --- | --- | --- | --- | --- | --- |
| `title` | 功能名称 | 512 | 23 | **69** | **0** | ~7× |
| `func_id` | 功能ID | 64 | 8 | **8**（纯 ASCII） | **0** | 8× |
| `menu` | 功能菜单路径 | 1024 | 57 | **165** | **0** | ~6× |
| `desc` | 业务功能说明/描述 | 65535 | 320 | **901** | **0** | ~72× |
| `scene_type` | `inferSceneType(功能名称)` | 64 | 6 | **6**（纯 ASCII） | **0** | ~10× |
| `pk`（推算） | `graphId` + `:scene:` + `leafKey`(8) + `:0` | 200 | ≈57 ~ 67 | **≈57 ~ 67**（纯 ASCII） | **0** | ~3× |
| `leaf_ref`（推算） | `graphId` + `:leaf:` + `leafKey`(8) | 200 | ≈54 ~ 64 | **≈54 ~ 64**（纯 ASCII） | **0** | ~3× |

⚠ `graphId` 形如 `org/custom/<assetId>/org-graph-v3`（`graph-builder-server/src/main/java/com/graphbuilder/server/store/DataPaths.java:121`），
量级 40 ~ 50 字符；它自身受 `graph_id VarChar(128)` 约束 ⇒ `pk` / `leaf_ref` 的 200 **最坏情况也够**（128 + 7 + 8 + 2 = 145 < 200）。

**② 数组字段：实测元素个数与元素长度（统计范围 = 1827 意图行）**

| 字段 | 来源列 | 非空行 | 元素总数 | 单行最多个数（上限 **512 个**） | 最长元素 字符 / **字节**（上限 **512 字节**） | 超限 |
| --- | --- | --- | --- | --- | --- | --- |
| `rp_recall_terms` | 业务功能的关键词 | 1157 | 11816 | **12** | 4 / **12** | **0** |
| `rp_recall_term_sets` | 业务功能的关键词组 | 1157 | 4284 | **4** | 14 / **42** | **0** |
| `rp_aliases` | 业务功能的关联问题 | 1782 | 3188 | **13** | 62 / **183** | **0** |
| `rp_negative_examples` | 业务功能的负例问法 | **0** | 0 | 0 | — / — | **0** |

⇒ ✅ **按字节重算后仍然零超限**，且每项上限都有**数倍到数十倍余量**（最紧的是 `title` ~7×、`menu` ~6×、`rp_aliases` 元素 183/512 ≈ 2.8×）
⇒ **U-11「沿用主 collection 既有上限」被实测证实**，§3.2 的 schema **就此定稿**，
§3.5 的「超限一律报错」在真实数据上**不会被触发**（RK-4 风险下调，见 RK-11）。
⚠ 唯一的余量提醒：`rp_aliases` 的元素上限 512 字节 ≈ **170 个汉字**，而实测最长的一条关联问题已是 **61 个汉字（183 字节）**
⇒ 内容 owner 若把关联问题写成整段话（>170 汉字），会**硬失败**；这是**有意的**（U-6），但值得在内容规范里写明。

**③ 行数与分页（校正 §7.3）**

| 项 | 实测值 |
| --- | --- |
| 全表数据行 | 2142 |
| 「是否为意图 = 是」 | **1827** ⇒ **词表行数上界 = 1827**（「1 功能 1 隐式场景」，`IdTreeMapper.java:672`） |
| 意图行层级分布 | 二级 936 / 三级 628 / 四级 226 / 五级 31 / 一级 6 |
| 全表层级分布 | 零级 1 / 一级 107 / 二级 1080 / 三级 688 / 四级 235 / 五级 31 |
| `scene_type` 分布（按 `SCENE_TYPE_RULES` 精确复算） | **QUERY 1481 / DO 232 / CHANGE 67 / CANCEL 35 / ASK 12** = 1827 ⇒ 最长值 6 字符 |
| 对照 SceneText（推算） | `title_description` 1827 + `alias` 3188 = **5015** ⇒ 词表行 / SceneText ≈ **0.36**（与 v3.3 的「1/3 ~ 1/4」吻合） |
| **分页结论** | **1827 ≪ 单窗口 16384 ⇒ 一页取完**；§7.3 的翻页逻辑是**保险**（源表涨到约 9 倍才触发） |

⚠ 该上界还要求部署模板**声明了 `scenes`**（`IdTreeMapper.java:672` 的 `declared.contains("scenes")`）：
本源表对应的 `intent-graph-v4` 模板**已声明**（golden `sourcebuild-golden.json` 里节点属性带 `scenes`）⇒ 1827 行会全部产出；
若某模板未声明 `scenes`，则词表行数为 **0**，且主 collection 的 SceneText 同样为 0 ⇒ **两者行为一致，不会只有词表为空**。

**④ ⚠ 两处顺带查出的数据事实（不是设计缺陷，需报告内容 owner）**

1. **`rp_negative_examples` 整列为空**（0 / 2142）⇒ 检索侧「负例一票否决」（`LexicalMatcher.java:33`、`LexicalService.java:57`）
   **当前不生效**，易混淆功能之间无法靠负例互斥。字段与通路都已就位，**源表一填即自动生效**（每轮全量 upsert，零代码改动，见 RK-10）。
2. **「业务功能ID」列 max 108 字符、10 行 > 64**（内容是 URL / 跳转参数，如 `https://mobile.ccb.com/e_report/outlink/...`）——
   它映射到 `capability` → `eb_*`、**不进词表** ⇒ **不影响** `func_id` 的 64 上限（`func_id` 只来自「功能ID」列，恒 8 位）。

⚠ **① ~ ④ 为「脚本复算」**（openpyxl + 上述列名/分隔符口径）。✅ **v3.6：真实 Java 代码路径的复跑已完成，见 ⑤，
两组数字逐项吻合** ⇒ 本节结论**双通道互证**，schema 与上限**正式定稿**。

**⑤ ✅ A13 真实 Java 代码路径复跑（v3.6，2026-11-20）**

复跑脚本已入库：`scripts/A13LexiconDryRun.java`（⚠ 不在任何 Maven 源码根下、**不参与构建**；文件头有完整的
`javac` / `java` 命令）。链路与生产 `/parse-document` + `/extract` **完全一致、零 LLM**：

```
xlsx --POI(PoiXlsxTextExtractor)--> CSV 文本(435181 字符，xlsx 通道不截断)
     --IdTreeMapper.parseTabularSections--> 1 个区段「功能树」(headers=26, rows=2142)
     --detectIdTreeColumns + buildDocumentFromIdTree(template=intent.v4)--> GraphDocument(nodes=2142, edges=2200)
     --TreeRows.buildTreeRows / buildSceneRows--> sceneMeta.rows=1827 + cypherIdByDocId=2142
     --LexiconRows.build(document, graphId, rows, cypherIdByDocId, dim=4)--> 1827 个词表实体
```

⚠ **模板参数必须给**：`properties.scenes` 只在模板声明了 `scenes` 时才写（`IdTreeMapper.java:670` 的
`declared.contains("scenes")`）；`template=null` 时回落 `DEFAULT_DECLARED`（**不含** `scenes`，`IdTreeMapper.java:69`）
⇒ `buildSceneRows` 产出 **0 行**、词表为空。本次用 `data/graph-builder-templates/template.intent.v4.json`，
`stats.intentCount = 1827`、`sceneCount = 1827` ⇒ 印证了 ③ 里那句「上界还要求模板声明了 `scenes`」。

| 实测项 | Java 路径实测值 | 与 ① ~ ④ 脚本复算对照 |
| --- | --- | --- |
| `LexiconRows.build` 是否抛错 | ✅ **零抛错**，实体数 **1827** | ✅ 与「零超限 / 1827 行」一致 |
| 实体键序 | `[pk, graph_id, leaf_ref, scene_index, title, func_id, menu, scene_type, desc, rp_aliases, rp_recall_terms, rp_recall_term_sets, rp_negative_examples, placeholder_vector]`，与 `LEXICON_ENTITY_FIELDS` **逐字相同** | ✅ 印证 §3.2 / L1 |
| `title` / `menu` / `desc` / `func_id` / `scene_type` 最大字节 | **69** / **165** / **901** / **8** / **6** | ✅ 与 ① 表**逐项全等** |
| `pk` / `leaf_ref` / `graph_id` 最大字节 | **56** / **64** / **39**（本次 `graphId` = `org/mobilebank/lexicon-a13/org-graph-v1`，39 字节） | ✅ 落在 ① 的「≈57 ~ 67」推算区间内（推算按 40 ~ 50 字符的 graphId） |
| 四个 `rp_*`：单行最多元素个数 | `rp_aliases` **13** / `rp_recall_terms` **12** / `rp_recall_term_sets` **4** / `rp_negative_examples` **0** | ✅ 与 ② 表**逐项全等**（上限 512） |
| 四个 `rp_*`：最长元素字节 | **183** / **12** / **42** / **—** | ✅ 与 ② 表**逐项全等**（上限 512） |
| 数组字段实例总数 / 其中空数组 `[]` / 元素总数 | **7308**（= 1827 × 4）/ **3212** / **19288** | ✅ **元素总数 19288 与 ② 表的 11816 + 4284 + 3188 + 0 精确相等**；空数组 3212 = 7308 − 4096 个非空实例，同样精确 |
| `rp_negative_examples` | **1827 行全部是 `[]`** | ✅ 印证 ④ 的「源表整列为空」（RK-10） |

⇒ ✅ **A13 正式关闭**：真实数据在**真实 Java 校验代码**上零超限，`pk` / `graph_id` / `leaf_ref` / `title` / `func_id` /
`menu` / `scene_type` / `desc` 的最小余量是 `title` 的 **~7×**、数组元素的最小余量是 `rp_aliases` 的 **183/512 ≈ 2.8×**。
⚠ 复跑用的 `graphId` 是干跑专用值；生产 `graphId` 更长时，`pk` / `leaf_ref` 的最坏值仍受
`graph_id VarChar(128)` 兜住（128 + 7 + 8 + 2 = 145 < 200，见 ①）。

### 10.5 ✅ 批次 0 联调实测结果（真 Milvus 2.6.0，2026-11-20）

**环境**：本机 Docker 单容器 Milvus **standalone `v2.6.0`**（内嵌 etcd + 本地存储），
由 `scripts/milvus-standalone.sh up` 拉起；探针 = `scripts/milvus-lexicon-probe.py`（python3 标准库，零依赖）。
**结果：33 PASS / 0 FAIL / 9 INFO**，探针 collection 用完自动 drop，**未触碰** `graph_scene_text`。

复现命令：

```bash
scripts/milvus-standalone.sh probe          # 拉起 2.6.0 + 跑 A1/A2 全套（默认 dim=4）
MILVUS_LEXICON_DIM=1 scripts/milvus-lexicon-probe.py   # 复现「dim=1 被拒」
MILVUS_URL=http://<生产地址>:19530 MILVUS_TOKEN=*** scripts/milvus-lexicon-probe.py   # 打真环境
```

**① 🔴 A1：`dim=1` 被服务端拒绝 ⇒ 定稿 `dim=4`**

| 项 | 实测 |
| --- | --- |
| `dim=1` 建表 | ❌ `code=65535`，原文 **`invalid dimension: 1. should be in range 2 ~ 32768`** ⇒ **实测下限 = 2**（官方 `limitations` 只写上限，是文档缺口） |
| `dim=4` 建表 | ✅ `code=0`；`describeCollection` 回来 `placeholder_vector FloatVector dim=4`、索引 `placeholder_idx / FLAT / L2` |
| 处置 | 按 **RK-1 的既定回退**采 `dim=4`（U-1 里预先批过的值），常量 `[0,0,0,0]`；`MILVUS_LEXICON_DIM` 仍是免改代码的覆盖口 |

**② ✅ A1 其余项 / A2 / U-3：全部通过**

| 验证项 | 实测结果 |
| --- | --- |
| 14 个字段名集合 | ✅ 逐字一致（`pk,graph_id,leaf_ref,scene_index,title,func_id,menu,scene_type,desc,rp_aliases,rp_recall_terms,rp_recall_term_sets,rp_negative_examples,placeholder_vector`） |
| **`desc` 字段名（U-3）** | ✅ **无保留字冲突**，建成 `VarChar(65535)` ⇒ **不需要**改名 `description` |
| `graph_id` partition key | ✅ `partitionKey=true`（其余字段均 false） |
| 四个 `rp_*` | ✅ `type=Array`、`elementType=VarChar`、`max_capacity=512`、`max_length=512` 全部生效 |
| `numPartitions=16` / `enableDynamicField=false` / `autoID=false` | ✅ `partitionsNum=16`、`shardsNum=1`、两者均按载荷生效 |
| `load` → 就绪 | ✅ `loadState=LoadStateLoaded`、`loadProgress=100` |
| **A2：四个 `rp_*` 写 `[]`** | ✅ `entities/upsert` 返回 `code=0`、`upsertCount=3` ⇒ **U-2 定稿「恒写 `[]`」，不需要 `nullable` 回退** |
| 空串标量（`func_id` / `menu` / `desc` = `""`） | ✅ 可写可读回，**不需要 nullable** |
| 中文 + 顿号词组原文（`"药店、定点"`、`"医保 定点 药店"`） | ✅ 读回**逐字相同**（原文直通成立） |
| `count(*)` + `consistencyLevel=Strong` | ✅ 返回 3（写完立刻可读，自校验可行） |
| `offset` 翻页 | ✅ `limit=2 offset=0` → 2 行、`limit=2 offset=2` → 1 行，无重复 |
| **pk 游标翻页**（`filter: pk > "…"`） | ✅ 可用 ⇒ §7.3 越过 16384 窗口后的续读方案成立 |
| `entities/delete` 按 `filter: pk in [...]` | ✅ 删 1 行后 `count(*) == 2` ⇒ `pruneStale` 可行 |
| `outputFields` 不含占位向量 | ✅ 不回传该字段（读写两端都不投影它，成立） |

**③ 🔴 长度上限的单位 = UTF-8 字节（A15）**

| 写入值 | 字段（上限） | 实测 |
| --- | --- | --- |
| 300 个汉字 = **900 字节** | `title`（512） | ❌ 拒绝：`length of varchar field title exceeds max length, row number: 0, length: 900, max length: 512: invalid parameter` |
| 170 个汉字 = **510 字节** | `title`（512） | ✅ 通过 |
| 512 个 ASCII = 512 字节 | `title`（512） | ✅ 通过（`<=` 边界成立） |
| 513 个 ASCII = 513 字节 | `title`（512） | ❌ 拒绝（`code=1100`） |
| 513 个汉字 = **1539 字节** | `rp_recall_terms` 元素（512） | ❌ 拒绝：`length of Array array field "rp_recall_terms" exceeds max length, … length: 1539, max length: 512` |

⇒ **结论：`max_length` 按 UTF-8 字节计算**（标量与数组元素同口径）；`max_capacity=512` 是**元素个数**、与字节无关。
⇒ **§3.5 的 `requireFit` 必须按字节**（单测 L15 / L16），§10.4 的上限结论已按字节重算（仍零超限）。
⚠ 服务端**也在强制**同一套上限（`code=1100`）⇒ build 阶段校验不是唯一防线，但仍必要（服务端文案只有 `row number` / `array index`，
**没有 pk 与业务字段名**，且失败发生在写请求中途 ⇒ 可能留半成品）。

**④ 🔴 Array 字段的读回形态（写进 §7.3 契约）**

```json
{ "rp_recall_term_sets": { "Data": { "StringData": { "data": ["药店、定点", "医保 定点 药店"] } } },
  "rp_negative_examples": { "Data": null } }
```

⇒ **非空是嵌套 proto-JSON、空数组是 `{"Data":null}`**；消费侧必须 unwrap（规则见 §7.3），否则四个 `rp_*` **一个都读不出来且不报错**。
⚠ 标量字段不受影响（`""` 就是 `""`、`scene_index` 就是整数 `0`）。⚠ 主 collection 没有 Array 字段 ⇒ 既有代码里**没有**可复用的 unwrap。

**⑤ 附带实证（INFO）**

| 项 | 实测 | 结论 |
| --- | --- | --- |
| 漏字段 upsert（少写 `menu`） | ✅ `code=0`，读回 `menu == ""` | ⚠ **静默**写默认值 ⇒ §6.2「必须带全部 14 个字段」的前提**成立且必要** |
| 对 `placeholder_vector` 发 `search` | ✅ `code=0`，命中 3 行，`distance=[0, 0, 0]` | 🔴 **不报错、全是伪结果** ⇒ RK-3 的「禁止 ANN」必须写进契约（已写，§3.4 / §7.3） |
| `get_load_state` 的返回形态 | `{"data":{"loadProgress":100,"loadState":"LoadStateLoaded"}}` | 归一化口径与 `MilvusClient.normalizeLoadState`（`MilvusClient.java:633`）一致 ⇒ 可直接复用 |

⇒ **批次 0 结论：schema 形态已实测锁定**（`dim=4`、非 nullable、`desc` 可用、数组 512×512 字节、16 分区），
**A1 / A2 两条回退路径都不再需要**（RK-1 已按回退值定稿、RK-2 解除）；批次 1 起可以照 §3.6 的载荷直接实现。

---

## 11. 工作量与批次

✅ **v3.6：批次 0 ~ 5 全部完成**（本仓侧零剩余工作）。

| 批次 | 内容 | 人日 | 状态 |
| --- | --- | --- | --- |
| **批次 0（前置）** | 本地 Milvus **2.6.0** standalone + 探针跑完 A1 / A2 / A15（**33 PASS / 0 FAIL / 9 INFO**，§10.5）。结论：🔴 **`dim=1` 被拒 ⇒ 定稿 `dim=4`**；✅ 空数组 `[]` 可用（**不需** nullable）；✅ `desc` 无保留字冲突；🔴 **`max_length` 按 UTF-8 字节**；🔴 **Array 字段读回需 unwrap**。交付物 = `scripts/milvus-standalone.sh` + `scripts/milvus-lexicon-probe.py` | 0.5 | ✅ **完成** |
| **批次 1** | `MilvusClient.buildLexiconCollectionSchema:819` + `MilvusLexiconStore.ensure:207` + golden + L7 / L8 | 1.0 | ✅ **完成**（golden 落在**新文件** `milvus-lexicon-golden.json` 的 `lexiconSchema` 段，v3.6 ③） |
| **批次 2** | `LexiconRows`（`leaf_ref` 解析、**§3.5 字节级长度 / 容量校验**、空数组、不去重）+ L1 ~ L6 / L15 / L16 + ⚠ **用 U-18 的源表重跑 A13** | 1.0 | ✅ **完成**（A13 走**真实 Java 路径**，`scripts/A13LexiconDryRun.java`，1827 实体零抛错，§10.4 ⑤） |
| **批次 3** | `MilvusLexiconStore.sync:300`（upsert / prune / count 自校验 / 408 减半）+ L9 / L10 / L12 / L17 | 1.0 | ✅ **完成**（⚠ 缺省批改 100、上限钳 500，v3.6 ⑥） |
| **批次 4** | `VectorStores.resolveLexiconStore:137` + `GraphDeployer.syncLexicon:277` 接线 + 摘要 / 进度 + L11 / L13 / L14 | 1.0 | ✅ **完成**（⚠ 跳过时**不写 `lexicon` 键**，v3.6 ②） |
| **批次 5** | 真库联调 A3 ~ A14 + A16 探针复跑 + `config.yml.example` 注释 + U-8 注释订正 + U-15 错误码登记 + 文档同步 | 0.5 | ✅ **完成**（真库项做成**自动化**的 `MilvusLexiconStoreLiveTest`，8 例全绿；A16 **34 PASS**） |
| **本仓小计** | — | **≈ 5.0** | ✅ **全部已用** |
| 检索侧（**不在本仓**） | 新增 Milvus 版 `LexiconLoader`（`IntentLexicon` 零改动，字段已齐）+ 修 §9.5 的 `lex_hg` | 1.0 ~ 1.5 | 🔴 **未排期**（U-9）⇒ 本方案是「**先建后用**」（U-10） |

✅ **schema 形态已实测锁定**（`dim=4`、非 nullable、`desc` 可用、数组 512 × 512 **字节**、16 分区、14 字段），
且 **A16 已证实 Java 构造的建表载荷与探针载荷全等**（34 PASS / 0 FAIL / 9 INFO）。
✅ 批次 2 的 `requireFit` 按 **UTF-8 字节**实现（§3.5、单测 L15 / L16），`readAll` 已 **unwrap Array**（§7.3、单测 L17）。

## 12. 未决项

✅ **v3.2：U-1 ~ U-9 已全部由用户确认**（U-1 ~ U-5、U-7、U-8 按建议采纳；**U-6 改为「报错」并扩展到全部字段**；U-9 确认「检索侧未排期」）。
✅ **v3.3：U-10 ~ U-14 也已由用户确认（全部按建议采纳）**。
✅ **v3.4：U-15 ~ U-19 也已由用户确认（全部按建议采纳）**；
且 **A13 干跑已用 U-18 指定的真实生产源表跑完**（§10.4）⇒ **字段上限与行数规模均已定稿**。
✅ **v3.5：U-20 已由用户同意「撤销 `sd_intent_type`」** ⇒ **schema 定 14 个字段**，U-15 的三个错误码已登记进 `docs/02-api-contract.md` §5。
🟢 **v3.6：U-1 ~ U-20 全部关闭，本节零待拍板项。**
⚠ 落地期（批次 1 ~ 5）另有 **12 处实现级取舍**，按用户「待定项按建议值自行决定」的授权拍板，逐条理由见 **§12.1**。

| ID | 未决项 | 选项 | 建议 / ✅ 决定 | 状态 |
| --- | --- | --- | --- | --- |
| **U-1** | 占位向量 `dim`（官方只给上限 32768、**未给下限**） | `1` / `4` | ✅ **原定 `dim=1`** ⇒ 🔴 **批次 0 实测被 2.6.0 拒绝**（`invalid dimension: 1. should be in range 2 ~ 32768`）⇒ **按 RK-1 的既定回退定稿 `dim=4`**，占位向量恒为 `[0,0,0,0]`（整数字面量，v3.6 ⑨）；§3.2 / §3.4 / §3.6 / §7.2 / §7.4 已同步，常量 = `LexiconRows.DEFAULT_PLACEHOLDER_DIM` | ✅ **已关闭（回退分支已触发）** |
| **U-2** | `rp_*` 缺席时写 `[]` 还是 `null` | ① `[]`（非 nullable）；② `nullable:true` + 缺席不写键 | ✅ **定 ①：恒写 `[]`、四个 `rp_*` 都不设 `nullable`** —— 消费侧无 null 分支，且规避 2.6.x「NULL 在过滤表达式中恒为 false、不进索引」。✅ **批次 0 的 A2 实测通过**（`code=0`、读回 unwrap 后就是 `[]`）⇒ **主选值成立，RK-2 解除、不需要 ② 回退**；真库测试 `readAllReturnsVerbatimLexicon` 亦覆盖 | ✅ **已关闭（主选值经实测成立）** |
| **U-3** | `desc` 字段名 | `desc` / `description` | ✅ **定 `desc`**（与检索侧 `IntentLexicon.desc` 同名，装配零转换）。✅ **批次 0 实测无保留字冲突**（建成 `VarChar(65535)`）⇒ **不需要改名 `description`** | ✅ **已关闭（实测无冲突）** |
| **U-4** | 词表同步失败是否让该 target 部署 `failed` | ① failed（显式）；② 只 warn（不阻断） | ✅ **定 ①：`failed` 且异常原样上抛**（含 `count` 自校验不符的 `MILVUS_LEXICON_MISMATCH`）—— 静默吞错正是既存缺陷 D1 的成因 | ✅ **已关闭** |
| **U-5** | collection 命名 | ① 派生 `<collection>_lexicon`；② 独立必填配置 | ✅ **定 ①：派生 `<collection>_lexicon`**（默认 `graph_scene_text_lexicon`），守住「零新增必填配置」；`target.vector.lexiconCollection` / `MILVUS_LEXICON_COLLECTION` 保留为**可选覆盖口** | ✅ **已关闭** |
| **U-6** | 数组超 `max_capacity=512` 的处置 | ① 截断 + warn；② 抛错 | ✅ **定 ②：抛错**（用户 2026-11-20 指定），且**扩展到全部字段** —— 标量超 `max_length`、数组元素超 512、数组个数超 512 **一律报错**，详见 §3.5；新增 `MILVUS_LEXICON_VALUE_TOO_LONG` / `MILVUS_LEXICON_ARRAY_TOO_LARGE` 两个错误码 | ✅ **已关闭** |
| **U-7** | 是否让词表同步跟随 `steps.sceneMeta` 开关 | ① 独立（恒同步）；② 跟随 | ✅ **定 ①：独立恒同步**（R3：任何部署轮次都能收敛，`prebuilt.sceneMeta` 缺席时自建）。**不新增 `steps.lexicon` 开关**；若将来运维要求可关，再按加法补 | ✅ **已关闭** |
| **U-8** | `MilvusClient.java:29` 注释写的实测基线是「Milvus **3.0.3**」，与生产 **2.6.0** 不一致 | 改 / 不改 | ✅ **定：改**（一行注释，随本方案的批次 5 一起提交）。已核对：既有 payload 的 `numPartitions` / HNSW 的 `M` / `efConstruction` / `consistencyLevel=Strong` / `groupByField` / `autoID` / `enableDynamicField` 在 2.6 **均可用**，**未发现 3.0 独占特性** ⇒ 只是文案风险，不是代码风险 | ✅ **已关闭** |
| **U-9** | 检索侧是否已排期消费词表 collection | 已排期 / 未排期 | ⚠ **已确认：检索侧未排期**（用户 2026-11-20）⇒ 词表建好后**暂时没有调用方**；且 §9.5 的 `lex_hg` 缺陷也归检索侧。**衍生出 U-10** | ✅ **已关闭（结论：未排期）** |
| **U-10** | ⚠ **新增**：检索侧未排期的情况下，建图侧是否**先建后用** | ① **先建**（本方案批次 0 ~ 5 照常做，词表先落地，等检索侧接入）；② **等检索侧排期后再动** | ✅ **定 ①：先建后用** —— 数据先备好，幂等且**无调用方也不产生任何副作用**；⚠ 但**上线前必须与检索侧对齐 §7.3 契约**（尤其 `desc` 字段名、`scene_index` 排序、空数组语义、`menu` 是否消费），否则将来改字段要 drop 重建 | ✅ **已关闭** |
| **U-11** | ⚠ **新增**：字段长度上限是否沿用主 collection 的既有值（`title` 512 / `func_id` 64 / `leaf_ref` 200 / `pk` 200 / 数组元素 512 / 容量 128） | ① **沿用**；② 放宽（例如数组元素 1024、容量 256） | ✅ **定 ①：沿用主 collection 既有值**（`graph_id` 128 / `title` 512 / `func_id` 64 / `menu` 1024 / `scene_type` 64 / 数组元素 512 / 容量 128；`pk` 与 `leaf_ref` 取 200）。⚠ 既然 U-6 是**硬失败**，**批次 2 一交付 `LexiconRows` 就必须跑 A13「只校验不写」的干跑**统计超限分布；若确有超限，按实测值放宽并同步 §3.2 / §3.6（此时尚未上线，改 schema 零成本）。⚠ **v3.4 收尾：A13 已用 U-18 的真实源表跑完（§10.4）⇒ 全部字段零超限、每项上限都有数量级余量 ⇒ 上限无需放宽，schema 定稿**。✅ **v3.6 追加固化：A13 已再走一次真实 Java 代码路径**（`scripts/A13LexiconDryRun.java`，1827 个实体零抛错、逐项与脚本复算吻合，§10.4 ⑤）⇒ **双通道互证** | ✅ **已关闭（含 A13 双通道实测）** |
| **U-12** | ⚠ **新增**：`rp_*` 数组内的**重复元素**是否去重 | ① **不去重**（原文直通）；② 建图侧去重保序 | ✅ **定 ①：不去重、不排序、不合并** —— P2 要求「与图库逐字相同」，去重会让 Milvus 与 HugeGraph 的值不再一致、跨库对账脚本失效。⚠ 已知晓：检索侧 `addRecallTerm` 是**累加**，重复元素会影响 IDF 的 df 统计 —— 属**检索侧既有行为**，不由本方案改 | ✅ **已关闭** |
| **U-14** | ⚠ **新增**：词表是否携带**附加字段**（`menu` 菜单路径 / `sd_intent_type` / `sd_user_goal` / `sd_boundary_definition` / 七个 `eb_*`） | ① **只带原来那 12 个标量**；② 追加 `menu` + `sd_intent_type`；③ 追加全部 `sd_*` / `eb_*` | ✅ **定 ②：追加 `menu`（1024）+ `sd_intent_type`（512）⇒ schema 变 15 个字段**（§3.2 / §3.6）。两者建图侧**已在内存里**（`menu` 来自文档节点属性、`sd_intent_type` 来自 `props`），**零额外成本**；而 ⚠ **建表后加字段必须 drop 重建**，趁没有调用方时定下来最划算。③ 不采纳：`eb_*` 是执行期绑定、其余 `sd_*` 与词法召回无关，白占字段与体积。⚠ **v3.4 部分回退：`sd_intent_type` 经 A13 实测与 `scene_type` 逐字同值（同出自 `inferSceneType`）⇒ 建议撤销，只保留 `menu` ⇒ schema 15 → 14 个字段，详见 U-20** | ✅ **已关闭（`menu` 保留；`sd_intent_type` 见 U-20）** |
| **U-13** | ⚠ **新增**：资产删除时是否清理词表行 | ① **不清理**（沿用既有行为）；② 新增清理逻辑 | ✅ **定 ①：不清理** —— `OrgGraphService.deleteAsset:918` 的既有注释明写「外部系统（Neo4j 已部署图 / 运行时 V4 文件）**不可归因到资产，不自动删**」⇒ 主 collection 本来就残留，词表**与它同命运**才一致；单独给词表加清理会造成两个 collection 生命周期不一致。需清理时由运维按 `graph_id` 手工 delete | ✅ **已关闭** |
| **U-15** | ⚠ **新增（交付层面）**：3 个新错误码（`MILVUS_LEXICON_VALUE_TOO_LONG` / `_ARRAY_TOO_LARGE` / `_MISMATCH`）是否登记进 `docs/02-api-contract.md` 的错误码表 | ① **登记**；② 只写在本文 | **建议 ①登记**：`docs/02` 是错误码的**权威清单**，前端与网关按它做文案与分流；不登记会变成「只有本文知道」的暗码。⚠ 属**加法**，不动既有错误码。✅ **用户已确认：登记**（随批次 5 提交） | ✅ **已关闭** |
| **U-16** | ⚠ **新增（交付层面）**：部署摘要新增的 `lexicon` 段，**前端是否要渲染** | ① **本期不渲染**（未知键被忽略）；② 前端加一行「关键词词表 N 条 / 清理 M 条」 | **建议 ①本期不渲染**：不动前端仓、不改弹窗契约，`lexicon` 段先只进**部署日志与接口响应**供排查；若运维确实要在弹窗里看，再按加法补一行（前端未识别的键本来就被忽略，**不会报错**）。✅ **用户已确认：本期不渲染** | ✅ **已关闭** |
| **U-17** | ⚠ **新增（交付层面）**：golden 新段的重刷方式 | ① **手工 / 脚本改 JSON**；② 找回仓外生成器重跑 | **建议 ①**：`README.md` 已记录生成器 `parity/` **已从本仓删除**、仓外两份副本**已不同步**且 `/tmp` 不持久 ⇒ 重跑风险高于收益；本方案的 golden 新段是**机械追加**（建表载荷 + upsert 实体键序），手工/脚本更可控。⚠ 既有 **11 段必须 0 diff**。✅ **用户已确认：手工 / 脚本改** | ✅ **已关闭** |
| **U-18** | ⚠ **新增（🔴 批次 2 的硬依赖）**：**A13 干跑需要一份真实生产文档**（含真实 `rp_*` 长度与个数分布），由谁提供 | ① 用户提供生产文档样本；② 用仓内测试语料代替；③ 跳过 A13 | **建议 ①**：U-6 改成**硬失败**后，「上限是否够用」只能用**真实数据**回答；② 仓内语料的关键词长度分布**不代表生产**，③ 跳过等于把风险推到上线当天。⚠ 若暂时拿不到生产文档，则**先按 ② 跑通流程**，但 A13 必须在上线前用真实文档补跑。✅ **用户已提供真实文档（定 ①）：`/lqh/code/temp/手机银行全景功能场景图谱源表-(95)-图谱基线表-20261117.xlsx`，并同意「内容多，可用部分数据验证」⇒ A13 已跑完，结论见 §10.4：零超限 / ≤1827 行 / 一页取完** | ✅ **已关闭（阻塞解除）** |
| **U-19** | ⚠ **新增（交付层面）**：是否存在「**同一 Milvus 实例 + 同一 `graphId` + 不同内容**」的部署形态（灰度 / 双跑 / 多环境共用） | ① **不存在**（`graphId` 全局唯一）；② 存在 | **建议确认为 ①**：词表与主 collection 都靠 `graph_id` 做多图谱隔离（§3.1），**同 `graphId` 的两个 target 会互相覆盖** —— 这与主 collection **同风险等级**，不是本方案新引入的。若答案是 ②，则需要在 `graph_id` 或 pk 上再加一个隔离键（**会改 schema，必须现在定**）。✅ **用户已确认：①「不存在」** ⇒ **不需要隔离键、schema 不加字段** | ✅ **已关闭** |
| **U-20** | **v3.4 新增**：是否同意**撤销 `sd_intent_type`**（schema 15 → **14** 个字段） | ① **撤销**（本文已按此写）；② **保留** | ✅ **用户已确认 ①撤销**（2026-11-20）⇒ **schema 定稿 14 个字段**，`LEXICON_ENTITY_FIELDS` / golden / 建表载荷均按 14 字段实现，**零回退点残留**。**原建议理由**： —— A13 实测：`buildScene`（`IdTreeMapper.java:1429`）用**同一个** `inferSceneType(record.name)` 的结果**同时**写 `scene.scene_type`（`:1432`）与 `semantic_definition.intentType`（`:1437`），golden 里也是 `"scene_type":"QUERY"` 与 `"intentType":"QUERY"` 成对出现 ⇒ **1827 行 100% 逐字相同、零信息量**；而 ⚠ **建表后加字段必须 drop 重建**，现在删比以后删便宜。② 保留的代价 = 1 个字段位 + 每行 ≤512 字节 + 消费侧多一个与 `scene_type` 冗余的字段。⚠ **若选 ②，回退点共 8 处**（§3.2 / §3.6 / §4.2 / §6.2 / §7.1 / §7.2 / §7.3 / §10.1），均为「加回 1 行」级别 | ✅ **已关闭（撤销）** |

### 12.1 v3.6 落地期的 12 处自决项（按用户授权拍板，逐条给理由）

用户授权原文：「所有待定项按你方案里的建议值自行决定，遇到需要拍板的地方选你推荐的那个并在交付汇报里说明理由」。
以下 12 项**都不是 U-1 ~ U-20 的重新讨论**，而是编码时才浮现的实现级取舍；⚠ 其中 ②⑥⑨ **改了 v3.5 正文的口径**。

| # | 决定 | 理由 | 影响面 |
| --- | --- | --- | --- |
| D-1 | 占位向量 **`dim=4`** | 2.6.0 拒绝 `dim=1`（实测下限 2）⇒ 走 RK-1 的既定回退；`4` 是 U-1 里预先批过的值，比下限留一倍余量 | §3.2 / §3.4 / §3.6 / §7.2 / §7.4 |
| D-2 | 🔴 **跳过时完全不写 `lexicon` 摘要键**（连 `{skipped:"provider"}` 也不写） | `DeployerGolden.java:353` 与 `DeployerRoutes.java:831` 都注册了 `FakeVectorStore("milvus")` ⇒ 一旦给「milvus provider」的部署结果加键，deploy golden 会**大批用例逐字节 diff**，而 golden 生成器已不在仓内（U-17）。跳过是**常态**，不值得为它破契约。⚠ `{skipped:"no-document"}` **仍会写**（只在真 Milvus 下可达，golden 不涉及） | §5.2 步骤 0 / §5.3 / §10.1 L11 / §10.3 A12 |
| D-3 | 词表 golden **另起新文件** `milvus-lexicon-golden.json` | 往 `vectorstore-golden.json` 加顶层段**必须同时改它的 `caseCounts`**（`caseCounts` 本身就是 11 段之一）⇒ 与 U-17「既有 11 段 0 diff」直接冲突。新文件既满足 U-17，又让词表 golden 有独立的重算入口 | §8.4 / §10.2 |
| D-4 | `requireFit` **按 UTF-8 字节**，文案同时给字符数与字节数，body = `{pk, field, chars, bytes, max}` | 批次 0 实测服务端就是按字节判（300 汉字 = 900 字节写 `title` 被拒）；只给字符数会让运维**算不出**为什么被拒 | §3.5 / L15 / L16 |
| D-5 | `build` / `toEntity` **签名扩参**（`nodeProperties`、`cypherIdByDocId`、`int dim`） | `func_id` / `menu` 只能从 `document.nodes[].properties` 取（`row` 上没有），`dim` 只有 `ensure` 之后才确定 ⇒ 必须由调用方传入，不能在 `LexiconRows` 里取常量 | §7.1 ① |
| D-6 | 🔴 **upsert 缺省批 = 100（不是 v3.5 写的 500）、上限钳 500**，且 `fromTarget` **不转发** `target.vector.upsertBatch` / `pruneBatch` | `HugeGraphBackend.java:812` 的既定运维结论是「写死 500 在远端 Milvus 上必超时」（`clampBatch(envInt("MILVUS_UPSERT_BATCH", 100d), 500d)`），而生产部署目标上 `upsertBatch` 恰好是 **500**（`DeployTargets.java:152`，`MILVUS_BATCH = 500`，`:65`）⇒ 转发它就等于把主链路踩过的坑再踩一遍。词表行比 SceneText 更重（14 字段含 4 个数组）⇒ **跟 100 不跟 500**；env `MILVUS_UPSERT_BATCH` 仍生效 | §5.2 步骤 4 / §7.4 |
| D-7 | 新增第 **3** 个复用错误码 `MILVUS_ENTITY_INVALID` | 「词表行不是对象」/「行上缺 `sceneId`（⇒ `pk` 为空）」是 v3.5 没枚举到的输入形态；`MilvusStore.required:838` 已用同一个码表示同类语义 ⇒ **复用而不新增** | §3.5 / §9.3 |
| D-8 | 多加一个测试文件 **`MilvusLexiconStoreLiveTest`**（8 例） | v3.5 的 §8.1 / §8.4 只规划了 4 个新文件 + 2 个测试类，A3 ~ A14 打算**手工**跑一次。做成自动化后，任何人改了词表代码都能一条命令重验（含真服务端行为：建表、整行覆盖、prune、幂等、超长零副作用、`graph_id` 隔离） | §8.1 / §8.4 / §10.3 |
| D-9 | 🔴 **`placeholder_vector` 的线格式是整数字面量 `[0,0,0,0]`** | `Json.putNumber` 对整值不加小数点（与 Node `JSON.stringify(0)` 同口径）⇒ golden 逐字节比对下 `[0,0,0,0]` 与浮点写法**不等价**，文档必须写实现真正产出的那一种 | §3.2 / §3.4 / §4.2 / §7.2（全文统一） |
| D-10 | **服务端路径下词表名恒为派生名、`dim` 恒为 4**；⚠ **刻意不改 server 的配置类** | `DeployTargets.hugeGraphTarget()` 不下发 `lexiconCollection` / `lexiconDim`、`deployEnv()` 不含任何 `MILVUS_*` ⇒ 加配置项就得改 `GraphBuilderProperties` + `DeployTargets`，而那会动 `/deploy-targets` 端点的 golden（U-17）。两个覆盖口对**自建 target / env 的宿主**（嵌入式用法）已经生效，够用；要界面可配请**单独排期** | §7.4 |
| D-11 | `sync` 的**步骤顺序保持文档口径**（ensure → build + 校验 → upsert → prune → count） | 换序（先 build 再 ensure）能让「首次部署 + 脏数据」少建一个空 collection，但会让 §5.2 的步骤表与实现不一致，且空 collection 本身无害（下一轮修好文档即自动填充）。⚠ **不改动已存在的数据**这一点两种顺序都成立 | §5.2 |
| D-12 | 探针默认 `MILVUS_LEXICON_DIM` **1 → 4**，并新增 `probe_java_schema()` | 批次 0 默认 1 是为了**验证** `dim=1` 是否可用；结论已定 ⇒ 默认值应等于生产值，否则每次复跑都要手工传 env。新增的 step `[2b]` 让 A16 成为**可重复**的对拍（`SCHEMA_JSON=<file>`），而不是一次性人工比对 | §10.3 A16 / `scripts/milvus-lexicon-probe.py` |

---

## 13. 附录

### 13.1 Milvus 2.6.0 官方文档出处

| 能力 / 限制 | 结论 | slug |
| --- | --- | --- |
| Collection schema | 原文「a primary key, **at least one vector field**, and several scalar fields」⇒ **不存在纯标量 collection**（§3.4 的依据） | `v2.6.x/schema` |
| 限制 | 单 collection **≤64 字段**、向量维度 **≤32768**（⚠ 官方页**未给下限**；🔴 **2.6.0 实测下限 = 2**，`dim=1` 被拒 ⇒ 本方案取 `4`）、单库 **≤65536 collections**、**单请求载荷 ≤64MB** | `v2.6.x/limitations` |
| Array 数据类型 | 建表用 `dataType:"Array"` + `elementDataType:"VarChar"` + `elementTypeParams:{max_capacity, max_length}`；`max_capacity ≤ 4096`、元素 `max_length ≤ 65535`；⚠ **不支持嵌套数组**；`ARRAY_APPEND` / `_REMOVE` 原地改需 **2.6.17+**（本方案不用）。🔴 **2.6.0 实测补充**：Array 元素的 `max_length` 同样按 **UTF-8 字节**判（513 汉字 = 1539 字节写 `rp_recall_terms` 被拒）；读回是**嵌套 proto-JSON**（⇒ §7.3 unwrap） | `v2.6.x/array_data_type` |
| nullable | 只在建表时可定；**NULL 在过滤表达式中恒为 false**、不进索引、不能作 partition key（⇒ §3.5 选择恒写 `[]`） | `v2.6.x/nullable-and-default` |
| INVERTED 索引 | 支持 ARRAY 字段（本方案**不建**标量索引，§3.3） | `v2.6.x/inverted` |
| NGRAM 索引 | ⚠ **自 2.6.2 引入**，2.6.0 上没有；且只加速「字段 ⊇ 常量」方向的 `LIKE`（⇒ §2.5 不做全文检索） | `v2.6.x/release_notes`、`ngram-index`（latest） |
| Analyzer | 内置仅 `standard` / `english` / `chinese`(jieba)，**无字符级 n-gram tokenizer**；`TEXT_MATCH` 需建表时 `enable_analyzer` + `enable_match`，**analyzer 建表后永久不可改** | `v2.6.x/analyzer-overview`、`v2.6.x/keyword-match` |
| Query（REST） | `filter` / `outputFields` / `limit` / `offset` / `consistencyLevel` | `api-reference/restful/v2/Entities (v2)/Query` |
| Create Collection（REST） | `schema` / `indexParams` / `params.numPartitions` | `api-reference/restful/v2/Collection (v2)/Create` |
| 2.6.0 其它 | Storage V2、online schema evolution、RaBitQ、phrase matching 等；⚠ **不支持从 pre-2.6.0 直接升级**（与本方案无关，P1 是重建） | `v2.6.x/release_notes` |

⚠ **REST 参考版本**：仓内既有实现按 `v3.0.x` REST 参考核对键名，生产服务端为 **2.6.0**；
本方案的所有载荷形态都**照抄既有已上线的 `MilvusClient`**，因此键名风险与主 collection 同级。
✅ **v3.6：`MilvusClient.java:29` 的版本注释已按 U-8 订正为 2.6.0**，并补进两条实测口径
（向量 `dim` **下限 2**、`max_length` 的单位是 **UTF-8 字节**）。
✅ **「partition key 的 REST 键名」已在真库上核对完毕**：既有代码用的 `isPartitionKey`（`MilvusClient.java:812`）
建表后 `describe` 回来的字段带 `partitionKey: true`，`MilvusLexiconStore.ensure` 正是按这个键校验的
（不符 ⇒ `MILVUS_PARTITION_KEY_MISSING`）；真库测试 `fullSyncCreatesAndFills` 断言了这一点。

⚠ **官方文档的两处缺口（实测才知，建议向上游反馈）**：
① `limitations` 页只给向量维度**上限** 32768、**未给下限**，而 2.6.0 实际拒绝 `dim=1`（`should be in range 2 ~ 32768`）；
② `max_length` 的**单位**（UTF-8 字节 vs 字符）在 schema / Array 两页都没有明说，只能从报错文案反推。

### 13.2 代码引用索引

| 文件 | 关键行 | 本文引用处 |
| --- | --- | --- |
| `graph-builder-core/src/main/java/com/graphbuilder/core/deploy/GraphDeployer.java` | ⚠ **v3.6 行号已刷新**：`:231`（`deployDocumentToTarget`，**接线点**）/ `:234`（`resolveVectorStore`）/ `:256`（`backend.deployDocument`）/ ✅ **`:259`（`syncLexicon(...)` 插桩）** / ✅ **`:277`（私有 `syncLexicon`，43 行）** / `:400`（`prebuilt.tree`）/ `:468`（**`prebuilt.sceneMeta` 每轮从整份文档重建**）/ `:596`（document 入请求）/ `:615`（`deployGraph` 里调 `deployDocumentToTarget`） | §2.4、§4.1、§5.1、§6.1、§7.1 ⑤ |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/TreeRows.java` | `:58`（`SCENE_META_SCENE_TYPES` = LEAF/CATEGORY/DOMAIN）/ `:66`（`buildSections`：三段字段名，含四个 `rp_*`）/ `:70`（`sd_intent_type`，⚠ **v3.4 已撤销该词表字段**，U-20）/ `:72`（**`sd_description` ⇒ 词表 `desc` 的来源**）/ `:147`（`cypherIdByDocId` 写进 tree JSON）/ `:191`（cypherId 构造规则）/ `:327`（`anchorId` 解析规则）/ `:423`（`buildSceneRows`）/ `:457`（`sceneIndex`）/ `:463`（`sceneId`）/ `:500`（`title` 口径：`properties.title` 优先、缺省节点 id）/ `:512`（`normalizeSceneMetaValue`）/ `:517`（`string_list` 分支：trim + 丢空 + 空列表→缺席） | §3.2、§4.1、§4.2、§4.3 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/source/SourceModel.java` | `:54`（默认列名映射：`funcId`←功能ID、`name`←功能名称、`path`←功能菜单路径、`description`←业务功能说明/描述、`keywords`←业务功能的关键词、`termSets`←业务功能的词组（**兜底默认名**）、`aliases`←业务功能的关联问题、`negatives`←业务功能的负例问法、`capability`←业务功能ID、`intentFlag`←是否为意图、`level`←功能层级）/ `:80`（`SEMICOLON_SPLIT = [;；]`）/ `:550`（四个 `rp_*` 列一律 `splitSemicolon`；`capability` 走 `splitComma`） | §10.4（A13 复算口径） |
| `graph-builder-core/src/main/java/com/graphbuilder/core/projection/IdTreeMapper.java` | `:61`（`SCENE_TYPE_RULES`：QUERY / CANCEL / CHANGE / DO / ASK 规则表）/ `:69`（`DEFAULT_DECLARED`，⚠ **不含** `description`）/ `:88`（`TERM_SETS_ALIASES`，**优先命中「业务功能的关键词组」**）/ `:651`（`properties.func_id`）/ `:654`（`properties.menu`）/ `:664`（`properties.description`，⚠ **依赖模板声明**）/ `:672`（`scenes` 块：**1 功能 1 隐式场景**，type ∈ LEAF/CATEGORY/DOMAIN）/ `:1369`（`inferSceneType`，缺省 `QUERY`）/ `:1429`（`buildScene`）/ `:1432`（`scene.scene_type`）/ `:1437`（`semantic_definition.intentType`，⚠ **与 `scene_type` 同值** ⇒ U-20）/ `:1439`（`semantic_definition.description`，**无条件写** ⇒ 词表 `desc` 的来源） | §3.2、§4.2、§9.4、§10.4、§12 U-20 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/GraphIds.java` | `:27`（`safeGraphId`）/ `:35`（`leafNodeId`）/ `:39`（**`sceneNodeId`** = 词表行的确定性 pk）/ `:43`（`sceneTextId`）/ `:48`（`leafKeyOf`） | §3.2、§4.3、§4.5 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusClient.java` | ⚠ **v3.6 行号已刷新**（`:29` 起注释扩写、`:819` 起新增方法 ⇒ 其后整体下移）：`:29`（✅ **版本注释已订正为 2.6.0**，U-8）/ `:169`（`listCollections`）/ `:176`（`createCollection`）/ `:180`（`describeCollection`）/ `:186`（`dropCollection`）/ `:192`（`loadCollection`）/ `:199`（`getLoadState`）/ `:249`（`ensureLoaded`）/ `:256`（`upsertRows`）/ `:274`（`query`）/ `:293`（`count`）/ `:316`（`listPks`）/ `:374`（`deleteByPks`）/ `:728`（`isRetryableStatus`，⚠ **408 不在可重试状态码里** ⇒ 立即 `MV_HTTP_408`）/ `:750`（`buildCollectionSchema`，**未改**）/ ✅ **`:819`（`buildLexiconCollectionSchema`，新增）** / ✅ **`:900`（`lengthParam`）** / ✅ **`:912`（`arrayField`）** / `:883`（`varCharField`，`isPartitionKey`） | §3.3、§3.6、§5.2、§7.1、§7.2 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusStore.java` | `:36`（`MAX_FIELD_LENGTH`）/ `:51`（单页上限 16000）/ `:54`（窗口上限 16384）/ `:57`（翻页保护 20000）/ `:103`（`create`，配置优先级）/ `:138`（`fromTarget`）/ `:234`（`ensure`）/ `:265`（`MILVUS_SCHEMA_MISMATCH`）/ `:280`（partition key 校验）/ `:315`（408 批减半）/ `:496`（`pruneStale`）/ `:533`（`readScalars`，**全量拉取的现成范式**）/ `:753`（`toEntity`，主 collection 的「展示字段**截断**、身份字段抛错」口径，⚠ **与本方案不同**）/ `:829`（`clip`，⚠ **本方案不使用**） | §3.5、§5.2、§7.1、§7.3 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/vector/VectorStores.java` | `:35`（`BUILTIN_PROVIDERS`）/ `:37`（`customStores`）/ `:58`（`providerOf`，缺省 `neo4j-native`）/ `:108`（`resolveVectorStore`）/ ✅ **`:137`（`resolveLexiconStore`，新增）** | §5.2、§7.1 ③ |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/VectorStore.java` | `:27`（SPI，**不扩**） | §7.1、§8.3 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/backend/HugeGraphBackend.java` | `:220`（Scene 顶点只对出现在 `vectorRows` 里的 sceneId 生成）/ `:347`（`FunctionNode.menu`，⚠ U-14 新增字段的来源）/ `:352`（`FunctionNode.description`，⚠ **v3.4**：词表 `desc` 改取 `sd_description`，两者**同源同值**） | §4.2、§4.4 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/source/SceneMaterials.java` | `:125`（**2 类素材**：标题+描述 / 别名）/ `:126`（`recallTermSets` **不再参与向量化**）/ `:132`（`items.add(title_description)`） | §9.5 |
| `graph-builder-core/src/main/java/com/graphbuilder/core/deploy/GraphDeployDiff.java` | `:167`（`metaHash` 只含 leafTitle/menu/sceneType，**不含 `rp_*`**） | §6.3 |
| `graph-builder-server/src/main/java/com/graphbuilder/server/service/DeployStepPlan.java` | `:69`（`DEPLOY_STEP_PLAN`）/ `:76`（hugegraph **十阶段**，键序即前端契约，**不改**） | §5.4、§8.3 |
| `config/config.yml.example` | `:159`（`MILVUS_*` 段起点）/ ✅ **`:172`（`#MILVUS_LEXICON_COLLECTION`）** / ✅ **`:174`（`#MILVUS_LEXICON_DIM: 4`）** | §7.4 |
| `graph-builder-core/src/test/resources/parity/vectorstore-golden.json` | 既有 **11 段一字未改**（🔴 **v3.6：词表 golden 不放在这里**，见 D-3） | §8.4、§10.2 |
| ✅ `graph-builder-core/src/test/resources/parity/milvus-lexicon-golden.json` | **新文件**（769 行）：`caseCounts = {lexiconSchema: 3, lexiconEntity: 18}` | §8.4、§10.2 |
| ✅ `graph-builder-core/src/main/java/com/graphbuilder/core/backend/LexiconRows.java` | `:37`（类）/ `:46`（`LEXICON_MAX_LENGTH`）/ `:49`（`LEXICON_ARRAY_FIELDS`）/ `:53`（元素上限 512）/ `:56`（容量上限 128）/ `:59` ~ `:64`（占位向量四个常量）/ `:73`（`DEFAULT_PLACEHOLDER_DIM = 4`）/ `:76`（`LEXICON_SCHEMA_FIELDS`）/ `:81`（**`LEXICON_ENTITY_FIELDS`**，键序即契约）/ `:87`（`LEXICON_FIELDS`，12 个投影）/ `:92`（`COLLECTION_SUFFIX`）/ `:112`（`build`）/ `:135`（`toEntity`）/ `:173`（`leafRef`）/ `:192`（**`requireFit`，按 UTF-8 字节**）/ `:218`（`stringArray`）/ `:241`（`utf8Length`）/ `:246`（`placeholderVector`） | §3.2、§3.5、§4.2、§7.1 ① |
| ✅ `graph-builder-core/src/main/java/com/graphbuilder/core/vector/MilvusLexiconStore.java` | `:38`（类）/ `:41`（`PROVIDER`）/ `:44` `:47` `:50`（翻页三常量）/ `:64`（`UPSERT_BATCH_CAP = 500`）/ `:66`（**`DEFAULT_UPSERT_BATCH = 100`**）/ `:69`（`ARRAY_DATA_KINDS`，unwrap 的方言表）/ `:101`（`create`，配置优先级）/ `:149`（`fromTarget`，⚠ **不转发 target 的批大小**）/ `:173`（`deriveCollection`）/ `:207`（`ensure`，三类 schema 校验 + 并发建表容错）/ `:300`（`sync`）/ `:362`（私有 `upsert`，408 减半）/ `:420`（`pruneStale`）/ `:444`（`count`）/ `:449`（`listPks`）/ `:468`（`readAll`）/ `:515`（`rowOf`）/ `:550`（**`unwrapArray`**）/ `:585`（`close`） | §5.2、§7.1 ②、§7.3 |
| ✅ `scripts/milvus-standalone.sh` | 97 行；子命令 `up` / `status` / `logs` / `down` / `probe`。⚠ 内嵌 etcd 必须带 `DEPLOY_MODE=STANDALONE` | §10.3、§10.5 |
| ✅ `scripts/milvus-lexicon-probe.py` | 569 行；A1 / A2 / A15 探针 + **`probe_java_schema()`**（step `[2b]`，env `SCHEMA_JSON`）；默认 `MILVUS_LEXICON_DIM = 4` | §10.3 A16、§10.5 |
| ✅ `scripts/A13LexiconDryRun.java` | 158 行；A13 的**真实 Java 路径**干跑（⚠ 不在 Maven 源码根下、不参与构建）；文件头有完整 `javac` / `java` 命令 | §10.4 ⑤ |
| ✅ 测试：`LexiconRowsTest`（447 行 / 19 例）、`MilvusLexiconStoreTest`（848 行 / 20 例）、`GraphDeployerLexiconTest`（407 行 / 8 例）、`MilvusLexiconStoreLiveTest`（487 行 / 8 例，需 `MILVUS_LIVE_URL`）、`LexiconGolden`（174 行，夹具，`-DlexiconGoldenDump=` 重算） | — | §8.4、§10.1、§10.3 |
| 检索侧 `/lqh/code/mobilebank_service_finder/service-finder-agent/external-connectors/intent-search/hugegraph_backend.py` | `:246`（`lex_hg` 读 `SceneText` 反推词表，⚠ §9.5 缺陷） | §9.5 |
| 检索侧 `.../intent-engine-java/intent-adapter/src/main/java/com/ccb/intent/adapter/lexical/LexiconLoader.java` | `:41`（`load`：两条 Cypher + 按 `leaf_ref` 合并 + IDF） | §7.3、§9.4 |

### 13.3 术语表

| 术语 | 含义 |
| --- | --- |
| **词表 collection** | 本方案新增的第二个 Milvus collection（默认 `graph_scene_text_lexicon`），**Scene 粒度**、原文直通，只用于**检索侧全量拉词表**；Milvus 在其中**不承担任何匹配** |
| **占位向量**（`placeholder_vector`） | Milvus **没有纯标量 collection**，故必须带一个**恒为常量**的向量字段以满足 schema 约束（`FLAT` + `L2`）；**禁止用于 ANN** |
| **关键词 / 关键词组** | 分别是文档 `retrieval_profile.recallTerms` / `recallTermSets`，落到图库属性 `rp_recall_terms` / `rp_recall_term_sets`，再**原样**落到词表 collection 的同名字段 |
| **原文直通** | 不做分词、不做大小写/全半角归一、不去重、不合并其它字段；值与文档 / 图库**逐字相同**（唯一的字符级处理是 `buildSceneRows` 已有的 trim + 丢空串） |
| **词法召回** | 基于字面匹配（相等 / 子串 / 词组全词命中）的召回，与「语义召回」（稠密 ANN）相对；本方案下**判档全在检索侧内存** |
| **R1 ~ R4** | §2.4 的四条「不依赖 HugeGraph」硬规定 |
| **十阶段** | hugegraph 后端的部署步骤：`diff, connecting, schema, cleaning, vertices, edges, vectors, prune, reconcile, closure`（本方案**不新增阶段**） |

---

**文档结束。**

✅ **本文状态为「已落地」（v3.6）**。方案收敛为**唯一方案**（独立词表 collection），备选方案与其论证章节已删除；
**U-1 ~ U-20 全部关闭**（含用户同意撤销 `sd_intent_type` ⇒ schema 定 **14 字段**）；
**批次 0 ~ 5 全部完成**：代码 / 47 个单测 / 8 个真库联调测试 / A16 探针（34 PASS）/ A13 双通道干跑 均已交付。
落地期的 12 处实现级取舍见 **§12.1**（其中 D-2 / D-6 / D-9 改了 v3.5 的正文口径）。

**已定稿的 11 条要点**（评审 / 交接时照这 11 条对表）：

1. **§3.2 的字段表**：**13 个标量 + 1 个占位向量 = 14 个字段**，`rp_*` 与图库属性同名，另含 U-14 追加并**保留**的 `menu`；
   `sd_intent_type` 已按 U-20 **撤销**。每项上限都被 **A13 双通道实测**证实（零超限，最小余量 `title` ~7×、
   `rp_aliases` 元素 183/512 ≈ 2.8×，§10.4）。
2. **§6 的增量口径**：每轮**全量 upsert + pruneStale + count 自校验**，不做 embedding 回填、不做标量对账、不动 hash。
   真库上 A5 ~ A8 已逐条验过（改关键词 / 删场景 / 加场景 / 重复部署）。
3. **§2.4 的 R1 ~ R4**：词表内容**全部来自建图进程内存**，接线点在 `GraphDeployer`（**与图后端无关**），全程不读 HugeGraph。
   单测 L13（neo4j 后端照写）/ L14（`sceneMeta` 缺席自行重建）/ L11（跳过时零 HTTP）已钉住。
4. **§5.3 / U-4**：词表同步失败 ⇒ 该 target 部署 **failed**（异常原样上抛，不静默）。
5. **U-1 ~ U-5**：`dim=4`（🔴 `dim=1` 实测被拒 ⇒ 回退已触发）、`rp_*` 缺席恒写 `[]`（A2 实测通过，**不需** nullable）、
   字段名 `desc`（实测无保留字冲突）、同步失败 ⇒ target `failed`、collection 名派生 `<collection>_lexicon`。
6. **U-6 ~ U-9**：**任何字段超长 / 数组超容量一律报错**（🔴 按 **UTF-8 字节**判，校验在 build 阶段 ⇒ 失败时库里**不留半成品**，
   A14 已在真库上验证）；词表同步**独立恒同步**、不跟随 `steps.sceneMeta`；`MilvusClient.java:29` 注释**已订正为 2.6.0**；
   **检索侧确认未排期**。
7. **U-10 ~ U-14**：**先建后用**（建图侧已上线就绪，上线前与检索侧对齐 §7.3 契约）、长度上限**沿用主 collection 既有值**（已实测证实）、
   `rp_*` **不去重不排序**、资产删除**不清理**词表行、schema 追加 `menu` ⇒ **14 个字段**。
8. **U-15 ~ U-19**：3 个新错误码**已登记进 `docs/02-api-contract.md` §5**（⚠ 明写它们是**内部码**，对外仍是
   `500 + ORG_GRAPH_ERROR`，网关 / 前端**不要**据此分流）；`lexicon` 摘要段**本期前端不渲染**；
   golden **手工 / 脚本改**（既有 11 段 **0 diff** 已复核）；A13 的真实生产文档 = U-18 指定的那份 xlsx（**已双通道跑完**）；
   「同 Milvus + 同 `graphId` + 不同内容」的双跑形态**不存在** ⇒ 不加隔离键。
9. **U-20**：✅ **已撤销 `sd_intent_type`**，`LEXICON_ENTITY_FIELDS` / golden / 建表载荷均按 **14 字段**实现，零回退点残留。
10. ⚠ **两处数据事实已报告**（§10.4 ④、§9.2 RK-10）：**`rp_negative_examples` 源表整列为空**（Java 路径复跑再次确认
    1827 行全是 `[]`）⇒ 检索侧「负例一票否决」当前不生效，字段与通路已就位，**源表一填即生效**（零代码改动）；
    **`scene_index` 当前恒为 0**（1 功能 1 隐式场景，§9.4 的顺序隐患当前不触发，字段为未来多场景保留）。
11. **§9.1**：首次上线**不需要** drop 主 collection；只有词表 collection schema 不符时才 drop 它（`ensure` **不自愈**，
    会抛 `MILVUS_SCHEMA_MISMATCH` / `MILVUS_PARTITION_KEY_MISSING` / `MILVUS_DIM_MISMATCH`）。

⚠ **仍待外部推进的三件事（都不在本仓）**：
① **检索侧改造未排期**（U-9）—— 消费契约见 §7.3（含 Array unwrap、禁止对占位向量发 `search`、按 `scene_index` 排序合并）；
② **§9.5 的 `lex_hg` 既存缺陷**（词法路今天只能拿到 `alias`）需检索侧一并修；
③ **RK-12 的既存缺陷**（主 collection 的 `MilvusStore.clip:829` / `required:835` 按**字符数**判长，而服务端按**字节**）
建议单独排期 —— 本方案已按字节实现，**不受影响**。
