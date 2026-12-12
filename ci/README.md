# ci/ — graph-builder 域只读契约用例集

对 WeKnora 的 graph-builder 代理层（`internal/handler/graph_builder_orchestrator.go`）
跑端到端契约断言。**只读**：不写图谱资产、不写数据库。默认套件仍有两处过真实模型
（triage 相关性半边、quality-scan 的 `llm:true` 对照），但**只断言形状不断言答案**，
模型抖动不会造成假红；单轮 37s 的 SSE 审计流被开关隔离在默认套件之外。

```bash
./ci/run-ci.sh                                    # 默认套件：370 断言，实测 ~28s
CI_INCLUDE_AUDIT_STREAM=1 ./ci/run-ci.sh          # 追加 SSE 审计流：+30 断言，共 ~83s（SSE 单轮实测 37s，真实 LLM）
CASE_FILTER=quality ./ci/run-ci.sh                # 只跑文件名含 quality 的用例
```

断言计数与耗时均为本机实测（`graph-builder` v20261211 / app `scanfix5`，2026-12-12）。
耗时不是 HTTP 成本——见下「运行时开销」。

## 名词表

| 名词 | 含义 |
|---|---|
| **契约用例** | 断言 HTTP 响应的**形状**（键序、类型、错误码），不断言业务答案对不对。形状变了 = 前端会静默错位 |
| **键序冻结** | 用 `jq keys_unsorted` 取对象键的**实际顺序**与期望数组比对。前端按位置解析响应时，顺序变化不报错但会错位 |
| **只读守卫** | `lib/ci-readonly-guard.sh`。用例首尾对三个观测面做快照，任何预期外写入判失败 |
| **降级形状** | 模型不可用时响应的固定形态。要点是「降级必须**可见**」，而不是静默返回空结果 |
| **gb / graph-builder** | 上游图谱服务（容器名 `graph-builder`），图资产的真正持有者 |
| **223-graph** | 被测资产，`kb 4ec2a9eb-9db8-4840-bd86-c0a982b506e7`，94 节点 / 111 画布边 / 100 部署边 |

## 目录

```
ci/
├── run-ci.sh                 驱动：鉴权 → 探活 → 顺序跑用例 → 全局只读终检
├── stability.sh              稳定性验证：连跑 N 轮，证明不会随机变红
├── lib/
│   ├── ci-common.sh          断言框架 + HTTP 原语（失败不中断，累计计数）
│   ├── ci-env.sh             自包含鉴权（refresh_token → /auth/refresh）
│   ├── ci-keys.sh            ★ 冻结契约的唯一事实源（键序 / 错误码 / 资产期望值）
│   └── ci-readonly-guard.sh  只读不变量守卫（三面快照 + 白名单）
├── cases/
│   ├── c-ro-auth.sh              鉴权与横切错误契约
│   ├── c-ro-deploy.sh            部署只读面（deploy-state / deploy-preview / versions）
│   ├── c-ro-content.sh           内容浏览 / 实体详情 / 画布图
│   ├── c-ro-validate.sh          草稿校验 + 运维只读面
│   ├── c-ro-quality.sh           质量流水线（键序冻结 + 规则清单）
│   ├── c-ro-gate.sh              发布门禁只读面
│   ├── c-ro-triage.sh            文档分诊确定性判定
│   ├── c-ro-ai-degradation.sh    AI 降级形状（P0-A 契约）
│   ├── c-ro-consistency.sh       跨端点一致性不变量（不钉绝对值）
│   └── c-ro-audit-stream.sh      SSE 审计流（默认跳过）
└── fixture/                  分诊输入样本（UTF-8，长/短/离题各一）
```

## 只读保证与唯一例外

三个观测面在每个用例首尾比对：

| 观测面 | 手段 | 说明 |
|---|---|---|
| gb volume | 逐文件 `md5sum`（批量 `-exec +`）排序后再整体 md5 | 新增/删除/改名/改内容任一发生都变 |
| WeKnora DB | 7 张通用表行数（单次 exec 内逐表查） | **库内无 graph 表**，图谱状态全在 gb volume |
| Neo4j | `MATCH (n) RETURN count(n)`，HTTP 端点优先 | 部署态顶点数（223-graph 场景下全库 333） |

### 换观测手段不得削弱检测力

Neo4j 从 `cypher-shell` 改成 HTTP 端点是本套唯一的「换了测量工具」的改动，
故专门做了两类验证：

