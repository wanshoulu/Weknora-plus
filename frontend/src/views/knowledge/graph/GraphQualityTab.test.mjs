// GraphQualityTab 的 SSE 契约（静态源码门禁）
//
// 背景：#228 之前「AI 深度审核」用原生 fetch 且裸 headers，漏了 axios 拦截器
// 注入的 Authorization / X-Tenant-ID，线上必 401；漏 header 不会让 vue-tsc、
// styleGuard 或后端契约用例变红，只在「真实鉴权 + 真实 DOM」层暴露。
// 这里把修复钉成源码形状契约，防止后续重构再绕开统一鉴权口径。
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const src = readFileSync(join(here, 'GraphQualityTab.vue'), 'utf8')
const script = src.split('<script setup lang="ts">')[1]?.split('</script>')[0] ?? ''
// 定位 handler 落在父组件 KnowledgeBase.vue（emit → 切 tab → GraphExplorer）
const parentSrc = readFileSync(join(here, '..', 'KnowledgeBase.vue'), 'utf8')

test('SSE 请求复用统一鉴权口径（Authorization + X-Tenant-ID + 401 刷新）', () => {
  const sse = script.slice(script.indexOf('const sseHeaders'), script.indexOf('const startDeepAudit'))
  assert.match(sse, /localStorage\.getItem\('weknora_token'\)/, '必须读取与 request.ts 相同的 token key')
  assert.match(sse, /h\.Authorization\s*=\s*`Bearer \$\{token\}`/, '必须注入 Bearer token')
  assert.match(sse, /localStorage\.getItem\('weknora_selected_tenant_id'\)/, '必须读取激活空间')
  assert.match(sse, /h\['X-Tenant-ID'\]/, '必须注入 X-Tenant-ID')
  assert.match(sse, /refreshAccessTokenShared/, '401 必须走统一刷新通道重试一次')
  assert.match(sse, /fetch\(url,\s*\{[^}]*headers:\s*sseHeaders\(\)/s, 'fetch 必须用 sseHeaders()')
})

test('SSE 帧按 type 分派，merged 帧替换而非累加', () => {
  const consume = script.slice(script.indexOf('const consumeAuditStream'), script.indexOf('const startDeepAudit'))
  assert.match(consume, /switch \(evt\.type\)/, '必须按帧类型分派')
  for (const type of ['progress', 'findings', 'merged', 'warning', 'done', 'error']) {
    assert.match(consume, new RegExp(`case '${type}'`), `必须处理 ${type} 帧`)
  }
  const merged = consume.slice(consume.indexOf("case 'merged'"), consume.indexOf("case 'warning'"))
  assert.match(merged, /deepAuditIssues\.value\s*=\s*\[/, 'merged 是累计视图，应整体替换')
  assert.doesNotMatch(merged, /\.\.\.deepAuditIssues\.value/, 'merged 帧不得再累加已有结果（会翻倍）')
})

test('卸载时收尾 SSE 流与增强轮询', () => {
  assert.match(script, /onUnmounted\(\(\) => \{[\s\S]*?deepAuditAbort\?\.abort\(\)/, 'SSE 必须可中断')
  assert.match(script, /onUnmounted\(\(\) => \{[\s\S]*?stopEnhancePolling\(\)/, '轮询必须清理')
  assert.match(script, /if \(\+\+ticks > 100\)/, '轮询必须有上限')
})

// ── 进入质检页必须自动回显上次评分（消除空白首屏）──
//
// 整改前 onMounted 只调 loadDomains（拉域列表），report 仅在用户点「运行评分」
// 后才被赋值 ⇒ 每次进 tab=quality 都是空白。后端 latest.json 已落盘完整报告，
// 且 scan 走 digest 缓存 + LLM 磁盘缓存（不会真调模型），故进页面静默重扫一次
// 等价于回显上次结果。历史持久化尚未上线（graph_quality_scans 编译失败未入库），
// 故当前以 latest.json 为准，首屏必须有内容。
test('进入质检页自动回显上次评分（消除空白首屏）', () => {
  assert.match(script, /const loadLatestScan\s*=\s*async/, '必须有静默加载函数')
  assert.match(script, /onMounted\(\(\) => \{[\s\S]*?loadLatestScan\(\)[\s\S]*?\}\)|onMounted\([\s\S]{0,80}loadLatestScan/,
    'onMounted 必须触发自动回显')
  // 静默语义：不弹成功提示；已有报告不重复拉取
  const fn = script.slice(script.indexOf('const loadLatestScan'), script.indexOf('const runScan'))
  assert.doesNotMatch(fn, /MessagePlugin\.success/, '自动回显不得弹「评分完成」提示')
  assert.match(fn, /report\.value/, '必须回填 report')
  assert.match(fn, /quality-scan/, '必须走既有 quality-scan 路由（不新增后端）')
})

// ── 内容审核打分 + 历史回显（用户拍板：100 分起按严重度扣分，下限 0）──
//
// 整改前 audit 视图的 deepAuditStarted/issues/lastAuditAt 全是纯内存 ref，刷新即归零，
// 回到「尚未运行审核」空态；且 audit 视图根本没有分数概念（只有问题清单）。
// 磁盘仅 2G 无法重建 app(2.02G)+gb(436MB) 大镜像做服务端落盘，故历史走 localStorage
// 按 kbId 隔离持久化，打分纯前端算，零后端改动。
test('内容审核打分：100 分起按严重度扣分，下限 0，口径可见', () => {
  assert.match(script, /const auditScore\s*=\s*computed/, '必须有打分 computed')
  const fn = script.slice(script.indexOf('const AUDIT_SCORE_BASE'), script.indexOf('const auditScoreGrade'))
  assert.match(fn, /const AUDIT_SCORE_BASE\s*=\s*100/, '必须从 100 分起算')
  assert.match(fn, /error\s*:\s*\d+/, 'error 必须有独立扣分权重')
  assert.match(fn, /warning\s*:\s*\d+/, 'warning 必须有独立扣分权重')
  assert.match(fn, /info\s*:\s*\d+/, 'info 必须有独立扣分权重')
  assert.match(fn, /Math\.max\(0,/, '下限必须截断到 0（不得出现负分）')
  assert.match(fn, /deepAuditIssues\.value/, '必须基于本轮审核发现计分')
  assert.match(template, /auditScore/, 'audit 视图必须渲染分数')
  assert.match(template, /auditScoreFormula/, '必须向用户展示扣分口径（机制名>形容词）')
})

test('内容审核容器无条件显示：未审核也要有引导态（防止整块消失被误认没做）', () => {
  const auditTpl = template.slice(template.indexOf('内容审核打分 + 历史'), template.indexOf('长任务进度'))
  // 容器本身不带 v-if；内部才按 deepAuditStarted / auditHistory.length 切分支
  assert.match(auditTpl, /class="graph-quality__audit-score">/, '打分卡容器必须无条件渲染')
  assert.doesNotMatch(auditTpl, /class="graph-quality__audit-score"[^>]*v-if/, '打分卡容器不得整体 v-if 隐藏')
  assert.match(auditTpl, /graph-quality__audit-score-idle/, '必须有未审核引导态')
  assert.match(auditTpl, /auditScoreIdle/, '引导态文案必须可见')
  assert.match(auditTpl, /class="graph-quality__audit-history">/, '历史列表容器必须无条件渲染')
  assert.match(auditTpl, /auditHistoryEmpty/, '无历史时必须有空态引导文案')
})

test('审核历史按 kbId 持久化到 localStorage 并可回显', () => {
  assert.match(script, /AUDIT_HISTORY_KEY/, '必须有固定的存储键')
  assert.match(script, /localStorage\.setItem\(\s*AUDIT_HISTORY_KEY/, '审核完成必须写历史')
  assert.match(script, /localStorage\.getItem\(\s*AUDIT_HISTORY_KEY/, '进页面必须读历史')
  assert.match(script, /\[kbId\.value\]|\[kbId\]/, '历史必须按 kbId 隔离（不得跨库串味）')
  // 写历史必须在审核 finally 之后（结果已定型），读历史必须在 onMounted
  const hist = script.slice(script.indexOf('const saveAuditHistory'))
  assert.match(hist, /scanId|Date\.now\(\)/, '每条历史必须有可区分的时间戳/ID')
  assert.match(script, /onMounted\(\(\) => \{[\s\S]*?restoreAuditHistory\(\)/, 'onMounted 必须触发历史回显')
  assert.match(script, /const restoreAuditHistory/, '必须有回显函数')
  assert.match(template, /auditHistory/, 'audit 视图必须渲染历史列表')
  assert.match(template, /restoreAuditHistory\(h\)/, '点击历史项必须能回显该次结果')
})

test('结果按来源分层且错误帧不会误报通过', () => {
  assert.match(script, /mapAuditFinding\(f, 'deterministic'\)/, '确定性发现须标记来源')
  assert.match(script, /mapAuditFinding\(f, 'semantic'\)/, '语义发现须标记来源')
  assert.match(script, /auditSourceFilter/, '须提供来源过滤')
  const tail = script.slice(script.indexOf('const frameFailed'), script.indexOf('const doApplyDecisions'))
  assert.match(tail, /if \(!frameFailed && deepAuditIssues\.value\.length === 0 && deepAuditWarnings\.value\.length === 0\)/,
    'error / warning 帧存在时不得弹「审核通过」')
})

// ── quality-scan 的 semantic 块（LLM 语义质检执行状态）渲染契约 ──
//
// 背景：后端 R01-R04 语义规则随每次扫描自动执行（llm 默认 true），响应里
// semantic 块带 llmAvailable / promptVersion / 每条规则的 status/count。
// 整改前该块从未被渲染——用户看不到「有没有用大模型、跑了什么」，
// 也无法区分「语义查过且干净」与「语义根本没跑」。钉成源码契约防止再丢。
// 模板段 = SFC 里 <script setup> 之前的全部内容。不能用 split('</template>')[0]：
// 模板内有嵌套的 <template #icon> 插槽，第一个闭合标签会把模板截断到十几行。
const template = src.split('<script setup lang="ts">')[0] ?? ''

test('LLM 语义质检执行状态块必须渲染（semantic 可见化）', () => {
  assert.match(script, /report\.value\?\.semantic/, 'semanticBlock 必须取自响应 semantic 块')
  assert.match(template, /semanticBlock\.llmAvailable/, '必须展示模型可用性')
  assert.match(template, /semanticBlock\.promptVersion/, '必须展示提示词版本')
  assert.match(template, /semanticStatusLabel\(r\.status\)/, '必须逐条渲染规则执行状态')
  assert.match(script, /semanticStatusLabel/, '状态标签必须走 i18n（未知状态逐字回显）')
  // 规则标题从 report.rules[] 按 ruleId 逐字取（后端串），不自建中文表
  assert.match(script, /rules\?\.find\(x => x\.id === r\.ruleId\)/, '规则标题必须来自后端 rules[]，不得自建文案表')
  // 五种上游状态都要有 i18n 键（ran/cached/empty/failed/skipped）
  for (const st of ['ran', 'cached', 'empty', 'failed', 'skipped']) {
    assert.match(script, new RegExp(`'${st}'`), `状态 ${st} 必须被识别`)
  }
  assert.match(script, /: key;[^\n]*逐字回显/, '未知状态必须逐字回显而非静默吞掉')
})

test('derived 源表（假满分根因）必须向用户披露', () => {
  assert.match(script, /modelSourceLabel/, '必须计算源表来源标签')
  assert.match(template, /modelSourceLabel/, '评分卡必须显示源表来源徽标')
  assert.match(template, /report\.modelDerived/, 'derived 必须触发根因提示')
  assert.match(template, /dimsSkippedDerivedNote/, '必须渲染 derived 假满分根因说明')
  assert.match(script, /modelSource\$\{src\.charAt/, '来源标签必须走 i18n 动态键映射')
})

test('semantic 命中数与失败状态必须可见（不得把失败渲染成干净）', () => {
  assert.match(template, /semanticHitTotal/, '必须汇总展示语义命中数')
  assert.match(script, /if \(status === 'failed'\) return 'danger'/, 'failed 必须标红')
  assert.match(script, /if \(status === 'skipped'\) return 'warning'/, 'skipped(模型不可用) 必须标警告而非成功')
  assert.match(template, /r\.error/, '规则级 error 码必须渲染')
  assert.match(template, /semanticNoRules/, 'semantic 块为空时必须有显式占位而非静默')
})

// ── origin=semantic 的 scan finding 必须归入「AI 审查」而非「规则」过滤器 ──
//
// 后端 QualityFinding.origin='semantic' 标记 LLM 语义追加项（不参与计分）。
// 合并问题表若把它们硬标 deterministic，「规则」过滤器会错误收纳语义命中，
// 用户按来源排查时被误导。钉住归类逻辑。
test('scan finding 按后端 origin 归类（语义项归 AI 侧）', () => {
  assert.match(script, /f\.origin === 'semantic'/, '必须以 origin 判定语义 finding')
  assert.match(script, /source: isSemantic \? 'semantic' : 'deterministic'/, '归类必须随 origin 切换')
})

// ── 后端 AuditPrompt.java 的全部 category 必须被前端映射 ──
//
// 后端 LLM 深度审核共 15 类 category（见 focusShape() 枚举）。整改前前端只映射
// 4 类，其余全 fallback 到「其他」，用户无法区分不同性质的问题——这是「质检审核
// 未完整实现」的实质缺口。钉住枚举，防止后续重构漏映射。
test('后端全部 category 必须被映射（不得整批 fallback 到「其他」）', () => {
  // 后端 AuditPrompt.java focusShape() 的 category 枚举全集
  const backendCategories = [
    'duplicate_nodes', 'missing_relation', 'type_mismatch', 'suspicious_edge',
    'boundary_conflict', 'insufficient_utterances', 'utterance_dimension_gap',
    'utterance_pattern_monotone', 'description_low_quality', 'description_utterance_mismatch',
    'near_duplicate_description', 'coverage_gap', 'delivery_incomplete',
    'semantic_overlap',
  ]
  const catFn = script.slice(script.indexOf('const categoryLabel'), script.indexOf('const allIssues'))
  for (const c of backendCategories) {
    assert.match(catFn, new RegExp(`${c}:`), `后端 category「${c}」必须在 categoryLabel 中映射`)
  }
  assert.match(catFn, /graphQuality\.catOther/, '未列举项仍须有「其他」兜底')
})

// ── #246 导入源表：素材持久化链路的源码契约 ──
//
// derived 源表不计分是「100/A 假满分」的根因（详见上方 derived 契约）。解锁路径是
// 把人工校订的源表模型持久化为草稿 .source.json（save-draft 带 sourceModel →
// 上游 /save）。链路三环缺一不可，钉住：①对话框入口 ②rows 校验 ③saveGraphDraft
// 调用点带 sourceModel。砍掉任何一环，用户就只能回到「评分永远是 skipped」。
test('导入源表链路：入口 + rows 校验 + saveGraphDraft(sourceModel)', () => {
  assert.match(script, /importSourceVisible/, '必须有导入源表对话框')
  assert.match(script, /Array\.isArray\(m\.rows\) && \(m\.rows as unknown\[\]\)\.length > 0/, '粘贴内容必须校验 rows 数组非空')
  assert.match(script, /saveGraphDraft\(/, '必须经 saveGraphDraft 持久化')
  assert.match(script, /sourceModel: importSourceModel\.value/, '调用必须携带 sourceModel 字段')
  assert.match(script, /fetchGraphDocument\(/, '保存时必须回拉当前草稿图（素材挂图上，不覆盖图）')
})

// ── 定位：节点 + 边 + 失败提示（用户实测「定位不到具体节点或边」）──
test('明细定位同时支持节点与边，且经健壮版 locateInCanvas 给出失败提示', () => {
  assert.match(script, /\(e: 'locateEdge', edgeId: string\): void/, '必须暴露 locateEdge 事件')
  assert.match(script, /edgeIds: Array\.isArray\(f\.edge_ids\)/, 'mapAuditFinding 必须解析后端下发的 edge_ids')
  assert.match(script, /edgeId: f\.target\?\.edgeId/, '规则评分 finding 的 target.edgeId 不能丢')
  assert.match(script, /edgeId: d\.edgeIds\?\.\[0\]/, 'AI finding 的边要进入明细行')
  assert.match(src, /v-if="row\.edgeId"[\s\S]{0,200}locateEdge/, '明细表格必须给边渲染定位按钮')
  assert.match(parentSrc, /locateInCanvas\(nodeId\)/, '父组件 onQualityLocate 必须走健壮版（草稿无此节点时提示）')
})

// ── 一键修复：提议 → 逐条决策 → 应用（写操作二次确认）──
test('一键修复链路：生成提议/轮询/逐条决策/应用落地，且 apply 需二次确认', () => {
  assert.match(script, /startEnhanceProposals\(/, '必须有生成提议入口')
  assert.match(script, /getEnhanceTask\(/, '必须轮询异步任务')
  assert.match(script, /decideReview\(/, '必须提交逐条决策')
  assert.match(script, /applyReview\(kbId/, '必须调用应用落地')
  assert.match(script, /DialogPlugin\.confirm\(\{[\s\S]{0,400}repairApplyConfirm/, '应用前必须二次确认（写操作）')
  assert.match(script, /emit\('graph-mutated'\)/, '落地后必须通知父组件刷新画布与版本')
  assert.match(script, /commitDecisions\(\)[\s\S]{0,80}applyReview\(/, '应用前必须先落盘决策')
  assert.match(src, /setDecision\(item\.proposalId, 'accept'\)[\s\S]{0,600}setDecision\(item\.proposalId, 'skip'\)/, '必须有逐条 accept/reject/skip 交互')
})

// ── 定位竞态：跨 tab 定位时 GraphExplorer 刚重新挂载，graphDoc/画布未就绪，
//    12-17 00:45 实测节点明明在草稿里却误报「只在已发布版本」。挂起-重试钉死。──
const explorerSrc = readFileSync(join(here, 'GraphExplorer.vue'), 'utf8')

test('跨 tab 定位必须等 graphDoc+画布就绪，加载完成才允许判「不在草稿」', () => {
  assert.match(explorerSrc, /const pendingLocate = ref<\{ kind: 'node' \| 'edge'; id: string \} \| null>\(null\)/,
    '必须有挂起定位目标的状态')
  assert.match(explorerSrc, /if \(!graphDoc\.value \|\| !frameReady\.value\) \{[\s\S]{0,120}pendingLocate\.value = \{ kind: 'node', id: nodeId \}/,
    '节点定位在文档/画布未就绪时必须挂起而不是误报')
  assert.match(explorerSrc, /if \(!graphDoc\.value \|\| !frameReady\.value\) \{[\s\S]{0,120}pendingLocate\.value = \{ kind: 'edge', id: edgeId \}/,
    '边定位同样挂起')
  assert.match(explorerSrc, /watch\(frameReady, ready => \{[\s\S]{0,400}locateInCanvas\(p\.id\)[\s\S]{0,80}locateEdgeInCanvas\(p\.id\)/,
    '画布就绪信号必须触发挂起定位重试')
  assert.match(explorerSrc, /sendGraph\(doc\);[\s\S]{0,600}if \(pendingLocate\.value && frameReady\.value\)/,
    'loadGraph 成功路径必须补执行挂起定位（画布先 ready 的时序）')
  // 判「不在草稿」必须在就绪检查之后（防止有人把提示挪回前面）
  assert.match(explorerSrc, /const inDraft = graphDoc\.value\.nodes\.some/, '就绪后必须非空断言查草稿')
})
