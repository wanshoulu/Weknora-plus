/** 规模表（§4.4，与 v0.1 §3.1 同格式）：在字段配置下方的文本预览中展示 */
import { Alert, Descriptions, Space } from 'antd';
import type { Preview, Validation } from '@/api/vectorQa';

export function ValidationAlerts({ validation }: { validation: Validation | null | undefined }) {
  if (!validation) return null;
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      {validation.errors.map((e) => <Alert key={e} type="error" showIcon message={e} />)}
      {validation.warnings.map((w) => <Alert key={w} type="warning" showIcon message={w} />)}
    </Space>
  );
}

export default function ScaleTable({ preview }: { preview: Preview }) {
  const kinds = Object.entries(preview.byKind);
  return (
    <Descriptions
      bordered
      size="small"
      column={2}
      items={[
        { key: 'idCount', label: '功能ID总数', children: preview.idCount },
        { key: 'withContent', label: '有内容的ID数', children: preview.withContent },
        { key: 'empty', label: '无内容的ID数', children: preview.empty },
        { key: 'single', label: '只有 1 条文本的ID数', children: preview.single },
        {
          key: 'textCount',
          label: '文本条数',
          children: `${preview.textCount}${kinds.length ? `（${kinds.map(([k, n]) => `${k} ${n}`).join(' + ')}）` : ''}`,
        },
        { key: 'uniqueTexts', label: '去重后的文本数（最多需要向量化的条数）', children: preview.uniqueTexts },
        { key: 'libraryTexts', label: '进入候选库的文本（库外评测）', children: preview.libraryTexts },
        { key: 'queryTexts', label: '作为查询的文本（列内留一法）', children: preview.queryTexts },
        { key: 'invalidRows', label: 'ID 为空但有内容的行（已跳过）', children: preview.invalidRows },
        { key: 'blankRows', label: '整行为空的行', children: preview.blankRows },
      ]}
    />
  );
}
