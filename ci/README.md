# ci/ — graph-builder 域只读契约用例集

对 WeKnora 的 graph-builder 代理层（`internal/handler/graph_builder_orchestrator.go`）
跑端到端契约断言。**只读**：不写图谱资产、不写数据库。默认套件仍有两处过真实模型
（triage 相关性半边、quality-scan 的 `llm:true` 对照），但**只断言形状不断言答案**，
模型抖动不会造成假红；单轮 37s 的 SSE 审计流被开关隔离在默认套件之外。

```bash
./ci/run-ci.sh                                    # 默认套件：370 断言，实测 ~91s
CI_INCLUDE_AUDIT_STREAM=1 ./ci/run-ci.sh          # 追加 SSE 审计流：+30 断言，+~50s（单轮流式审查实测 37s，真实 LLM）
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
| gb volume | 逐文件 `md5sum` 排序后再整体 md5 | 新增/删除/改名/改内容任一发生都变 |
| WeKnora DB | 7 张通用表行数 | **库内无 graph 表**，图谱状态全在 gb volume |
| Neo4j | `MATCH (n) RETURN count(n)` | 部署态顶点数（223-graph 场景下全库 333） |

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

单跑每个用例都稳定落在 **~12.5s**，与被测接口快慢无关。逐环节单独计时：

| 环节 | 单次耗时 | 每用例次数 | `docker exec` |
|---|---|---|---|
| gb volume 全仓 `find -exec md5sum`（155 文件） | 4.0s | 2（首尾各一次） | 2 |
| Neo4j `MATCH (n) RETURN count(n)`（cypher-shell 冷启） | 2.3s | 2 | 2 |
| WeKnora DB 7 表 `count(*)`（逐表一次 `psql`） | 0.84s | 2 | 14 |
| 用例自身的 HTTP 断言 | < 1s | — | 0 |
| `run-ci.sh` 启动 + 鉴权 + 探活（实测空跑基线） | 0.2s | 每轮 1 次 | — |

上表各项相加是 ~14.3s，略高于实测的 12.5s 地板——因为单独计时时 Neo4j/psql
连接是冷的，跑在真实用例里被前后调用摊薄了。数量级结论成立：**每用例约 19 次
`docker exec` 就是地板的全部来源，HTTP 往返可以忽略不计。**

这是刻意的取舍：守卫是「零写入」这条铁律的唯一自动化证据，宁可慢也不省。
想压时间有三个不损检测力的方向（**均未实施**，避免为了跑得快而削弱守卫）：
volume 指纹先用 `find -printf '%T@ %s %p'` 粗筛、只对可疑文件算 md5；
7 张表的 `count(*)` 合并成一次 `docker exec` 内的单条 SQL（直接省掉 12 次 exec）；
Neo4j 走 HTTP 端点替代 cypher-shell 冷启。

`triage`（23.4s）比地板慢是真实接口成本：相关性半边要过 LLM（1.5-2.1s/次，含重试预算）。
`audit-stream` 的 +37s 同理——上游不认 `llm:false`，每轮必跑真实语义审查。

## 稳定性：连跑 10 轮零随机红

一套会随机变红的契约用例比没有用例更糟——团队会学会「红了就重跑」，真回归被当抖动忽略。
故做了整轮稳定性验证（2026-12-12，连续 10 轮默认套件）：

```
run#1..#10  每轮 PASS=370 FAIL=0 SKIP=1  退出码=0
单轮耗时 89~93s（均值 ~91s，波动 <5%）
累计 3700 断言，出现失败/非零退出的轮次：0 / 10
资产指纹（排除 quality/scans/ 缓存）首尾均为 cec2faf66ff80e31c351827a8a472125（152 文件）
```

即 10 轮跑完**真实图资产逐字节未变**，且无任何一轮变红。
README 里提到的两处抖动源都已被设计吸收：`cacheHit` 键位置抖动由 `assert_keyseq_omit`
摘出顺序断言，triage 非确定值一律不钉。

复跑：

```bash
N=10 ./ci/stability.sh        # 默认 10 轮，约 15 分钟；N=3 可快速抽查
```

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
