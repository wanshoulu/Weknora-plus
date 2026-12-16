/**
 * AI 自动建图面板（文件导入驱动，无对话交互）
 *
 * 建图入口只有一条（导入文档），产物统一落到右侧结果抽屉（质检评分 + 明细/层级树/资源注册表 + 保存/发布），
 * 建图完成自动展开，也可从过程窗口顶部「查看图谱产物」随时重新打开：
 *   - 导入文档 → 服务端解析 → 文档体检 → 体检通过自动分块抽取（断点续跑 + 实时进度）→ 结果抽屉
 * 表格类材料不自动跑 LLM 抽取（规整表格抽取易漏列），可按需强制抽取。
 */
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Drawer, Empty, Input, Popconfirm, Popover, Progress, Select, Space, Table, Tabs, Tag, Tooltip, Typography, Upload } from 'antd';
import {
  RocketOutlined, SaveOutlined, CheckCircleOutlined, CloseCircleOutlined, ClearOutlined,
  DownloadOutlined, EyeOutlined, FileTextOutlined, InboxOutlined, ThunderboltOutlined, DeleteOutlined,
} from '@ant-design/icons';
import { message } from '@/utils/antdStatic';
import type { GraphAsset, GraphDocument, GraphTemplate, QualityScanReport, TriageResult } from '@/api/orgGraph';
import {
  validateGraph, publishGraph, saveGraph, scanQuality, exportSourceModel, loadGraph,
  parseDocument, documentTriage, extractGraph, OrgGraphApiError,
} from '@/api/orgGraph';
import { ReviewWorkbenchDrawer } from '../review/ReviewWorkbenchDrawer';
import { ReleaseGateModal } from '../review/ReleaseGateModal';
import { PublishPreviewModal } from '../review/PublishPreviewModal';
import { currentIntentTemplateDocument, extractResultToDocument, nodeDisplayName } from '../lib/graphDoc';
import { readRegistries } from '../lib/intentGraphV4';
import { ResourceRegistryPanel, type V4Registries } from '../shared/ResourceRegistryDrawer';
import { parseCsvHeaders } from '../lib/tabular';
import { ResultTreeView } from './ResultTreeView';
import { QualityCard } from './QualityPanel';

const { Text } = Typography;

interface AutoBuildPanelProps {
  asset: string;
  template: GraphTemplate | null;
  /** 全部图谱资产（面板内模板选择器数据源） */
  assets?: GraphAsset[];
  /** 面板内切换目标模板（与顶部资产选择同源同步） */
  onAssetChange?: (v: string) => void;
  /** 生成结果回调（供「编辑器精修」跳转） */
  onGenerated?: (document: GraphDocument) => void;
  /** 切换到专家编辑模式（用于审核精修） */
  onSwitchToManual?: () => void;
}

const EMPTY_DOCUMENT: GraphDocument = { nodes: [], edges: [] };

/** 建图步骤日志（替代原对话流：只读，不可交互） */
interface BuildLog {
  key: string;
  level: 'info' | 'ok' | 'warn' | 'error';
  text: string;
}

const LOG_COLOR: Record<BuildLog['level'], string> = {
  info: '#1677ff', ok: '#52c41a', warn: '#faad14', error: '#ff4d4f',
};
const LOG_TAG: Record<BuildLog['level'], string> = {
  info: '解析', ok: '完成', warn: '提示', error: '失败',
};

function arrayBufferToBase64(buf: ArrayBuffer): string {
  const bytes = new Uint8Array(buf);
  let binary = '';
  for (let i = 0; i < bytes.byteLength; i += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  }
  return btoa(binary);
}

/** 文档体检结论 → 日志行（与后端 recommendation 一一对应） */
function triageSummary(fileName: string, triage: TriageResult): { level: BuildLog['level']; lines: string[] } {
  const { profile, structure, relevance, plan, recommendation } = triage;
  const lines: string[] = [`文档体检「${fileName}」`];
  lines.push(`${profile.chars.toLocaleString()} 字符 · ${profile.lines} 行${profile.tableLikeRatio >= 0.5 ? ` · 表格特征 ${(profile.tableLikeRatio * 100).toFixed(0)}%` : ''}`);
  (structure || []).filter((s) => s.match && s.match.score >= 0.3).forEach((s) => {
    lines.push(`表格「${s.name}」${s.rows} 行 × ${s.headers.length} 列，与模板字段匹配 ${s.match!.matchedCount}/${s.match!.headerCount}`);
  });
  if (relevance?.relevant != null) {
    lines.push(`相关性：${relevance.relevant === true ? '与模板相关' : '与模板相关性低'}${relevance.contentTypes ? `（识别为 ${relevance.contentTypes}）` : ''}`);
  }
  if (recommendation.mode === 'reject') {
    lines.push('体检不通过，已拦截（0 次 LLM 调用）：');
    recommendation.reasons.forEach((r) => lines.push(`· ${r}`));
    lines.push('请更换或修复文档后重新上传。');
    return { level: 'error', lines };
  }
  lines.push(`成本预估：${plan.llmCalls} 次 LLM 调用 · 约 ${Math.max(1, Math.round(plan.estSeconds / 60))} 分钟`);
  if (recommendation.mode === 'low_relevance') {
    lines.push('内容与模板相关性低，继续抽取质量可能不佳。');
    return { level: 'warn', lines };
  }
  if (recommendation.mode === 'suggest_tabular' && !recommendation.idTree) {
    lines.push('识别为结构化表格：已跳过自动抽取（规整表格走 LLM 抽取易漏列），可点击「仍要抽取」强制运行。');
    return { level: 'warn', lines };
  }
  lines.push('体检通过，开始分块抽取。');
  return { level: 'info', lines };
}