**① 新旧通道结果逐字一致**（含 DB 摘要与 volume 指纹一并回归比对）：

```
DB 摘要   旧=新=[knowledge_bases=54;…;temporary_documents=0;]  len=130（含末尾分号）
volume    旧=新=202d1adc364bd086b45b45618a2389d5
Neo4j     旧=新=333          count 旧=新=155
```

**② 故障注入：任何异常都必须「给空」而非「给 0」**。给 0 会让守卫拿 0 跟 0 比而
静默判过——把「查不到」伪装成「没变化」，正是守卫要防的事。实测：

| 注入 | 结果 | 守卫行为 |
|---|---|---|
| 库名写错（HTTP `errors` 非空） | 回落 cypher-shell → `333` | 正常判定 |
| URL 指向死端口 + 禁用回落 | **空** | `ci_skip`，不误判 |
| 密码错 + 允许回落 | 回落 cypher-shell → `333` | 正常判定 |
| 容器名不存在 | 空 | `ci_skip`，不崩 |
| DB 容器名不存在 | 空串 | 正常比对，不崩 |

回落开关 `CI_NEO_FALLBACK_SHELL=0` 可强制只走 HTTP，用于验证 HTTP 通道本身。

**③ 守卫检测力复验**（改造后重做变异，不是沿用改造前的结论）。
编号用 `G` 前缀，与下文「变异验证」表里断言侧的 `M` 编号区分开：

| # | 注入 | 结果 | 资产复原 |
|---|---|---|---|
| G1 | 篡改已发布版本 `org-graph-v1.json` | ✘ 报错点名文件 | md5 `0e5e7748…` 逐字节复原 |
| G2 | 资产目录新增 `INJECTED.txt` | ✘ 报错 | 已删 |
| G3 | 篡改 `template.json`（左侧树单一依赖） | ✘ 报错 | md5 `70893ff3…` 复原 |
| G4 | 只改白名单内 `quality/scans/latest.json` | ✓ 正确放行 | — |
| G5 | 覆盖 `_ro_neo_count` 返回假 `0` | ✘ `before=[333] after=[0]` | 证明 HTTP 通道仍有效 |

G5 是这次优化专门加的：它验的不是「守卫能发现顶点数变化」（旧版已验过），
而是「**换成 HTTP 之后这条观测面没有失效**」。

一个复测时踩到的坑值得记下：第一次跑 G1 我用了
`kb-{id}/versions/org-graph-v1.json`，而真实路径是 `kb-{id}/org-graph-v1.json`
（没有 `versions/` 中间层）。目录不存在 → 追加操作静默失败 → 什么都没改 →
守卫报「未变」看起来像**漏检**。变异验证本身也必须验证：注入前先确认目标路径真实存在、
注入后用 md5 前后比对证明「确实改动了」，否则「守卫没报错」和「变异没生效」无法区分。

**唯一例外已实证并白名单**：`quality-scan` 会写 `quality/scans/latest.json`（扫描结果缓存）。
它不动图资产、不动 Neo4j、不动 DB。白名单定义在 `ci-keys.sh` 的 `RO_ALLOWED_WRITES`，
守卫只放行**精确匹配该相对路径**的写入，其余一律失败。

逐端点写入归因（实测，`graph-builder` 容器 volume 指纹前后比对）：

```
GET  graph / content / deploy-state / versions / quality-ignores / node-detail   UNCHANGED
POST release-gate / document-triage / deploy-preview / validate                  UNCHANGED
POST quality-scan                                                                CHANGED → quality/scans/latest.json
POST audit-stream                                                                UNCHANGED
```

守卫有效性经变异验证确认（详见下节），不是装饰。

## 运行时开销：钱花在守卫上，不是花在被测接口上

优化前每个用例稳定卡在 ~12.5s 地板，与被测接口快慢无关。逐项计时定位到根因是
**只读守卫的观测原语**，三项都做了实测优化（2026-12-12）：

| 观测原语 | 优化前 | 优化后 | 做法 |
|---|---|---|---|
| Neo4j `count(n)` | 2.21s | **0.013s** | cypher-shell → HTTP transactional 端点 |
| gb volume 指纹 | 0.81s | **0.24s** | `find -exec md5sum {} \;` → `{}`**`+`** 批量 |
| DB 7 表行数 | 0.75s | **0.35s** | 7 次 `docker exec` → 1 次（循环搬进容器内） |
| **单对快照** | **3.92s** | **0.80s** | — |
| **默认套件整轮** | **90.9s** | **28.4s** | 370 断言，一条不少 |
| 含 SSE 整轮 | ~142s | **83.1s** | 400 断言 |

