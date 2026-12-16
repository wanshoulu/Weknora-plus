/**
 * 质检与增强面板：质检 → 增强提议 → 审核决策（三个页签按顺序展示）
 *
 * 接入后端：
 *   POST /quality/scan         质量扫描（源表 / 图谱）
 *   POST /enhance/proposals    finding → 增强提议（E01 召回对齐 / E02 负例 / E03 同义关系 / E04 易混淆关系 /
 *                              E05 别名去重 / E06 别名优化 / E07 重投影）+ 自动创建审核会话（异步任务带进度）
 *   POST /reviews/decide       记录 accept / reject / edit / skip
 *   POST /reviews/apply        应用并保存草稿（返回新文档与复检结果）
 *
 * 只读（版本审核）时禁用全部写操作。
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import {
  Alert, Button, Card, Empty, Input, Modal, Progress, Segmented, Select, Space, Table, Tabs, Tag, Typography,
} from 'antd';
import type { TableColumnsType } from 'antd';
import { CheckOutlined, CloseOutlined, EditOutlined, AimOutlined, PlayCircleOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons';
import { message } from '@/utils/antdStatic';
import type {
  EnhanceProposal, EnhanceProposalProgress, EnhanceProposalResponse, GraphDocument, QualityFinding, QualityIgnoreAudit, QualityIgnoreEntry,
  QualityAdvice, QualityIgnoreStore, QualityRuleMeta, QualityScanReport, QualityScore, ReviewApplyResponse, ReviewDecision, ReviewSessionDetail, ReviewSessionItem, ReviewSessionStats,
} from '@/api/orgGraph';
import {
  applyReview, decideReview, fetchEnhanceProposalTask, fetchQualityIgnores, fetchReviewSession,
  listReviewSessions, scanQuality, startEnhanceProposals, updateQualityIgnore,
} from '@/api/orgGraph';

const { Text, Paragraph } = Typography;

type LayerFilter = 'all' | 'source' | 'graph';
type ScanFilters = { layer?: string | string[]; severity?: string | string[]; ruleId?: string | string[]; keyword?: string };
type DecisionState = Record<string, { action: 'accept' | 'reject' | 'skip' | 'edit'; value?: unknown }>;

const PAGE_SIZE_DEFAULT = 50;
const PAGE_SIZE_OPTIONS = ['20', '50', '100', '200'];
const SEVERITY_OPTIONS = [
  { value: 'error', label: '错误' },
  { value: 'warning', label: '警告' },
  { value: 'info', label: '提示' },
];

/** 去掉空筛选项，避免把 undefined/空数组下发给服务端 */
function normalizeFilters(raw: ScanFilters): ScanFilters | undefined {
  const filters: ScanFilters = {};
  if (raw.layer && raw.layer !== 'all') filters.layer = raw.layer;
  if (Array.isArray(raw.severity) && raw.severity.length) filters.severity = raw.severity;
  else if (typeof raw.severity === 'string' && raw.severity) filters.severity = raw.severity;
  if (raw.ruleId) filters.ruleId = raw.ruleId;
  if (raw.keyword && String(raw.keyword).trim()) filters.keyword = String(raw.keyword).trim();
  return Object.keys(filters).length ? filters : undefined;
}

const ARRAY_FIELDS = new Set([
  'aliases', 'negatives', 'keywords', 'termSets', 'capabilityRefs',
  'sameIds', 'samePaths', 'confusedIds', 'confusedPaths',
  'negativeExamples', 'capabilities',
]);

const SEVERITY_COLOR: Record<string, string> = { error: 'red', warning: 'orange', info: 'blue' };
const LAYER_LABEL: Record<string, string> = { source: '源表', graph: '图谱' };
const ACTION_LABEL: Record<string, string> = { add: '新增', remove: '删除', replace: '替换', reproject: '重投影', manual: '人工' };
const ACTION_COLOR: Record<string, string> = { add: 'green', remove: 'volcano', replace: 'blue', reproject: 'purple', manual: 'gold' };
const SOURCE_LABEL: Record<string, string> = { rule: '确定性规则', derived: '推导', llm: 'LLM', manual: '人工' };

const GRADE_COLOR: Record<string, string> = { A: '#52c41a', B: '#1677ff', C: '#faad14', D: '#fa8c16', F: '#f5222d' };
const GRADE_LABEL: Record<string, string> = { A: '优秀', B: '良好', C: '合格', D: '待改进', F: '不合格' };
const ADVICE_KIND_LABEL: Record<string, string> = { blocker: '阻断项', autofix: '可自动修复', manual: '需人工', dimension: '维度短板' };
const ADVICE_KIND_COLOR: Record<string, string> = { blocker: 'red', autofix: 'green', manual: 'orange', dimension: 'blue' };
const MODEL_SOURCE_LABEL: Record<string, string> = {
  request: '发布快照', draft: '草稿源表', staged: '暂存源表', version: '版本快照', derived: '图反推', none: '无',
};

/** 编辑弹框的分区样式：规则 / 目标 / 当前数据 / 问题 / 建议 */
const MODAL_SECTION: CSSProperties = { marginBottom: 10 };
const MODAL_LABEL: CSSProperties = { fontSize: 12, fontWeight: 600, display: 'block', marginBottom: 4 };
const MODAL_VALUE: CSSProperties = {
  margin: 0, padding: '6px 8px', background: '#fafafa', border: '1px solid #f0f0f0', borderRadius: 4,
  fontSize: 12, lineHeight: 1.6, whiteSpace: 'pre-wrap', wordBreak: 'break-word', maxHeight: 160, overflow: 'auto',
};

/** 质量评分卡：分数 / 等级 / 四维 / 改进建议，全部来自后端 score */
function QualityScoreCard({ score, onAdvice }: { score: QualityScore; onAdvice?: (item: QualityAdvice) => void }) {
  const grade = score.grade || 'F';
  const gradeColor = GRADE_COLOR[grade] || '#f5222d';
  return (
    <div style={{ marginBottom: 10, padding: '10px 12px', background: '#fafafa', borderRadius: 8, border: '1px solid #f0f0f0' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
        <div style={{
          width: 52, height: 52, borderRadius: '50%', display: 'flex', alignItems: 'center', justifyContent: 'center',
          fontWeight: 700, fontSize: 20, color: gradeColor, border: `2px solid ${gradeColor}`,
          background: `${gradeColor}14`,
        }}>
          {score.overall === null ? '—' : score.overall}
        </div>
        <div style={{ minWidth: 0 }}>
          <div style={{ fontSize: 14, fontWeight: 600 }}>
            质量评分 <span style={{ color: gradeColor }}>{grade} {GRADE_LABEL[grade]}</span>
            {score.blocking ? <Tag color="red" style={{ marginLeft: 8 }}>存在阻断项</Tag> : null}
            {score.skipped.includes('source') ? <Tag style={{ marginLeft: 8 }}>源表未评估</Tag> : null}
          </div>
          <div style={{ fontSize: 11, color: '#86909c', marginTop: 2 }}>
            评分口径 {score.rulesVersion} · 结构 / 召回 / 语义 / 连通
          </div>
        </div>
      </div>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(4, minmax(0, 1fr))', gap: 10, marginTop: 10 }}>
        {score.dimensions.map((dim) => {
          const dimScore = dim.skipped || dim.score === null ? 0 : dim.score;
          const dimColor = dimScore >= 75 ? '#52c41a' : dimScore >= 50 ? '#faad14' : '#f5222d';
          return (
            <div key={dim.key}>
              <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 11, color: '#1d2129' }}>
                <span>{dim.name} <span style={{ color: '#86909c' }}>({dim.weight}%)</span></span>
                <span style={{ color: dimColor, fontWeight: 600 }}>{dim.skipped ? '未评估' : dim.score}</span>
              </div>
              <Progress percent={dimScore} showInfo={false} size="small" strokeColor={dimColor} />
              {dim.issues > 0 ? <div style={{ fontSize: 10, color: '#86909c' }}>{dim.issues} 个问题</div> : null}
            </div>
          );
        })}
      </div>
      {score.advice.length > 0 ? (
        <div style={{ marginTop: 8 }}>
          <Text strong style={{ fontSize: 12 }}>改进建议</Text>
          {score.advice.map((item, index) => (
            <div
              key={`${item.kind}-${index}`}
              title={item.action === 'enhance' ? '点击按该规则生成增强提议' : item.action === 'locate' ? '点击在画布定位' : ''}
              onClick={() => onAdvice?.(item)}
              style={{
                display: 'flex', alignItems: 'center', gap: 6, marginTop: 3,
                cursor: onAdvice ? 'pointer' : 'default',
              }}
            >
              <Tag color={ADVICE_KIND_COLOR[item.kind]} style={{ margin: 0 }}>{ADVICE_KIND_LABEL[item.kind]}</Tag>
              <Text style={{ fontSize: 12 }}>{item.label}</Text>
            </div>
          ))}
        </div>
      ) : null}
    </div>
  );
}

function formatValue(value: unknown): string {
  if (value === undefined || value === null || value === '') return '—';
  if (Array.isArray(value)) return value.length ? value.map((item) => formatValue(item)).join('；') : '（空）';
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}

type TargetLike = EnhanceProposal['target'] | QualityFinding['target'];

/**
 * 目标展示文案：类型 + 功能号 + 功能名称 + 场景/行号。
 * 增强提议的 target 不带 nodeTitle，由调用方传入 resolveName 从当前文档补全功能名称；
 * involved 为跨功能问题（R03/R04）涉及的全部功能，行级目标会补「涉及 #id 名称」，
 * 关系型目标（same_as / confusable_with）两侧都带功能 ID。
 */
