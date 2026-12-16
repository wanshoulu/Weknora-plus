/**
 * 资产详情抽屉 — 概览（元数据/草稿/版本时间线）/ 内容浏览 / 版本对比 / 审计日志
 */
import { useNavigate } from 'react-router-dom';
import { Alert, Button, Card, Checkbox, Collapse, Descriptions, Divider, Drawer, Empty, Form, Input, List, Modal, Popconfirm, Progress, Radio, Space, Spin, Statistic, Tabs, Tag, Timeline, Typography, message } from 'antd';
import { CheckCircleOutlined, CloudUploadOutlined, DeleteOutlined, DownloadOutlined, EditOutlined, ExportOutlined, HistoryOutlined, PartitionOutlined, RollbackOutlined } from '@ant-design/icons';
import { useEffect, useState } from 'react';
import {
  decidePublishRequest,
  deleteVersion,
  discardDraft,
  fetchAssetAudit,
  getLatestPublished,
  getStatus,
  getTemplate,
  listPublishRequests,
  loadGraph,
  rollbackVersionToDraft,
  setActiveVersion,
  updateAsset,
  deployGraph,
  fetchDeployProgress,
  fetchDeployTargets,
  fetchDeployPreview,
  OrgGraphApiError,
  type AssetLatest,
  type AuditEntry,
  type DeployGraphProgress,
  type DeployMode,
  type DeployPreviewResult,
  type DeployStepProgress,
  type DeployTargetInfo,
  type DeployTargetProgress,
  type GraphAsset,
  type GraphStatus,
  type GraphTemplate,
  type PublishRequest,
} from '@/api/orgGraph';
import { buildVersionTimeline, draftRollbackDrift } from './lib';
import { ContentBrowser } from './ContentBrowser';
import { DiffView } from './DiffView';

const { Text, Paragraph } = Typography;

/**
 * 部署子任务展示顺序（与后端 DEPLOY_STEP_PLAN 的真实执行顺序对齐）。
 * 后端若新增阶段而这里没跟上，按「未知阶段排最后」兜底，避免再出现
 * 「diff 最先执行却排在最后一项」这类顺序错乱。
 */
const DEPLOY_PHASE_ORDER = [
  'diff', 'connecting', 'schema', 'cleaning', 'indexing', 'vertices', 'edges',
  'vectors', 'vectorIndex', 'tree', 'sceneMeta', 'prune', 'reconcile', 'rebuildIndex', 'closure', 'done',
];
const phaseOrder = (phase: string) => {
  const index = DEPLOY_PHASE_ORDER.indexOf(phase);
  return index >= 0 ? index : DEPLOY_PHASE_ORDER.length;
};

const DEPLOY_PHASE_LABEL: Record<string, string> = {
  diff: '差异计算',
  connecting: '连接数据库',
  schema: '初始化 Schema',
  cleaning: '清理旧数据',
  indexing: '创建 id 索引',
  vertices: '写入顶点',
  edges: '写入边',
  vectors: '导入场景向量',
  vectorIndex: '物化向量索引',
  tree: '导入树结构',
  sceneMeta: '写入场景元数据',
  reconcile: '校准向量库标量',
  prune: '清理残留向量',
  rebuildIndex: '重建索引',
  closure: '落库闭合校验',
  done: '完成',
};

interface AssetDetailDrawerProps {
  asset: GraphAsset | null;
  onClose: () => void;
  /** 元数据变更后刷新列表 */
  onChanged: () => void;
}

const AUDIT_ACTION_LABEL: Record<string, string> = {
  publish: '发布版本',
  rollback: '回滚',
  rollback_to_draft: '回滚为草稿',
  discard_draft: '放弃草稿',
  delete_version: '删除版本',
  publish_requested: '提交发布申请',
  publish_approved: '审批通过',
  publish_rejected: '审批拒绝',
  deploy_graph: '同步部署',
};

/** 回滚确认（from → to 摘要展示） */
function confirmRollback(asset: GraphAsset, status: GraphStatus | null, version: string, onOk: () => void | Promise<void>) {
  const from = status?.activeVersion || '（无）';
  const note = status?.versions.find((v) => v.version === version)?.note;
  Modal.confirm({
    title: '确认切换 active 版本？',
    content: (
      <div>
        <div>{asset.name}：{from} → {version}</div>
        {note && <Text type="secondary" style={{ fontSize: 12 }}>目标版本说明：{note}</Text>}
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 4 }}>历史版本不重写，回滚事件记录在 manifest，可再次切换。</Text>
      </div>
    ),
    okText: '切换',
    cancelText: '取消',
    onOk,
  });
}

