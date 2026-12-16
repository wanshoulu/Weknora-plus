/** 明细原始行（/items?format=raw）的分页读取与导出按钮：留一法、离群文本的自定义表格共用 */
import { useEffect, useState, type ReactNode } from 'react';
import { DownloadOutlined } from '@ant-design/icons';
import { Button, Space, Typography } from 'antd';
import { message } from '@/utils/antdStatic';
import { exportItems, getRawItems } from '@/api/vectorQa';

/** 读取一页原始行；filters 按内容判断是否变化（调用方每次渲染传入新对象） */
export function useRawItems<T>(
  taskId: string,
  runId: string,
  check: string,
  page: number,
  pageSize: number,
  q: string,
  filters?: Record<string, string>,
) {
  const [data, setData] = useState<{ total: number; rows: T[] } | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const filterKey = JSON.stringify(filters || {});
  useEffect(() => {
    let alive = true;
    setLoading(true);
    getRawItems<T>(taskId, runId, check, page, pageSize, q, JSON.parse(filterKey))
      .then((d) => { if (alive) { setData({ total: d.total, rows: d.rows }); setError(''); } })
      .catch((e) => { if (alive) setError((e as Error).message); })
      .finally(() => { if (alive) setLoading(false); });
    return () => { alive = false; };
  }, [taskId, runId, check, page, pageSize, q, filterKey]);
  return { data, loading, error };
}

/** 导出与当前筛选一致的 CSV */
export function ExportButton({ taskId, runId, check, q, filters, filtered }: {
  taskId: string;
  runId: string;
  check: string;
  q: string;
  filters?: Record<string, string>;
  /** 是否处于筛选状态（按钮文案提示） */
  filtered: boolean;
}) {
  const [exporting, setExporting] = useState(false);
  return (
    <Button
      icon={<DownloadOutlined />}
      loading={exporting}
      onClick={() => {
        setExporting(true);
        exportItems(taskId, runId, check, q, filters)
          .catch((e) => message.error(`导出失败：${(e as Error).message}`))
          .finally(() => setExporting(false));
      }}
    >
      导出 CSV{filtered ? '（当前筛选）' : ''}
    </Button>
  );
}

/** 限宽、可折行的文本块 */
export function Wrap({ children, width = 280 }: { children: ReactNode; width?: number }) {
  return <div style={{ maxWidth: width, whiteSpace: 'normal', wordBreak: 'break-all' }}>{children}</div>;
}

/** ID + 名称 */
export function IdName({ id, name, width = 200 }: { id: string | null; name?: string | null; width?: number }) {
  if (!id) return <Typography.Text type="secondary">—</Typography.Text>;
  return (
    <Space direction="vertical" size={0}>
      <Typography.Text strong>{id}</Typography.Text>
      {name && <Wrap width={width}><Typography.Text type="secondary">{name}</Typography.Text></Wrap>}
    </Space>
  );
}
