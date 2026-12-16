/**
 * ④ 质检报告 / ⑤ 库外评测（§6、§9）：运行参数、等价 ID 清单、运行记录（可选两次对比），
 * 以及报告页签：易混淆 ID 对、相似度分布（总览）、留一法、离群文本、库外评测
 */
import { useEffect, useMemo, useState } from 'react';
import { PlayCircleOutlined, UploadOutlined } from '@ant-design/icons';
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Divider,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Table,
  Tabs,
  Tag,
  Tooltip,
  Typography,
  Upload,
} from 'antd';
import { message } from '@/utils/antdStatic';
import {
  cancelTask,
  createRun,
  getRun,
  putEquivalence,
  suggestEquivalence,
  type Aggregate,
  type EquivalenceSuggestion,
  type RunDetail,
  type RunHeadlineLoo,
  type RunListItem,
  type RunParams,
  type TaskConfig,
  type TaskDetail,
  type VectorQaEnv,
} from '@/api/vectorQa';
import { checkTabItems } from './CheckReport';
import EvaluatePanel from './EvaluatePanel';
import HelpLabel from './HelpLabel';
import RunCompare from './RunCompare';
import { INTENT_COLUMNS } from './IntentCard';
import { AGGREGATE_LABELS, fmtTime, paramsText, pct, RUN_STATUS } from './lib';

/** 运行参数的悬停说明 */
const HELP = {
  aggregate: (
    <>
      一个 ID 有多条候选文本，先汇总成一个分数再按 ID 排名。
      <br />最高分：取该 ID 最相近那条文本的相似度；
      <br />前 k 名平均：取该 ID 最相近的 k 条文本的平均相似度（不足 k 条按实有条数）；
      <br />投票：看全部候选里最相近的 k 条，各 ID 占几条（票数相同再比最高分）
    </>
  ),
  aggregateK: '「前 k 名平均」取每个 ID 最相近的几条文本求平均；「投票」看全部候选中最相近的几条。与「前 k 名召回的 k」无关',
  topK: '正确 ID 排在前 k 名以内即算召回，用于「前 k 名召回」指标；不影响第一名准确率和误判判定',
  library:
    '库外评测时，测试集的查询在这些字段的文本里检索；「完全相同文本」检查也在这些字段和查询字段的文本里找跨 ID 相同的文本。不影响留一法：留一法只在各查询字段的本列内比较',
  query: (
    <>
      库内质检用列内留一法：该列每条文本依次作查询，候选是同一列里的其余文本（不含查询自身），看排第一的是不是它自己的 ID。
      <br />勾选多个字段时每列单独算一份结果，在「留一法」页签按列名切换。
      <br />只有配置了分隔符的字段可选：整格只算一条文本的列，留出这一条后本 ID 在本列就没有文本了，无法评测
    </>
  ),
  pairWrongRate: '易混淆 ID 对中，某一方的查询有这么大比例被判给对方（含无法区分），这对就列为「必须处理」；只用于库内质检',
  pairLowMargin: '没有误判的 ID 对中，判对查询的领先幅度落在全部判对查询中最低的这个比例内，列为「酌情处理」；设为 0 不列。只用于库内质检',
  idLowAccuracy: '留一法「按 ID 看」的分级：查询全部判错为「全错」；有判对的、但判对比例低于这个值为「准确率偏低」；其余有错的为「部分错」。只影响分级，不影响准确率等指标',
  outlierStrong: (
    <>
      离群文本：一条文本与其他 ID 某条文本的相似度，高过与本 ID 其他文本的最高相似度，差值 = 其他 ID 最高分 − 本 ID 最高分。
      <br />差值达到这个值列为「明显」，最可能是写偏或放错了 ID
    </>
  ),
  outlierMedium: '差值达到这个值（但不到「明显」）列为「较明显」，其余离群文本为「轻微」；不能大于「明显」的值',
  equivalence: '开启后，判给等价 ID 清单中同组的 ID 也算正确，留一法和库外评测都生效；需先在下方「等价 ID 清单」上传',
  excludeNonIntent: (
    <>
      开启后，非意图节点（意图标记列的取值不是意图取值的 ID，含空值）既不作查询也不作候选，库内质检各项和库外评测都只看意图节点；
      期望 ID 都是非意图节点的测试样本记为无法评测、单独计数，不算误判。
      <br />意图标记列与取值在「字段配置」中设置，向量化后仍可修改；相似度矩阵只由未开启此项的库内质检生成
    </>
  ),
};