三个坑，都是实测踩出来的，不是推演：

1. **最大头是 cypher-shell 冷启 JVM，不是 docker exec**。光 `cypher-shell --version`
   就要 1.1s，纯 `docker exec` 只要 0.065s。所以「减少 exec 次数」这个直觉方向收益很小，
   换掉 cypher-shell 才是真解——HTTP 快 **170 倍**且返回值一致（333）。
2. **DB 合并没有想象中划算**（0.75s→0.35s），因为开销主体同样是进程启动。
   但这里**不能**用「一条 SQL 出 7 个 count」——那样任一表名写错整条 SELECT 失败返回
   空串，守卫会拿空串跟空串比而**静默判过**（历史上 `graph_versions` 表不存在就踩过）。
   改成容器内 shell 逐表查：实测传入不存在的表只坏自己那一格
   （`graph_versions_not_exist=ERR`，其余表照出行数），隔离性保住了。
3. **`find -exec ... +` 批量化的输出与 `\;` 逐文件逐字相同**（指纹 `e734ee9f033b` 一致），
   因为后面有 `sort`，批内顺序不影响结果。

`triage` 仍是套内最慢的用例，因为相关性半边要过真实 LLM（1.5-2.1s/次）；
`audit-stream` 的 +37s 同理，上游不认 `llm:false`。这两项是接口成本，不是守卫成本。

## 稳定性：连跑多轮零随机红

一套会随机变红的契约用例比没有用例更糟——团队会学会「红了就重跑」，真回归被当抖动忽略。
故做了整轮稳定性验证，**优化前后各测一次**：

```
优化前（2026-12-12）10 轮：每轮 PASS=370 FAIL=0，累计 3700 断言，0/10 轮失败，单轮 89~93s
优化后（2026-12-12） 8 轮：每轮 PASS=370 FAIL=0，累计 2960 断言，0/8  轮失败，单轮 27~31s
两次资产指纹均为 cec2faf66ff80e31c351827a8a472125（152 文件）→ 优化前后逐字相同
```

即累计 6660 次断言零随机红，且**换掉观测手段后资产指纹口径未变**（`-exec +` 批量化
不影响 `stability.sh` 排除缓存后的指纹值，两次都是 `cec2faf6…`）。
README 里提到的两处抖动源都已被设计吸收：`cacheHit` 键位置抖动由 `assert_keyseq_omit`
摘出顺序断言，triage 非确定值一律不钉。

复跑：

```bash
N=10 ./ci/stability.sh        # 默认 10 轮；提速后每轮 ~28s，10 轮约 5 分钟
N=3  ./ci/stability.sh        # 快速抽查
```

提速前每轮 ~91s，10 轮要 15 分钟——慢到会让人不想跑，而**不想跑的稳定性验证等于没做**。
这也是这次优化的真实动机：不是嫌 91s 难看，而是它贵到阻碍了重复采样。

`stability.sh` 与 `run-ci.sh` 分工不同：后者验「契约对不对」，前者验「契约断言稳不稳」
（循环调 run-ci.sh，并额外在首尾比对一次资产指纹作整轮终检）。两者都不写资产。

注意稳定性脚本里的资产指纹**必须排除 `quality/scans/`**——该目录是白名单缓存，
每轮 `quality-scan` 都会重写（scanId 与时间戳都变），不排除必然前后不同、
会把「缓存刷新」误报成「资产被改」。

## 变异验证

「一套永远绿的用例可能毫无价值」。故对断言本身做了 14 项变异测试，确认每类断言真能抓到破坏：

| # | 注入的破坏 | 结果 |
|---|---|---|
| M1 | 篡改已发布版本 `org-graph-v1.json` | 守卫报错，指名文件 |
| M2 | 资产目录新增 `INJECTED.txt` | 守卫报错 |
| M3 | 篡改 `template.json`（左侧树单一依赖） | 守卫报错 |
| M4 | 只改白名单内的 `latest.json` | **正确放行**（不误报） |
| M5 | `EXPECT_NODES` 94→99999 | content 用例报错 |
| M6 | `rulesVersion` 改成 1999-01-01.9 | quality 用例报错 |
| M7 | 期望键序删掉末尾 `semantic` 键（模拟上游增键） | 键序断言报错 |
| M8 | 全部回滚 | 370 PASS / 0 FAIL 复绿 |
| M9 | `KEYS_QS_DATA_N` 29→30（模拟字段丢失） | 键数断言报错 |
| M10 | 对调 `ignores`/`changes` 顺序 | 键序断言报错（顺序真在生效） |
| SSE-1 | `EXPECT_AUDIT_DETERMINISTIC` 3→99 | 计数断言报错 |
| SSE-2 | 帧序期望打乱 | 帧序断言报错 |
| SSE-3 | 同血统 category 改成不存在的值 | 一致性断言报错 |
| R1/R3 | triage 键序改错 / 闸门期望改错 | **重试机制未掩盖真失败**，仍报错 |

