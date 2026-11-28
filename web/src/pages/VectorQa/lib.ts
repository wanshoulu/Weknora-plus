/** 向量质检页面的公共常量与格式化（状态文案与 routes/vector-qa.js:38 一致） */
import type { Aggregate, EquivalenceSummary, RunIntent, RunParams, RunStatus, TaskDetail, TaskStatus } from '@/api/vectorQa';

export const TASK_STATUS: Record<TaskStatus, { label: string; color: string }> = {
  uploaded: { label: '已上传', color: 'default' },
  configured: { label: '已配置', color: 'blue' },
  embedding: { label: '向量化中', color: 'processing' },
  ready: { label: '向量已生成', color: 'green' },
  failed: { label: '向量化失败', color: 'red' },
  interrupted: { label: '已中断', color: 'orange' },
};

export const RUN_STATUS: Record<RunStatus, { label: string; color: string }> = {
  queued: { label: '排队中', color: 'default' },
  running: { label: '运行中', color: 'processing' },
  done: { label: '已完成', color: 'green' },
  failed: { label: '失败', color: 'red' },
  cancelled: { label: '已取消', color: 'default' },
  interrupted: { label: '已中断', color: 'orange' },
};

export const TESTSET_STATUS: Record<string, { label: string; color: string }> = {
  embedding: { label: '查询向量化中', color: 'processing' },
  ready: { label: '可评测', color: 'green' },
  failed: { label: '失败', color: 'red' },
  interrupted: { label: '已中断', color: 'orange' },
};

export const AGGREGATE_LABELS: Record<Aggregate, string> = {
  max: '最高分',
  topkMean: '前 k 名平均',
  vote: '投票',
};

/** 6 个步骤（§9）：下标即 Steps 的 current */
export const STEPS = ['上传', '字段配置', '向量化', '质检报告', '库外评测'] as const;

/** 任务当前所处步骤：用于默认打开的步骤 */
export function defaultStep(task: TaskDetail): number {
  if (task.status === 'uploaded') return 1;
  if (task.status === 'ready') return 3;
  return 2;
}

/** 任务是否还有后台作业（向量化 / 测试集向量化 / 质检排队或运行）——决定是否每 3 秒轮询 */
export function isTaskActive(task: TaskDetail | null): boolean {
  if (!task) return false;
  if (task.status === 'embedding') return true;
  if ((task.testsets || []).some((s) => s.status === 'embedding')) return true;
  if ((task.runs || []).some((r) => r.status === 'queued' || r.status === 'running')) return true;
  const a = task.activity;
  return !!a && (!!a.embedding || a.testsets.length > 0 || a.runs.length > 0);
}

export function pct(v: number | null | undefined, digits = 1): string {
  return v === null || v === undefined ? '—' : `${(v * 100).toFixed(digits)}%`;
}

export function num(v: number | null | undefined, digits = 4): string {
  return v === null || v === undefined ? '—' : String(Number(v.toFixed(digits)));
}

export function fmtTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/** 距离 expiresAt 的剩余天数（向上取整，过期为 0） */
export function remainingDays(expiresAt: string): number {
  const ms = new Date(expiresAt).getTime() - Date.now();
  return ms > 0 ? Math.ceil(ms / 86_400_000) : 0;
}

export function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

/** 运行时排除的非意图节点，如「排除非意图节点 263 个 ID / 667 条文本（是否为意图 ≠ 是）」 */
export function intentText(intent: RunIntent): string {
  return `排除非意图节点 ${intent.nonIntentIds} 个 ID / ${intent.nonIntentTexts} 条文本（${intent.column} ≠ ${intent.values.join('、')}）`;
}

/** 运行使用的等价 ID 清单，如「（等价 ID 清单 37 组，排除非意图节点后生效 0 组）」；未使用时为空 */
export function equivalenceText(eq: EquivalenceSummary | null | undefined): string {
  if (!eq) return '';
  return `（等价 ID 清单 ${eq.groups} 组${eq.effectiveGroups !== undefined ? `，排除非意图节点后生效 ${eq.effectiveGroups} 组` : ''}）`;
}

/** 运行参数的一行摘要，用于运行记录表与报告；查询列与各项分级阈值只属于库内质检（旧运行没有阈值） */
export function paramsText(p: RunParams, type: 'check' | 'evaluate' = 'check', intent?: RunIntent | null): string {
  const parts = [
    `汇总：${AGGREGATE_LABELS[p.aggregate]}${p.aggregate === 'max' ? '' : `（k=${p.aggregateK}）`}`,
    `k=${p.topK}`,
    `候选库：${p.libraryFields.join('、')}`,
  ];
  if (type === 'check') parts.push(`查询：${p.queryFields.join('、')}`);
  if (p.useEquivalence) parts.push('使用等价ID');
  if (intent) parts.push(intentText(intent));
  else if (p.excludeNonIntent) parts.push('排除非意图节点');
  if (p.minQueries) parts.push(`N=${p.minQueries}`);
  if (type === 'check' && p.pairWrongRatePct !== undefined && p.pairLowMarginPct !== undefined) parts.push(`ID 对分级：${p.pairWrongRatePct}% / ${p.pairLowMarginPct}%`);
  if (type === 'check' && p.idLowAccuracyPct !== undefined) parts.push(`ID 体检：< ${p.idLowAccuracyPct}% 偏低`);
  if (type === 'check' && p.outlierStrongGap !== undefined && p.outlierMediumGap !== undefined) parts.push(`离群分级：${p.outlierStrongGap} / ${p.outlierMediumGap}`);
  return parts.join(' · ');
}