export function AutoBuildPanel({ asset, template, assets, onAssetChange, onGenerated, onSwitchToManual }: AutoBuildPanelProps) {
  const [result, setResult] = useState<GraphDocument | null>(null);
  /** 审核工作台抽屉（质检问题 + 增强提议）与发布门禁弹窗 */
  const [reviewOpen, setReviewOpen] = useState(false);
  /** 发布前预览（质量评分 + 版本差异）→ 发布门禁；与辅助建图页同一套流程 */
  const [previewOpen, setPreviewOpen] = useState(false);
  const [gateOpen, setGateOpen] = useState(false);
  /** 结果抽屉：建图产物 + 质检 + 保存/发布（建图完成后自动展开，标题栏按钮可重开） */
  const [resultDrawerOpen, setResultDrawerOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [publishing, setPublishing] = useState(false);
  const [note, setNote] = useState('');
  const [syncedToDraft, setSyncedToDraft] = useState(false);
  /** 本次会话内已发布的版本号（结果区展示，避免重复发布） */
  const [publishedVersion, setPublishedVersion] = useState<string | null>(null);
  const [validation, setValidation] = useState<{ valid: boolean; errors: string[] } | null>(null);
  // 质检报告（/quality/scan：source / graph 两层）
  const [scan, setScan] = useState<QualityScanReport | null>(null);
  const [scanLoading, setScanLoading] = useState(false);
  const [scanError, setScanError] = useState<string | undefined>(undefined);
  // Excel 导出状态
  const [exportingSource, setExportingSource] = useState(false);
  /** 文档名称（草稿命名 + 发布时带入版本记录） */
  const [docName, setDocName] = useState('');
  // 分块抽取详细状态（右侧结果区顶部状态卡；聊天流移除后这里是唯一进度展示）
  const [extractStatus, setExtractStatus] = useState<{ name: string; completed: number; total: number; startedAt: number; phase?: string; gleanTotal?: number; failed?: boolean; error?: string } | null>(null);
  /** 解析/体检进行中（抽取有独立状态卡，不并入这里） */
  const [parsing, setParsing] = useState(false);
  /** 体检判定为表格数据而跳过自动抽取的材料（可强制抽取） */
  const [pendingTabular, setPendingTabular] = useState<{ name: string; text: string } | null>(null);
  /** 建图步骤日志 */
  const [logs, setLogs] = useState<BuildLog[]>([]);
  /** 日志滚动容器：只滚自己。用 scrollIntoView 会把外层过程窗口一起滚走，反而看不到日志 */
  const logBoxRef = useRef<HTMLDivElement>(null);
  const [, setClockTick] = useState(0);

  const addLog = useCallback((level: BuildLog['level'], text: string) => {
    setLogs((items) => [...items, { key: `log-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`, level, text }]);
  }, []);

  useEffect(() => {
    if (!extractStatus || extractStatus.failed) return;
    const timer = setInterval(() => setClockTick((t) => t + 1), 1000);
    return () => clearInterval(timer);
  }, [extractStatus]);

  useEffect(() => {
    const box = logBoxRef.current;
    if (box) box.scrollTop = box.scrollHeight;
  }, [logs]);

  // 资产切换 → 加载已有草稿（进入页面即恢复上次产物，syncedToDraft 正确标记为已同步）
  useEffect(() => {
    if (!asset) return;
    let cancelled = false;
    loadGraph(asset)
      .then((draft) => {
        if (cancelled) return;
        if (draft && Array.isArray(draft.nodes) && draft.nodes.length > 0) {
          setResult(draft);
          setDocName((draft.metadata?.name as string) || '');
          // 只有真正来自草稿的文档才标记“已同步”；active 版本/起始模板不算
          const fromDraft = draft.loaded_from ? draft.loaded_from === 'draft' : !draft.is_starter;
          setSyncedToDraft(fromDraft);
          onGenerated?.(draft);
        }
      })
      .catch(() => { /* 无草稿不报错 */ });
    return () => { cancelled = true; };
  }, [asset]);

  const nodeColumns = useMemo(() => [
    { title: '名称', dataIndex: 'name', key: 'name', ellipsis: true },
    { title: '类型', dataIndex: 'type', key: 'type', width: 140, render: (t: string) => <Tag>{t}</Tag> },
    { title: '置信度', dataIndex: 'confidence', key: 'confidence', width: 90, render: (c?: number) => (c !== undefined ? c.toFixed(2) : '-') },
    { title: '来源', dataIndex: 'source', key: 'source', width: 200, ellipsis: true },
  ], []);
  const edgeColumns = useMemo(() => [
    { title: '关系', dataIndex: 'type', key: 'type', width: 140, render: (t: string) => <Tag color="blue">{t}</Tag> },
    { title: '源', dataIndex: 'source', key: 'source', ellipsis: true },
    { title: '目标', dataIndex: 'target', key: 'target', ellipsis: true },
    { title: '置信度', dataIndex: 'confidence', key: 'confidence', width: 90, render: (c?: number) => (c !== undefined ? c.toFixed(2) : '-') },
  ], []);

  const nodeRows = useMemo(() => (result?.nodes || []).map((n, i) => ({
    key: i,
    name: nodeDisplayName(n, template || undefined),
    type: n.type,
    confidence: n.confidence,
    source: n.provenance?.sourceDoc || n.provenance?.source || '-',
  })), [result, template]);
  const edgeRows = useMemo(() => {
    const nameOf: Record<string, string> = {};
    (result?.nodes || []).forEach((n) => { nameOf[n.id] = nodeDisplayName(n, template || undefined); });
    return (result?.edges || []).map((e, i) => ({
      key: i,
      type: e.type,
      source: nameOf[e.source] || e.source,
      target: nameOf[e.target] || e.target,
      confidence: e.confidence,
    }));
  }, [result, template]);

  // ── 质检（产物写入后刷新）；独立单调 seq：新一次质检发起即废弃旧 in-flight 响应 ──
  const docSeqRef = useRef(0);
  const scanSeqRef = useRef(0);
  /** 已发起过质检的文档引用：避免同一文档重复扫描，也用于“加载草稿后自动补扫” */
  const scannedDocRef = useRef<GraphDocument | null>(null);
  const runQuality = useCallback(async (doc: GraphDocument) => {
    scannedDocRef.current = doc;
    const seq = ++scanSeqRef.current;
    setScanLoading(true);
    setScanError(undefined);
    try {
      // 结果区摘要 + 质检/增强页沿用同一份报告：取全量 findings（服务端上限 2000）
      const report = await scanQuality(asset, { document: doc, limit: 2000 });
      if (seq === scanSeqRef.current) setScan(report);
    } catch (e) {
      if (seq === scanSeqRef.current) {
        setScan(null);
        setScanError(e instanceof Error ? e.message : '质检服务暂不可用，请稍后重试');
      }
    } finally {
      if (seq === scanSeqRef.current) setScanLoading(false);
    }
  }, [asset]);

  // 结果来自草稿 / 外部写入（未经过 handleDocument）时补一次质检：
  // 否则结果区评分卡会显示"暂无可评分内容"，而「质检与增强」面板打开后自己扫描又有分数。
  useEffect(() => {
    if (!result) return;
    if (scannedDocRef.current === result) return;
    void runQuality(result);
  }, [result, runQuality]);

  // ── 产物统一出口：导入抽取完成 ──
  // 导入即重建：每次导入都用本次产物整体替换结果区，绝不与上一次结果合并。
  // 源表可能整体重编号/改层级（同一功能从 LEAF 变 CATEGORY 等），按节点 id 或
  // 「类型+名称」增量合并会把旧节点留在树里——同一 func_id 出现两个场景节点，
  // 部署时 Scene id 撞号合并（1841 行 → 1840 节点），闭合校验必然失败。
  // 宁可整份替换，也不让上一次的产物污染新结果。
  const handleDocument = useCallback((doc: GraphDocument) => {
    const replaced = Boolean(result && (result.nodes.length > 0 || result.edges.length > 0));
    const seq = ++docSeqRef.current;
    setResult(doc);
    // 新产物落地即展开结果抽屉（与旧版「对话生成后自动展开」一致）
    setResultDrawerOpen(true);
    setSyncedToDraft(false);
    setDocName('');
    if (replaced) addLog('info', '已清空上一次构建结果，按本次导入内容整体重建（导入即重建，不做增量合并）');
    onGenerated?.(doc);
    try {
      validateGraph(asset, doc)
        .then((v) => {
          if (seq !== docSeqRef.current) return;
          setValidation({ valid: v.valid, errors: [...v.asset.errors, ...v.template.errors].map((e) => e.message) });
        })
        .catch(() => { /* 校验服务不可用时不阻塞建图流程 */ });
    } catch { /* 不阻塞 */ }
    runQuality(doc);
  }, [addLog, asset, onGenerated, result, runQuality]);

  // ── 分块抽取（导入与强制抽取共用） ──
  const runExtract = useCallback(async (name: string, text: string) => {
    const startedAt = Date.now();
    setExtractStatus({ name, completed: 0, total: 0, startedAt });
    addLog('info', `开始分块抽取「${name}」…`);
    try {
      const raw = await extractGraph(asset, text, name, undefined, {
        jobId: `ej-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
        onProgress: (completed, total, phase, gleanTotal) => {
          setExtractStatus({ name, completed, total, startedAt, phase, gleanTotal });
        },
      });
      setExtractStatus(null);
      const resume = raw.resume;
      const resumeNote = resume && resume.fromCache > 0 ? `，断点续跑复用 ${resume.fromCache} 块缓存` : '';
      const failedNote = resume && resume.failed > 0 ? `；有 ${resume.failed} 个分块失败，结果可能不完整（重新上传同一文档会自动续跑补齐）` : '';
      // ID 直连建树：服务端已按功能ID/上级功能ID 严格组装完整文档，直接使用（不再按名称转换，同名功能各自保留）
      const doc = raw.document
        ? raw.document
        : template
        ? extractResultToDocument(raw, template)
        : extractResultToDocument(raw, { template_id: 'raw', template_version: '0', name: 'raw', node_types: [], edge_types: [], validation_rules: {} });
      if (doc.nodes.length === 0 && doc.edges.length === 0) {
        // 0 实体不是成功：空产物若落草稿，会把已有真实草稿盖掉
        addLog('warn', `抽取完成，但 ${resume ? resume.total : '?'} 块${resumeNote}${failedNote}均未抽出任何实体，本次不产生图谱改动。\n常见原因：内容是表格/清单类结构，文本抽取抓不到——建议补充更叙述性的材料再试。`);
        return;
      }
      const idTreeNote = raw.mode === 'id-tree'
        ? '（功能ID 外键严格组装，零 LLM、同名按 ID 消歧）'
        : raw.mode === 'path-tree'
        ? '（功能菜单路径前缀建树，零 LLM）'
        : `（${resume ? resume.total : '?'} 块${resumeNote}）${failedNote}`;
      addLog('ok', `${raw.mode === 'id-tree' ? 'ID 直连建树完成' : raw.mode === 'path-tree' ? '路径前缀建树完成' : '抽取完成'}：${doc.nodes.length} 节点 / ${doc.edges.length} 边${idTreeNote}，已写入构建结果。`);
      // 标记来源文件名，供草稿保存与审核精修时识别图谱来源
      handleDocument({ ...doc, metadata: { ...(doc.metadata || {}), sourceFileName: name } });
    } catch (e) {
      const error = e instanceof Error ? e.message : '未知错误';
      setExtractStatus({ name, completed: 0, total: 0, startedAt, failed: true, error });
      addLog('error', `抽取失败：${error}。已完成部分已缓存——重新上传同一文档将从断点续跑，无需重头抽取。`);
    }
  }, [addLog, asset, handleDocument, template]);

  // ── 导入文档：解析 → 体检 → 通过则自动分块抽取 → 写入结果区 ──
  async function handleUpload(file: File) {
    if (parsing || (extractStatus && !extractStatus.failed)) return;
    const lower = file.name.toLowerCase();
    setParsing(true);
    setPendingTabular(null);
    try {
      let text: string;
      let sheets: { name: string; headers: string[]; rows: number }[] | null = null;
      let parseNote = '';
      if (/\.(docx|pdf|xlsx|xls)$/.test(lower)) {
        const buf = await file.arrayBuffer();
        const parsed = await parseDocument(file.name, { base64: arrayBufferToBase64(buf) });
        text = parsed.text;
        sheets = parsed.sheets;
        parseNote = parsed.truncated
          ? `${parsed.format} 格式，提取 ${parsed.totalLength.toLocaleString()} 字符，超出 ${parsed.maxChars} 字符上限的部分已截断，建议拆分文档`
          : `${parsed.format} 格式，提取 ${parsed.totalLength.toLocaleString()} 字符`;
      } else {
        text = await file.text();
        parseNote = `纯文本 ${text.length.toLocaleString()} 字符`;
      }
      addLog('info', `已解析「${file.name}」（${parseNote}）`);
      if (!text.trim()) {
        addLog('error', `「${file.name}」解析后没有可用文本，请检查文档内容。`);
        return;
      }
      // CSV 纯文本没有 sheets 结构：客户端解析表头合成 sheets，让表头↔模板匹配能识别表格数据模式
      let triageSheets = sheets;
      if (!triageSheets && /\.csv$/i.test(file.name)) {
        try {
          const parsed = parseCsvHeaders(text);
          if (parsed.headers.length >= 2) triageSheets = [{ name: 'CSV', headers: parsed.headers, rows: parsed.rowCount }];
        } catch { /* 非 CSV 内容 → 走普通抽取 */ }
      }
      const triage = await documentTriage(asset, text, triageSheets);
      const summary = triageSummary(file.name, triage);
      addLog(summary.level, summary.lines.join('\n'));
      if (triage.recommendation.mode === 'reject') return;

      // 表格数据模式：不自动跑 LLM 抽取（规整表格确定性建图更稳，避免漏列白烧 token）
      // 例外：含功能ID/上级功能ID 列的表格走 ID 直连建树（/extract 服务端确定性组装），优先于表格映射
      if (triage.recommendation.mode === 'suggest_tabular' && !triage.recommendation.idTree) {
        setPendingTabular({ name: file.name, text });
        return;
      }
      await runExtract(file.name, text);
    } catch (e) {
      addLog('error', `文档处理失败：${e instanceof Error ? e.message : '未知错误'}`);
    } finally {
      setParsing(false);
    }
  }

  async function saveDraft() {
    if (!result) return;
    setSaving(true);
    try {
      // intent-graph 资产必须绑定当前模板版本（与专家建图页保存同语义）
      const nextDocument = currentIntentTemplateDocument(asset, template, result);
      // 写入图谱名称到 metadata（与 GraphBuilder 一致）
      if (docName.trim()) {
        nextDocument.metadata = { ...(nextDocument.metadata || {}), name: docName.trim() };
      }
      // 用户显式点击保存：force 绕过骤减防线（旧稿自动归档可回退）
      const res = await saveGraph(asset, nextDocument, { force: true });
      // 写回落盘后的最终摘要：后端保存时可能重建/转正源模型并改写 metadata.sourceDigest，
      // 内存文档不同步就会带着旧摘要去质检/发布，命中 G02「文档绑定摘要与当前源模型不一致」
      if (res?.sourceDigest) {
        nextDocument.metadata = { ...(nextDocument.metadata || {}), sourceDigest: res.sourceDigest };
      }
      if (res?.updatedAt) {
        nextDocument.metadata = { ...(nextDocument.metadata || {}), updated_at: res.updatedAt };
      }
      setResult(nextDocument);
      setSyncedToDraft(true);
      message.success('草稿已保存，可在图谱管理中查看');
    } catch (e) {
      message.error(e instanceof Error ? e.message : '保存失败');
    } finally {
      setSaving(false);
    }
  }

  async function publish() {
    if (!result) return;
    setPublishing(true);
    try {
      const nextDocument = currentIntentTemplateDocument(asset, template, result);
      // 写入图谱名称到 metadata（与 GraphBuilder 一致）
      if (docName.trim()) {
        nextDocument.metadata = { ...(nextDocument.metadata || {}), name: docName.trim() };
      }
      const res = await publishGraph(asset, nextDocument, note.trim());
      setResult(nextDocument);
      // 发布只写版本不写草稿：这里真实保存一次草稿，让「草稿已同步」名副其实。
      // 保存可能改写源模型摘要，同样要把最终值写回内存文档，避免后续质检再报摘要漂移。
      try {
        const saved = await saveGraph(asset, nextDocument);
        if (saved?.sourceDigest) {
          nextDocument.metadata = { ...(nextDocument.metadata || {}), sourceDigest: saved.sourceDigest };
        }
        if (saved?.updatedAt) {
          nextDocument.metadata = { ...(nextDocument.metadata || {}), updated_at: saved.updatedAt };
        }
        setResult(nextDocument);
        setSyncedToDraft(true);
      } catch { setSyncedToDraft(false); }
      if (res.pendingApproval) {
        message.success(`已提交发布审批（请求 ${res.request?.id || ''}），管理员审批通过后在图谱管理中发布生效`, 8);
      } else {
        setPublishedVersion(res.version);
        message.success(`已发布 ${res.version}，可在图谱管理中查看版本记录`);
      }
      setValidation({ valid: true, errors: [] });
      setGateOpen(false);
    } catch (e) {
      if (e instanceof OrgGraphApiError && e.code === 'ORG_GRAPH_RELEASE_GATE_BLOCKED') {
        setGateOpen(false);
        setReviewOpen(true);
        message.error('发布被门禁拦截：请先处理未结算的增强值或校验问题');
      } else {
        message.error(e instanceof Error ? e.message : '发布失败');
      }
    } finally {
      setPublishing(false);
    }
  }

  // ── 导出源表 Excel（SourceModel → 源表格式，保留原表头/列序/未知列，可再回导） ──
  async function exportSourceExcel() {
    setExportingSource(true);
    try {
      const { blob, fileName } = await exportSourceModel(asset, { scope: 'draft' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = fileName;
      a.click();
      URL.revokeObjectURL(url);
      message.success('已导出源表 Excel');
    } catch (e) {
      message.error(e instanceof Error ? e.message : '导出源表失败');
    } finally {
      setExportingSource(false);
    }
  }

  // ── 渲染：目标模板信息条（一行收纳，类型详情进 Popover） ──
  const renderTemplateBar = () => {
    if (!template) return null;
    const detail = (
      <div style={{ maxWidth: 540, maxHeight: 380, overflowY: 'auto' }}>
        <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 6 }}>节点类型（{template.node_types.length}）</div>
        <div style={{ marginBottom: 12 }}>
          {template.node_types.map((t) => {
            const required = (t.fields || []).filter((f) => f.required);
            const fieldList = (t.fields || []).map((f) => `${f.label || f.key}${f.required ? '（必填）' : ''}`).join('、');
            return (
              <Tooltip key={t.type} title={fieldList || t.type}>
                <Tag style={{ marginBottom: 4 }}>
                  {t.label || t.type}{required.length > 0 ? ` · ${required.length}必填` : ''}
                </Tag>
              </Tooltip>
            );
          })}
        </div>
        <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 6 }}>关系类型（{template.edge_types.length}）</div>
        <div>
          {template.edge_types.map((e) => {
            const endpoints = `${(e.source_types || []).join('/') || '?'} → ${(e.target_types || []).join('/') || '?'}`;
            return (
              <Tooltip key={e.type} title={`${e.type}：${endpoints}`}>
                <Tag color="blue" style={{ marginBottom: 4 }}>{e.label || e.type}</Tag>
              </Tooltip>
            );
          })}
        </div>
        <div style={{ fontSize: 11, color: '#86909c', marginTop: 10 }}>
          生成与抽取严格收敛到以上模板类型（LLM 未知类型由服务端回退）；保存 / 发布前执行双关校验。
        </div>
      </div>
    );
    return (
      <div style={{ flexShrink: 0, display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap', padding: '10px 14px', borderRadius: 12, border: '1px solid #e6ebf5', background: '#fff' }}>
        <Text strong style={{ fontSize: 13 }}>图谱</Text>
        {assets && assets.length > 0 && onAssetChange ? (
          <Select
            size="small"
            style={{ minWidth: 250 }}
            value={asset}
            onChange={onAssetChange}
            options={assets.map((a) => ({ value: a.assetId, label: `${a.name}${a.name_en ? ' / ' + a.name_en : ''}（${a.assetId}）` }))}
          />
        ) : (
          <Tag color="blue">{template.name}</Tag>
        )}
        <Popover content={detail} placement="bottomLeft" trigger="click">
          <Tag style={{ cursor: 'pointer', marginInlineEnd: 0 }} color="geekblue">
            节点类型 {template.node_types.length} · 关系类型 {template.edge_types.length}
          </Tag>
        </Popover>
        {template.description && (
          <Text type="secondary" style={{ fontSize: 12, flex: 1, minWidth: 200 }} ellipsis>{template.description}</Text>
        )}
      </div>
    );
  };

  // ── 渲染：分块抽取状态卡（结果区顶部；剩余时间按完成速率线性外推） ──
  const renderExtractStatusCard = () => {
    if (!extractStatus) return null;
    const { name, completed, total, startedAt, phase, gleanTotal, failed, error } = extractStatus;
    // 失败状态：红色失败卡（可关闭，避免一直占位）
    if (failed) {
      return (
        <div style={{
          flexShrink: 0, marginBottom: 10, padding: '12px 16px', borderRadius: 10,
          border: '1px solid #ffa39e', background: '#fff1f0',
        }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <CloseCircleOutlined style={{ color: '#ff4d4f' }} />
            <Text strong style={{ fontSize: 13, color: '#cf1322' }}>抽取失败「{name}」</Text>
            <Tag color="error">失败</Tag>
            <span style={{ flex: 1 }} />
            <Button size="small" onClick={() => setExtractStatus(null)}>关闭</Button>
          </div>
          <div style={{ marginTop: 8 }}>
            <Text style={{ fontSize: 12, color: '#cf1322' }}>{error || '未知错误'}</Text>
          </div>
          <div style={{ marginTop: 6 }}>
            <Text type="secondary" style={{ fontSize: 11 }}>已完成部分已缓存——重新上传同一文档将从断点续跑，无需重头抽取</Text>
          </div>
        </div>
      );
    }
    const fmt = (ms: number) => {
      const s = Math.max(0, Math.round(ms / 1000));
      return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
    };
    const elapsedMs = Date.now() - startedAt;
    const isGleaning = phase === 'gleaning';
    // gleaning 阶段 completed 会超过 total（onGleanDone 累加到同一计数器），分阶段计算
    const mainDone = isGleaning ? total : Math.min(completed, total);
    const gleanDone = isGleaning ? completed - total : 0;
    const mainPercent = total > 0 ? Math.min(100, Math.round((mainDone / total) * 100)) : 0;
    const etaMs = mainDone > 0 && mainDone < total ? (elapsedMs / mainDone) * (total - mainDone) : null;
    return (
      <div style={{
        flexShrink: 0, marginBottom: 10, padding: '12px 16px', borderRadius: 10,
        border: `1px solid ${isGleaning ? '#b7eb8f' : '#91caff'}`,
        background: isGleaning ? '#f6ffed' : '#f0f7ff',
      }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <FileTextOutlined style={{ color: isGleaning ? '#52c41a' : '#1677ff' }} />
          <Text strong style={{ fontSize: 13 }}>
            {isGleaning ? '补充抽取' : '分块抽取'}「{name}」
          </Text>
          <Tag color={isGleaning ? 'success' : 'processing'}>
            {total === 0
              ? '分块中…'
              : isGleaning
                ? `主抽取 ${total}/${total} 块 ✓ · 补充扫描 ${gleanDone}${gleanTotal ? `/${gleanTotal}` : ''} 块`
                : `主抽取 ${mainDone}/${total} 块`}
          </Tag>
          <span style={{ flex: 1 }} />
          <Text type="secondary" style={{ fontSize: 12 }}>
            已用时 {fmt(elapsedMs)}{etaMs != null ? ` · 预计还需 ${fmt(etaMs)}` : ''}
          </Text>
        </div>
        <Progress
          percent={isGleaning ? 100 : mainPercent}
          size="small"
          status="active"
          strokeColor={isGleaning ? '#52c41a' : '#1677ff'}
          style={{ marginTop: 8, marginBottom: 4 }}
        />
        <Text type="secondary" style={{ fontSize: 11 }}>
          {isGleaning
            ? '正在对实体不足的块进行二次补充扫描，提升召回率…'
            : '5 路并发抽取 · 已完成块实时落盘缓存，中断后重新上传同一文件将自动续跑'}
        </Text>
      </div>
    );
  };

  // ── 渲染：结果展示 Tabs（明细表格 / 层级树 / 资源注册表） ──
  const handleRegistryChange = useCallback((next: V4Registries) => {
    setResult((prev) => (prev ? { ...prev, metadata: { ...(prev.metadata || {}), v4ResourceRegistries: next } } : prev));
    setSyncedToDraft(false);
  }, []);

  const renderResultTabs = () => {
    const isV4 = template?.template_id === 'intent-graph-v4';
    const items = [
      {
        key: 'table',
        label: '明细表格',
        children: (
          <>
            <div style={{ marginBottom: 6 }}><Text strong style={{ fontSize: 13 }}>节点明细（{nodeRows.length}）</Text></div>
            <Table size="small" columns={nodeColumns} dataSource={nodeRows} pagination={{ pageSize: 6 }} />
            <div style={{ margin: '14px 0 6px' }}><Text strong style={{ fontSize: 13 }}>关系明细（{edgeRows.length}）</Text></div>
            <Table size="small" columns={edgeColumns} dataSource={edgeRows} pagination={{ pageSize: 6 }} />
          </>
        ),
      },
      {
        key: 'tree',
        label: '层级树',
        children: result && template ? <ResultTreeView document={result} template={template} height={420} /> : null,
      },
    ];
    if (isV4) {
      items.push({
        key: 'registry',
        label: '资源注册表',
        children: (
          <ResourceRegistryPanel
            registries={result ? (readRegistries(result) as unknown as V4Registries) : null}
            onChange={handleRegistryChange}
          />
        ),
      });
    }
    return <Tabs defaultActiveKey="table" items={items} />;
  };

  // ── 渲染：结果区（产物 + 质检 + 保存/发布） ──
  const renderResult = () => result ? (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8, marginBottom: 12 }}>
        <Space size={8} wrap>
          <Text strong style={{ fontSize: 14 }}>构建结果</Text>
          <Tag color="blue" style={{ borderRadius: 4 }}>{result.nodes.length} 节点</Tag>
          <Tag color="cyan" style={{ borderRadius: 4 }}>{result.edges.length} 边</Tag>
          {validation && (validation.valid
            ? <Tag color="green" icon={<CheckCircleOutlined />} style={{ borderRadius: 4 }}>双关校验通过</Tag>
            : <Tag color="orange" icon={<CloseCircleOutlined />} style={{ borderRadius: 4 }}>{validation.errors.length} 个校验问题</Tag>)}
          {syncedToDraft && <Tag color="green" style={{ borderRadius: 4 }}>草稿已同步</Tag>}
          {publishedVersion && (
            <Tooltip title="当前内容已发布为正式版本；继续修改后需重新发布">
              <Tag color="purple" icon={<RocketOutlined />} style={{ borderRadius: 4 }}>已发布 {publishedVersion}</Tag>
            </Tooltip>
          )}
        </Space>
        <Space size={8}>
          <Popconfirm
            title="清空当前结果？"
            description="清空只影响本页结果区，已保存的草稿不会被删除。"
            okText="清空"
            cancelText="取消"
            onConfirm={() => { setResult(null); setValidation(null); setScan(null); setSyncedToDraft(false); setPublishedVersion(null); setDocName(''); onGenerated?.(EMPTY_DOCUMENT); }}
          >
            <Button size="small" icon={<ClearOutlined />} disabled={saving}>清空结果</Button>
          </Popconfirm>
          <Button size="small" icon={<DownloadOutlined />} loading={exportingSource} onClick={() => void exportSourceExcel()}>导出源表</Button>
          {onSwitchToManual && (
            <Button size="small" type="primary" ghost onClick={onSwitchToManual}>进入审核精修</Button>
          )}
        </Space>
      </div>
      {validation && !validation.valid && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 12 }}
          message={`仍有 ${validation.errors.length} 个校验问题，建议处理后发布`}
          description={(
            <ul style={{ margin: 0, paddingLeft: 16, fontSize: 12 }}>
              {validation.errors.slice(0, 5).map((e, i) => <li key={i}>{e}</li>)}
              {validation.errors.length > 5 && <li>…还有 {validation.errors.length - 5} 条</li>}
            </ul>
          )}
        />
      )}
      <QualityCard
        scan={scan}
        loading={scanLoading}
        error={scanError}
        onOpen={() => setReviewOpen(true)}
        onRetry={() => result && runQuality(result)}
      />
      {renderResultTabs()}
    </div>
  ) : (
    <div style={{ height: '100%', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
      <Empty
        image={Empty.PRESENTED_IMAGE_SIMPLE}
        description={<Text type="secondary" style={{ fontSize: 12 }}>导入文件后，这里显示构建结果与质检评分</Text>}
      />
    </div>
  );

  // ── 渲染：保存/发布固定底栏（不随结果区滚动，操作动线：导入 → 质检 → 保存/发布） ──
  const renderPublishBar = () => (
    <div style={{ flexShrink: 0, borderTop: '1px solid #f0f2f7', paddingTop: 10, marginTop: 10, display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
      <Input
        size="small"
        style={{ width: 200 }}
        value={docName}
        onChange={(e) => setDocName(e.target.value)}
        placeholder="图谱名称（留空自动生成）"
        prefix={<FileTextOutlined style={{ color: '#999' }} />}
      />
      <Button icon={<SaveOutlined />} loading={saving} disabled={publishing} onClick={saveDraft}>
        {syncedToDraft ? '重新保存草稿' : '保存草稿'}
      </Button>
      <Input
        size="small"
        style={{ width: 200 }}
        value={note}
        onChange={(e) => setNote(e.target.value)}
        placeholder="发布说明（可选）"
      />
      <Button type="primary" icon={<RocketOutlined />} loading={publishing} disabled={saving} onClick={() => setPreviewOpen(true)}>
        发布为正式版本
      </Button>
      {publishedVersion && <Text type="secondary" style={{ fontSize: 11 }}>当前内容已发布为 {publishedVersion}</Text>}
    </div>
  );

  const busy = parsing || Boolean(extractStatus && !extractStatus.failed);

  return (
    <div style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', gap: 12 }}>
      {renderTemplateBar()}

      {/* ── 过程窗口：导入 / 生成入口 + 抽取进度 + 步骤日志（整块可滚动） ── */}
      <div
        className="auto-build-pane auto-build-agent-pane"
        style={{
          flex: 1, minWidth: 0, minHeight: 0, overflowY: 'auto',
          display: 'flex', flexDirection: 'column',
          padding: '12px 14px', borderRadius: 12, border: '1px solid #e6ebf5', background: '#fff',
        }}
      >
        <div style={{ flexShrink: 0, display: 'flex', alignItems: 'center', gap: 8, marginBottom: 10, flexWrap: 'wrap' }}>
          <div style={{ width: 26, height: 26, borderRadius: 7, background: 'linear-gradient(135deg, #1677ff, #722ed1)', display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 }}>
            <ThunderboltOutlined style={{ color: '#fff', fontSize: 13 }} />
          </div>
          <Text strong style={{ fontSize: 13 }}>导入文件自动建图</Text>
          <Text type="secondary" style={{ fontSize: 11 }}>解析 → 体检 → 抽取 → 质检</Text>
          <span style={{ flex: 1 }} />
          {result && (
            <Button size="small" icon={<EyeOutlined />} onClick={() => setResultDrawerOpen(true)}>
              查看图谱产物
            </Button>
          )}
        </div>

        <Upload.Dragger
          accept=".txt,.md,.csv,.docx,.pdf,.xlsx,.xls"
          multiple={false}
          showUploadList={false}
          disabled={busy}
          beforeUpload={(file) => {
            handleUpload(file as File).catch((e) => message.error(e instanceof Error ? e.message : '上传处理失败'));
            return false;
          }}
          style={{ flexShrink: 0 }}
        >
          <p className="ant-upload-drag-icon" style={{ marginBottom: 4 }}>
            <InboxOutlined style={{ color: '#1677ff', fontSize: 30 }} />
          </p>
          <p style={{ fontSize: 13, marginBottom: 2 }}>{busy ? '正在处理中，请稍候…' : '点击或拖拽文件到此处'}</p>
          <p style={{ fontSize: 11, color: '#86909c', margin: 0 }}>
            支持 txt / md / csv / docx / pdf / xlsx / xls；体检通过自动分块抽取
          </p>
        </Upload.Dragger>

        {pendingTabular && (
          <Alert
            type="warning"
            showIcon
            style={{ marginTop: 12, flexShrink: 0 }}
            message={`「${pendingTabular.name}」判定为表格数据，已跳过自动抽取`}
            description="规整表格走 LLM 抽取容易漏列；如确认要按文本抽取，可继续。"
            action={(
              <Button size="small" onClick={() => {
                const pending = pendingTabular;
                setPendingTabular(null);
                if (pending) void runExtract(pending.name, pending.text);
              }}>
                仍要抽取
              </Button>
            )}
          />
        )}

        {/* 抽取进度：结果搬进抽屉后，过程窗口是唯一常驻的进度展示位 */}
        {extractStatus && (
          <div style={{ flexShrink: 0, marginTop: 12 }}>{renderExtractStatusCard()}</div>
        )}

        {/* 步骤日志：独立滚动容器（日志再长也不会把上面的入口顶出视野） */}
        <div
          ref={logBoxRef}
          style={{ flex: '1 1 auto', minHeight: 140, marginTop: 12, overflowY: 'auto', borderTop: '1px solid #f0f2f7', paddingTop: 8 }}
        >
          {logs.length === 0 ? (
            <Text type="secondary" style={{ fontSize: 11 }}>处理日志会显示在这里。</Text>
          ) : logs.map((item) => (
            <div key={item.key} style={{ display: 'flex', gap: 6, marginBottom: 8 }}>
              <Tag color={LOG_COLOR[item.level]} style={{ flexShrink: 0, height: 20, lineHeight: '18px', fontSize: 11, marginInlineEnd: 0 }}>
                {LOG_TAG[item.level]}
              </Tag>
              <Text style={{ fontSize: 12, whiteSpace: 'pre-wrap', lineHeight: 1.6 }}>{item.text}</Text>
            </div>
          ))}
        </div>

        {logs.length > 0 && (
          <div style={{ flexShrink: 0, paddingTop: 6, borderTop: '1px solid #f0f2f7' }}>
            <Button size="small" type="text" icon={<DeleteOutlined />} onClick={() => setLogs([])} disabled={busy}>清空日志</Button>
          </div>
        )}
      </div>

      {/* ── 结果抽屉（沿用旧版形态）：产物 + 质检 + 保存/发布，底栏固定不随内容滚动 ── */}
      <Drawer
        title="图谱产物 · 质检 · 增强"
        placement="right"
        open={resultDrawerOpen}
        onClose={() => setResultDrawerOpen(false)}
        width="85vw"
        styles={{ body: { padding: 0, display: 'flex', flexDirection: 'column', height: '100%' } }}
      >
        {result && (
          <>
            <div style={{ flex: 1, minHeight: 0, overflowY: 'auto', padding: '12px 14px' }}>{renderResult()}</div>
            <div style={{ flexShrink: 0, padding: '0 14px 12px' }}>{renderPublishBar()}</div>
          </>
        )}
      </Drawer>

      <ReviewWorkbenchDrawer
        open={reviewOpen}
        asset={asset}
        document={result}
        initialScan={scan}
        onClose={() => setReviewOpen(false)}
        onChange={(next) => { setResult(next); onGenerated?.(next); }}
        onSave={saveDraft}
        onPublish={() => { setReviewOpen(false); setPreviewOpen(true); }}
      />

      <PublishPreviewModal
        open={previewOpen}
        asset={asset}
        document={result}
        template={template}
        publishing={publishing}
        onOpenQuality={() => { setPreviewOpen(false); setReviewOpen(true); }}
        onCancel={() => setPreviewOpen(false)}
        onConfirm={() => { setPreviewOpen(false); setGateOpen(true); }}
      />

      <ReleaseGateModal
        open={gateOpen}
        asset={asset}
        document={result}
        saving={saving}
        publishing={publishing}
        note={note}
        nameValue={docName}
        onNameChange={setDocName}
        onNoteChange={setNote}
        onSaveFirst={saveDraft}
        onGoFix={() => { setGateOpen(false); setReviewOpen(true); }}
        onConfirm={publish}
        onClose={() => setGateOpen(false)}
      />
    </div>
  );
}
