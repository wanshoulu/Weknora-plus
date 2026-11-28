/** ③ 向量化（§5）：开始 / 重试（从断点继续）/ 取消，进度与向量元信息 */
import { useState } from 'react';
import { Alert, Button, Descriptions, Popconfirm, Progress, Space, Tag, Tooltip, Typography } from 'antd';
import { message } from '@/utils/antdStatic';
import { cancelTask, startEmbed, type TaskDetail, type VectorQaEnv } from '@/api/vectorQa';
import { fmtTime, TASK_STATUS } from './lib';

interface Props {
  task: TaskDetail;
  env: VectorQaEnv | null;
  onChanged: () => void;
  /** 向量已生成后进入 ④ 质检报告 */
  onNext: () => void;
}

export default function EmbedPanel({ task, env, onChanged, onNext }: Props) {
  const [busy, setBusy] = useState(false);
  const status = TASK_STATUS[task.status];
  const canStart = ['configured', 'failed', 'interrupted'].includes(task.status) && !!task.config;
  const isRetry = task.status === 'failed' || task.status === 'interrupted';
  const job = task.activity?.embedding || null;
  const meta = task.embedding;

  const start = () => {
    setBusy(true);
    startEmbed(task.taskId)
      .then((r) => message.success(r.position > 0 ? `已加入向量化队列，前面还有 ${r.position} 个作业` : '已开始向量化'))
      .catch((e) => message.error(`无法开始向量化：${(e as Error).message}`))
      .finally(() => { setBusy(false); onChanged(); });
  };

  const cancel = () => {
    setBusy(true);
    cancelTask(task.taskId)
      .then(() => message.success('已请求取消：正在请求的这一段返回后停止'))
      .catch((e) => message.error(`取消失败：${(e as Error).message}`))
      .finally(() => { setBusy(false); onChanged(); });
  };

  const percent = job && job.total ? Math.floor(((job.done || 0) / job.total) * 100) : 0;

  return (
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      <Space wrap>
        <span>状态</span>
        <Tag color={status.color}>{status.label}</Tag>
        {canStart && (
          <Tooltip title={env && !env.enabled ? 'graph-builder 的 embedding 未启用' : ''}>
            <Button type="primary" loading={busy} disabled={!env || !env.enabled} onClick={start}>
              {isRetry ? '重试（从断点继续）' : '开始向量化'}
            </Button>
          </Tooltip>
        )}
        {task.status === 'embedding' && (
          <Popconfirm title="取消向量化？" description="已完成的段会保留，之后可以从断点重试" onConfirm={cancel}>
            <Button danger loading={busy} disabled={!!job?.cancelling}>
              {job?.cancelling ? '正在取消…' : '取消'}
            </Button>
          </Popconfirm>
        )}
        {task.status === 'uploaded' && <Typography.Text type="secondary">请先在「② 字段配置」中保存配置</Typography.Text>}
        {task.status === 'ready' && <Button type="primary" onClick={onNext}>下一步：库内质检</Button>}
      </Space>

      {task.error && task.status !== 'ready' && <Alert type={task.status === 'interrupted' ? 'warning' : 'error'} showIcon message={task.error.message} description={task.error.code} />}

      {task.status === 'embedding' && (
        <div>
          {job && job.queued ? (
            <Alert type="info" showIcon message={`排队中：前面还有 ${job.position} 个向量化作业（全局串行）`} />
          ) : (
            <>
              <Progress percent={percent} status="active" />
              <Typography.Text type="secondary">
                {job
                  ? `已完成 ${job.done ?? 0} / ${job.total ?? '—'} 条 · 第 ${job.segmentsDone ?? 0} / ${job.segments ?? '—'} 段 · 缓存命中 ${job.cacheHits ?? 0} · 实际请求 ${job.fetched ?? 0}${job.resumedSegments ? ` · 从断点恢复 ${job.resumedSegments} 段` : ''}`
                  : '正在启动…'}
              </Typography.Text>
            </>
          )}
        </div>
      )}

      {meta && (meta.model || meta.provider) && (
        <Descriptions
          bordered
          size="small"
          column={2}
          title="向量信息"
          items={[
            { key: 'provider', label: 'provider', children: meta.provider || '—' },
            { key: 'model', label: '模型', children: meta.model || '—' },
            { key: 'configuredDim', label: '配置维度', children: meta.configuredDim ?? '—' },
            { key: 'actualDim', label: '实际维度', children: meta.actualDim ?? '—' },
            { key: 'uniqueTexts', label: '去重后文本数', children: meta.uniqueTexts ?? '—' },
            { key: 'cacheHits', label: '缓存命中 / 实际请求', children: `${meta.cacheHits ?? '—'} / ${meta.fetched ?? '—'}` },
            { key: 'segments', label: '分段数（从断点恢复）', children: meta.segments === undefined ? '—' : `${meta.segments}（${meta.resumedSegments ?? 0}）` },
            {
              key: 'consistency',
              label: '缓存一致性抽检',
              children: meta.consistency
                ? `${meta.consistency.ok ? '通过' : '不通过'}（余弦 ${meta.consistency.rounded ?? '—'}${meta.consistency.reason ? `，${meta.consistency.reason}` : ''}）`
                : '无缓存命中，未抽检',
            },
            { key: 'startedAt', label: '开始时间', children: fmtTime(meta.startedAt) },
            { key: 'finishedAt', label: '结束时间', children: fmtTime(meta.finishedAt) },
          ]}
        />
      )}
    </Space>
  );
}
