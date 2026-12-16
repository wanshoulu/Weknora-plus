/**
 * ⑤ 库外评测（§6.5）：上传测试集（xlsx / csv：query、expected_ids、note），查询向量化后按当前运行参数评测，
 * 展示第一名准确率、前 k 名召回率、领先幅度、按 ID 准确率、无法区分率，以及有负样本时的拒识阈值扫描
 */
import { useState } from 'react';
import { UploadOutlined } from '@ant-design/icons';
import { Alert, Button, Descriptions, Select, Space, Table, Tag, Tooltip, Typography, Upload } from 'antd';
import { message } from '@/utils/antdStatic';
import {
  evaluateTestset,
  uploadTestset,
  type EvaluateSummary,
  type RunDetail,
  type RunParams,
  type TaskDetail,
  type TestsetSummary,
  type VectorQaEnv,
} from '@/api/vectorQa';
import JudgedDescriptions from './JudgedDescriptions';
import DetailTable from './DetailTable';
import { equivalenceText, fmtTime, num, paramsText, pct, RUN_STATUS, TESTSET_STATUS } from './lib';

interface Props {
  task: TaskDetail;
  env: VectorQaEnv | null;
  params: Partial<RunParams>;
  run: RunDetail | null;
  onSelectRun: (runId: string) => void;
  onChanged: () => void;
}