### 重试机制不得掩盖真失败

`document-triage` 的相关性半边要过 LLM（实测 1.5-2.1s/次），上游偶发瞬时错误。
一次抖动会让后续 4 条形状断言全部拿到空值，刷出一屏 `期望[..] 实得[]` 的噪音，
把真回归淹在里面。故 `lib/ci-common.sh` 提供 `api_post_json_retry`，但**只用于
LLM 通道**；确定性路径（<50 字符闸门、长度边界、空 body、畸形 sheets）一律不重试，
否则重试会把真失败盖过去。R1/R3 两项变异专门验证了这一点。

## 断言什么、不断言什么

**钉死（确定性）**：键序、字段类型、错误码、枚举值域、跨端点互证关系、降级标记。

**不钉（非确定，钉了只会造出随机红的假用例）**：

- `document-triage` 的 `relevance.confidence` / `contentTypes` / `recommendation.reasons` 文案与数值
- `document-triage` 的 `recommendation.mode`（离题文本时）
- `audit-stream` 的 `semantic` 条数与 `category` 具体集合

实测依据：同一份 fixture 跑两遍，confidence `0.95→0.98`、contentTypes `7→10`、
reasons 文本全变；`audit-stream` 的 semantic 计数 `5 / 9` 漂移；离题英文文本的 mode
出现过 `reject` 也出现过 `extract`。且 `llm:false` **不能**让分诊的相关性半边变确定。

## 已知限制

1. **依赖运行机的容器与 DB 访问**。鉴权走 `docker exec psql` 取 refresh_token，
   在纯 HTTP 环境跑不起来。逃生口：设 `CI_ACCESS_TOKEN=<有效token>` 跳过 DB。
2. **绝对值断言会随资产编辑而漂移**。`ci-keys.sh` 里的 `EXPECT_*` 全部支持 env 覆盖：
   正常编辑 223-graph 后需同步更新，或运行时传 `EXPECT_NODES=... EXPECT_CANVAS_EDGES=...`。
   `c-ro-consistency.sh` 刻意不钉任何绝对值，只做端点互证，故资产怎么改它都不误报。
3. **`audit-stream` 无法关掉语义审查**。上游忽略 `llm:false` / `semantic:false` /
   `mode:deterministic`（Go 代理是逐键透传的，已读源码确认），每轮必跑真实 LLM。
   故隔离进 `CI_INCLUDE_AUDIT_STREAM=1` 开关，不进默认套件。
4. **只覆盖只读面**。需要创建探针 KB 的写路径（build / publish / deploy / 审批流 /
   版本回滚）不在本套范围内。
5. **Neo4j 观测依赖容器 IP 的 7474 端口在宿主可达**。7474 **没有映射到宿主**
   （`docker port` 为空），走的是容器网络 IP `172.20.0.2:7474`；7687 bolt 同理不暴露。
   换了网络模式或 IP 会变，故支持 `CI_NEO_HTTP_URL` 显式指定。拿不到时自动回落
   `cypher-shell`（慢 170 倍但结果一致），回落关掉（`CI_NEO_FALLBACK_SHELL=0`）
   则返回空、该面走 `ci_skip` 而不误判。

## 本轮实测发现（用例据此撰写，均为实证非推测）