/** 与 tools/vector-qa/checks.js normalizeRunParams 的默认值一致 */
function defaultParams(config: TaskConfig | null): RunParams {
  const fields = config ? config.fields : [];
  return {
    aggregate: 'max',
    aggregateK: 3,
    topK: 5,
    libraryFields: fields.filter((f) => f.inLibrary).map((f) => f.column),
    queryFields: fields.filter((f) => f.asQuery && f.separators.length).map((f) => f.column),
    useEquivalence: false,
    excludeNonIntent: !!config?.intentColumn,
    minQueries: null,
    minTextLength: 8,
    thinFields: fields.filter((f) => !f.asQuery).map((f) => f.column),
    pairWrongRatePct: 50,
    pairLowMarginPct: 5,
    idLowAccuracyPct: 50,
    outlierStrongGap: 0.1,
    outlierMediumGap: 0.05,
  };
}

/** 选中运行的详情；version 变化（状态 / 进度）时重新读取 */
function useRunDetail(taskId: string, runId: string | null, version: string): RunDetail | null {
  const [detail, setDetail] = useState<RunDetail | null>(null);
  useEffect(() => {
    if (!runId) { setDetail(null); return; }
    let alive = true;
    getRun(taskId, runId)
      .then((d) => { if (alive) setDetail(d); })
      .catch(() => { if (alive) setDetail(null); });
    return () => { alive = false; };
  }, [taskId, runId, version]);
  return detail && detail.runId === runId ? detail : null;
}

function latestRun(runs: RunListItem[], type: 'check' | 'evaluate'): string | null {
  const ofType = runs.filter((r) => r.type === type);
  const done = ofType.filter((r) => r.status === 'done');
  const pick = (done.length ? done : ofType)[(done.length ? done : ofType).length - 1];
  return pick ? pick.runId : null;
}

/** 运行记录的核心指标：库内质检每个查询列一行；库外评测与早于列内留一法的库内质检只有一份 */
function HeadlineCell({ run }: { run: RunListItem }) {
  const h = run.headline;
  if (!h) return <>—</>;
  const line = (x: Pick<RunHeadlineLoo, 'accuracy' | 'topkRecall' | 'indistinguishableRate'>) =>
    `${pct(x.accuracy)} / ${pct(x.topkRecall)} / ${pct(x.indistinguishableRate)}`;
  if (h.loo) {
    return (
      <Space direction="vertical" size={0}>
        {h.loo.map((l) => <span key={l.column}><Typography.Text type="secondary">{l.column}：</Typography.Text>{line(l)}</span>)}
      </Space>
    );
  }
  const flat = line({ accuracy: h.accuracy ?? null, topkRecall: h.topkRecall ?? null, indistinguishableRate: h.indistinguishableRate ?? null });
  if (run.type === 'evaluate') return <>{flat}</>;
  return (
    <Tooltip title="早于列内留一法的运行：查询在全部候选库文本里比较（跨列），与新运行不可直接对比">
      <span>{flat} <Typography.Text type="secondary">（旧版跨列）</Typography.Text></span>
    </Tooltip>
  );
}