export default function EvaluatePanel({ task, env, params, run, onSelectRun, onChanged }: Props) {
  const [uploading, setUploading] = useState(false);
  const [starting, setStarting] = useState('');
  const ready = task.status === 'ready';
  const enabled = !!env && env.enabled;
  const tsActivity = new Map((task.activity?.testsets || []).map((a) => [a.tsId, a]));
  const evalRuns = (task.runs || []).filter((r) => r.type === 'evaluate').slice().reverse();
  const tsName = new Map((task.testsets || []).map((s) => [s.tsId, s.fileName]));

  const upload = (file: File) => {
    setUploading(true);
    uploadTestset(task.taskId, file)
      .then((r) => {
        message.success(`已上传 ${r.fileName}，${r.stats.rows} 条查询开始向量化${r.position > 0 ? `（前面还有 ${r.position} 个作业）` : ''}`);
        r.warnings.forEach((w) => message.warning(w));
      })
      .catch((e) => message.error(`上传失败：${(e as Error).message}`))
      .finally(() => { setUploading(false); onChanged(); });
    return false;
  };

  const evaluate = (ts: TestsetSummary) => {
    setStarting(ts.tsId);
    evaluateTestset(task.taskId, ts.tsId, params)
      .then((r) => {
        message.success(r.position > 0 ? `已加入质检队列，前面还有 ${r.position} 个运行` : '已开始评测');
        onSelectRun(r.runId);
      })
      .catch((e) => message.error(`无法开始评测：${(e as Error).message}`))
      .finally(() => { setStarting(''); onChanged(); });
  };

  const s = run && run.type === 'evaluate' && run.status === 'done' ? (run.summary as EvaluateSummary) : null;
  const best = s?.rejection?.bestF1 || null;

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Typography.Text type="secondary">
        测试集为 xlsx 或 csv，取第一个含 query 列的工作表：query（必填）、expected_ids（多个 ID 用「；」分隔，留空表示负样本）、note（选填）。
        查询用 graph-builder 当前的 embedding 向量化（只读缓存），评测使用上方的运行参数。测试集随任务一起删除。
      </Typography.Text>
      <Space>
        <Upload accept=".xlsx,.csv" showUploadList={false} beforeUpload={upload} disabled={!ready || !enabled || uploading}>
          <Tooltip title={!ready ? '任务向量生成后才能上传测试集' : !enabled ? 'graph-builder 的 embedding 未启用' : ''}>
            <Button icon={<UploadOutlined />} loading={uploading} disabled={!ready || !enabled}>上传测试集</Button>
          </Tooltip>
        </Upload>
      </Space>
      <Table
        size="small"
        rowKey="tsId"
        pagination={false}
        dataSource={(task.testsets || []).slice().reverse()}
        locale={{ emptyText: '还没有测试集' }}
        columns={[
          { title: '文件', dataIndex: 'fileName', key: 'fileName' },
          {
            title: '状态',
            key: 'status',
            render: (_: unknown, ts: TestsetSummary) => {
              const st = TESTSET_STATUS[ts.status] || { label: ts.status, color: 'default' };
              const a = tsActivity.get(ts.tsId);
              return (
                <Space direction="vertical" size={0}>
                  <Tag color={st.color}>{st.label}{a ? (a.queued ? `（排队，前面 ${a.position} 个）` : a.total ? `（${a.done ?? 0}/${a.total}）` : '') : ''}</Tag>
                  {ts.error && <Typography.Text type="danger">{ts.error}</Typography.Text>}
                </Space>
              );
            },
          },
          {
            title: '查询 / 正样本 / 负样本',
            key: 'stats',
            render: (_: unknown, ts: TestsetSummary) => `${ts.stats.rows} / ${ts.stats.positives} / ${ts.stats.negatives}`,
          },
          {
            title: '提示',
            key: 'warnings',
            render: (_: unknown, ts: TestsetSummary) =>
              ts.warnings.length ? (
                <Space direction="vertical" size={0}>
                  {ts.warnings.map((w) => <Typography.Text key={w} type="warning">{w}</Typography.Text>)}
                </Space>
              ) : '—',
          },
          { title: '上传时间', dataIndex: 'createdAt', key: 'createdAt', render: (v: string) => fmtTime(v) },
          {
            title: '',
            key: 'op',
            render: (_: unknown, ts: TestsetSummary) => (
              <Button size="small" type="primary" disabled={!ready || ts.status !== 'ready'} loading={starting === ts.tsId} onClick={() => evaluate(ts)}>
                按当前参数评测
              </Button>
            ),
          },
        ]}
      />

      <Space wrap>
        <span>评测结果</span>
        <Select
          style={{ minWidth: 420 }}
          placeholder="选择一次库外评测"
          value={run && run.type === 'evaluate' ? run.runId : undefined}
          onChange={(v: string) => onSelectRun(v)}
          options={evalRuns.map((r) => ({
            value: r.runId,
            label: `${fmtTime(r.createdAt)} · ${tsName.get(r.testsetId || '') || r.testsetId} · ${RUN_STATUS[r.status].label}${r.headline ? ` · 准确率 ${pct(r.headline.accuracy)}` : ''}`,
          }))}
        />
      </Space>

      {run && run.type === 'evaluate' && run.status !== 'done' && (
        <Alert
          type={run.status === 'failed' || run.status === 'interrupted' ? 'error' : 'info'}
          showIcon
          message={`${RUN_STATUS[run.status].label}${run.progress ? `（${run.progress.done}/${run.progress.total}）` : ''}${run.error ? `：${run.error}` : ''}`}
        />
      )}

      {s && run && (
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          <Typography.Text type="secondary">参数：{paramsText(run.params, 'evaluate', run.intent)}{equivalenceText(run.equivalence)}</Typography.Text>
          {run.intent && (
            <Alert
              type="info"
              showIcon
              message={`这次评测排除了非意图节点 ${run.intent.nonIntentIds} 个 ID（意图标记列「${run.intent.column}」取值不是 ${run.intent.values.join('、')}），它们不在候选库中`}
              description={
                s.excludedExpected
                  ? `${s.excludedExpected} 条正样本的期望 ID（含等价 ID）都是非意图节点，记为「无法评测（期望为非意图节点）」，不计入准确率`
                  : undefined
              }
            />
          )}
          <Descriptions
            bordered
            size="small"
            column={3}
            items={[
              { key: 'rows', label: '测试集条数', children: s.rows },
              { key: 'positives', label: '正样本', children: s.positives },
              { key: 'negatives', label: '负样本', children: s.negatives },
              ...(run.intent ? [{ key: 'excludedExpected', label: '期望为非意图节点（不计入）', children: s.excludedExpected ?? 0 }] : []),
            ]}
          />
          <JudgedDescriptions s={s} />
          <Descriptions
            bordered
            size="small"
            column={2}
            title={`拒识（${s.rejectScore}低于阈值视为拒识）`}
            items={
              s.rejection && best
                ? [
                    { key: 'thresholds', label: '扫描阈值数（步长 0.01）', children: s.rejection.thresholds },
                    { key: 'threshold', label: 'F1 最高的阈值', children: best.threshold },
                    { key: 'recall', label: '拒识召回率 / 准确率', children: `${pct(best.rejectRecall)} / ${pct(best.rejectPrecision)}` },
                    { key: 'f1', label: 'F1', children: num(best.f1) },
                    { key: 'posAccuracy', label: '该阈值下正样本端到端准确率', children: pct(best.posAccuracy) },
                    { key: 'negTop1', label: '负样本第一名得分 中位数 / 95% 分位', children: `${num(s.negativeTop1?.median)} / ${num(s.negativeTop1?.p95)}` },
                    { key: 'posTop1', label: '正样本第一名得分 5% 分位 / 中位数', children: `${num(s.positiveTop1?.p5)} / ${num(s.positiveTop1?.median)}` },
                  ]
                : [{ key: 'none', label: '拒识', children: '测试集中没有负样本，不统计拒识' }]
            }
          />
          <DetailTable taskId={task.taskId} runId={run.runId} check="oos" title="逐条结果" />
          <DetailTable taskId={task.taskId} runId={run.runId} check="oosById" title="按 ID 准确率" description="按准确率从低到高，用于定位表现差的功能ID" />
          {s.rejection && <DetailTable taskId={task.taskId} runId={run.runId} check="oosReject" title="拒识阈值扫描" />}
        </Space>
      )}
    </Space>
  );
}
