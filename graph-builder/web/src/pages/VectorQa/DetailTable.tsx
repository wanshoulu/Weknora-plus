/** 明细表：按检查项分页读取 /runs/:runId/items，关键词筛选（任一列包含）与固定的精确筛选（filters，如查询列），导出与筛选条件一致的 CSV */
import { useCallback, useEffect, useState } from 'react';
import { DownloadOutlined } from '@ant-design/icons';
import { Alert, Button, Input, Space, Table, Typography } from 'antd';
import { message } from '@/utils/antdStatic';
import { exportItems, getItems, type ItemsPage } from '@/api/vectorQa';

interface Props {
  taskId: string;
  runId: string;
  check: string;
  /** 按原始字段精确匹配，如 { column: '业务功能关联问题' } */
  filters?: Record<string, string>;
  title?: string;
  description?: string;
  defaultPageSize?: number;
}

type Cell = string | number | boolean | null;

function renderCell(v: Cell) {
  if (v === null || v === '') return <Typography.Text type="secondary">—</Typography.Text>;
  if (typeof v === 'boolean') return v ? '是' : '否';
  const s = String(v);
  return <div style={{ maxWidth: 360, whiteSpace: 'normal', wordBreak: 'break-all' }}>{s}</div>;
}

export default function DetailTable({ taskId, runId, check, filters, title, description, defaultPageSize = 20 }: Props) {
  const [data, setData] = useState<ItemsPage | null>(null);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(defaultPageSize);
  const [q, setQ] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [exporting, setExporting] = useState(false);
  const filterKey = JSON.stringify(filters || {}); // 调用方每次渲染传入新对象，按内容判断是否变化

  useEffect(() => { setPage(1); setQ(''); }, [taskId, runId, check, filterKey]);

  const load = useCallback(() => {
    setLoading(true);
    getItems(taskId, runId, check, page, pageSize, q, JSON.parse(filterKey))
      .then((d) => { setData(d); setError(''); })
      .catch((e) => setError((e as Error).message))
      .finally(() => setLoading(false));
  }, [taskId, runId, check, filterKey, page, pageSize, q]);

  useEffect(() => { load(); }, [load]);

  const doExport = () => {
    setExporting(true);
    exportItems(taskId, runId, check, q, filters)
      .catch((e) => message.error(`导出失败：${(e as Error).message}`))
      .finally(() => setExporting(false));
  };

  const columns = (data?.columns || []).map((c) => ({
    title: c.label,
    dataIndex: c.key,
    key: c.key,
    render: (v: Cell) => renderCell(v),
  }));

  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Space wrap style={{ width: '100%', justifyContent: 'space-between' }}>
        <Space direction="vertical" size={0}>
          {title && <Typography.Text strong>{title}</Typography.Text>}
          {description && <Typography.Text type="secondary">{description}</Typography.Text>}
        </Space>
        <Space>
          <Input.Search
            allowClear
            placeholder="关键词筛选（任一列包含）"
            style={{ width: 260 }}
            onSearch={(v) => { setPage(1); setQ(v.trim()); }}
          />
          <Button icon={<DownloadOutlined />} loading={exporting} onClick={doExport}>
            导出 CSV{q ? '（当前筛选）' : ''}
          </Button>
        </Space>
      </Space>
      {error && <Alert type="error" showIcon message={error} />}
      <Table
        size="small"
        rowKey="_k"
        loading={loading}
        columns={columns}
        dataSource={(data?.rows || []).map((r, i) => ({ ...r, _k: (data!.page - 1) * data!.pageSize + i }))}
        scroll={{ x: 'max-content' }}
        pagination={{
          current: page,
          pageSize,
          total: data?.total || 0,
          showSizeChanger: true,
          pageSizeOptions: [20, 50, 100, 200],
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, ps) => { setPage(ps !== pageSize ? 1 : p); setPageSize(ps); },
        }}
      />
    </Space>
  );
}