/** 按同名生成的结果：生成了几组、跳过几组；没有可生成的组时说明原因（输入框内容不变） */
function SuggestionResult({ s }: { s: EquivalenceSuggestion }) {
  if (!s.groups.length) {
    return (
      <Alert
        type="warning"
        showIcon
        message={s.sameName ? `同名组 ${s.sameName} 个，去掉非意图节点后都不足 2 个 ID，没有可生成的等价组` : '没有功能名称相同的 ID，没有可生成的等价组'}
        description={
          s.sameName
            ? '这些同名组每组至多 1 个意图节点（多为非意图节点照抄了意图节点的内容）。开启「排除非意图节点」运行时它们本就不参与，不需要等价清单；不排除时可取消「跳过非意图节点」再生成。输入框内容未改动。'
            : '输入框内容未改动。'
        }
      />
    );
  }
  const skipped = s.excludeNonIntent && s.skipped ? `，跳过 ${s.skipped} 组（去掉非意图节点后不足 2 个 ID）` : '';
  return (
    <Alert
      type="info"
      showIcon
      message={`已按同名生成 ${s.groups.length} 组${skipped}，已填入下方。名称相同不一定等价，请核对后保存`}
      description={
        <div style={{ maxHeight: 160, overflow: 'auto' }}>
          {s.groups.map((g) => (
            <div key={g.name}><Typography.Text strong>{g.name}</Typography.Text>：{g.ids.join('；')}</div>
          ))}
        </div>
      }
    />
  );
}

interface Props {
  task: TaskDetail;
  env: VectorQaEnv | null;
  tab: string;
  onTabChange: (key: string) => void;
  onChanged: () => void;
}