function targetLabel(
  target: TargetLike,
  resolveName?: (target: TargetLike) => string | undefined,
  involved?: Array<{ funcId: string; name: string }>,
): string {
  if (target.kind === 'edge') {
    const side = (funcId?: string, title?: string, fallback?: string) => {
      const name = title || fallback || '?';
      const id = funcId ? `#${funcId}` : '';
      return [id, name].filter(Boolean).join(' ');
    };
    return `${target.edgeType || 'confusable_with'}：${side(target.sourceFuncId, target.sourceTitle, target.sourceId)} → ${side(target.targetFuncId, target.targetTitle, target.targetId)}`;
  }
  const parts: string[] = [];
  if (target.kind) parts.push(target.kind);
  if (target.funcId) parts.push(`#${target.funcId}`);
  const name = target.nodeTitle || resolveName?.(target);
  if (name && name !== target.funcId && parts.indexOf(name) < 0) parts.push(name);
  if (target.sceneIndex !== undefined && target.sceneIndex !== null) parts.push(`场景${Number(target.sceneIndex) + 1}`);
  if (target.rowNumber) parts.push(`行${target.rowNumber}`);
  if (involved && involved.length > 1) {
    const others = involved.filter((item) => item.funcId && item.funcId !== target.funcId);
    if (others.length) {
      parts.push(`涉及：${others.map((item) => [item.funcId ? `#${item.funcId}` : '', item.name].filter(Boolean).join(' ')).join('、')}`);
    }
  }
  return parts.join(' ') || '—';
}

function targetNodeIdOf(target?: EnhanceProposal['target'] | QualityFinding['target']): string {
  if (!target) return '';
  return String(target.nodeId || target.funcId || target.sourceId || '');
}

/** 提议自带问题的唯一键：优先 findingId，旧数据回退到「规则:文案」 */
function problemKeyOf(problem: { findingId?: string; ruleId?: string; message?: string }): string {
  return problem.findingId || `${problem.ruleId || ''}:${problem.message || ''}`;
}

/**
 * 判断两份质检结果是否不同：sourceDigest（源表）+ semanticDigest（图谱）。
 * 任一侧缺失 digest 时视为无法比较（返回 false，不做失效处理），避免误杀历史会话。
 */
function scanDigestsDiffer(
  previous?: { sourceDigest?: string; semanticDigest?: string } | null,
  next?: { sourceDigest?: string; semanticDigest?: string } | null,
): boolean {
  const prevSource = previous?.sourceDigest || '';
  const nextSource = next?.sourceDigest || '';
  const prevSemantic = previous?.semanticDigest || '';
  const nextSemantic = next?.semanticDigest || '';
  if (!prevSource && !prevSemantic) return false;
  if (prevSource && nextSource && prevSource !== nextSource) return true;
  if (prevSemantic && nextSemantic && prevSemantic !== nextSemantic) return true;
  return false;
}

/** 目标 → 画布定位参数（边取起点节点） */
function locateTargetOf(target?: EnhanceProposal['target'] | QualityFinding['target']): { nodeId: string; sceneIndex: number } | null {
  const nodeId = targetNodeIdOf(target);
  if (!nodeId) return null;
  const sceneIndex = target && typeof target.sceneIndex === 'number' ? target.sceneIndex : 0;
  return { nodeId, sceneIndex };
}

function parseEditedValue(proposal: EnhanceProposal, raw: string): unknown {
  const value = raw.trim();
  if (proposal.field === 'scenes' || proposal.field === 'edge') {
    try { return JSON.parse(value); } catch { return null; }
  }
  if (ARRAY_FIELDS.has(proposal.field) || Array.isArray(proposal.proposed)) {
    return value.split(/[\n；;]/).map((item) => item.trim()).filter(Boolean);
  }
  return value;
}

/** 表格容器自适应高度：ResizeObserver 测量剩余空间，扣除表头与分页器 */
function useAutoTableHeight(reserved = 96) {
  const [element, setElement] = useState<HTMLDivElement | null>(null);
  const [height, setHeight] = useState(360);
  const ref = useCallback((node: HTMLDivElement | null) => { setElement(node); }, []);
  useEffect(() => {
    if (!element) return;
    const update = () => {
      const rect = element.getBoundingClientRect();
      setHeight(Math.max(120, Math.round(rect.height - reserved)));
    };
    update();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(update);
    observer.observe(element);
    return () => observer.disconnect();
  }, [element, reserved]);
  return [ref, height] as const;
}

/** 审核会话条目 → 提议表格行 */
function proposalFromSessionItem(item: ReviewSessionItem): EnhanceProposal {
  return {
    id: item.proposalId,
    taskId: item.taskId,
    task: item.task,
    title: item.title,
    layer: item.layer,
    ruleIds: item.ruleIds || [],
    ruleCodes: item.ruleCodes || [],
    target: item.target,
    field: item.field,
    action: item.action,
    current: item.current,
    proposed: item.proposed,
    source: item.source,
    confidence: item.confidence,
    auto: item.auto,
    status: (['proposed', 'manual', 'skipped'].indexOf(item.status) >= 0 ? item.status : 'proposed') as EnhanceProposal['status'],
    evidence: item.evidence,
    problems: item.problems || [],
    involvedFunctions: item.involvedFunctions || [],
  };
}

export interface QualityPipelinePanelProps {
  asset: string;
  document: GraphDocument | null;
  readOnly?: boolean;
  /** 深链聚焦：只展示该节点的质检问题与增强提议 */
  focusNodeId?: string;
  /** 在画布定位到节点/场景 */
  onLocate?: (target: { nodeId: string; sceneIndex: number }) => void;
  onChange?: (document: GraphDocument) => void;
  onSaved?: () => void;
  /** 生成图谱后已跑过的质检报告：打开即展示，不再重复扫描 */
  initialScan?: QualityScanReport | null;
}

type PipelineTab = 'scan' | 'proposals' | 'review';

export function QualityPipelinePanel({ asset, document, readOnly, focusNodeId, onLocate, onChange, onSaved, initialScan }: QualityPipelinePanelProps) {
  const [activeTab, setActiveTab] = useState<PipelineTab>('scan');
  const [focusNode, setFocusNode] = useState<string | undefined>(focusNodeId);
  useEffect(() => { setFocusNode(focusNodeId); }, [focusNodeId]);
  const [layer, setLayer] = useState<LayerFilter>('all');
  const [scan, setScan] = useState<QualityScanReport | null>(null);
  const [scanning, setScanning] = useState(false);
  const [scanError, setScanError] = useState<string | undefined>(undefined);
  /** 面板内文档被应用修改后，旧报告不再对应当前内容 */
  const [scanStale, setScanStale] = useState(false);
  // 服务端分页（N13）：列表只保存当前页，统计信息始终取全量
  const [paging, setPaging] = useState(false);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(PAGE_SIZE_DEFAULT);
  // 增强提议 / 审核决策：本地分页（数据已在内存，与质检列表同样的分页交互）
  const [proposalPage, setProposalPage] = useState(1);
  const [proposalPageSize, setProposalPageSize] = useState(20);
  const [reviewPage, setReviewPage] = useState(1);
  const [reviewPageSize, setReviewPageSize] = useState(20);
  /** 审核决策：按任务 / 规则 / 原始质检问题筛选，批量操作只作用于筛选结果 */
  const [reviewTaskFilter, setReviewTaskFilter] = useState<string[]>([]);
  const [reviewRuleFilter, setReviewRuleFilter] = useState<string[]>([]);
  const [reviewProblemFilter, setReviewProblemFilter] = useState<string[]>([]);
  const [severity, setSeverity] = useState<string[]>([]);
  const [ruleFilter, setRuleFilter] = useState<string | undefined>(undefined);
  const [keyword, setKeyword] = useState('');
  const requestSeq = useRef(0);

  // 生成范围：默认针对全部问题（源表规则均为 warning）；规则可多选（清空 = 全部）
  const [scopeSeverity, setScopeSeverity] = useState<string[]>([]);
  const [scopeRules, setScopeRules] = useState<string[]>([]);

  const [findingTableRef, findingTableHeight] = useAutoTableHeight();
  const [proposalTableRef, proposalTableHeight] = useAutoTableHeight();
  const [reviewTableRef, reviewTableHeight] = useAutoTableHeight();

  const [proposalResponse, setProposalResponse] = useState<EnhanceProposalResponse | null>(null);
  /** 本次提议来自刷新前未处理完的审核会话（非本轮生成） */
  const [restoredSession, setRestoredSession] = useState<{ reviewId: string; updatedAt: string } | null>(null);
  const [generating, setGenerating] = useState(false);
  const [proposalWait, setProposalWait] = useState(0);
  const [progress, setProgress] = useState<EnhanceProposalProgress | null>(null);
  const proposalRunRef = useRef(0);
  const [proposalError, setProposalError] = useState<string | undefined>(undefined);

  const [decisions, setDecisions] = useState<DecisionState>({});
  // L09：审核人备注（匿名 + 可选备注），随决策一并提交
  const [decisionNotes, setDecisionNotes] = useState<Record<string, string>>({});
  const [reviewStats, setReviewStats] = useState<ReviewSessionStats | null>(null);
  const [saving, setSaving] = useState(false);
  const [applying, setApplying] = useState(false);
  const [applyResult, setApplyResult] = useState<ReviewApplyResponse | null>(null);
  const [applyError, setApplyError] = useState<string | undefined>(undefined);

  const [editTarget, setEditTarget] = useState<EnhanceProposal | null>(null);
  const [editText, setEditText] = useState('');

  // 规则级豁免（N09）
  const [ignoreStore, setIgnoreStore] = useState<QualityIgnoreStore | null>(null);
  const [ignoreOpen, setIgnoreOpen] = useState(false);
  const [ignoreRuleId, setIgnoreRuleId] = useState<string | undefined>(undefined);
  const [ignoreReason, setIgnoreReason] = useState('');
  const [ignoreNote, setIgnoreNote] = useState('');
  const [ignoreOperator, setIgnoreOperator] = useState('');
  const [ignoreExpiresAt, setIgnoreExpiresAt] = useState('');
  const [ignoreBusy, setIgnoreBusy] = useState(false);
  // 单条 finding 豁免（N09）
  const [findingTarget, setFindingTarget] = useState<QualityFinding | null>(null);
  const [findingReason, setFindingReason] = useState('');
  const [findingNote, setFindingNote] = useState('');
  const [findingExpiresAt, setFindingExpiresAt] = useState('');
  const [findingBusy, setFindingBusy] = useState(false);

  const currentFilters = useMemo<ScanFilters>(() => ({
    layer: layer === 'all' ? undefined : layer,
    severity: severity.length ? severity : undefined,
    ruleId: ruleFilter,
    keyword: keyword.trim() || undefined,
  }), [layer, severity, ruleFilter, keyword]);

  /** 当前提议快照：供扫描回调判断「质检结果是否已重新生成」，避免闭包取到旧值 */
  const proposalRef = useRef<EnhanceProposalResponse | null>(null);
  useEffect(() => { proposalRef.current = proposalResponse; }, [proposalResponse]);
  /** 最近一次质检结果快照：恢复审核会话时校验是否同一份 */
  const scanRef = useRef<QualityScanReport | null>(null);
  useEffect(() => { scanRef.current = scan; }, [scan]);

  /**
   * 提议/审核任务与质检结果一一对应：sourceDigest（源表）或 semanticDigest（图谱）任一变化，
   * 说明质检结果已重新生成，旧提议与审核任务全部失效，必须重新生成。
   */
  const invalidateProposalsIfScanChanged = useCallback((report: QualityScanReport) => {
    const current = proposalRef.current;
    if (!current) return;
    if (!scanDigestsDiffer(current.scan, report)) return;
    proposalRef.current = null;
    setProposalResponse(null);
    setRestoredSession(null);
    setDecisions({});
    setDecisionNotes({});
    setReviewStats(null);
    setApplyResult(null);
    setApplyError(undefined);
    setProposalWait(0);
    setProgress(null);
    message.warning('质检结果已更新，之前的增强提议与审核任务已失效，请重新生成');
  }, []);

  /**
   * 服务端分页加载：每次只取一页，统计信息随响应回填。
   * mode=full 用于首次扫描 / 重扫 / 豁免变更（按钮显示 loading）；
   * mode=page 用于翻页与筛选（仅表格 loading）。
   */
  const loadScan = useCallback(async (options: {
    page?: number;
    pageSize?: number;
    filters?: ScanFilters;
    mode?: 'full' | 'page';
    /** 应用后的自动重扫：文档刚被本面板改写，保留剩余待处理项，不做失效判定 */
    preserveProposals?: boolean;
  } = {}) => {
    if (!asset) return null;
    const seq = requestSeq.current + 1;
    requestSeq.current = seq;
    const nextPage = Math.max(options.page ?? 1, 1);
    const nextSize = options.pageSize ?? pageSize;
    const filters = normalizeFilters(options.filters ?? currentFilters);
    const full = options.mode !== 'page';
    if (full) setScanning(true); else setPaging(true);
    setScanError(undefined);
    try {
      const report = await scanQuality(asset, {
        document: document || undefined,
        filters,
        offset: (nextPage - 1) * nextSize,
        limit: nextSize,
      });
      // 连续翻页 / 改筛选时只认最后一次响应，避免旧页覆盖新页
      if (seq !== requestSeq.current) return null;
      setScan(report);
      setScanStale(false);
      setPage(nextPage);
      setPageSize(nextSize);
      if (report.ignoreStore) setIgnoreStore(report.ignoreStore);
      // 质检结果重新生成（digest 变化）→ 旧提议与审核任务失效
      if (full && !options.preserveProposals) invalidateProposalsIfScanChanged(report);
      return report;
    } catch (e) {
      if (seq !== requestSeq.current) return null;
      setScanError(e instanceof Error ? e.message : '质检失败');
      return null;
    } finally {
      if (seq === requestSeq.current) { setScanning(false); setPaging(false); }
    }
  }, [asset, document, pageSize, currentFilters, invalidateProposalsIfScanChanged]);

  const runScan = useCallback((nextLayer: LayerFilter = layer) => (
    loadScan({ page: 1, mode: 'full', filters: { ...currentFilters, layer: nextLayer === 'all' ? undefined : nextLayer } })
  ), [loadScan, currentFilters, layer]);

  /** 评分建议 → 面板操作：增强提议按规则筛选 / 定位到画布 */
  const handleAdvice = useCallback((item: QualityAdvice) => {
    if (item.action === 'enhance') {
      setScopeRules(item.ruleIds.filter(Boolean));
      setActiveTab('proposals');
      message.info('已按该建议筛选规则，点击「生成增强提议」生成修复建议');
      return;
    }
    if (item.action === 'locate' && item.sampleTarget && onLocate) {
      const locate = locateTargetOf(item.sampleTarget);
      if (locate) onLocate(locate);
    }
  }, [onLocate]);

  const runProposals = useCallback(async () => {
    if (!asset) return;
    const runId = proposalRunRef.current + 1;
    proposalRunRef.current = runId;
    setGenerating(true);
    setProposalWait(0);
    setProgress({ percent: 0, phase: 'prepare', message: '正在提交生成任务' });
    setProposalError(undefined);
    setApplyError(undefined);
    try {
      // N07：先提交异步任务，再按 taskId 轮询，避免长连接超时
      const started = await startEnhanceProposals(asset, {
        document: document || undefined,
        filters: {
          severity: scopeSeverity.length ? scopeSeverity : undefined,
          ruleId: scopeRules.length ? scopeRules : undefined,
        },
      });
      const began = Date.now();
      let response: EnhanceProposalResponse | null = null;
      for (let attempt = 0; attempt < 900; attempt += 1) {
        await new Promise((resolve) => window.setTimeout(resolve, 1000));
        if (proposalRunRef.current !== runId) return; // 资产/文档切换后停止轮询
        setProposalWait(Math.round((Date.now() - began) / 1000));
        const task = await fetchEnhanceProposalTask(started.taskId);
        if (task.progress) setProgress(task.progress);
        if (task.status === 'done') { response = task.result || null; break; }
        if (task.status === 'failed') throw new Error(task.error?.message || '生成增强提议失败');
      }
      if (!response) throw new Error('提议任务超时（任务仍在后台运行，可稍后重试）');
      setProgress({ percent: 100, phase: 'done', message: '增强提议生成完成' });
      setProposalResponse(response);
      setRestoredSession(null);
      setReviewStats(response.session.stats);
      setProposalPage(1);
      setReviewPage(1);
      // 新一轮提议：清空上一轮的筛选条件（问题集合已不同）
      setReviewTaskFilter([]);
      setReviewRuleFilter([]);
      setReviewProblemFilter([]);
      const initial: DecisionState = {};
      response.proposals.forEach((proposal) => {
        if (proposal.status === 'skipped') initial[proposal.id] = { action: 'skip' };
      });
      setDecisions(initial);
      // 生成完成 → 进入审核决策页签
      setActiveTab('review');
      if (!scan) await runScan(layer);
    } catch (e) {
      setProposalError(e instanceof Error ? e.message : '生成增强提议失败');
    } finally {
      if (proposalRunRef.current === runId) setGenerating(false);
    }
  }, [asset, document, layer, scan, runScan, scopeSeverity, scopeRules]);

  const prevDocRef = useRef(document);
  /** 记录「应用并保存」产生的文档变更，重置时保留应用结果视图 */
  const keepAfterApplyRef = useRef<GraphDocument | null>(null);
  /** 已尝试恢复的资产：每个资产只恢复一次，避免文档变化后把旧会话又拉回列表 */
  const restoreAttemptedRef = useRef('');

  /**
   * 刷新后恢复「未处理完」的审核会话：
   * 提议与决策都已落盘在服务端 reviews/<reviewId>.json，前端此前只放内存，刷新即丢。
   */
  const restoreLastReview = useCallback(async () => {
    if (!asset) return;
    const runId = proposalRunRef.current;
    try {
      const listed = await listReviewSessions(asset);
      const latest = (listed.reviews || []).slice()
        .sort((left, right) => String(right.updatedAt).localeCompare(String(left.updatedAt)))[0];
      if (!latest) return;
      const session: ReviewSessionDetail = await fetchReviewSession(asset, latest.reviewId);
      // 期间用户已重新生成 / 切换资产：放弃恢复
      if (proposalRunRef.current !== runId) return;
      // 质检结果已经重新生成过：旧会话与当前质检不再一一对应，直接判失效
      if (scanRef.current && scanDigestsDiffer(session, scanRef.current)) {
        message.warning('上次审核会话基于旧的质检结果，已失效，请重新生成');
        return;
      }
      const items = Array.isArray(session.items) ? session.items : [];
      // 已应用的项移出列表；拒绝/跳过但尚未应用的项要保留（决策还没落地）
      const open = items.filter((item) => !(item.apply && item.apply.status === 'applied'));
      if (!open.length) return;

      const proposals = open.map(proposalFromSessionItem);
      const initial: DecisionState = {};
      const notes: Record<string, string> = {};
      open.forEach((item) => {
        if (item.decision === 'accepted') initial[item.proposalId] = { action: 'accept' };
        else if (item.decision === 'edited') initial[item.proposalId] = { action: 'edit', value: item.editedValue ?? item.proposed };
        else if (item.decision === 'rejected') initial[item.proposalId] = { action: 'reject' };
        else if (item.decision === 'skipped') initial[item.proposalId] = { action: 'skip' };
        if (item.note) notes[item.proposalId] = item.note;
      });

      const byTask: Record<string, number> = {};
      const byLayer: Record<string, number> = {};
      const byAction: Record<string, number> = {};
      proposals.forEach((proposal) => {
        byTask[proposal.taskId] = (byTask[proposal.taskId] || 0) + 1;
        byLayer[proposal.layer] = (byLayer[proposal.layer] || 0) + 1;
        byAction[proposal.action] = (byAction[proposal.action] || 0) + 1;
      });

      setProposalResponse({
        proposalId: session.proposalId || '',
        reviewId: session.reviewId,
        llm: { available: false, calls: 0, failed: 0 },
        summary: {
          findings: items.length,
          covered: items.length,
          uncovered: 0,
          uncoveredByRule: {},
          proposals: proposals.length,
          byTask: byTask,
          byLayer: byLayer,
          byAction: byAction,
          autoCount: proposals.filter((item) => item.auto && item.action !== 'manual').length,
          manualCount: proposals.filter((item) => !item.auto || item.action === 'manual').length,
          deferred: [],
          skipped: [],
        },
        proposals: proposals,
        filters: null,
        findings: items.length,
        scan: {
          scanId: session.scanId || '',
          generatedAt: session.createdAt,
          summary: { findingCount: 0, errorCount: 0, warningCount: 0, infoCount: 0, enhancedCount: 0, byLayer: {}, byCategory: {}, byRule: {} },
          sourceDigest: session.sourceDigest || '',
          semanticDigest: session.semanticDigest || '',
        },
        session: {
          reviewId: session.reviewId,
          stats: session.stats || { total: open.length, pending: 0, accepted: 0, rejected: 0, edited: 0, skipped: 0, actionable: 0, manual: 0, applied: 0, failed: 0 },
        },
      });
      setDecisions(initial);
      setDecisionNotes(notes);
      setReviewStats(session.stats || null);
      setRestoredSession({ reviewId: session.reviewId, updatedAt: session.updatedAt });
    } catch (e) {
      // 从未生成过提议 / 会话文件被清理时静默跳过，不影响面板
    }
  }, [asset]);
  useEffect(() => {
    // 资产或文档切换后清空旧流水线结果，避免把过期提议应用到新文档
    requestSeq.current += 1; // 作废在途请求
    proposalRunRef.current += 1; // 停止在途提议轮询
    const docChanged = prevDocRef.current !== document;
    prevDocRef.current = document;
    const keepAfterApply = !!keepAfterApplyRef.current && keepAfterApplyRef.current === document;
    keepAfterApplyRef.current = null;
    setProposalWait(0);
    setProgress(null);
    // 生成图谱后已跑过的报告直接展示；文档被应用修改后标记过期，需重新质检
    const reusable = !docChanged && initialScan && initialScan.assetId === asset ? initialScan : null;
    setScan(reusable);
    setScanStale(docChanged);
    setPage(1);
    setActiveTab(keepAfterApply ? 'review' : 'scan');
    if (keepAfterApply) {
      // 应用后文档已变更：自动重扫，质检问题列表跟随刷新
      // 保留未处理完的提议（digest 已在应用回包里同步，不属于「重新生成质检结果」）
      void loadScan({ page: 1, mode: 'full', preserveProposals: true });
    } else {
      setScopeSeverity([]);
      setScopeRules([]);
      setProposalResponse(null);
      setRestoredSession(null);
      setDecisions({});
      setDecisionNotes({});
      setReviewStats(null);
      setApplyResult(null);
      setApplyError(undefined);
      // 刷新/首次进入：把未处理完的审核会话恢复出来（每个资产只恢复一次）
      if (restoreAttemptedRef.current !== asset) {
        restoreAttemptedRef.current = asset;
        void restoreLastReview();
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [asset, document, initialScan]);

  // 打开即展示最近一次质检：有生成后报告直接复用，否则自动执行一次（语义结果命中 digest 缓存）
  const autoScannedRef = useRef('');
  useEffect(() => {
    if (!asset) return;
    if (initialScan && initialScan.assetId === asset) { autoScannedRef.current = asset; return; }
    if (autoScannedRef.current === asset) return;
    autoScannedRef.current = asset;
    void loadScan({ page: 1, mode: 'full' });
  }, [asset, initialScan, document, loadScan]);

  useEffect(() => {
    if (!asset) { setIgnoreStore(null); return; }
    let cancelled = false;
    fetchQualityIgnores(asset)
      .then((response) => { if (!cancelled) setIgnoreStore(response.store); })
      .catch(() => { /* 豁免清单读取失败不阻塞流水线 */ });
    return () => { cancelled = true; };
  }, [asset]);

  // 关键词防抖（N13）：停止输入 300ms 后回到第 1 页重新查询
  const keywordInitialized = useRef(false);
  useEffect(() => {
    if (!keywordInitialized.current) { keywordInitialized.current = true; return; }
    if (!scan) return; // 未运行过质检时不自动触发
    const timer = window.setTimeout(() => {
      void loadScan({ page: 1, mode: 'page' });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [keyword]); // eslint-disable-line react-hooks/exhaustive-deps

  const submitIgnore = useCallback(async () => {
    if (!asset || !ignoreRuleId) { message.warning('请选择要豁免的规则'); return; }
    if (!ignoreReason.trim()) { message.warning('请填写豁免原因（审计必填）'); return; }
    setIgnoreBusy(true);
    try {
      const result = await updateQualityIgnore(asset, {
        action: 'add',
        kind: 'rule',
        ruleId: ignoreRuleId,
        reason: ignoreReason.trim(),
        note: ignoreNote.trim(),
        operator: ignoreOperator.trim(),
        expiresAt: ignoreExpiresAt.trim() || null,
      });
      setIgnoreStore(result.store);
      setIgnoreRuleId(undefined);
      setIgnoreReason('');
      setIgnoreNote('');
      setIgnoreExpiresAt('');
      message.success(`已豁免 ${result.entry.ruleId}（已记录审计）`);
      await runScan(layer);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '新增豁免失败');
    } finally {
      setIgnoreBusy(false);
    }
  }, [asset, ignoreRuleId, ignoreReason, ignoreNote, ignoreOperator, ignoreExpiresAt, runScan, layer]);

  const revokeIgnore = useCallback(async (entry: QualityIgnoreEntry) => {
    if (!asset) return;
    setIgnoreBusy(true);
    try {
      const result = await updateQualityIgnore(asset, {
        action: 'remove', kind: 'rule', ruleId: entry.ruleId, reason: '人工撤销', operator: ignoreOperator.trim(),
      });
      setIgnoreStore(result.store);
      message.success(`已撤销 ${entry.ruleId} 豁免`);
      await runScan(layer);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '撤销豁免失败');
    } finally {
      setIgnoreBusy(false);
    }
  }, [asset, ignoreOperator, runScan, layer]);

  const openFindingIgnore = useCallback((finding: QualityFinding) => {
    setFindingTarget(finding);
    setFindingReason('');
    setFindingNote('');
    setFindingExpiresAt('');
  }, []);

  const submitFindingIgnore = useCallback(async () => {
    if (!asset || !findingTarget) return;
    if (!findingReason.trim()) { message.warning('请填写豁免原因（审计必填）'); return; }
    setFindingBusy(true);
    try {
      const result = await updateQualityIgnore(asset, {
        action: 'add',
        kind: 'finding',
        findingId: findingTarget.id,
        ruleId: findingTarget.ruleId,
        target: findingTarget.target,
        message: findingTarget.message,
        reason: findingReason.trim(),
        note: findingNote.trim(),
        operator: ignoreOperator.trim(),
        expiresAt: findingExpiresAt.trim() || null,
      });
      setIgnoreStore(result.store);
      setFindingTarget(null);
      message.success(`已豁免 ${result.entry.findingId}（已记录审计）`);
      await runScan(layer);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '新增单条豁免失败');
    } finally {
      setFindingBusy(false);
    }
  }, [asset, findingTarget, findingReason, findingNote, findingExpiresAt, ignoreOperator, runScan, layer]);

  const revokeFindingIgnore = useCallback(async (entry: QualityIgnoreEntry) => {
    if (!asset || !entry.findingId) return;
    setIgnoreBusy(true);
    try {
      const result = await updateQualityIgnore(asset, {
        action: 'remove', kind: 'finding', findingId: entry.findingId,
        reason: '人工撤销', operator: ignoreOperator.trim(),
      });
      setIgnoreStore(result.store);
      message.success(`已撤销 ${entry.findingId} 豁免`);
      await runScan(layer);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '撤销单条豁免失败');
    } finally {
      setIgnoreBusy(false);
    }
  }, [asset, ignoreOperator, runScan, layer]);

  const setDecision = useCallback((proposalId: string, action: DecisionState[string]['action'], value?: unknown) => {
    setDecisions((prev) => ({ ...prev, [proposalId]: { action, value } }));
  }, []);

  const openEdit = useCallback((proposal: EnhanceProposal) => {
    setEditTarget(proposal);
    setEditText(Array.isArray(proposal.proposed) ? proposal.proposed.map(String).join('\n') : formatValue(proposal.proposed) === '—' ? '' : formatValue(proposal.proposed));
  }, []);

  const confirmEdit = useCallback(() => {
    if (!editTarget) return;
    const parsed = parseEditedValue(editTarget, editText);
    if (parsed === null) {
      message.error('场景数组需要合法 JSON');
      return;
    }
    setDecision(editTarget.id, 'edit', parsed);
    setEditTarget(null);
  }, [editTarget, editText, setDecision]);

  const proposals = proposalResponse?.proposals || [];

  const decisionList = useCallback((): ReviewDecision[] => (
    Object.keys(decisions).map((proposalId) => {
      const item = decisions[proposalId];
      const note = (decisionNotes[proposalId] || '').trim();
      return { proposalId, action: item.action, value: item.value, note: note || undefined };
    })
  ), [decisions, decisionNotes]);

  const saveDecisions = useCallback(async () => {
    if (!proposalResponse || !asset || readOnly) return;
    const list = decisionList();
    if (!list.length) { message.warning('尚未设置任何审核决策'); return; }
    setSaving(true);
    try {
      const result = await decideReview(asset, proposalResponse.reviewId, list);
      setReviewStats(result.stats);
      message.success(`决策已保存：更新 ${result.updated} 条${result.ignored.length ? `，忽略 ${result.ignored.length} 条无效项` : ''}`);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '保存决策失败');
    } finally {
      setSaving(false);
    }
  }, [asset, proposalResponse, readOnly, decisionList]);

  const handleApply = useCallback(async () => {
    if (!proposalResponse || !asset || readOnly) return;
    const list = decisionList();
    if (!list.some((item) => item.action !== 'skip')) { message.warning('请先设置接受/改写/拒绝决策'); return; }
    setApplying(true);
    setApplyError(undefined);
    try {
      const result = await applyReview(asset, proposalResponse.reviewId, {
        document: document || undefined,
        decisions: list,
        save: true,
      });
      setApplyResult(result);
      // 闭环过滤：应用成功 / 拒绝 / 跳过移出列表；待定与应用失败项保留继续处理
      if (Array.isArray(result.items)) {
        const open: EnhanceProposal[] = [];
        const nextDecisions: DecisionState = {};
        result.items.forEach((item) => {
          const closed = (item.apply && item.apply.status === 'applied')
            || item.decision === 'rejected'
            || item.decision === 'skipped';
          if (closed) return;
          open.push(proposalFromSessionItem(item));
          if (item.decision === 'accepted') nextDecisions[item.proposalId] = { action: 'accept' };
          else if (item.decision === 'edited') {
            nextDecisions[item.proposalId] = { action: 'edit', value: item.editedValue ?? item.proposed };
          }
        });
        setProposalResponse((prev) => (prev ? {
          ...prev,
          proposals: open,
          summary: { ...prev.summary, proposals: open.length },
          // 应用后源表/图谱已变化：把提议绑定的扫描摘要更新为应用后的结果，
          // 使「剩余待处理项」与随后自动重扫的 digest 一致，不会被判为失效
          scan: {
            ...prev.scan,
            sourceDigest: result.sourceDigest || prev.scan.sourceDigest,
            semanticDigest: result.semanticDigest || prev.scan.semanticDigest,
          },
        } : prev));
        setDecisions(nextDecisions);
        setDecisionNotes({});
      }
      if (result.document && onChange) {
        // 标记本次文档变更来自「应用」，刷新时保留应用结果与审核会话视图
        keepAfterApplyRef.current = result.document;
        onChange(result.document);
      }
      if (result.sessionStats) setReviewStats(result.sessionStats);
      message.success(`已应用 ${result.summary.applied} 项并保存草稿（失败 ${result.summary.failed}、跳过 ${result.summary.skipped}）`);
      onSaved?.();
    } catch (e) {
      setApplyError(e instanceof Error ? e.message : '应用失败');
    } finally {
      setApplying(false);
    }
  }, [asset, document, proposalResponse, readOnly, decisionList, onChange, onSaved]);

  /** 功能名称索引：增强提议的 target 只带 funcId / nodeId，展示时从当前文档补全功能名称 */
  const nameIndex = useMemo(() => {
    const byId = new Map<string, string>();
    const byFuncId = new Map<string, string>();
    (document?.nodes || []).forEach((node) => {
      const props = (node.properties || {}) as Record<string, unknown>;
      const name = String(props.title || props.name || node.id || '').trim();
      if (!name) return;
      byId.set(node.id, name);
      const funcId = props.func_id;
      if (funcId !== undefined && funcId !== null && String(funcId).trim()) byFuncId.set(String(funcId).trim(), name);
    });
    return { byId, byFuncId };
  }, [document]);

  const resolveTargetName = useCallback((item: TargetLike) => {
    if (item.nodeId && nameIndex.byId.has(item.nodeId)) return nameIndex.byId.get(item.nodeId);
    const funcId = item.funcId || item.sourceFuncId;
    if (funcId && nameIndex.byFuncId.has(String(funcId))) return nameIndex.byFuncId.get(String(funcId));
    return undefined;
  }, [nameIndex]);

  const targetLabelOf = useCallback((target: TargetLike) => targetLabel(target, resolveTargetName), [resolveTargetName]);

  /** 提议目标：跨功能问题额外展示涉及的全部功能 */
  const proposalTargetLabelOf = useCallback((proposal: EnhanceProposal) => (
    targetLabel(proposal.target, resolveTargetName, proposal.involvedFunctions)
  ), [resolveTargetName]);

  /** 规则元数据（R0x → 中文标题 / 说明 / 建议） */
  const ruleMetaOf = useCallback((ruleId: string): QualityRuleMeta | undefined => (
    (scan?.rules || []).find((rule) => rule.id === ruleId)
  ), [scan]);

  /** 提议规则列文案：R04 别名跨功能重复或语义冲突 */
  const proposalRuleText = useCallback((item: EnhanceProposal) => {
    const ids = item.ruleIds || [];
    if (!ids.length) return (item.ruleCodes || []).join('、') || '—';
    return ids.map((id) => {
      const rule = ruleMetaOf(id);
      return rule ? `${id} ${rule.title}` : id;
    }).join('；');
  }, [ruleMetaOf]);

  const findingColumns = useMemo<TableColumnsType<QualityFinding>>(() => [
    {
      title: '严重度', dataIndex: 'severity', width: 84,
      render: (value: string) => <Tag color={SEVERITY_COLOR[value]}>{value}</Tag>,
    },
    { title: '层', dataIndex: 'layer', width: 64, render: (value: string) => LAYER_LABEL[value] || value },
    {
      title: '规则', dataIndex: 'ruleId', width: 104,
      render: (value: string, record: QualityFinding) => (
        <Space size={4} wrap>
          <Text>{value}</Text>
          {record.engine === 'llm' ? <Tag color="purple">LLM</Tag> : null}
        </Space>
      ),
    },
    {
      title: '问题', dataIndex: 'message',
      render: (value: string, record) => (
        <div>
          <Text>{value}</Text>
          {record.suggestion ? <div><Text type="secondary">{record.suggestion}</Text></div> : null}
        </div>
      ),
    },
    {
      title: '目标', dataIndex: 'target', width: 176,
      render: (value: QualityFinding['target']) => <Text type="secondary">{targetLabelOf(value)}</Text>,
    },
    {
      title: '', width: 96,
      render: (_: unknown, record: QualityFinding) => {
        const locate = locateTargetOf(record.target);
        return (
          <Space size={2}>
            <Button
              size="small" type="text" icon={<AimOutlined />} title="在画布定位"
              disabled={!locate || !onLocate}
              onClick={() => { if (locate && onLocate) onLocate(locate); }}
            />
            <Button size="small" type="link" disabled={readOnly} onClick={() => openFindingIgnore(record)}>豁免</Button>
          </Space>
        );
      },
    },
  ], [readOnly, openFindingIgnore, onLocate, targetLabelOf]);

  const proposalColumns = useMemo<TableColumnsType<EnhanceProposal>>(() => [
    {
      title: '任务', dataIndex: 'taskId', width: '11%',
      render: (value: string, record) => (
        <div>
          <Tag color="blue" style={{ marginRight: 4 }}>{value}</Tag>
          <Text>{record.title}</Text>
        </div>
      ),
    },
    {
      title: '规则', dataIndex: 'ruleIds', width: '10%',
      render: (_: string[], record: EnhanceProposal) => <Text type="secondary">{proposalRuleText(record)}</Text>,
    },
    {
      title: '目标', dataIndex: 'target', width: '12%',
      render: (_: EnhanceProposal['target'], record: EnhanceProposal) => <Text>{proposalTargetLabelOf(record)}</Text>,
    },
    { title: '字段', dataIndex: 'field', width: '6%' },
    {
      title: '动作', dataIndex: 'action', width: '7%',
      render: (value: string) => <Tag color={ACTION_COLOR[value]}>{ACTION_LABEL[value] || value}</Tag>,
    },
    {
      title: '当前 → 建议', width: '20%',
      render: (_, record) => (
        <div>
          <Text type="secondary">{formatValue(record.current)}</Text>
          <span style={{ margin: '0 6px', color: '#bfbfbf' }}>→</span>
          <Text>{formatValue(record.proposed)}</Text>
          {record.evidence ? <div><Text type="secondary">{record.evidence}</Text></div> : null}
        </div>
      ),
    },
    {
      title: '来源', dataIndex: 'source', width: '7%',
      render: (value: string, record) => (
        <Text type="secondary">
          {SOURCE_LABEL[value] || value}{typeof record.confidence === 'number' ? ` · ${record.confidence}` : ''}
        </Text>
      ),
    },
    {
      title: '审核备注', width: '10%',
      render: (_, record) => (
        <Input
          size="small"
          placeholder="可选备注"
          value={decisionNotes[record.id] || ''}
          disabled={readOnly}
          onChange={(event) => setDecisionNotes((prev) => ({ ...prev, [record.id]: event.target.value }))}
        />
      ),
    },
    {
      title: '决策', width: '17%',
      render: (_, record) => {
        const current = decisions[record.id];
        const locate = locateTargetOf(record.target);
        return (
          <Space size={0}>
            <Select
              size="small"
              style={{ width: 76 }}
              value={current?.action || 'pending'}
              disabled={readOnly}
              options={[
                { value: 'pending', label: '待定' },
                { value: 'accept', label: '接受' },
                { value: 'reject', label: '拒绝' },
                { value: 'skip', label: '跳过' },
              ]}
              onChange={(value) => {
                const action = String(value);
                if (action === 'pending') {
                  setDecisions((prev) => { const next = { ...prev }; delete next[record.id]; return next; });
                  return;
                }
                if (action === 'accept' && record.action === 'manual' && !current?.value) {
                  openEdit(record);
                  return;
                }
                setDecision(record.id, action as DecisionState[string]['action']);
              }}
            />
            <Button size="small" type="text" icon={<EditOutlined />} style={{ padding: 0, width: 22 }} disabled={readOnly} onClick={() => openEdit(record)} />
            <Button
              size="small" type="text" icon={<AimOutlined />} title="在画布定位"
              style={{ padding: 0, width: 22 }}
              disabled={!locate || !onLocate}
              onClick={() => { if (locate && onLocate) onLocate(locate); }}
            />
          </Space>
        );
      },
    },
  ], [decisions, decisionNotes, readOnly, openEdit, setDecision, onLocate, proposalTargetLabelOf, proposalRuleText]);

  /** 增强提议页签的只读列（决策操作在审核决策页签）；宽度按去列后重新分配为 100% */
  const proposalReadColumns = useMemo<TableColumnsType<EnhanceProposal>>(() => {
    const readWidths: Record<string, string> = {
      任务: '15%', 规则: '13%', 目标: '15%', 字段: '7%', 动作: '8%', '当前 → 建议': '32%', 来源: '10%',
    };
    return proposalColumns
      .filter((column) => {
        const title = (column as { title?: unknown }).title;
        return title !== '审核备注' && title !== '决策';
      })
      .map((column) => {
        const title = String((column as { title?: unknown }).title || '');
        return readWidths[title] ? { ...column, width: readWidths[title] } : column;
      });
  }, [proposalColumns]);

  const allFindings = (scan?.findings || []).filter((item) => !focusNode || targetNodeIdOf(item.target) === focusNode);
  const visibleProposals = proposals.filter((item) => !focusNode || targetNodeIdOf(item.target) === focusNode);

  /** 审核决策筛选：任务 / 规则（多选，交集语义） */
  const reviewTaskOptions = useMemo(() => {
    const map = new Map<string, string>();
    visibleProposals.forEach((item) => {
      if (!map.has(item.taskId)) map.set(item.taskId, item.title || '');
    });
    return Array.from(map, ([value, label]) => ({ value, label: label ? `${value} ${label}` : value }));
  }, [visibleProposals]);

  const reviewRuleOptions = useMemo(() => {
    const set = new Set<string>();
    visibleProposals.forEach((item) => (item.ruleIds || []).forEach((id) => set.add(id)));
    return Array.from(set).sort().map((value) => {
      const rule = ruleMetaOf(value);
      return { value, label: rule ? `${value} ${rule.title}` : value };
    });
  }, [visibleProposals, ruleMetaOf]);

  /** 原始质检问题选项：来自提议携带的 problems（消息含目标功能名，便于定位） */
  const reviewProblemOptions = useMemo(() => {
    const map = new Map<string, string>();
    visibleProposals.forEach((item) => (item.problems || []).forEach((problem) => {
      const key = problemKeyOf(problem);
      if (!map.has(key)) map.set(key, `[${problem.ruleId || ''}] ${problem.message || ''}`.trim());
    }));
    return Array.from(map, ([value, label]) => ({ value, label }));
  }, [visibleProposals]);

  const reviewFiltered = useMemo(() => visibleProposals.filter((item) => {
    const taskHit = !reviewTaskFilter.length || reviewTaskFilter.indexOf(item.taskId) >= 0;
    const ruleHit = !reviewRuleFilter.length
      || (item.ruleIds || []).some((id) => reviewRuleFilter.indexOf(id) >= 0);
    const problemHit = !reviewProblemFilter.length
      || (item.problems || []).some((problem) => reviewProblemFilter.indexOf(problemKeyOf(problem)) >= 0);
    return taskHit && ruleHit && problemHit;
  }), [visibleProposals, reviewTaskFilter, reviewRuleFilter, reviewProblemFilter]);

  const reviewFilterActive = reviewTaskFilter.length > 0 || reviewRuleFilter.length > 0 || reviewProblemFilter.length > 0;

  // 筛选变化后回到第 1 页，避免落在空页
  useEffect(() => { setReviewPage(1); }, [reviewTaskFilter, reviewRuleFilter, reviewProblemFilter]);

  /** 批量决策：只作用于当前筛选结果；人工项需逐条编辑，不参与批量接受 */
  const batchDecide = useCallback((action: 'accept' | 'reject' | 'skip') => {
    if (!reviewFiltered.length) { message.warning('当前筛选结果为空'); return; }
    if (action === 'accept') {
      const next: DecisionState = { ...decisions };
      let accepted = 0;
      let manualPending = 0;
      reviewFiltered.forEach((item) => {
        if (item.status === 'skipped') { next[item.id] = { action: 'skip' }; return; }
        if (item.action === 'manual' && next[item.id]?.value === undefined) { manualPending += 1; return; }
        next[item.id] = { action: 'accept' };
        accepted += 1;
      });
      setDecisions(next);
      message.success(`已批量接受 ${accepted} 条${manualPending ? `；${manualPending} 条人工项需逐条编辑` : ''}`);
      return;
    }
    const next: DecisionState = { ...decisions };
    reviewFiltered.forEach((item) => { next[item.id] = { action }; });
    setDecisions(next);
    message.success(`已批量${action === 'reject' ? '拒绝' : '跳过'} ${reviewFiltered.length} 条`);
  }, [reviewFiltered, decisions]);

  /** 重置筛选结果的决策（备注保留） */
  const batchReset = useCallback(() => {
    if (!reviewFiltered.length) { message.warning('当前筛选结果为空'); return; }
    const ids = reviewFiltered.map((item) => item.id);
    setDecisions((prev) => {
      const next = { ...prev };
      ids.forEach((id) => { delete next[id]; });
      return next;
    });
    message.success(`已重置 ${ids.length} 条决策`);
  }, [reviewFiltered]);

  /**
   * 编辑弹框的问题清单：直接取提议自带的 problems（质检阶段随 finding 记录、后端合并去重），
   * 不再用当前页质检结果按目标猜测，避免「问题描述与修改对象不匹配」。
   */
  const editProblems = editTarget?.problems || [];

  const deferredOnlyLlmUnavailable = !!proposalResponse
    && proposalResponse.summary.deferred.length > 0
    && proposalResponse.summary.deferred.every((item) => item.reason === 'LLM_UNAVAILABLE');

  const progressText = (() => {
    const elapsed = proposalWait > 0 ? ` · 已用时 ${proposalWait}s` : '';
    if (!progress) return `正在生成增强提议${elapsed}`;
    if (progress.phase === 'task' || progress.phase === 'batch') {
      const taskLabel = progress.taskId ? `${progress.taskId} ${progress.task || ''}`.trim() : (progress.task || '');
      const batch = progress.phase === 'batch' && progress.total
        ? ` · 第 ${progress.done || 0}/${progress.total} 批`
        : '';
      return `${taskLabel ? `正在生成 ${taskLabel}` : '正在生成增强提议'}${batch}${elapsed}`;
    }
    return `${progress.message || '正在生成增强提议'}${elapsed}`;
  })();

  return (
    <div className="qp-root">
      {focusNode ? (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 10 }}
          message={`仅显示节点 ${focusNode} 的质检问题与增强提议`}
          action={<Button size="small" onClick={() => setFocusNode(undefined)}>显示全部</Button>}
        />
      ) : null}

      <Tabs
        className="qp-tabs"
        activeKey={activeTab}
        onChange={(key) => setActiveTab(key as PipelineTab)}
        items={[
          {
            key: 'scan',
            label: '① 质检',
            children: (
              <Card size="small" className="qp-card" title="质检结果" extra={(
                <Space size={6}>
                  <Segmented
                    size="small"
                    value={layer}
                    options={[
                      { value: 'all', label: '全部' },
                      { value: 'source', label: '源表' },
                      { value: 'graph', label: '图谱' },
                    ]}
                    onChange={(value) => {
                      const next = value as LayerFilter;
                      setLayer(next);
                      void loadScan({
                        page: 1, mode: 'full',
                        filters: { ...currentFilters, layer: next === 'all' ? undefined : next },
                      });
                    }}
                  />
                  <Button size="small" onClick={() => setIgnoreOpen(true)}>
                    质量豁免{ignoreStore && ignoreStore.entries.length ? ` (${ignoreStore.entries.length})` : ''}
                  </Button>
                  <Button
                    size="small"
                    icon={<ReloadOutlined />}
                    loading={scanning}
                    onClick={async () => {
                      const report = await runScan(layer);
                      if (report) {
                        message.success(`质检完成：${report.summary.findingCount} 条问题（错误 ${report.summary.errorCount} / 警告 ${report.summary.warningCount}）`);
                      }
                    }}
                  >
                    运行质检
                  </Button>
                </Space>
              )}>
                {scanError ? <Alert type="error" showIcon message="质检失败" description={scanError} /> : null}
                {!scan && !scanning && !scanError ? (
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    {scanStale ? '内容已变更，请点击「运行质检」重新扫描。' : '正在加载质检结果；也可点击「运行质检」重新扫描。'}
                  </Text>
                ) : null}
                {scan ? (
                  <>
                    {scan.score ? (
                      <QualityScoreCard score={scan.score} onAdvice={handleAdvice} />
                    ) : (
                      <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 8 }}>
                        暂无可评分内容（空图谱或缺少文档）
                      </Text>
                    )}
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Tag color="red">错误 {scan.summary.errorCount}</Tag>
                      <Tag color="orange">警告 {scan.summary.warningCount}</Tag>
                      <Tag color="blue">提示 {scan.summary.infoCount}</Tag>
                      <Tag>可增强 {scan.summary.enhancedCount}</Tag>
                      {scan.semantic ? (
                        <Tag color={scan.semantic.llmAvailable ? 'geekblue' : 'default'}>
                          LLM 语义 {scan.semantic.rules.reduce((sum, rule) => sum + (rule.count || 0), 0)} 项
                        </Tag>
                      ) : null}
                      {scan.ignores && scan.ignores.ruleIds.length ? (
                        <Tag color="purple">
                          规则豁免 {Object.values(scan.ignores.ignoredByRule).reduce((sum, count) => sum + count, 0)} 条
                          （{scan.ignores.ruleIds.join('、')}）
                        </Tag>
                      ) : null}
                      {scan.ignores && scan.ignores.findingIgnoredCount > 0 ? (
                        <Tag color="geekblue">单条豁免 {scan.ignores.findingIgnoredCount} 条</Tag>
                      ) : null}
                      {scan.ignores && scan.ignores.staleFindingIds.length ? (
                        <Tag color="gold">失效豁免 {scan.ignores.staleFindingIds.length} 条（目标已变化）</Tag>
                      ) : null}
                      {scan.modelSource ? (
                        <Tag color={scan.modelDerived ? 'gold' : 'default'}>
                          源表 {MODEL_SOURCE_LABEL[scan.modelSource] || scan.modelSource}
                          {scan.modelDerived ? '（不计分）' : ''}
                        </Tag>
                      ) : null}
                      <Text type="secondary" style={{ fontSize: 11 }}>
                        源表 {scan.layers.source?.findingCount || 0} · 图谱 {scan.layers.graph?.findingCount || 0}
                      </Text>
                    </Space>
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Select
                        mode="multiple"
                        allowClear
                        size="small"
                        placeholder="严重级别"
                        style={{ minWidth: 150 }}
                        maxTagCount="responsive"
                        value={severity}
                        onChange={(values: string[]) => {
                          setSeverity(values);
                          void loadScan({ page: 1, mode: 'page', filters: { ...currentFilters, severity: values } });
                        }}
                        options={SEVERITY_OPTIONS}
                      />
                      <Select
                        allowClear
                        showSearch
                        size="small"
                        placeholder="规则"
                        style={{ minWidth: 200 }}
                        optionFilterProp="label"
                        value={ruleFilter}
                        onChange={(value?: string) => {
                          setRuleFilter(value);
                          void loadScan({ page: 1, mode: 'page', filters: { ...currentFilters, ruleId: value } });
                        }}
                        options={(scan.rules || []).map((rule) => ({ value: rule.id, label: `${rule.id} ${rule.title}` }))}
                      />
                      <Input
                        allowClear
                        size="small"
                        placeholder="搜索标题 / 消息 / 规则码"
                        style={{ width: 220 }}
                        value={keyword}
                        onChange={(event) => setKeyword(event.target.value)}
                      />
                      {severity.length || ruleFilter || keyword.trim() ? (
                        <Button
                          size="small"
                          type="link"
                          onClick={() => {
                            setSeverity([]);
                            setRuleFilter(undefined);
                            setKeyword('');
                            void loadScan({
                              page: 1, mode: 'page',
                              filters: { ...currentFilters, severity: undefined, ruleId: undefined, keyword: undefined },
                            });
                          }}
                        >
                          清空筛选
                        </Button>
                      ) : null}
                    </Space>
                    <div className="qp-table-wrap" ref={findingTableRef}>
                      <Table
                        size="small"
                        rowKey="id"
                        tableLayout="fixed"
                        columns={findingColumns}
                        dataSource={allFindings}
                        loading={paging}
                        pagination={focusNode ? false : {
                          current: page,
                          pageSize,
                          total: scan.totalFindings ?? allFindings.length,
                          showSizeChanger: true,
                          pageSizeOptions: PAGE_SIZE_OPTIONS,
                          showTotal: (total, range) => `第 ${range[0]}-${range[1]} 条 / 共 ${total} 条`,
                          onChange: (nextPage, nextSize) => {
                            // 改每页条数时回到第 1 页，避免偏移错位
                            void loadScan({
                              page: nextSize !== pageSize ? 1 : nextPage,
                              pageSize: nextSize,
                              mode: 'page',
                              filters: currentFilters,
                            });
                          },
                        }}
                        scroll={{ y: findingTableHeight }}
                      />
                    </div>
                  </>
                ) : null}
              </Card>
            ),
          },
          {
            key: 'proposals',
            label: '② 增强提议',
            children: (
              <Card size="small" className="qp-card" title="增强提议" extra={(
                <Button size="small" type="primary" ghost loading={generating} disabled={readOnly} icon={<PlayCircleOutlined />} onClick={() => void runProposals()}>生成增强提议</Button>
              )}>
                <Space wrap size={6} style={{ marginBottom: 8 }}>
                  <Text strong style={{ fontSize: 12 }}>生成范围</Text>
                  <Select
                    mode="multiple"
                    allowClear
                    size="small"
                    placeholder="问题级别"
                    style={{ minWidth: 150 }}
                    maxTagCount="responsive"
                    value={scopeSeverity}
                    disabled={readOnly || generating}
                    onChange={(values: string[]) => {
                      setScopeSeverity(values);
                      // 级别收窄后，剔除不再匹配的已选规则
                      setScopeRules((prev) => prev.filter((id) => {
                        const rule = (scan?.rules || []).find((item) => item.id === id);
                        return !rule || !values.length || values.indexOf(rule.severity) >= 0;
                      }));
                    }}
                    options={SEVERITY_OPTIONS}
                  />
                  <Select
                    mode="multiple"
                    allowClear
                    showSearch
                    size="small"
                    placeholder="质检规则（可多选）"
                    style={{ minWidth: 280 }}
                    maxTagCount="responsive"
                    optionFilterProp="label"
                    value={scopeRules}
                    disabled={readOnly || generating}
                    onChange={setScopeRules}
                    options={(scan?.rules || [])
                      .filter((rule) => !scopeSeverity.length || scopeSeverity.indexOf(rule.severity) >= 0)
                      .map((rule) => ({ value: rule.id, label: `${rule.id} ${rule.title}` }))}
                  />
                  <Text type="secondary" style={{ fontSize: 11 }}>
                    默认针对全部问题生成；按级别或规则收窄范围
                  </Text>
                </Space>
                {generating ? (
                  <div style={{ marginBottom: 10 }}>
                    <Progress percent={progress?.percent ?? 0} status="active" size="small" />
                    <Text type="secondary" style={{ fontSize: 11 }}>{progressText}</Text>
                  </div>
                ) : null}
                {proposalError ? <Alert type="error" showIcon message="生成失败" description={proposalError} /> : null}
                {!proposalResponse && !generating ? (
                  <Text type="secondary" style={{ fontSize: 12 }}>基于质检 finding 生成确定性 / LLM 增强提议；生成后自动建立审核会话。</Text>
                ) : null}
                {proposalResponse ? (
                  <>
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      {restoredSession ? <Tag color="blue">已恢复上次审核会话 {restoredSession.reviewId}</Tag> : null}
                      <Tag color="blue">提议 {proposalResponse.summary.proposals}</Tag>
                      <Tag color="green">自动 {proposalResponse.summary.autoCount}</Tag>
                      <Tag color="gold">人工 {proposalResponse.summary.manualCount}</Tag>
                      {!restoredSession ? (
                        <Tag>覆盖 finding {proposalResponse.summary.covered}/{proposalResponse.summary.findings}</Tag>
                      ) : null}
                      {!restoredSession ? (
                        <Tag color="cyan">本次针对 {proposalResponse.findings ?? proposalResponse.summary.findings} 条问题生成</Tag>
                      ) : null}
                      {!restoredSession ? (
                        <Tag color={proposalResponse.llm.available ? 'purple' : 'default'}>
                          LLM {proposalResponse.llm.available ? `可用（调用 ${proposalResponse.llm.calls}）` : '不可用'}
                        </Tag>
                      ) : null}
                    </Space>
                    {restoredSession ? (
                      <Paragraph type="secondary" style={{ fontSize: 11, marginBottom: 8 }}>
                        已从服务端恢复刷新前未处理完的审核会话（更新于 {restoredSession.updatedAt}），决策与备注一并还原；
                        基线可能已变化，应用前请复核，需要按当前内容重算时点右上角「生成增强提议」。
                      </Paragraph>
                    ) : null}
                    {!restoredSession && proposalResponse.summary.uncovered > 0 ? (
                      <Paragraph type="secondary" style={{ fontSize: 11, marginBottom: 8 }}>
                        未覆盖问题 {proposalResponse.summary.uncovered} 条（
                        {Object.entries(proposalResponse.summary.uncoveredByRule).map(([ruleId, count]) => `${ruleId}×${count}`).join('、')}
                        ），保留为人工确认。
                      </Paragraph>
                    ) : null}
                    {proposalResponse.summary.deferred.length > 0 ? (
                       <Alert
                        type={deferredOnlyLlmUnavailable ? 'info' : 'warning'}
                        showIcon
                        style={{ marginBottom: 8 }}
                        message={deferredOnlyLlmUnavailable ? '未配置 LLM，语义类任务已跳过' : '部分任务未生成'}
                        description={proposalResponse.summary.deferred.map((item) => (
                          `${item.taskId} ${item.task}：${item.reason}（${item.targets} 个目标）${item.detail ? ` · ${item.detail}` : ''}`
                        )).join('；')}
                      />
                    ) : null}
                    {proposalResponse.summary.skipped && proposalResponse.summary.skipped.length > 0 ? (
                      <Paragraph type="secondary" style={{ fontSize: 11, marginBottom: 8 }}>
                        无法自动推导、需人工处理的目标：
                        {proposalResponse.summary.skipped.map((item) => `${item.taskId} ${item.task} ${item.reason}×${item.targets}`).join('；')}
                      </Paragraph>
                    ) : null}
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Button size="small" type="primary" ghost onClick={() => setActiveTab('review')}>去审核决策</Button>
                    </Space>
                    <div className="qp-table-wrap" ref={proposalTableRef}>
                       <Table
                         size="small"
                         rowKey="id"
                         tableLayout="fixed"
                         columns={proposalReadColumns}
                         dataSource={visibleProposals}
                         pagination={focusNode ? false : {
                           current: proposalPage,
                           pageSize: proposalPageSize,
                           total: visibleProposals.length,
                           showSizeChanger: true,
                           pageSizeOptions: PAGE_SIZE_OPTIONS,
                           showTotal: (total, range) => `第 ${range[0]}-${range[1]} 条 / 共 ${total} 条`,
                           onChange: (nextPage, nextSize) => {
                             if (nextSize !== proposalPageSize) {
                               setProposalPageSize(nextSize);
                               setProposalPage(1);
                               return;
                             }
                             setProposalPage(nextPage);
                           },
                         }}
                         scroll={{ y: proposalTableHeight }}
                       />
                     </div>
                  </>
                ) : null}
              </Card>
            ),
          },
          {
            key: 'review',
            label: '③ 审核决策',
            children: (
              <>
                {!proposalResponse ? (
                  <Card size="small">
                    <Text type="secondary" style={{ fontSize: 12 }}>请先在「增强提议」页签生成提议，再逐条审核决策。</Text>
                  </Card>
                ) : (
                  <Card size="small" className="qp-card">
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Select
                        mode="multiple"
                        allowClear
                        showSearch
                        size="small"
                        placeholder="按任务筛选"
                        style={{ minWidth: 220 }}
                        maxTagCount="responsive"
                        optionFilterProp="label"
                        value={reviewTaskFilter}
                        disabled={readOnly}
                        onChange={setReviewTaskFilter}
                        options={reviewTaskOptions}
                      />
                      <Select
                        mode="multiple"
                        allowClear
                        size="small"
                        placeholder="按规则筛选"
                        style={{ minWidth: 170 }}
                        maxTagCount="responsive"
                        value={reviewRuleFilter}
                        disabled={readOnly}
                        onChange={setReviewRuleFilter}
                        options={reviewRuleOptions}
                      />
                      <Select
                        mode="multiple"
                        allowClear
                        showSearch
                        size="small"
                        placeholder="按原始质检问题筛选"
                        style={{ minWidth: 260 }}
                        maxTagCount="responsive"
                        optionFilterProp="label"
                        value={reviewProblemFilter}
                        disabled={readOnly}
                        onChange={setReviewProblemFilter}
                        options={reviewProblemOptions}
                        notFoundContent="当前提议未携带问题原文，请重新生成提议"
                      />
                      {reviewFilterActive ? (
                        <Button
                          size="small"
                          type="link"
                          onClick={() => { setReviewTaskFilter([]); setReviewRuleFilter([]); setReviewProblemFilter([]); }}
                        >
                          清空筛选
                        </Button>
                      ) : null}
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        筛选出 {reviewFiltered.length} / {visibleProposals.length} 条
                      </Text>
                    </Space>
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Button size="small" icon={<CheckOutlined />} disabled={readOnly || !reviewFiltered.length || !reviewFiltered.some((item) => item.action !== 'manual' || decisions[item.id]?.value !== undefined)} onClick={() => batchDecide('accept')}>
                        批量接受
                      </Button>
                      <Button size="small" danger icon={<CloseOutlined />} disabled={readOnly || !reviewFiltered.length} onClick={() => batchDecide('reject')}>批量拒绝</Button>
                      <Button size="small" disabled={readOnly || !reviewFiltered.length} onClick={() => batchDecide('skip')}>批量跳过</Button>
                      <Button size="small" disabled={readOnly || !reviewFiltered.length} onClick={batchReset}>重置筛选结果</Button>
                      <Button size="small" icon={<SaveOutlined />} loading={saving} disabled={readOnly || !visibleProposals.length} onClick={() => void saveDecisions()}>保存决策</Button>
                      <Button size="small" type="primary" loading={applying} disabled={readOnly || !visibleProposals.length} onClick={() => void handleApply()}>应用并保存草稿</Button>
                      {reviewStats ? (
                        <Text type="secondary" style={{ fontSize: 12 }}>
                          会话 {proposalResponse.reviewId} · 待定 {reviewStats.pending} / 接受 {reviewStats.accepted + reviewStats.edited} / 拒绝 {reviewStats.rejected} / 应用 {reviewStats.applied}
                        </Text>
                      ) : null}
                    </Space>
                    {visibleProposals.length === 0 ? (
                      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="本轮提议已全部闭环" />
                    ) : (
                      <div className="qp-table-wrap" ref={reviewTableRef}>
                        <Table
                          size="small"
                          rowKey="id"
                          tableLayout="fixed"
                          columns={proposalColumns}
                          dataSource={reviewFiltered}
                          pagination={focusNode ? false : {
                            current: reviewPage,
                            pageSize: reviewPageSize,
                            total: reviewFiltered.length,
                            showSizeChanger: true,
                            pageSizeOptions: PAGE_SIZE_OPTIONS,
                            showTotal: (total, range) => `第 ${range[0]}-${range[1]} 条 / 共 ${total} 条`,
                            onChange: (nextPage, nextSize) => {
                              if (nextSize !== reviewPageSize) {
                                setReviewPageSize(nextSize);
                                setReviewPage(1);
                                return;
                              }
                              setReviewPage(nextPage);
                            },
                          }}
                          scroll={{ y: reviewTableHeight }}
                        />
                      </div>
                    )}
                  </Card>
                )}
                {applyError ? <Alert style={{ marginTop: 12 }} type="error" showIcon message="应用失败" description={applyError} /> : null}
                {applyResult ? (
                  <Card size="small" style={{ marginTop: 12, flexShrink: 0, maxHeight: '42%', overflowY: 'auto' }} title="应用与复检结果">
                    <Space wrap size={6} style={{ marginBottom: 8 }}>
                      <Tag color="green">应用 {applyResult.summary.applied}</Tag>
                      <Tag color="red">失败 {applyResult.summary.failed}</Tag>
                      <Tag>跳过 {applyResult.summary.skipped}</Tag>
                      <Tag color="blue">复检验证通过 {applyResult.summary.verified}</Tag>
                      {applyResult.summary.reprojected ? <Tag color="purple">已全量重投影</Tag> : null}
                      {applyResult.saved ? <Tag color="green">已保存草稿</Tag> : null}
                    </Space>
                    {applyResult.warnings.length ? (
                      <Alert type="warning" showIcon style={{ marginBottom: 8 }} message={applyResult.warnings.join('；')} />
                    ) : null}
                    {applyResult.recheck ? (
                      <div style={{ marginBottom: 8 }}>
                        <Text style={{ fontSize: 12 }}>复检结果：</Text>
                        <Tag color="red">错误 {applyResult.recheck.summary.errorCount}</Tag>
                        <Tag color="orange">警告 {applyResult.recheck.summary.warningCount}</Tag>
                        <Tag color="blue">提示 {applyResult.recheck.summary.infoCount}</Tag>
                        {Object.keys(applyResult.recheck.resolvedByRule).length ? (
                          <div style={{ marginTop: 4 }}>
                            <Text type="secondary" style={{ fontSize: 11 }}>已解决：</Text>
                            {Object.entries(applyResult.recheck.resolvedByRule).map(([ruleId, count]) => (
                              <Tag key={ruleId} color="green" style={{ fontSize: 10 }}>{ruleId}×{count}</Tag>
                            ))}
                          </div>
                        ) : null}
                        {Object.keys(applyResult.recheck.addedByRule).length ? (
                          <div style={{ marginTop: 4 }}>
                            <Text type="secondary" style={{ fontSize: 11 }}>新增问题：</Text>
                            {Object.entries(applyResult.recheck.addedByRule).map(([ruleId, count]) => (
                              <Tag key={ruleId} color="red" style={{ fontSize: 10 }}>{ruleId}×{count}</Tag>
                            ))}
                          </div>
                        ) : null}
                      </div>
                    ) : null}
                    {applyResult.summary.failed > 0 ? (
                      <div style={{ marginBottom: 8 }}>
                        {applyResult.applied.filter((item) => item.status === 'failed').slice(0, 5).map((item) => (
                          <div key={item.proposalId} style={{ fontSize: 11 }}>
                            <Tag color="red">{item.taskId}</Tag>
                            <Text type="secondary">{targetLabel(item.target)} · {item.reason}{item.detail ? `：${item.detail}` : ''}</Text>
                          </div>
                        ))}
                      </div>
                    ) : null}
                    {applyResult.summary.applied === 0 && applyResult.summary.failed === 0 && applyResult.summary.skipped === 0 ? (
                      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="没有可应用的决策项" />
                    ) : null}
                  </Card>
                ) : null}
              </>
            ),
          },
        ]}
      />

      <Modal
        open={!!editTarget}
        title="编辑建议值"
        width={680}
        okText="保存"
        cancelText="取消"
        onOk={confirmEdit}
        onCancel={() => setEditTarget(null)}
        destroyOnClose
      >
        {editTarget ? (
          <div>
            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>规则</Text>
              {(editTarget.ruleIds || []).length ? (editTarget.ruleIds || []).map((ruleId) => {
                const rule = ruleMetaOf(ruleId);
                return (
                  <div key={ruleId} style={{ marginBottom: 4 }}>
                    <Text strong style={{ fontSize: 12 }}>{ruleId} {rule ? rule.title : ''}</Text>
                    {rule && rule.description ? (
                      <div><Text type="secondary" style={{ fontSize: 12 }}>{rule.description}</Text></div>
                    ) : null}
                  </div>
                );
              }) : (
                <Text type="secondary" style={{ fontSize: 12 }}>{(editTarget.ruleCodes || []).join('、') || '—'}</Text>
              )}
            </div>

            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>目标</Text>
              <Text style={{ fontSize: 12 }}>
                {editTarget.taskId} · {editTarget.title} · {proposalTargetLabelOf(editTarget)} · 字段 {editTarget.field}
              </Text>
              {(editTarget.involvedFunctions || []).length > 1 ? (
                <ul style={{ margin: '4px 0 0', paddingLeft: 18 }}>
                  {(editTarget.involvedFunctions || []).map((item) => (
                    <li key={item.funcId} style={{ fontSize: 12, lineHeight: 1.8 }}>
                      <Text style={{ fontSize: 12 }}>{item.funcId ? `#${item.funcId}` : ''} {item.name || '（未命名）'}</Text>
                      {item.path ? (
                        <Text type="secondary" style={{ fontSize: 12 }}>（{item.path}）</Text>
                      ) : null}
                    </li>
                  ))}
                </ul>
              ) : null}
            </div>

            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>当前数据</Text>
              <pre style={MODAL_VALUE}>{formatValue(editTarget.current)}</pre>
            </div>

            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>存在的问题</Text>
              {editProblems.length ? (
                <ul style={{ margin: 0, paddingLeft: 18, fontSize: 12 }}>
                  {editProblems.map((problem, index) => (
                    <li key={`${problem.findingId || problem.ruleId}-${index}`} style={{ fontSize: 12, lineHeight: 1.8 }}>
                      <Text style={{ fontSize: 12 }}>{problem.message}</Text>
                      {problem.suggestion ? (
                        <div><Text type="secondary" style={{ fontSize: 12 }}>处理建议：{problem.suggestion}</Text></div>
                      ) : null}
                    </li>
                  ))}
                </ul>
              ) : (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {editTarget.evidence || '该提议未记录问题原文（由旧版本生成）。请到「增强提议」页签重新生成提议；「运行质检」只刷新质检列表，不会更新已生成的提议。'}
                </Text>
              )}
            </div>

            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>建议改为</Text>
              <pre style={MODAL_VALUE}>{formatValue(editTarget.proposed)}</pre>
              {(editTarget.ruleIds || []).map((ruleId) => {
                const rule = ruleMetaOf(ruleId);
                return rule && rule.suggestion ? (
                  <div key={ruleId}>
                    <Text type="secondary" style={{ fontSize: 12 }}>{ruleId} 建议：{rule.suggestion}</Text>
                  </div>
                ) : null;
              })}
              {editTarget.evidence ? (
                <div><Text type="secondary" style={{ fontSize: 12 }}>依据：{editTarget.evidence}</Text></div>
              ) : null}
            </div>

            <div style={MODAL_SECTION}>
              <Text style={MODAL_LABEL}>编辑建议值</Text>
              <Input.TextArea
                rows={5}
                value={editText}
                onChange={(event) => setEditText(event.target.value)}
                placeholder={ARRAY_FIELDS.has(editTarget.field) || Array.isArray(editTarget.proposed) ? '每行一个值' : '输入新的值'}
              />
              <Text type="secondary" style={{ fontSize: 12 }}>
                人工改写值会绕过自动阈值；应用后复检仍不满足规则的问题会继续上报。
              </Text>
            </div>
          </div>
        ) : null}
      </Modal>

      <Modal
        open={ignoreOpen}
        title="质量豁免（带审计）"
        width={880}
        footer={null}
        onCancel={() => setIgnoreOpen(false)}
        destroyOnClose
      >
        <Paragraph type="secondary" style={{ fontSize: 12 }}>
          豁免只影响质检结果与发布门禁，不修改源表与规则注册表；撤销后立即恢复。
          规则级作用于整条规则，单条 finding 只作用于指定指纹；新增与撤销都会写入审计流水。
        </Paragraph>
        <Tabs
          size="small"
          items={[
            {
              key: 'rule',
              label: `规则级（${(ignoreStore?.entries || []).filter((entry) => entry.kind === 'rule').length}）`,
              children: (
                <>
                  <Space wrap style={{ marginBottom: 10 }}>
                    <Select
                      style={{ width: 250 }}
                      showSearch
                      optionFilterProp="label"
                      placeholder={scan ? '选择规则' : '请先运行质检以加载规则'}
                      value={ignoreRuleId}
                      onChange={setIgnoreRuleId}
                      options={(scan?.rules || []).map((rule) => ({
                        value: rule.id,
                        label: `${rule.id} ${rule.title}（${rule.severity}）`,
                      }))}
                    />
                    <Input style={{ width: 180 }} placeholder="原因（必填）" value={ignoreReason} onChange={(event) => setIgnoreReason(event.target.value)} />
                    <Input style={{ width: 140 }} placeholder="备注（可选）" value={ignoreNote} onChange={(event) => setIgnoreNote(event.target.value)} />
                    <Input style={{ width: 120 }} placeholder="操作人（可选）" value={ignoreOperator} onChange={(event) => setIgnoreOperator(event.target.value)} />
                    <Input style={{ width: 170 }} placeholder="到期（可选，2026-12-31）" value={ignoreExpiresAt} onChange={(event) => setIgnoreExpiresAt(event.target.value)} />
                    <Button type="primary" loading={ignoreBusy} disabled={readOnly} onClick={() => void submitIgnore()}>新增豁免</Button>
                  </Space>
                  <Table
                    size="small"
                    rowKey="ruleId"
                    pagination={false}
                    dataSource={(ignoreStore?.entries || []).filter((entry) => entry.kind === 'rule')}
                    locale={{ emptyText: '暂无规则级豁免' }}
                    columns={[
                      { title: '规则', dataIndex: 'ruleId', width: 70 },
                      { title: '规则码', dataIndex: 'code', width: 190 },
                      { title: '原因', dataIndex: 'reason' },
                      { title: '操作人', dataIndex: 'operator', width: 90 },
                      { title: '到期', dataIndex: 'expiresAt', width: 130, render: (value: string | null) => value || '长期' },
                      {
                        title: '', width: 70,
                        render: (_: unknown, record: QualityIgnoreEntry) => (
                          <Button size="small" type="link" disabled={readOnly} onClick={() => void revokeIgnore(record)}>撤销</Button>
                        ),
                      },
                    ]}
                  />
                </>
              ),
            },
            {
              key: 'finding',
              label: `单条 finding（${(ignoreStore?.entries || []).filter((entry) => entry.kind === 'finding').length}）`,
              children: (
                <>
                  <Paragraph type="secondary" style={{ fontSize: 11 }}>
                    在质检列表点击行末「豁免」新增；操作人沿用下方字段留空记匿名。
                    指纹随目标定位变化会失配，届时该豁免自动失效并在质检结果中提示。
                  </Paragraph>
                  <Table
                    size="small"
                    rowKey="findingId"
                    pagination={false}
                    dataSource={(ignoreStore?.entries || []).filter((entry) => entry.kind === 'finding')}
                    locale={{ emptyText: '暂无单条豁免' }}
                    columns={[
                      { title: '规则', dataIndex: 'ruleId', width: 70 },
                      { title: '指纹', dataIndex: 'findingId', width: 150 },
                      { title: '目标', dataIndex: 'target', width: 150, render: (value: QualityIgnoreEntry['target']) => (value ? targetLabel(value) : '—') },
                      { title: '问题', dataIndex: 'message', ellipsis: true },
                      { title: '原因', dataIndex: 'reason', ellipsis: true },
                      { title: '操作人', dataIndex: 'operator', width: 90 },
                      { title: '到期', dataIndex: 'expiresAt', width: 110, render: (value: string | null) => value || '长期' },
                      {
                        title: '', width: 70,
                        render: (_: unknown, record: QualityIgnoreEntry) => (
                          <Button size="small" type="link" disabled={readOnly} onClick={() => void revokeFindingIgnore(record)}>撤销</Button>
                        ),
                      },
                    ]}
                  />
                </>
              ),
            },
          ]}
        />
        <Paragraph type="secondary" style={{ fontSize: 11, marginTop: 12, marginBottom: 4 }}>审计流水（最近 10 条）</Paragraph>
        <Table
          size="small"
          rowKey={(item) => `${item.at}|${item.action}|${item.ruleId}|${item.findingId || ''}`}
          pagination={false}
          dataSource={(ignoreStore?.audit || []).slice(-10).reverse()}
          locale={{ emptyText: '暂无审计记录' }}
          columns={[
            { title: '时间', dataIndex: 'at', width: 175 },
            {
              title: '动作', dataIndex: 'action', width: 110,
              render: (value: string) => {
                const isFinding = value.indexOf('ignore.finding.') === 0;
                const added = value.indexOf('.added') > 0;
                return (
                  <Tag color={added ? (isFinding ? 'geekblue' : 'purple') : 'default'}>
                    {isFinding ? '单条' : '规则'}{added ? '新增' : '撤销'}
                  </Tag>
                );
              },
            },
            {
              title: '对象', width: 170,
              render: (_: unknown, item: QualityIgnoreAudit) => item.findingId || item.ruleId,
            },
            { title: '原因', dataIndex: 'reason' },
            { title: '操作人', dataIndex: 'operator', width: 90 },
          ]}
        />
      </Modal>

      <Modal
        open={!!findingTarget}
        title="单条 finding 豁免（带审计）"
        okText="确认豁免"
        cancelText="取消"
        confirmLoading={findingBusy}
        onOk={() => void submitFindingIgnore()}
        onCancel={() => setFindingTarget(null)}
        destroyOnClose
      >
        {findingTarget ? (
          <div>
            <Paragraph type="secondary" style={{ fontSize: 12 }}>
              {findingTarget.ruleId} · {targetLabel(findingTarget.target)} · {findingTarget.message}
            </Paragraph>
            <Paragraph code style={{ fontSize: 11 }}>指纹 {findingTarget.id}</Paragraph>
            <Space direction="vertical" style={{ width: '100%' }} size={6}>
              <Input placeholder="原因（必填）" value={findingReason} onChange={(event) => setFindingReason(event.target.value)} />
              <Input placeholder="备注（可选）" value={findingNote} onChange={(event) => setFindingNote(event.target.value)} />
              <Input placeholder="到期（可选，2026-12-31）" value={findingExpiresAt} onChange={(event) => setFindingExpiresAt(event.target.value)} />
            </Space>
            <Text type="secondary" style={{ fontSize: 11 }}>
              操作人沿用质量豁免弹窗中的「操作人」，留空记匿名；指纹随目标定位变化会失配，届时豁免自动失效并提示。
            </Text>
          </div>
        ) : null}
      </Modal>
    </div>
  );
}

export default QualityPipelinePanel;