export function AssetDetailDrawer({ asset, onClose, onChanged }: AssetDetailDrawerProps) {
  const navigate = useNavigate();
  const [status, setStatus] = useState<GraphStatus | null>(null);
  const [latest, setLatest] = useState<AssetLatest | null>(null);
  const [audit, setAudit] = useState<AuditEntry[] | null>(null);
  const [requests, setRequests] = useState<PublishRequest[] | null>(null);
  const [auditError, setAuditError] = useState('');
  const [requestsError, setRequestsError] = useState('');
  const [templateError, setTemplateError] = useState('');
  const [activeTab, setActiveTab] = useState('overview');
  const [loading, setLoading] = useState(false);
  const [editing, setEditing] = useState(false);
  const [form] = Form.useForm();
  const [template, setTemplate] = useState<GraphTemplate | null>(null);
  // 一键同步部署到 Neo4j（版本时间线入口 → Modal 选目标 → 轮询 /deploy-progress）
  const [deployOpen, setDeployOpen] = useState(false);
  const [deployVersion, setDeployVersion] = useState('');
  const [deployTargets, setDeployTargets] = useState<string[]>([]);
  const [deployTargetOptions, setDeployTargetOptions] = useState<DeployTargetInfo[]>([]);
  const [deployTargetsLoading, setDeployTargetsLoading] = useState(false);
  const [deployTargetError, setDeployTargetError] = useState('');
  const [deployStarting, setDeployStarting] = useState(false);
  const [deployId, setDeployId] = useState<string | null>(null);
  const [deployProgress, setDeployProgress] = useState<DeployGraphProgress | null>(null);
  // 全量 / 增量由人显式选择；后端严格按所选执行，不会因差异大小自动切换
  const [deployMode, setDeployMode] = useState<DeployMode>('full');
  // 预演结果：让用户「知情地选」全量还是增量（增量基线固定为服务器实际数据）
  const [deployPreview, setDeployPreview] = useState<DeployPreviewResult | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewError, setPreviewError] = useState('');

  // 部署进行中：每秒轮询进度（内存态；done/failed 自动停）
  useEffect(() => {
    if (!deployId || !asset) return;
    let stop = false;
    const timer = setInterval(() => {
      fetchDeployProgress(asset.assetId, deployId).then((p) => {
        if (stop) return;
        setDeployProgress(p);
        if (p.status === 'done' || p.status === 'failed') {
          stop = true;
          clearInterval(timer);
          setAudit(null); // 部署完成后刷新审计缓存
        }
      }).catch(() => undefined);
    }, 1000);
    return () => { stop = true; clearInterval(timer); };
  }, [deployId, asset]);

  useEffect(() => {
    if (!asset) {
      setStatus(null); setLatest(null); setAudit(null); setRequests(null); setTemplate(null); setEditing(false); setActiveTab('overview');
      setAuditError(''); setRequestsError(''); setTemplateError('');
      return;
    }
    setLoading(true);
    getStatus(asset.assetId)
      .then(setStatus)
      .catch((e) => message.error(e instanceof Error ? e.message : '加载状态失败'))
      .finally(() => setLoading(false));
    getLatestPublished(asset.assetId)
      .then((value) => { setLatest(value); })
      .catch((e) => {
        setLatest(null);
        // 404 表示尚无已发布版本；其他错误必须提示，不能伪装成“无版本”
        if (!(e instanceof OrgGraphApiError && e.statusCode === 404)) {
          message.error(e instanceof Error ? e.message : '加载最新版本失败');
        }
      });
    setTemplateError('');
    getTemplate(asset.assetId)
      .then(setTemplate)
      .catch((e) => {
        setTemplate(null);
        setTemplateError(e instanceof Error ? e.message : '加载模板失败');
      });
  }, [asset]);

  // 审计日志 / 审批列表懒加载：切到对应标签时拉取
  useEffect(() => {
    if (!asset || activeTab !== 'audit' || audit) return;
    setAuditError('');
    fetchAssetAudit(asset.assetId)
      .then((r) => setAudit(r.auditLog))
      .catch((e) => {
        setAudit([]);
        setAuditError(e instanceof Error ? e.message : '加载审计日志失败');
      });
  }, [asset, activeTab, audit]);

  useEffect(() => {
    if (!asset || activeTab !== 'approval' || requests) return;
    setRequestsError('');
    listPublishRequests(asset.assetId)
      .then((r) => setRequests(r.requests))
      .catch((e) => {
        setRequests([]);
        setRequestsError(e instanceof Error ? e.message : '加载审批列表失败');
      });
  }, [asset, activeTab, requests]);

  if (!asset) return null;
  const currentAsset = asset;
  const refreshStatus = () => getStatus(currentAsset.assetId).then(setStatus).catch(() => undefined);
  // 版本状态变化后统一刷新：active 版本（消费端 graphId）、审计缓存、列表统计
  const refreshAfterVersionChange = () => {
    refreshStatus();
    getLatestPublished(currentAsset.assetId).then(setLatest).catch(() => setLatest(null));
    setAudit(null);
    setRequests(null);
    onChanged();
  };
  const timeline = status ? buildVersionTimeline(status) : [];
  const drift = draftRollbackDrift(status);
  const hasPublished = !!status?.activeVersion;
  // 版本切换时强制重挂载内容视图，避免陈旧数据
  const contentKey = `${asset.assetId}:${status?.activeVersion ?? 'none'}`;

  const openBuilder = (version?: string) => {
    const query = version ? `?asset=${encodeURIComponent(currentAsset.assetId)}&version=${encodeURIComponent(version)}` : `?asset=${encodeURIComponent(currentAsset.assetId)}`;
    navigate(`/knowledge/graph/builder${query}`);
  };

  async function doSaveMeta() {
    let values: { name?: string; description?: string };
    try { values = await form.validateFields(); } catch { return; }
    try {
      await updateAsset(currentAsset.assetId, values);
      message.success('元数据已更新');
      setEditing(false);
      onChanged();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '更新失败');
    }
  }

  function doSetActive(version: string) {
    confirmRollback(currentAsset, status, version, async () => {
      try {
        await setActiveVersion(currentAsset.assetId, version);
        message.success(`已切换 active 到 ${version}（回滚事件已记录）`);
        refreshAfterVersionChange();
      } catch (e) {
        message.error(e instanceof Error ? e.message : '切换失败');
      }
    });
  }

  async function doDeleteVersion(version: string) {
    try {
      await deleteVersion(currentAsset.assetId, version);
      message.success(`版本 ${version} 已删除`);
      refreshAfterVersionChange();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '删除失败');
    }
  }

  /** 把发布版本回滚为草稿（覆盖当前草稿），随后可在草稿上做质检与增强 */
  function doRollbackToDraft(version: string) {
    Modal.confirm({
      title: `把 ${version} 回滚为草稿？`,
      content: (
        <div>
          <div>版本快照会覆盖当前草稿（旧草稿进草稿历史，可在草稿历史恢复）。</div>
          <Text type="secondary" style={{ fontSize: 12 }}>
            已发布版本与 active 指针不受影响；回滚后进入「质检与增强」即对这份草稿做质检、增强与审核。
          </Text>
        </div>
      ),
      okText: '回滚为草稿',
      cancelText: '取消',
      onOk: async () => {
        try {
          const result = await rollbackVersionToDraft(currentAsset.assetId, version);
          message.success(`已将 ${version} 回滚为草稿（${result.stats.nodes} 节点 / ${result.stats.edges} 边）`);
          refreshAfterVersionChange();
        } catch (e) {
          message.error(e instanceof Error ? e.message : '回滚为草稿失败');
        }
      },
    });
  }

  /** 下载该历史版本的图谱 JSON 快照（浏览器端落文件，文件名带版本号以免与其它版本混淆） */
  async function doDownloadVersion(version: string) {
    const fileName = `${currentAsset.assetId}-${version}.json`;
    try {
      const doc = await loadGraph(currentAsset.assetId, version);
      const blob = new Blob([JSON.stringify(doc, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = fileName;
      link.click();
      URL.revokeObjectURL(url);
      message.success(`已下载：${fileName}（${doc.nodes.length} 节点 / ${doc.edges.length} 边）`);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '下载失败');
    }
  }

  /** 打开「同步到图数据库」弹窗（动态加载可用目标并默认全选） */
  function openDeployModal(version: string) {
    setDeployVersion(version);
    setDeployStarting(false);
    setDeployId(null);
    setDeployProgress(null);
    setDeployTargets([]);
    setDeployTargetOptions([]);
    setDeployTargetError('');
    // 每次打开都回到安全默认：全量
    setDeployMode('full');
    setDeployPreview(null);
    setPreviewError('');
    setDeployOpen(true);
    setDeployTargetsLoading(true);
    fetchDeployTargets()
      .then((r) => {
        const available = (r.targets || []).filter((t) => t.available);
        setDeployTargetOptions(available);
        setDeployTargets(available.map((t) => t.id));
      })
      .catch((e) => {
        setDeployTargetOptions([]);
        setDeployTargets([]);
        setDeployTargetError(e instanceof Error ? e.message : '部署目标加载失败');
      })
      .finally(() => setDeployTargetsLoading(false));
  }

  /** 预演增量差异：只算不写，用于在点「开始同步」前看清本轮会写多少 */
  async function doPreview() {
    if (!deployTargets.length) { setDeployPreview(null); return; }
    setPreviewLoading(true);
    setPreviewError('');
    try {
      const r = await fetchDeployPreview(currentAsset.assetId, {
        version: deployVersion, targets: deployTargets,
      });
      setDeployPreview(r);
    } catch (e) {
      setDeployPreview(null);
      setPreviewError(e instanceof Error ? e.message : '预演失败');
    } finally {
      setPreviewLoading(false);
    }
  }

  async function doStartDeploy() {
    if (deployTargetsLoading) { message.warning('部署目标仍在加载'); return; }
    if (!deployTargets.length) { message.warning('请至少选择一个部署目标'); return; }
    setDeployStarting(true);
    try {
      const r = await deployGraph(currentAsset.assetId, deployVersion, deployTargets, {
        mode: deployMode,
      });
      setDeployId(r.deployId);
      setDeployProgress({ status: 'running', deployId: r.deployId, asset: r.asset, version: r.version, graphId: r.graphId, embedding: null, targets: {} });
      message.success(`部署任务已启动（${deployMode === 'incremental' ? '增量' : '全量'} · ${r.targets.join(' + ')}）`);
    } catch (e) {
      message.error(e instanceof Error ? e.message : '启动失败');
    } finally {
      setDeployStarting(false);
    }
  }

  async function doDiscardDraft() {
    try {
      const r = await discardDraft(currentAsset.assetId);
      message.success(r.hadDraft ? '草稿已放弃' : '本无草稿');
      refreshAfterVersionChange();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '操作失败');
    }
  }

  async function doDecide(requestId: string, approve: boolean) {
    try {
      const r = await decidePublishRequest(currentAsset.assetId, requestId, approve);
      message.success(approve ? `审批通过，已按快照发布 ${r.published?.version ?? ''}` : `申请 ${requestId} 已拒绝`);
      refreshAfterVersionChange();
    } catch (e) {
      message.error(e instanceof Error ? e.message : '审批操作失败');
    }
  }

  const overviewTab = (
    <>
      {/* 元数据区 */}
      {!editing ? (
        <>
          <Space direction="vertical" size={2} style={{ width: '100%' }}>
            <Text type="secondary" style={{ fontSize: 12 }}>assetId</Text>
            <Text copyable code>{asset.assetId}</Text>
            {asset.description ? <Paragraph type="secondary" style={{ marginTop: 8, marginBottom: 0 }}>{asset.description}</Paragraph> : <Text type="secondary">暂无描述</Text>}
          </Space>
          <Space style={{ marginTop: 12 }} wrap>
            <Button size="small" icon={<EditOutlined />} onClick={() => { form.setFieldsValue({ name: asset.name, description: asset.description || '' }); setEditing(true); }}>编辑元数据</Button>
            <Button size="small" type="primary" ghost icon={<ExportOutlined />} onClick={() => openBuilder()}>进入构建</Button>
            {asset.createdAt && <Text type="secondary" style={{ fontSize: 12 }}>创建于 {new Date(asset.createdAt).toLocaleString('zh-CN')}</Text>}
          </Space>
        </>
      ) : (
        <Form form={form} layout="vertical">
          <Form.Item name="name" label="显示名" rules={[{ required: true, message: '名称不能为空' }]}><Input /></Form.Item>
          <Form.Item name="description" label="描述"><Input.TextArea rows={2} /></Form.Item>
          <Space>
            <Button type="primary" size="small" onClick={doSaveMeta}>保存</Button>
            <Button size="small" onClick={() => setEditing(false)}>取消</Button>
          </Space>
        </Form>
      )}

      <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>模板</Text></Divider>
      <Space size={6} wrap>
        <Tag>{asset.templateId} · {asset.templateVersion}</Tag>
        <Tag color="geekblue">{asset.nodeTypes.length} 节点类型</Tag>
        <Tag color="cyan">{asset.edgeTypes.length} 边类型</Tag>
      </Space>

      {/* 已发布版本与消费端 */}
      <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>已发布（消费端）</Text></Divider>
      {latest ? (
        <Space size={24} wrap>
          <Statistic title="active 版本" value={latest.version} valueStyle={{ fontSize: 18 }} />
          <Statistic title="规模" valueRender={() => <Text>{latest.stats.nodes} 节点 / {latest.stats.edges} 边</Text>} valueStyle={{ fontSize: 14 }} />
          <div>
            <Text type="secondary" style={{ fontSize: 12 }}>消费端 graphId（运行时检索使用）</Text>
            <div><Text copyable code style={{ fontSize: 12 }}>{latest.graphId}</Text></div>
            <Text type="secondary" style={{ fontSize: 12 }}>发布于 {new Date(latest.publishedAt).toLocaleString('zh-CN')}</Text>
          </div>
        </Space>
      ) : (
        <Alert type="warning" showIcon message="尚无已发布版本，消费端不可用；请构建后发布" />
      )}

      {/* 草稿区 */}
      <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>草稿</Text></Divider>
      {status?.draft ? (
        <Space direction="vertical" size={4} style={{ width: '100%' }}>
          <Space size={6}>
            <Tag color="orange">{status.draft.nodes} 节点 / {status.draft.edges} 边</Tag>
            {status.draft.updated_at && <Text type="secondary" style={{ fontSize: 12 }}>更新于 {new Date(status.draft.updated_at).toLocaleString('zh-CN')}</Text>}
          </Space>
          {drift && (
            <Alert
              type="warning"
              showIcon
              message="草稿保存于最近一次回滚之前"
              description={`最近回滚 ${drift.from || '（无）'} → ${drift.to}（${new Date(drift.at).toLocaleString('zh-CN')}）发生在草稿最后保存之后；发布当前草稿会把回滚掉的内容重新发布。请先在构建页核对差异。`}
            />
          )}
          <Space>
            <Button size="small" onClick={() => openBuilder()}>编辑草稿</Button>
            <Popconfirm
              title="放弃草稿？"
              description="未发布的草稿内容将不可恢复（已发布版本不受影响）"
              okText="放弃"
              okType="danger"
              cancelText="取消"
              onConfirm={doDiscardDraft}
            >
              <Button size="small" danger icon={<DeleteOutlined />}>放弃草稿</Button>
            </Popconfirm>
          </Space>
        </Space>
      ) : <Text type="secondary">无草稿</Text>}

      {/* 版本时间线 */}
      <Divider orientation="left" orientationMargin={0}>
        <Space size={4}><Text type="secondary" style={{ fontSize: 12 }}>版本历史</Text><Tag style={{ fontSize: 11 }}>{timeline.length} 个版本</Tag></Space>
      </Divider>
      {timeline.length ? (
        <Timeline
          items={timeline.map((v) => ({
            dot: v.isActive ? <CheckCircleOutlined style={{ color: '#52c41a', fontSize: 16 }} /> : undefined,
            children: (
              <div>
                <Space size={6} wrap>
                  <Text strong style={{ fontSize: 13 }}>{v.version}</Text>
                  {v.isActive && <Tag color="green" style={{ marginRight: 0 }}>active</Tag>}
                  {v.nodes !== undefined && <Tag style={{ marginRight: 0 }}>{v.nodes} 节点 / {v.edges} 边</Tag>}
                </Space>
                <div>
                  <Text type="secondary" style={{ fontSize: 12 }}>{new Date(v.publishedAt).toLocaleString('zh-CN')}</Text>
                  {v.note && <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>{v.note}</Text>}
                </div>
                {/* 第一行：版本级主操作（切 active / 写回草稿） */}
                <Space size={4} style={{ marginTop: 4 }} wrap>
                  {v.canSetActive && (
                    <Button size="small" icon={<RollbackOutlined />} onClick={() => doSetActive(v.version)}>设为 active（回滚）</Button>
                  )}
                  <Button size="small" onClick={() => doRollbackToDraft(v.version)}>回滚为草稿</Button>
                </Space>
                {/* 第二行：查看 / 下载 / 部署 / 删除 */}
                <Space size={4} style={{ marginTop: 4 }} wrap>
                  <Button size="small" type="link" style={{ padding: 0 }} onClick={() => openBuilder(v.version)}>查看</Button>
                  <Button size="small" type="link" style={{ padding: 0 }} icon={<DownloadOutlined />} onClick={() => doDownloadVersion(v.version)}>下载图谱 JSON</Button>
                  <Button size="small" type="link" style={{ padding: 0 }} icon={<CloudUploadOutlined />} onClick={() => openDeployModal(v.version)}>同步到图数据库</Button>
                  {v.canDelete && (
                    <Popconfirm
                      title={`删除版本 ${v.version}？`}
                      description="版本文件将被删除且不可恢复"
                      okText="删除"
                      okType="danger"
                      cancelText="取消"
                      onConfirm={() => doDeleteVersion(v.version)}
                    >
                      <Button size="small" type="link" danger style={{ padding: 0 }}>删除</Button>
                    </Popconfirm>
                  )}
                </Space>
              </div>
            ),
          }))}
        />
      ) : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="从未发布过版本" style={{ margin: '12px 0' }} />}

      {/* 回滚事件 */}
      {status?.rollbacks && status.rollbacks.length > 0 && (
        <>
          <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>回滚记录</Text></Divider>
          <List
            size="small"
            dataSource={[...status.rollbacks].reverse()}
            renderItem={(r) => (
              <List.Item style={{ padding: '4px 0' }}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {new Date(r.at).toLocaleString('zh-CN')}：{r.from || '（无）'} → {r.to}
                </Text>
              </List.Item>
            )}
          />
        </>
      )}
    </>
  );

  // ── Schema Tab：模板定义（节点类型 / 边类型 / 字段 / 校验规则 / 布局配置）──
  const schemaTab = template ? (
    <>
      <Descriptions size="small" column={1} bordered style={{ marginBottom: 12 }}>
        <Descriptions.Item label="模板ID">{template.template_id}</Descriptions.Item>
        <Descriptions.Item label="版本">{template.template_version}</Descriptions.Item>
        <Descriptions.Item label="名称">{template.name}</Descriptions.Item>
        {template.description && <Descriptions.Item label="描述">{template.description}</Descriptions.Item>}
      </Descriptions>

      <Divider orientation="left" orientationMargin={0}>
        <Space size={4}><PartitionOutlined /><Text type="secondary" style={{ fontSize: 12 }}>节点类型（{template.node_types.length}）</Text></Space>
      </Divider>
      <Collapse
        size="small"
        items={template.node_types.map((nt) => ({
          key: nt.type,
          label: <Space size={4}><Tag color="blue" style={{ marginRight: 0 }}>{nt.type}</Tag><Text strong>{nt.label}</Text></Space>,
          children: (
            <div>
              {nt.style && (nt.style.color || nt.style.shape) && (
                <Space size={6} style={{ marginBottom: 8 }}>
                  <Text type="secondary" style={{ fontSize: 12 }}>样式：</Text>
                  {nt.style.color && <Tag style={{ marginRight: 0 }}>{nt.style.color}</Tag>}
                  {nt.style.shape && <Tag style={{ marginRight: 0 }}>{nt.style.shape}</Tag>}
                </Space>
              )}
              <Text type="secondary" style={{ fontSize: 12 }}>字段（{nt.fields.length}）</Text>
              <List
                size="small"
                dataSource={nt.fields}
                renderItem={(f) => (
                  <List.Item style={{ padding: '4px 0' }}>
                    <Space size={6} wrap>
                      <Text code style={{ fontSize: 12 }}>{f.key}</Text>
                      <Tag style={{ marginRight: 0 }}>{f.type}</Tag>
                      {f.required && <Tag color="red" style={{ marginRight: 0 }}>必填</Tag>}
                      <Text style={{ fontSize: 12 }}>{f.label}</Text>
                      {f.options && f.options.length > 0 && <Text type="secondary" style={{ fontSize: 11 }}>[{f.options.join(', ')}]</Text>}
                    </Space>
                  </List.Item>
                )}
              />
            </div>
          ),
        }))}
      />

      <Divider orientation="left" orientationMargin={0}>
        <Space size={4}><PartitionOutlined /><Text type="secondary" style={{ fontSize: 12 }}>边类型（{template.edge_types.length}）</Text></Space>
      </Divider>
      <Collapse
        size="small"
        items={template.edge_types.map((et) => ({
          key: et.type,
          label: <Space size={4}><Tag color="cyan" style={{ marginRight: 0 }}>{et.type}</Tag><Text strong>{et.label}</Text></Space>,
          children: (
            <div>
              <Space size={6} style={{ marginBottom: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>连接关系：</Text>
                <Text style={{ fontSize: 12 }}>{et.source_types.join(' | ')}</Text>
                <Text>→</Text>
                <Text style={{ fontSize: 12 }}>{et.target_types.join(' | ')}</Text>
              </Space>
              {et.fields.length > 0 && (
                <>
                  <Text type="secondary" style={{ fontSize: 12 }}>字段（{et.fields.length}）</Text>
                  <List
                    size="small"
                    dataSource={et.fields}
                    renderItem={(f) => (
                      <List.Item style={{ padding: '4px 0' }}>
                        <Space size={6} wrap>
                          <Text code style={{ fontSize: 12 }}>{f.key}</Text>
                          <Tag style={{ marginRight: 0 }}>{f.type}</Tag>
                          {f.required && <Tag color="red" style={{ marginRight: 0 }}>必填</Tag>}
                          <Text style={{ fontSize: 12 }}>{f.label}</Text>
                        </Space>
                      </List.Item>
                    )}
                  />
                </>
              )}
            </div>
          ),
        }))}
      />

      {Object.keys(template.validation_rules).length > 0 && (
        <>
          <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>校验规则</Text></Divider>
          <Space wrap>
            {Object.entries(template.validation_rules).map(([rule, enabled]) => (
              <Tag key={rule} color={enabled ? 'green' : 'default'} style={{ marginRight: 4 }}>
                {enabled ? '✓' : '✗'} {rule}
              </Tag>
            ))}
          </Space>
        </>
      )}

      {template.layout && (
        <>
          <Divider orientation="left" orientationMargin={0}><Text type="secondary" style={{ fontSize: 12 }}>布局配置</Text></Divider>
          <Descriptions size="small" column={1}>
            {template.layout.tree_edges && Array.isArray(template.layout.tree_edges) && template.layout.tree_edges.length > 0 && (
              <Descriptions.Item label="树骨架边">{template.layout.tree_edges.map((e) => typeof e === 'string' ? e : e.type).join(', ')}</Descriptions.Item>
            )}
            {template.layout.tree_parent && <Descriptions.Item label="父节点端">{template.layout.tree_parent}</Descriptions.Item>}
            {template.layout.default_layout && <Descriptions.Item label="默认布局">{template.layout.default_layout}</Descriptions.Item>}
            {template.layout.initial_collapse_depth !== undefined && <Descriptions.Item label="初始折叠深度">{template.layout.initial_collapse_depth}</Descriptions.Item>}
            {template.layout.default_hidden_edges && template.layout.default_hidden_edges.length > 0 && (
              <Descriptions.Item label="默认隐藏边">{template.layout.default_hidden_edges.join(', ')}</Descriptions.Item>
            )}
          </Descriptions>
        </>
      )}
    </>
  ) : templateError ? (
    <Alert type="error" showIcon message="模板加载失败" description={templateError} />
  ) : <Spin style={{ display: 'block', textAlign: 'center', padding: 24 }} />;

  return (
    <Drawer
      title={<Space><HistoryOutlined />{asset.name}</Space>}
      open={!!asset}
      onClose={onClose}
      width={720}
      destroyOnHidden
    >
      {loading && !status ? <Spin style={{ display: 'block', textAlign: 'center', padding: 40 }} /> : (
        <Tabs
          activeKey={activeTab}
          onChange={setActiveTab}
          items={[
            { key: 'overview', label: '概览', children: overviewTab },
            { key: 'schema', label: <Space size={2}><PartitionOutlined />Schema</Space>, children: schemaTab },
            {
              key: 'content', label: '内容浏览',
              children: hasPublished
                ? <ContentBrowser key={contentKey} asset={asset} />
                : <Alert type="info" showIcon message="发布版本后可浏览内容" />,
            },
            {
              key: 'diff', label: '版本对比',
              children: timeline.length >= 2
                ? <DiffView key={contentKey} asset={asset} versions={status!.versions} />
                : <Alert type="info" showIcon message="至少需要两个已发布版本才能对比" />,
            },
            {
              key: 'approval', label: '发布审批',
              children: requestsError
                ? <Alert type="error" showIcon message="审批列表加载失败" description={requestsError}
                    action={<Button size="small" onClick={() => { setRequests(null); setRequestsError(''); }}>重试</Button>} />
                : requests === null
                ? <Spin style={{ display: 'block', textAlign: 'center', padding: 24 }} />
                : requests.length === 0
                  ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无发布申请。发布审批默认启用，设置 REQUIRE_PUBLISH_APPROVAL=false 可关闭" style={{ padding: 24 }} />
                  : (
                    <List
                      size="small"
                      dataSource={requests}
                      renderItem={(rq) => (
                        <List.Item
                          style={{ padding: '8px 0' }}
                          actions={rq.status === 'pending' ? [
                            <Popconfirm key="ok" title="通过并发布？" description="按提交时的快照发布为新版本（非当前草稿）" okText="通过" cancelText="取消" onConfirm={() => doDecide(rq.id, true)}>
                              <Button size="small" type="primary" ghost>通过</Button>
                            </Popconfirm>,
                            <Popconfirm key="no" title="拒绝该申请？" okText="拒绝" okType="danger" cancelText="取消" onConfirm={() => doDecide(rq.id, false)}>
                              <Button size="small" danger>拒绝</Button>
                            </Popconfirm>,
                          ] : undefined}
                        >
                          <div style={{ width: '100%' }}>
                            <Space size={6} wrap>
                              <Tag color={rq.status === 'pending' ? 'orange' : rq.status === 'approved' ? 'green' : 'red'} style={{ marginRight: 0 }}>
                                {rq.status === 'pending' ? '待审批' : rq.status === 'approved' ? '已通过' : '已拒绝'}
                              </Tag>
                              <Text code style={{ fontSize: 12 }}>{rq.id}</Text>
                              <Text type="secondary" style={{ fontSize: 12 }}>{rq.stats.nodes} 节点 / {rq.stats.edges} 边</Text>
                              <Text type="secondary" style={{ fontSize: 12 }}>{new Date(rq.createdAt).toLocaleString('zh-CN')}</Text>
                              {rq.decidedAt && <Text type="secondary" style={{ fontSize: 12 }}>处理于 {new Date(rq.decidedAt).toLocaleString('zh-CN')}</Text>}
                            </Space>
                            {rq.note ? <div><Text type="secondary" style={{ fontSize: 12 }}>说明：{rq.note}</Text></div> : null}
                          </div>
                        </List.Item>
                      )}
                    />
                  ),
            },
            {
              key: 'audit', label: '审计日志',
              children: auditError
                ? <Alert type="error" showIcon message="审计日志加载失败" description={auditError}
                    action={<Button size="small" onClick={() => { setAudit(null); setAuditError(''); }}>重试</Button>} />
                : audit === null
                ? <Spin style={{ display: 'block', textAlign: 'center', padding: 24 }} />
                : audit.length === 0
                  ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无操作记录（发布/回滚/删除等操作会记录在此）" style={{ padding: 24 }} />
                  : (
                    <List
                      size="small"
                      dataSource={audit}
                      renderItem={(entry) => (
                        <List.Item style={{ padding: '6px 0' }}>
                          <div style={{ width: '100%' }}>
                            <Space size={6} wrap>
                              <Tag color={entry.action.includes('reject') ? 'red' : entry.action.includes('approve') || entry.action === 'publish' ? 'green' : 'blue'} style={{ marginRight: 0 }}>
                                {AUDIT_ACTION_LABEL[entry.action] ?? entry.action}
                              </Tag>
                              <Text type="secondary" style={{ fontSize: 12 }}>{new Date(entry.at).toLocaleString('zh-CN')}</Text>
                              {entry.version && <Text style={{ fontSize: 12 }}>{entry.version}</Text>}
                              {entry.from !== undefined && entry.from !== null && <Text style={{ fontSize: 12 }}>{entry.from} → {entry.to}</Text>}
                              {entry.requestId && <Text type="secondary" code style={{ fontSize: 11 }}>{entry.requestId}</Text>}
                              {entry.stats && <Text type="secondary" style={{ fontSize: 12 }}>{entry.stats.nodes} 节点 / {entry.stats.edges} 边</Text>}
                            </Space>
                            {entry.note ? <div><Text type="secondary" style={{ fontSize: 12 }}>{String(entry.note)}</Text></div> : null}
                          </div>
                        </List.Item>
                      )}
                    />
                  ),
            },
          ]}
        />
      )}

      {/* 同步到图数据库：动态目标（Neo4j / HugeGraph + Milvus）→ 启动 → 轮询进度 */}
      <Modal
        open={deployOpen}
        title={<Space size={6}><CloudUploadOutlined />同步到图数据库 — 【{asset.name || asset.assetId}@{deployVersion}】</Space>}
        width={720}
        styles={{ body: { maxHeight: '68vh', overflowY: 'auto' } }}
        onCancel={() => setDeployOpen(false)}
        footer={deployId ? null : ([
          <Button key="cancel" onClick={() => setDeployOpen(false)}>取消</Button>,
          <Button key="go" type="primary" loading={deployStarting} disabled={deployTargetsLoading || !deployTargets.length} onClick={doStartDeploy}>开始同步</Button>,
        ])}
      >
        {(() => {
          if (!deployId) {
            return (
              <Space direction="vertical" size={12} style={{ width: '100%' }}>
                {deployTargetError && (
                  <Alert type="error" showIcon message="部署目标加载失败" description={deployTargetError} />
                )}
                <Text type="secondary" style={{ fontSize: 12 }}>
                  将该发布版本的树结构本体（ROOT/DOMAIN/CATEGORY/LEAF + HAS_CHILD）与场景向量三层结构（Leaf→Scene→SceneText，1024 维）一体导入所选目标。
                  Neo4j 使用原生向量索引；HugeGraph 使用 Milvus 向量库。
                </Text>

                {/* 启动前的长耗时动作：增量要先回读服务器基线并算 diff，几十秒内没有轮询数据，
                    必须给出不确定态进度，否则看起来像点了没反应 */}
                {deployStarting && (
                  <div>
                    <Text style={{ fontSize: 13 }}>
                      正在准备部署：{deployMode === 'incremental' ? '回读服务器基线并计算差异' : '连接目标数据库'}…
                    </Text>
                    <div className="deploy-indeterminate" style={{ marginTop: 4 }} />
                  </div>
                )}

                {deployTargetsLoading && <Text type="secondary">正在加载部署目标...</Text>}
                {!deployTargetsLoading && !deployTargetOptions.length && (
                  <Alert type="warning" showIcon message="没有可用的部署目标，请检查 NEO4J_DEPLOY_URL / NEO4J_SSH_* / HUGEGRAPH_DEPLOY_* / MILVUS_* 配置" />
                )}
                {!!deployTargetOptions.length && (
                  <div>
                    <div style={{ marginBottom: 6 }}>
                      <Text strong style={{ fontSize: 13 }}>部署目标</Text>
                    </div>
                    <Checkbox.Group
                      disabled={deployTargetsLoading}
                      options={deployTargetOptions.map((t) => ({ label: t.label, value: t.id }))}
                      value={deployTargets}
                      onChange={(vals) => { setDeployTargets(vals as string[]); setDeployPreview(null); }}
                    />
                  </div>
                )}

                {/* 同步方式：由人显式选择，系统不会因为「差异大」擅自改成全量 */}
                {!!deployTargetOptions.length && (
                  <div>
                    <div style={{ marginBottom: 6 }}>
                      <Text strong style={{ fontSize: 13 }}>同步方式</Text>
                    </div>
                    <Radio.Group
                      value={deployMode}
                      onChange={(e) => {
                        const m = e.target.value as DeployMode;
                        setDeployMode(m);
                        if (m === 'incremental') doPreview();
                        else { setDeployPreview(null); setPreviewError(''); }
                      }}
                    >
                      <Space direction="vertical" size={4}>
                        <Radio value="full">
                          全量同步
                          <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>
                            先清空该 graph_id 的旧数据再整体写入（稳妥，耗时随数据量线性增长）
                          </Text>
                        </Radio>
                        <Radio value="incremental">
                          增量同步
                          <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>
                            只写新增与变更，删掉目标版本已不存在的（快；基线不可信或模型指纹变化时自动按全量执行）
                          </Text>
                        </Radio>
                      </Space>
                    </Radio.Group>
                  </div>
                )}

                {/* 预演结果 */}
                {deployMode === 'incremental' && (
                  <Card size="small" title={<span style={{ fontSize: 13 }}>本轮差异预演</span>}
                    extra={<Button size="small" type="link" loading={previewLoading}
                      onClick={() => doPreview()}>重新预演</Button>}>
                    {previewLoading && (
                      <Space size={6}>
                        <Spin size="small" />
                        <Text type="secondary">正在读取基线并计算差异…</Text>
                      </Space>
                    )}
                    {!previewLoading && previewError && (
                      <Alert type="warning" showIcon message="预演失败" description={previewError} />
                    )}
                    {!previewLoading && !previewError && !deployPreview && (
                      <Text type="secondary">选择目标后自动预演</Text>
                    )}
                    {!previewLoading && !previewError && deployPreview && (
                      <Space direction="vertical" size={10} style={{ width: '100%' }}>
                        {deployTargets.map((tid) => {
                          const t = deployPreview.targets[tid];
                          const label = deployTargetOptions.find((o) => o.id === tid)?.label || tid;
                          if (!t) return null;
                          if (!t.diff) {
                            return (
                              <Alert key={tid} type="info" showIcon
                                message={`${label}：无可用基线，本次将按全量执行`}
                                description={t.hint} />
                            );
                          }
                          const d = t.diff;
                          return (
                            <div key={tid} style={{ border: '1px solid var(--color-border-secondary)', borderRadius: 6, padding: 10 }}>
                              <div style={{ marginBottom: 6 }}>
                                <Text strong style={{ fontSize: 13 }}>{label}</Text>
                                <Tag color="purple" style={{ marginLeft: 8 }}>
                                  基线：{t.baseline ?? '—'}（服务器实际数据）
                                </Tag>
                              </div>
                              {t.manifest && (t.manifest.rewriteAll || t.manifest.source === 'file') && (
                                <Alert
                                  type={t.manifest.rewriteAll ? 'warning' : 'info'}
                                  showIcon
                                  style={{ marginBottom: 6 }}
                                  message={t.manifest.rewriteAll
                                    ? '向量将整表重写：模型指纹缺失或已变化'
                                    : '部署清单来自本地缓存（图库元数据不可用）'}
                                  description={t.manifest.rewriteAll
                                    ? `${t.manifest.rewriteReason || '指纹变化'}；本轮会按当前模型重写全部向量，但不额外调用 embedding`
                                    : '若本地缓存与库内不一致，以库内为准；本次基线仍来自服务器实际数据'}
                                />
                              )}
                              {t.manifest?.source === 'missing' && (
                                <Alert
                                  type="info"
                                  showIcon
                                  style={{ marginBottom: 6 }}
                                  message="未找到本地部署清单"
                                  description="图库与本地均无可用清单时，部署会按全量重写向量（不额外调用 embedding）；若图库内已有清单则以图库为准"
                                />
                              )}
                              <Space size={16} wrap>
                                <Text style={{ fontSize: 12 }}>
                                  节点 <Text type="success">+{d.nodes.added}</Text>{' '}
                                  <Text type="warning">~{d.nodes.changed}</Text>{' '}
                                  <Text type="danger">-{d.nodes.removed}</Text>{' '}
                                  <Text type="secondary">共 {d.nodes.total}</Text>
                                </Text>
                                <Text style={{ fontSize: 12 }}>
                                  边 <Text type="success">+{d.edges.added}</Text>{' '}
                                  <Text type="warning">~{d.edges.changed}</Text>{' '}
                                  <Text type="danger">-{d.edges.removed}</Text>{' '}
                                  <Text type="secondary">共 {d.edges.total}</Text>
                                </Text>
                                <Text style={{ fontSize: 12 }}>
                                  向量 <Text type="success">+{d.vectors.added}</Text>{' '}
                                  <Text type="warning">~{d.vectors.changed}</Text>{' '}
                                  {(d.vectors.metaChanged ?? 0) > 0 && (
                                    <Text type="warning">~{d.vectors.metaChanged}(仅标量)</Text>
                                  )}{' '}
                                  {d.vectors.rewriteAll && <Text type="danger">全量重写</Text>}{' '}
                                  <Text type="danger">-{d.vectors.removed}</Text>{' '}
                                  <Text type="secondary">共 {d.vectors.total}</Text>
                                </Text>
                              </Space>
                              <div style={{ marginTop: 6 }}>
                                {d.vectors.needEmbedding === 0 ? (
                                  <Text type="success" style={{ fontSize: 12 }}>向量全部可复用，无需调用 embedding</Text>
                                ) : (
                                  <Text style={{ fontSize: 12 }}>
                                    需重新向量化 <Text strong>{d.vectors.needEmbedding}</Text> 条
                                    （{(d.vectors.changeRate * 100).toFixed(1)}%）
                                  </Text>
                                )}
                                {d.nodes.added === 0 && d.nodes.changed === 0 && d.nodes.removed === 0
                                  && d.vectors.added === 0 && d.vectors.changed === 0 && d.vectors.removed === 0 && (
                                  <Text type="success" style={{ fontSize: 12, marginLeft: 8 }}>
                                    与基线完全一致
                                  </Text>
                                )}
                                {(d.vectors.metaChanged ?? 0) > 0 && (
                                  <div>
                                    <Text type="secondary" style={{ fontSize: 12 }}>
                                      其中 {d.vectors.metaChanged} 条仅标题/菜单/场景类型等标量变化，由 Milvus 标量对账补齐（不重新向量化）
                                    </Text>
                                  </div>
                                )}
                                {d.vectors.rewriteAll && (
                                  <div>
                                    <Text type="warning" style={{ fontSize: 12 }}>
                                      模型指纹变化：本轮按当前模型整表重写向量
                                    </Text>
                                  </div>
                                )}
                              </div>
                              {/* 内容体检：diff 只比文档语义，库里标题/场景字段/文本的偏差要单独看 */}
                              {t.content && (
                                <div style={{ marginTop: 6 }}>
                                  {t.content.ok ? (
                                    <Text type="success" style={{ fontSize: 12 }}>
                                      内容体检：标题 / 场景字段 / 文本 / 挂载端点均与目标版本一致
                                    </Text>
                                  ) : (
                                    <Space direction="vertical" size={2} style={{ width: '100%' }}>
                                      <Text type="warning" style={{ fontSize: 12 }}>
                                        内容体检发现偏差（不影响计数校验，增量会按目标版本覆盖写入）：
                                      </Text>
                                      {t.content.failures.map((f, i) => (
                                        <Text key={`f-${i}`} type="secondary" style={{ fontSize: 12 }}>· {f}</Text>
                                      ))}
                                      {(t.content.samples || []).map((s, i) => (
                                        <Text key={`s-${i}`} type="secondary" style={{ fontSize: 11 }}>样例 {s}</Text>
                                      ))}
                                    </Space>
                                  )}
                                </div>
                              )}
                            </div>
                          );
                        })}
                        <Text type="secondary" style={{ fontSize: 11 }}>
                          变更大小只影响耗时，不影响正确性；系统不会自动切换同步方式。
                        </Text>
                      </Space>
                    )}
                  </Card>
                )}
              </Space>
            );
          }
          const dp = deployProgress;
          const st = dp?.status;
          const emb = dp?.embedding;
          // pending：本轮需要重算的条数；materials：全量场景素材条数（增量时两者通常不相等）
          const embPending = emb?.pending ?? emb?.total ?? 0;
          const embPercent = embPending > 0 ? Math.round(((emb?.done ?? 0) / embPending) * 100) : 0;
          const embSkipped = !!emb && emb.status === 'done' && embPending === 0 && (emb.materials ?? 0) > 0;
          const targetLabel: Record<string, string> = { remote: '远程 Neo4j', 'hg-remote': '远程 HugeGraph + Milvus' };
          deployTargetOptions.forEach((t) => { targetLabel[t.id] = t.label; });
          return (
            <Space direction="vertical" size={6} style={{ width: '100%' }}>
              {st === 'failed' && <Alert type="error" showIcon message={`部署失败：${dp?.error ?? ''}`} />}
              {st === 'done' && <Alert type="success" showIcon message={`部署完成，耗时 ${((dp?.durationMs ?? 0) / 1000).toFixed(1)}s`} />}
              {emb && (embPending > 0 || emb.status === 'running' || (emb.materials ?? 0) > 0) && (
                <>
                  <Text style={{ fontSize: 13 }}>
                    {embSkipped
                      ? `场景素材向量化：无需重算，复用 ${emb.materials ?? 0} 条已有向量`
                      : `场景素材向量化：${embPending > 0 ? `${emb.done ?? 0}/${embPending}（${embPercent}%）` : '准备中…'}`}
                  </Text>
                  {embPending > 0
                    ? <Progress percent={embPercent} status={st === 'failed' ? 'exception' : st === 'done' ? 'success' : 'active'} />
                    : embSkipped ? null : <div className="deploy-indeterminate" style={{ marginTop: 4 }} />}
                  {!embSkipped && ((emb.cacheHits ?? 0) > 0 || (emb.requested ?? 0) > 0) && (
                    <Text type="secondary" style={{ fontSize: 11 }}>
                      待重算 {embPending} 条 · 缓存命中 {emb.cacheHits ?? 0} 条 · 请求 {emb.requested ?? 0} 条（全量素材 {emb.materials ?? 0} 条）
                    </Text>
                  )}
                </>
              )}
              {(Object.entries(dp?.targets ?? {}) as [string, DeployTargetProgress][]).map(([id, tp]) => {
                const s = tp.summary;
                // 后端只在增量模式下发射 reconcile（校准向量库标量），全量（含「基线不可信」自动降级）
                // 时计划里仍保留该步、却永远不会触发，运行中会一直停在「待执行」，与同时进行的闭合校验矛盾。
                // 判定为跳过的依据：请求即全量 / 实际生效的全量 / diff 声明按全量执行 /
                // closure 已开始但 reconcile 仍未启动（增量下该步一定先于 closure）。
                const allSteps = tp.steps ?? [];
                const closureStep = allSteps.find((x) => x.phase === 'closure');
                const reconcileStep = allSteps.find((x) => x.phase === 'reconcile');
                const reconcileSkipped = tp.mode === 'full'
                  || s?.mode === 'full'
                  || allSteps.some((x) => x.phase === 'diff' && x.detail?.mode === 'full')
                  || (!!reconcileStep && reconcileStep.status === 'pending'
                    && !!closureStep && (closureStep.status === 'running' || closureStep.status === 'done'));
                // 按真实执行顺序展示，而不是事件到达顺序（diff 会最先到、但不能排最后）
                const steps = allSteps
                  .filter((x) => !(reconcileSkipped && x.phase === 'reconcile'))
                  .sort((a, b) => phaseOrder(a.phase) - phaseOrder(b.phase));
                const doneSteps = steps.filter((x) => x.status === 'done').length;
                const failedSteps = steps.filter((x) => x.status === 'failed').length;
                const totalSteps = steps.length;
                // 正在执行的子任务按其自身进度折算，长阶段也能看到总进度在动
                const runningStep = steps.find((x) => x.status === 'running');
                const runningFraction = runningStep && runningStep.total && runningStep.total > 0
                  ? Math.min(0.99, (runningStep.done ?? 0) / runningStep.total)
                  : 0;
                const overallPercent = totalSteps
                  ? Math.min(100, Math.round(((doneSteps + runningFraction) / totalSteps) * 100))
                  : 0;
                const stepTag = (status: DeployStepProgress['status']) => {
                  if (status === 'done') return <Tag color="success" style={{ margin: 0, minWidth: 56, textAlign: 'center', fontSize: 11 }}>完成</Tag>;
                  if (status === 'running') return <Tag color="processing" style={{ margin: 0, minWidth: 56, textAlign: 'center', fontSize: 11 }}>执行中</Tag>;
                  if (status === 'failed') return <Tag color="error" style={{ margin: 0, minWidth: 56, textAlign: 'center', fontSize: 11 }}>失败</Tag>;
                  return <Tag style={{ margin: 0, minWidth: 56, textAlign: 'center', fontSize: 11 }}>待执行</Tag>;
                };
                return (
                  <div key={id} style={{ border: '1px solid #f0f0f0', borderRadius: 6, padding: 8, marginBottom: 8 }}>
                    <Space size={8} style={{ width: '100%', justifyContent: 'space-between' }}>
                      <Space size={8}>
                        <Text strong style={{ fontSize: 13 }}>{targetLabel[id] ?? id}</Text>
                        {tp.backend && <Tag style={{ fontSize: 11 }}>{tp.backend}</Tag>}
                      </Space>
                      <Space size={6}>
                        <Text type="secondary" style={{ fontSize: 12 }}>
                          子任务 {doneSteps}/{totalSteps}{failedSteps ? `（失败 ${failedSteps}）` : ''}
                        </Text>
                        {tp.status === 'pending' && <Tag>等待中</Tag>}
                        {tp.status === 'running' && <Tag color="processing">执行中</Tag>}
                        {tp.status === 'ok' && <Tag color="success">成功 {((s?.durationMs ?? 0) / 1000).toFixed(1)}s</Tag>}
                        {tp.status === 'failed' && <Tag color="error">失败</Tag>}
                      </Space>
                    </Space>
                    <Progress
                      percent={overallPercent}
                      size="small"
                      showInfo={false}
                      status={tp.status === 'failed' ? 'exception' : tp.status === 'ok' ? 'success' : 'active'}
                      style={{ margin: '4px 0' }}
                    />
                    {steps.map((step, idx) => {
                      const percent = step.total && step.total > 0
                        ? Math.min(100, Math.round(((step.done ?? 0) / step.total) * 100))
                        : 0;
                      // 增量且没有需要重算的向量时，后端只发 summary（written=0），没有真实批次；
                      // 步骤收口为 done 但没有 done/total，用「已跳过」而不是「已完成」表达。
                      const vectorsSkipped = step.phase === 'vectors' && step.status === 'done'
                        && !(step.total && step.total > 0)
                        && step.detail && typeof step.detail.written === 'number'
                        && (step.detail.written as number) === 0;
                      const detailText = step.detail
                        ? Object.entries(step.detail)
                          .filter(([, v]) => v !== '' && v !== null && v !== undefined)
                          .slice(0, 4)
                          .map(([k, v]) => `${k}=${String(v)}`)
                          .join(' · ')
                        : '';
                      return (
                        <div key={`${id}-${step.phase}-${idx}`} style={{ padding: '2px 0' }}>
                          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                            {stepTag(step.status)}
                            <div style={{ flex: 1, minWidth: 0 }}>
                              <Text style={{ fontSize: 12 }}>
                                {DEPLOY_PHASE_LABEL[step.phase] ?? step.phase}
                                {step.label ? <Text type="secondary" style={{ fontSize: 12 }}>{` · ${step.label}`}</Text> : null}
                              </Text>
                              {detailText && <div><Text type="secondary" style={{ fontSize: 11 }}>{detailText}</Text></div>}
                            </div>
                            <div style={{ width: 170 }}>
                              {step.total && step.total > 0 ? (
                                <Progress
                                  percent={percent}
                                  size="small"
                                  status={step.status === 'failed' ? 'exception' : step.status === 'done' ? 'success' : 'active'}
                                  format={() => `${step.done ?? 0}/${step.total}`}
                                />
                              ) : step.status === 'running' ? (
                                // 无总数阶段（diff / 连接 / 建索引 / 闭合校验等）也给一条不确定态进度条，
                                // 避免长耗时操作看起来像卡死
                                <div className="deploy-indeterminate" />
                              ) : (
                                <Text type="secondary" style={{ fontSize: 11 }}>
                                  {step.status === 'done' ? (vectorsSkipped ? '已跳过' : '已完成') : ''}
                                </Text>
                              )}
                            </div>
                          </div>
                          {(() => {
                            // 只展示有信息量的分项（有进度或备注），避免空标签占行
                            const subs = (step.labels ?? []).filter((l) => l.total > 0 || l.note);
                            if (subs.length <= 1) return null;
                            return (
                              <div style={{ paddingLeft: 64 }}>
                                <Text type="secondary" style={{ fontSize: 11 }}>
                                  {subs.map((l) => `${l.label}${l.total > 0 ? ` ${l.done}/${l.total}` : ''}${l.note ? `（${l.note}）` : ''}`).join(' · ')}
                                </Text>
                              </div>
                            );
                          })()}
                        </div>
                      );
                    })}
                    {tp.status === 'failed' && tp.error && <div><Text type="danger" style={{ fontSize: 12 }}>{tp.error}</Text></div>}
                    {tp.status === 'ok' && s && (() => {
                      const skipped = s.tree?.relationSkipped;
                      const skippedTotal = skipped ? (skipped.same_as || 0) + (skipped.confusable_with || 0) : 0;
                      return (
                        <div>
                          {s.manifest?.gate && s.manifest.gate.ok === false && (
                            <Alert
                              type="warning"
                              showIcon
                              style={{ marginBottom: 4 }}
                              message={
                                s.mode === 'full'
                                  ? `基线不可信（${s.manifest.gate.reason || '原因未知'}），本次已按全量执行`
                                  : `基线不可信（${s.manifest.gate.reason || '原因未知'}），本次按增量执行，仅写入待写向量`
                              }
                            />
                          )}
                          {s.manifest?.rewriteAll && (
                            <div style={{ marginBottom: 4 }}>
                              <Tag color="gold">向量整表重写</Tag>
                              <Text type="secondary" style={{ fontSize: 12 }}>
                                模型指纹 {s.manifest.currentKey}
                                {s.manifest.previousKey ? ` ← ${s.manifest.previousKey}` : ''}
                                {s.manifest.rewriteReason ? `（${s.manifest.rewriteReason}）` : ''}
                              </Text>
                            </div>
                          )}
                          <Text type="secondary" style={{ fontSize: 12 }}>
                            {s.vectors ? `向量 SceneText=${s.vectors.sceneText} Scene=${s.vectors.scene} Leaf=${s.vectors.leaf}${s.vectors.hasScene !== undefined ? ` HAS_SCENE=${s.vectors.hasScene} HAS_TEXT=${s.vectors.hasText}` : ''}${s.vectors.closed ? '（闭合✓）' : ''}；` : ''}
                            {s.treeCounts ? `树 ROOT=${s.treeCounts.root} DOMAIN=${s.treeCounts.domain} CATEGORY=${s.treeCounts.category} LEAF=${s.treeCounts.leaf} HAS_CHILD=${s.treeCounts.hasChild} SAME_AS=${s.treeCounts.sameAs ?? 0} CONFUSABLE=${s.treeCounts.confusable ?? 0}（孤儿 ${s.treeCounts.orphan}）；` : ''}
                            {s.vertices ? `顶点 FunctionNode=${s.vertices.functionNode} Scene=${s.vertices.scene} SceneText=${s.vertices.sceneText}；` : ''}
                            {s.edges ? `边 HAS_CHILD=${s.edges.hasChild} SAME_AS=${s.edges.sameAs ?? 0} CONFUSABLE_WITH=${s.edges.confusableWith ?? 0} HAS_SCENE=${s.edges.hasScene} HAS_TEXT=${s.edges.hasText}；` : ''}
                            {skippedTotal ? `关系跳过 SAME_AS=${skipped?.same_as ?? 0} CONFUSABLE_WITH=${skipped?.confusable_with ?? 0}；` : ''}
                            {s.counts ? `孤儿=${s.counts.orphan}；` : ''}
                            {s.vector ? `Milvus 向量=${s.vector.count}/${s.vector.expected}${(s.vector.scalars?.repaired ?? 0) > 0 ? `（标量校准 ${s.vector.scalars?.repaired} 条）` : ''}；` : ''}
                            {s.closure ? [
                              `闭合${s.closure.ok ? '✓' : '✗'}`,
                              `哈希${[s.closure.nodesHashed, s.closure.scenesHashed, s.closure.textsHashed, s.closure.edgesHashed].filter((v) => v !== false).length}/4`,
                              s.closure.idSetsClosed === false ? 'ID集合✗' : '',
                              s.closure.vectorScalarsClosed === false ? '标量✗' : '',
                              s.closure.vectorFreshnessClosed === false ? '抽样✗' : '',
                              s.closure.propsClosed === false ? '属性✗' : '',
                            ].filter(Boolean).join(' · ') : ''}
                          </Text>
                          {s.closure && !s.closure.ok && (s.closure.failures ?? []).slice(0, 3).map((f, i) => (
                            <div key={`closure-f-${i}`}>
                              <Text type="danger" style={{ fontSize: 12 }}>· {f}</Text>
                            </div>
                          ))}
                        </div>
                      );
                    })()}
                  </div>
                );
              })}
            </Space>
          );
        })()}
      </Modal>

    </Drawer>
  );
}
