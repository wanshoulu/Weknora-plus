/**
 * 注册资产弹窗 — 模板驱动注册（二选一）：
 *   选择模板：直接从模板库（graph-builder-templates）下拉选择
 *   上传模板 JSON：本地模板文件（与模板库同构）
 */
import { Alert, Form, Input, Modal, Radio, Select, message } from 'antd';
import { useEffect, useState } from 'react';
import { listTemplates, registerAsset, type GraphTemplate, type TemplateLibraryItem } from '@/api/orgGraph';

interface RegisterAssetModalProps {
  open: boolean;
  onClose: () => void;
  onCreated: (assetId: string) => void;
}

type SourceMode = 'template' | 'upload';

export function RegisterAssetModal({ open, onClose, onCreated }: RegisterAssetModalProps) {
  const [form] = Form.useForm();
  const [mode, setMode] = useState<SourceMode>('template');
  const [templates, setTemplates] = useState<TemplateLibraryItem[]>([]);
  const [loadingTemplates, setLoadingTemplates] = useState(false);
  const [template, setTemplate] = useState<GraphTemplate | null>(null);
  const [templateName, setTemplateName] = useState('');
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    if (open) {
      form.resetFields();
      setMode('template');
      setTemplate(null);
      setTemplateName('');
      setLoadingTemplates(true);
      listTemplates()
        .then((r) => setTemplates(r.templates || []))
        .catch(() => setTemplates([]))
        .finally(() => setLoadingTemplates(false));
    }
  }, [open, form]);

  async function handleFile(file: File) {
    try {
      const parsed = JSON.parse(await file.text()) as GraphTemplate;
      if (!Array.isArray(parsed.node_types) || !parsed.node_types.length) throw new Error('模板缺少 node_types 数组');
      if (!Array.isArray(parsed.edge_types)) throw new Error('模板缺少 edge_types 数组');
      setTemplate(parsed);
      setTemplateName(file.name);
    } catch (e) {
      setTemplate(null);
      setTemplateName('');
      message.error(e instanceof Error ? `模板解析失败：${e.message}` : '模板解析失败');
    }
  }

  async function doRegister() {
    let values: { assetId: string; name?: string; description?: string; templateKey?: string };
    try {
      values = await form.validateFields();
    } catch { return; }
    if (mode === 'upload' && !template) { message.warning('请先选择模板 JSON 文件'); return; }
    if (mode === 'template' && !values.templateKey) { message.warning('请选择模板'); return; }
    setSubmitting(true);
    try {
      await registerAsset({
        assetId: values.assetId,
        name: values.name,
        description: values.description,
        ...(mode === 'upload' ? { template: template! } : { templateKey: values.templateKey }),
      });
      message.success(`资产 ${values.assetId} 已注册，可进入 AI 辅助建图开始建图`);
      onCreated(values.assetId);
      onClose();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '注册失败');
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <Modal
      title="注册图谱资产"
      open={open}
      onOk={doRegister}
      onCancel={onClose}
      confirmLoading={submitting}
      okText="注册"
      cancelText="取消"
      width={560}
      destroyOnHidden
    >
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 12 }}
        message="模板是资产唯一真源"
        description="选择模板只继承节点/关系定义（schema），不复制模板内置的示例数据——新资产从空图开始；注册后即可在 AI 辅助建图中编辑，可随时发布版本。"
      />
      <Form form={form} layout="vertical">
        <Form.Item label="模板来源">
          <Radio.Group
            value={mode}
            onChange={(e) => setMode(e.target.value as SourceMode)}
            options={[
              { label: '选择模板', value: 'template' },
              { label: '上传模板 JSON', value: 'upload' },
            ]}
            optionType="button"
          />
        </Form.Item>
        {mode === 'template' ? (
          <>
            <Form.Item name="templateKey" label="模板" rules={[{ required: true, message: '请选择模板' }]}>
              <Select
                placeholder="选择模板"
                showSearch
                optionFilterProp="label"
                loading={loadingTemplates}
                options={templates.map((t) => ({
                  value: t.key,
                  disabled: !!t.error,
                  label: `${t.name || t.key}（${t.templateId || t.key}${t.version ? ' · v' + t.version : ''} · ${t.nodeTypeCount ?? 0} 类型 / ${t.edgeTypeCount ?? 0} 关系）${t.error ? ' — ' + t.error : ''}`,
                }))}
              />
            </Form.Item>
          </>
        ) : (
          <Form.Item label="模板 JSON 文件" required validateStatus={templateName ? 'success' : undefined}>
            <input
              type="file"
              accept="application/json,.json"
              style={{ width: '100%' }}
              onChange={(e) => { const f = e.target.files?.[0]; if (f) handleFile(f); }}
            />
            {templateName && <span style={{ fontSize: 12, color: '#52c41a' }}>已解析：{templateName}（{template?.node_types?.length ?? 0} 节点类型 / {template?.edge_types?.length ?? 0} 边类型）</span>}
          </Form.Item>
        )}
        <Form.Item
          name="assetId"
          label="资产 ID（slug）"
          rules={[
            { required: true, message: '请输入资产 ID' },
            { pattern: /^[a-z][a-z0-9-]{2,63}$/, message: '3~64 位，小写字母开头，仅小写字母/数字/连字符' },
          ]}
          extra="全局唯一，注册后不可修改"
        >
          <Input placeholder="如：risk-control-graph" disabled={false} />
        </Form.Item>
        <Form.Item name="name" label="显示名"><Input placeholder="默认取模板名" /></Form.Item>
        <Form.Item name="description" label="描述"><Input.TextArea rows={2} placeholder="可选" /></Form.Item>
      </Form>
    </Modal>
  );
}