1. **`quality-scan` 不是纯只读**——写 `quality/scans/latest.json` 缓存。
2. **`node-detail` 的参数名是 `node_id`（下划线），不是 `nodeId`**。传驼峰恒 400
   （代理读 `c.Query("node_id")` 得空串）。id 校验拒 `/` `\` `%` `..`，但接受中文标签。
3. **门禁与质检的 `modelSource` 不同**：`release-gate` 是 `none`，`quality-scan` 是
   `derived`。门禁完全不碰模型，连「派生」都算不上。
4. **门禁与质检是两次独立扫描**，`scanId` 不同（`qs-…-rg8fnf` vs `qs-…-dscwki`），
   只有 `score.overall` 一致。不可用 `scanId` 关联两处结果。
5. **`versions[].status` 值域是 `published` / `draft`，没有 `active`**。
   `deploy-preview.activeVersion` 指向 `published` 那个。
6. **`connectivity` 是派生维度**，没有任何对应规则，由 `score.metrics`
   （components / orphanRatio / edgeNodeRatio）算出——这正是无模型时它仍能打分的原因。
7. **四维权重和恰为 100**（structure 35 + recall 20 + semantic 20 + connectivity 25）。
8. **`.data.ignores` 是对象不是数组**（名字是复数，易误判），含 6 键。
9. **两个部署目标形状不对称**：`remote` 7 键（带 manifest/content），`hg-remote` 3 键。
   `hg-remote` 当前读不到基线，`diff=null` + `hint` 解释「只能走全量」。
10. **`document-triage` 的 `sheets` 契约是 `{name:string, rows:number, headers:string[]}`**。
    `rows` 传二维数组或改名 `rowCount`/`headerRow` 都会被上游忽略。传 `sheets` 后
    `structure` 由 `null` 变数组，并额外算出 `match:{score,matchedCount,headerCount,matched}`。
11. **错误壳有两种形状，不可混用**：业务层 `{error:{code,details,message},success:false}`
    （code 1000/1001/1002/1003）；鉴权中间件 `{error:"字符串"}`。
12. **`GET quality-scan` 返回 403/1002 而非 405**——代理的只读白名单刻意不放行。
13. **`audit-stream` 的 SSE 帧前缀是 `data: `（带空格）**，与 app 自身 SSE 的
    `data:{`（无空格）口径不同，不能套用同一条断言。必需帧序 `progress→findings→
    merged→done`，另有**条件 warning 帧**（见下条）。`category` 含
    `near_duplicate_description` / `insufficient_utterances` /
    `utterance_dimension_gap`，与上游参考实现逐字一致。
14. **`audit-stream` 有 warning 帧，是「降级可见」的正面案例**：实测出现
    `{"type":"warning","message":"AI 语义输出解析失败，本次结果不含语义发现"}`，
    此时 `done.summary.semantic` 归 0 而 `deterministic` 照常给 3 条。上游不静默吞掉
    模型故障，而是显式发帧 + 归零计数，两者自洽。故用例把它断言成：warning 只允许
    出现在 merged 之后，且出现时 `semantic` 必须为 0（防「说没有语义发现却报非零」的假成功）。
    帧序因此不能钉死成固定四帧。
15. **`quality-scan` 的 `cacheHit` 键位置会偶发抖动**（约 1/50 采样）：常态在位置 18
    （`…changes, cacheHit, totalFindings…`），偶发跳到位置 27（`…ignoreStore, cacheHit,
    semantic`）。键**集合**恒定 29 个。成因是 gb 侧 `quality/scans/latest.json` 自身是
    另一套持久化键序（`…changes, cacheHit, documentDigest, savedAt`），缓存回显与新建
    响应走不同插入顺序。连续 25 次采样、破坏缓存文件后重测均为形态 A，说明抖动不由
    `cacheHit` 真假驱动。前端按名读该布尔值、不按位置，故无功能影响。对策：把它从
    顺序断言里单独摘出（`assert_keyseq_omit` + `assert_key_present`），既不随机红，
    也不放过任何真实契约变更（M7/M9/M10 三项变异已验证）。
16. **同秒 refresh 会产出逐字节相同的 token**（JWT `iat` 只有秒级精度）。轮换吊销后
    DB 里同 token 出现两行（一行 revoked、一行有效），服务端按字符串查库命中被吊销那行
    → `refresh token is revoked`，表现为「明明还有未吊销 token 却换不出 access_token」。
    `ci-env.sh` 用 `NOT EXISTS` 排掉有已吊销双胞胎的 token，并取多条候选逐个重试；
    另留 `CI_ACCESS_TOKEN` 应急逃生口。
17. **`document-triage` 的相关性半边偶发瞬时错误**（实测一次抖动导致 4 条形状断言连带
    报空）。用 `api_post_json_retry` 重试，且**只**用于 LLM 通道；确定性路径不重试，
    否则重试会掩盖真失败（变异 R1/R3 已验证）。