export default function ReportPanel({ task, env, tab, onTabChange, onChanged }: Props) {
  const runs = task.runs || [];
  const ready = task.status === 'ready';
  const activeRuns = task.activity?.runs || [];
  const runActivity = new Map(activeRuns.map((a) => [a.runId, a]));
  const columns = (task.config?.fields || []).map((f) => ({ label: f.column, value: f.column }));
  // 列内留一法：只有配置了分隔符的字段能作查询
  const queryColumns = (task.config?.fields || []).filter((f) => f.separators.length).map((f) => f.column);
  const tsName = (tsId: string | null) => (task.testsets || []).find((s) => s.tsId === tsId)?.fileName || tsId || '—';

  const [params, setParams] = useState<RunParams>(() => defaultParams(task.config));
  const [checkRunId, setCheckRunId] = useState<string | null>(() => latestRun(runs, 'check'));
  const [evalRunId, setEvalRunId] = useState<string | null>(() => latestRun(runs, 'evaluate'));
  const [starting, setStarting] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [comparing, setComparing] = useState(false);
  const [eqOpen, setEqOpen] = useState(false);
  const [eqText, setEqText] = useState('');
  const [eqFileName, setEqFileName] = useState('');
  const [eqSaving, setEqSaving] = useState(false);
  const [eqSkipNonIntent, setEqSkipNonIntent] = useState(false);
  const [eqSuggesting, setEqSuggesting] = useState(false);
  const [eqSuggestion, setEqSuggestion] = useState<EquivalenceSuggestion | null>(null);

  // 运行被删除 / 首次出现时补上默认选择
  useEffect(() => {
    if (!checkRunId || !runs.some((r) => r.runId === checkRunId)) setCheckRunId(latestRun(runs, 'check'));
    if (!evalRunId || !runs.some((r) => r.runId === evalRunId)) setEvalRunId(latestRun(runs, 'evaluate'));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [runs]);

  const versionOf = (runId: string | null) => {
    const r = runs.find((x) => x.runId === runId);
    const a = runId ? runActivity.get(runId) : undefined;
    return `${r ? r.status : ''}|${a && a.progress ? a.progress.done : ''}`;
  };
  const checkRun = useRunDetail(task.taskId, checkRunId, versionOf(checkRunId));
  const evalRun = useRunDetail(task.taskId, evalRunId, versionOf(evalRunId));

  const patch = (p: Partial<RunParams>) => setParams((x) => ({ ...x, ...p }));

  const start = () => {
    setStarting(true);
    createRun(task.taskId, params)
      .then((r) => {
        message.success(r.position > 0 ? `已加入质检队列，前面还有 ${r.position} 个运行` : '已开始库内质检');
        setCheckRunId(r.runId);
        if (tab === 'oos') onTabChange('distribution');
      })
      .catch((e) => message.error(`无法发起质检：${(e as Error).message}`))
      .finally(() => { setStarting(false); onChanged(); });
  };

  const cancelAll = () => {
    setCancelling(true);
    cancelTask(task.taskId)
      .then((r) => message.success(`已取消：质检 ${r.runs} 个，测试集向量化 ${r.testsets} 个`))
      .catch((e) => message.error(`取消失败：${(e as Error).message}`))
      .finally(() => { setCancelling(false); onChanged(); });
  };

  const saveEquivalence = (text: string, fileName: string) => {
    setEqSaving(true);
    putEquivalence(task.taskId, text, fileName)
      .then((r) => {
        message.success(r.equivalence ? `已保存等价 ID 清单：${r.equivalence.groups} 组` : '已清除等价 ID 清单');
        r.warnings.forEach((w) => message.warning(w));
        if (!r.equivalence) patch({ useEquivalence: false });
        setEqOpen(false);
      })
      .catch((e) => message.error(`保存失败：${(e as Error).message}`))
      .finally(() => { setEqSaving(false); onChanged(); });
  };

  const openEquivalence = () => {
    setEqText('');
    setEqFileName('');
    setEqSuggestion(null);
    setEqSkipNonIntent(!!task.config?.intentColumn && !!params.excludeNonIntent);
    setEqOpen(true);
  };

  /** 按同名生成候选清单：有可用的组时替换输入框内容，没有时保留原内容并说明原因 */
  const suggestByName = () => {
    setEqSuggesting(true);
    suggestEquivalence(task.taskId, eqSkipNonIntent)
      .then((r) => {
        setEqSuggestion(r);
        if (!r.groups.length) return;
        setEqText(r.text);
        setEqFileName('');
      })
      .catch((e) => message.error(`生成失败：${(e as Error).message}`))
      .finally(() => setEqSuggesting(false));
  };

  const selectRun = (r: RunListItem) => {
    if (r.type === 'evaluate') { setEvalRunId(r.runId); onTabChange('oos'); }
    else { setCheckRunId(r.runId); if (tab === 'oos') onTabChange('distribution'); }
  };

  /** 旧运行的查询字段可能没有分隔符（早于列内留一法），套用时去掉；去掉后为空则用默认 */
  const applyParams = (r: RunListItem) => {
    const base = defaultParams(task.config);
    const queryFields = r.params.queryFields.filter((c) => queryColumns.includes(c));
    const dropped = r.params.queryFields.filter((c) => !queryColumns.includes(c));
    // 旧运行没有 excludeNonIntent（当时不排除）；现在没有意图标记列时不能开启
    const excludeNonIntent = !!task.config?.intentColumn && !!r.params.excludeNonIntent;
    setParams({ ...base, ...r.params, queryFields: queryFields.length ? queryFields : base.queryFields, excludeNonIntent });
    if (dropped.length) message.info(`已套用这次运行的参数；查询字段「${dropped.join('、')}」未配置分隔符，不能做列内留一法，已去掉`);
    else message.info('已套用这次运行的参数');
  };

  const compareRuns = useMemo(() => {
    const picked = runs.filter((r) => selected.includes(r.runId));
    return picked.length === 2 ? ([picked[0], picked[1]] as [RunListItem, RunListItem]) : null;
  }, [runs, selected]);
  const selectedType = runs.find((r) => r.runId === selected[0])?.type;

  const eqBusy = activeRuns.length > 0;
  const gapInvalid = (params.outlierMediumGap ?? 0) > (params.outlierStrongGap ?? Infinity);
  const eq = task.equivalence;
  const intentColumn = task.config?.intentColumn || '';
  const intent = task.preview?.intent;
  // 表头有「是否为意图」但字段配置没选（早于意图设置的任务）时也显示开关，提示去字段配置设置
  const intentHeaderUnset = !intentColumn && !!task.sheets.find((x) => x.name === task.config?.sheet)?.headers.some((h) => INTENT_COLUMNS.includes(h));
  // 开启「排除非意图节点」后不生效的等价组（组内意图节点不足 2 个）；只用与当前意图设置一致的缓存
  const eqIntent = eq?.intent && intentColumn && eq.intent.column === intentColumn
    && JSON.stringify(eq.intent.values) === JSON.stringify(task.config?.intentValues || []) ? eq.intent : null;
  const eqIneffective = eq && eqIntent ? eq.groups - eqIntent.effectiveGroups : 0;
  const eqIneffectiveText = eq && eqIneffective
    ? (eqIneffective === eq.groups ? `排除非意图节点后全部 ${eq.groups} 组不生效` : `排除非意图节点后 ${eq.groups} 组中有 ${eqIneffective} 组不生效`)
    : '';

  const tabItems = [
    ...checkTabItems(task.taskId, checkRun),
    {
      key: 'oos',
      label: '库外评测',
      children: <EvaluatePanel task={task} env={env} params={params} run={evalRun} onSelectRun={setEvalRunId} onChanged={onChanged} />,
    },
  ];

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      {!ready && <Alert type="info" showIcon message="任务向量生成（状态为「向量已生成」）后才能质检和评测" />}

      <Card size="small" title="运行参数（库内质检与库外评测共用）">
        <Form layout="inline" style={{ rowGap: 12 }}>
          <Form.Item label={<HelpLabel label="按 ID 汇总" help={HELP.aggregate} />}>
            <Select
              style={{ width: 140 }}
              value={params.aggregate}
              options={(Object.keys(AGGREGATE_LABELS) as Aggregate[]).map((k) => ({ value: k, label: AGGREGATE_LABELS[k] }))}
              onChange={(v: Aggregate) => patch({ aggregate: v })}
            />
          </Form.Item>
          {params.aggregate !== 'max' && (
            <Form.Item label={<HelpLabel label="汇总 k" help={HELP.aggregateK} />}>
              <InputNumber min={1} max={50} precision={0} value={params.aggregateK} onChange={(v) => patch({ aggregateK: v ?? 3 })} />
            </Form.Item>
          )}
          <Form.Item label={<HelpLabel label="前 k 名召回的 k" help={HELP.topK} />}>
            <InputNumber min={1} max={50} precision={0} value={params.topK} onChange={(v) => patch({ topK: v ?? 5 })} />
          </Form.Item>
          <Form.Item label={<HelpLabel label="候选库字段（库外评测）" help={HELP.library} />}>
            <Checkbox.Group options={columns} value={params.libraryFields} onChange={(v) => patch({ libraryFields: v as string[] })} />
          </Form.Item>
          <Form.Item label={<HelpLabel label="查询字段（列内留一法）" help={HELP.query} />}>
            {queryColumns.length ? (
              <Checkbox.Group
                options={columns.map((c) => {
                  const ok = queryColumns.includes(c.value);
                  return { value: c.value, disabled: !ok, label: ok ? c.label : <Tooltip title="未配置分隔符，整格只算一条文本，无法做列内留一法">{c.label}</Tooltip> };
                })}
                value={params.queryFields}
                onChange={(v) => patch({ queryFields: v as string[] })}
              />
            ) : (
              <Typography.Text type="warning">没有配置分隔符的字段，无法做列内留一法：请「复制为新任务」并为作查询的字段配置分隔符</Typography.Text>
            )}
          </Form.Item>
          <Form.Item label={<HelpLabel label="使用等价 ID 清单" help={HELP.equivalence} />}>
            <Space>
              <Tooltip title={eq ? '' : '尚未上传等价 ID 清单'}>
                <Switch checked={params.useEquivalence} disabled={!eq} onChange={(v) => patch({ useEquivalence: v })} />
              </Tooltip>
              {params.useEquivalence && params.excludeNonIntent && eqIneffectiveText && (
                <Tooltip title="组内的意图节点不足 2 个：排除非意图节点后，这些组里没有可以互相算对的 ID">
                  <Typography.Text type="warning">{eqIneffectiveText}</Typography.Text>
                </Tooltip>
              )}
            </Space>
          </Form.Item>
          {(intentColumn || intentHeaderUnset) && (
            <Form.Item label={<HelpLabel label="排除非意图节点" help={HELP.excludeNonIntent} />}>
              <Space>
                <Tooltip title={intentColumn ? '' : '尚未在「字段配置」中选择意图标记列'}>
                  <Switch checked={!!params.excludeNonIntent} disabled={!intentColumn} onChange={(v) => patch({ excludeNonIntent: v })} />
                </Tooltip>
                {intentColumn && intent ? (
                  <Typography.Text type="secondary">
                    {intent.column} = {intent.values.join('、')}：非意图节点 {intent.nonIntentIds} 个 ID{intent.nonIntentTexts !== null ? ` / ${intent.nonIntentTexts} 条文本` : ''}
                  </Typography.Text>
                ) : (
                  !intentColumn && <Typography.Text type="secondary">请先到「字段配置」选择意图标记列与取值并保存</Typography.Text>
                )}
              </Space>
            </Form.Item>
          )}
        </Form>
        <Divider orientation="left" plain style={{ margin: '12px 0' }}>
          <Typography.Text type="secondary">分级阈值（只用于库内质检报告的分级）</Typography.Text>
        </Divider>
        <Form layout="inline" style={{ rowGap: 12 }}>
          <Form.Item label={<HelpLabel label="ID 对·必须处理：一方出错 ≥" help={HELP.pairWrongRate} />}>
            <InputNumber
              min={1}
              max={100}
              precision={1}
              addonAfter="%"
              style={{ width: 120 }}
              value={params.pairWrongRatePct}
              onChange={(v) => patch({ pairWrongRatePct: v ?? 50 })}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="ID 对·酌情处理：领先幅度最低" help={HELP.pairLowMargin} />}>
            <InputNumber
              min={0}
              max={50}
              precision={1}
              addonAfter="%"
              style={{ width: 120 }}
              value={params.pairLowMarginPct}
              onChange={(v) => patch({ pairLowMarginPct: v ?? 5 })}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="留一法·准确率偏低 <" help={HELP.idLowAccuracy} />}>
            <InputNumber
              min={1}
              max={100}
              precision={1}
              addonAfter="%"
              style={{ width: 120 }}
              value={params.idLowAccuracyPct}
              onChange={(v) => patch({ idLowAccuracyPct: v ?? 50 })}
            />
          </Form.Item>
          <Form.Item label={<HelpLabel label="离群·明显：差值 ≥" help={HELP.outlierStrong} />}>
            <InputNumber
              min={0}
              max={2}
              step={0.01}
              precision={3}
              style={{ width: 100 }}
              value={params.outlierStrongGap}
              onChange={(v) => patch({ outlierStrongGap: v ?? 0.1 })}
            />
          </Form.Item>
          <Form.Item
            label={<HelpLabel label="离群·较明显：差值 ≥" help={HELP.outlierMedium} />}
            validateStatus={gapInvalid ? 'error' : undefined}
            help={gapInvalid ? '不能大于「明显」的差值' : undefined}
          >
            <InputNumber
              min={0}
              max={2}
              step={0.01}
              precision={3}
              style={{ width: 100 }}
              value={params.outlierMediumGap}
              onChange={(v) => patch({ outlierMediumGap: v ?? 0.05 })}
            />
          </Form.Item>
        </Form>
        <Space style={{ marginTop: 12 }} wrap>
          <Button type="primary" icon={<PlayCircleOutlined />} loading={starting} disabled={!ready || gapInvalid} onClick={start}>
            发起库内质检
          </Button>
          <Button onClick={() => setParams(defaultParams(task.config))}>恢复默认参数</Button>
          {activeRuns.length > 0 && (
            <Popconfirm title="取消本任务所有排队和运行中的作业？" description="包括质检运行和测试集的查询向量化" onConfirm={cancelAll}>
              <Button danger loading={cancelling}>取消排队 / 运行中的作业</Button>
            </Popconfirm>
          )}
        </Space>
      </Card>

      <Card
        size="small"
        title="等价 ID 清单"
        extra={
          <Space>
            <Tooltip title={eqBusy ? '有质检正在排队或运行，结束后再修改' : ''}>
              <Button size="small" icon={<UploadOutlined />} disabled={!ready || eqBusy} onClick={openEquivalence}>
                {eq ? '替换' : '上传'}
              </Button>
            </Tooltip>
            {eq && (
              <Popconfirm title="清除等价 ID 清单？" onConfirm={() => saveEquivalence('', '')}>
                <Button size="small" danger disabled={!ready || eqBusy} loading={eqSaving}>清除</Button>
              </Popconfirm>
            )}
          </Space>
        }
      >
        {eq ? (
          <Space direction="vertical" size={0}>
            <Typography.Text>
              {eq.groups} 组 · {eq.ids} 个 ID{eq.fileName ? ` · ${eq.fileName}` : ''} · 更新于 {fmtTime(eq.updatedAt)}
            </Typography.Text>
            {eqIntent && (
              <Typography.Text type={eqIneffective ? 'warning' : 'secondary'}>
                {eqIneffective
                  ? `${eqIneffectiveText}（组内意图节点不足 2 个）；不排除时全部生效`
                  : `排除非意图节点后全部 ${eq.groups} 组仍生效`}
              </Typography.Text>
            )}
            {eq.warnings.map((w) => <Typography.Text key={w} type="warning">{w}</Typography.Text>)}
          </Space>
        ) : (
          <Typography.Text type="secondary">未上传。上传后可在运行参数中选择「使用等价 ID 清单」：命中等价 ID 也算正确</Typography.Text>
        )}
      </Card>

      <Card
        size="small"
        title="运行记录"
        extra={
          <Space>
            <Typography.Text type="secondary">勾选两次同类型运行可对比</Typography.Text>
            <Button size="small" disabled={!compareRuns} onClick={() => setComparing(true)}>对比</Button>
          </Space>
        }
      >
        <Table
          size="small"
          rowKey="runId"
          dataSource={runs.slice().reverse()}
          pagination={{ pageSize: 10, hideOnSinglePage: true }}
          locale={{ emptyText: '还没有运行记录' }}
          rowSelection={{
            selectedRowKeys: selected,
            onChange: (keys) => setSelected((keys as string[]).slice(-2)),
            getCheckboxProps: (r: RunListItem) => ({
              disabled: (selected.length >= 2 && !selected.includes(r.runId)) || (!!selectedType && r.type !== selectedType) || r.status !== 'done',
            }),
          }}
          rowClassName={(r) => (r.runId === checkRunId || r.runId === evalRunId ? 'ant-table-row-selected' : '')}
          columns={[
            { title: '发起时间', dataIndex: 'createdAt', key: 'createdAt', render: (v: string) => fmtTime(v), width: 160 },
            {
              title: '类型',
              key: 'type',
              render: (_: unknown, r: RunListItem) => (r.type === 'evaluate' ? `库外评测（${tsName(r.testsetId)}）` : '库内质检'),
            },
            {
              title: '状态',
              key: 'status',
              render: (_: unknown, r: RunListItem) => {
                const a = runActivity.get(r.runId);
                const extra = a ? (a.queued ? `（前面 ${a.position} 个）` : a.progress ? `（${a.progress.done}/${a.progress.total}）` : '') : '';
                return (
                  <Tooltip title={r.error || ''}>
                    <Tag color={RUN_STATUS[r.status].color}>{RUN_STATUS[r.status].label}{extra}</Tag>
                  </Tooltip>
                );
              },
            },
            {
              title: '参数',
              key: 'params',
              render: (_: unknown, r: RunListItem) => (
                <Typography.Text style={{ maxWidth: 360 }} ellipsis={{ tooltip: paramsText(r.params, r.type, r.intent) }}>{paramsText(r.params, r.type, r.intent)}</Typography.Text>
              ),
            },
            {
              title: '第一名准确率 / 前 k 名召回 / 无法区分',
              key: 'headline',
              render: (_: unknown, r: RunListItem) => <HeadlineCell run={r} />,
            },
            {
              title: '易混淆 ID 对：必须 / 建议 / 酌情',
              key: 'pairs',
              render: (_: unknown, r: RunListItem) => {
                const h = r.headline;
                return h && h.pairsMust !== undefined ? `${h.pairsMust} / ${h.pairsSuggest} / ${h.pairsOptional}` : '—';
              },
            },
            {
              title: '',
              key: 'op',
              render: (_: unknown, r: RunListItem) => (
                <Space size={4}>
                  <Button size="small" type="link" onClick={() => selectRun(r)}>查看</Button>
                  <Button size="small" type="link" onClick={() => applyParams(r)}>套用参数</Button>
                </Space>
              ),
            },
          ]}
        />
      </Card>

      <Tabs activeKey={tab} onChange={onTabChange} items={tabItems} />

      <RunCompare runs={comparing ? compareRuns : null} testsetName={tsName} onClose={() => setComparing(false)} />

      <Modal
        open={eqOpen}
        title="等价 ID 清单"
        okText="保存"
        confirmLoading={eqSaving}
        okButtonProps={{ disabled: !eqText.trim() }}
        onOk={() => saveEquivalence(eqText, eqFileName)}
        onCancel={() => setEqOpen(false)}
      >
        <Space direction="vertical" style={{ width: '100%' }}>
          <Typography.Text type="secondary">每行一组等价的功能ID，组内用「；」「;」「，」「,」、顿号或空白分隔；只有 1 个 ID 的行会被忽略。</Typography.Text>
          <Space wrap>
            <Upload
              accept=".txt,.csv"
              showUploadList={false}
              beforeUpload={(file) => {
                file.text().then((t) => { setEqText(t); setEqFileName(file.name); setEqSuggestion(null); });
                return false;
              }}
            >
              <Button size="small" icon={<UploadOutlined />}>从文本文件读取</Button>
            </Upload>
            <Tooltip title="功能名称（去掉首尾空格）相同的 ID 生成一组，填入下方供核对；不会直接保存">
              <Button size="small" loading={eqSuggesting} onClick={suggestByName}>按同名生成</Button>
            </Tooltip>
            {intentColumn && (
              <Tooltip title="生成时跳过非意图节点：排除非意图节点运行时，组内只剩 1 个意图节点的组不起作用">
                <Checkbox checked={eqSkipNonIntent} onChange={(e) => { setEqSkipNonIntent(e.target.checked); setEqSuggestion(null); }}>
                  跳过非意图节点
                </Checkbox>
              </Tooltip>
            )}
          </Space>
          {eqSuggestion && <SuggestionResult s={eqSuggestion} />}
          <Input.TextArea rows={10} value={eqText} onChange={(e) => setEqText(e.target.value)} placeholder={'例如：\nID001；ID002\nID010；ID011；ID012'} />
          {eqFileName && <Typography.Text type="secondary">来源文件：{eqFileName}</Typography.Text>}
        </Space>
      </Modal>
    </Space>
  );
}
