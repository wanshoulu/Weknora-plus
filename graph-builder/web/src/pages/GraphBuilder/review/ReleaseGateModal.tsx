/**
 * 发布门禁弹窗（两个建图入口共用）
 *
 * 打开时先跑 POST /release-gate 预检：
 *   阻断项（未结算增强值 / 校验失败 / 场景守卫 C 类）→ 禁止发布，提供「去处理」
 *   提醒项（门禁警告）→ 仅提示，可勾选知悉
 * 发布动作仍由页面持有（onConfirm），本组件只负责展示与门禁拦截。
 */
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { Alert, Button, Checkbox, Input, List, Modal, Space, Spin, Tag, Typography } from 'antd';
import { CheckCircleOutlined, CloseCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { getReleaseGate, type ReleaseGate, type ReleaseGateItem, type GraphDocument } from '@/api/orgGraph';
import { message } from '@/utils/antdStatic';

const { Text, Paragraph } = Typography;

export interface ReleaseGateModalProps {
  open: boolean;
  asset: string;
  document: GraphDocument | null;
  dirty?: boolean;
  saving?: boolean;
  publishing?: boolean;
  note: string;
  nameValue?: string;
  onNameChange?: (value: string) => void;
  onNoteChange: (value: string) => void;
  /** 额外提示区（例如「草稿保存于回滚之前」） */
  extra?: ReactNode;
  onSaveFirst?: () => Promise<void> | void;
  onGoFix: (item: ReleaseGateItem) => void;
  onConfirm: () => Promise<void> | void;
  onClose: () => void;
}

function GateItemRow({ item, onGoFix }: { item: ReleaseGateItem; onGoFix: (item: ReleaseGateItem) => void }) {
  return (
    <List.Item
      actions={[
        <Button size="small" type="link" key="fix" onClick={() => onGoFix(item)}>去处理</Button>,
      ]}
    >
      <div style={{ width: '100%' }}>
        <Space size={6} wrap>
          <Tag color={item.severity === 'blocker' ? 'red' : 'gold'} style={{ marginRight: 0 }}>
            {item.severity === 'blocker' ? '阻断' : '提醒'}
          </Tag>
          <Text style={{ fontSize: 13 }}>{item.message}</Text>
          {typeof item.count === 'number' && item.count > 0 && <Text type="secondary" style={{ fontSize: 11 }}>共 {item.count} 项</Text>}
        </Space>
      </div>
    </List.Item>
  );
}

export function ReleaseGateModal({
  open, asset, document, dirty, saving, publishing, note, nameValue, onNameChange, onNoteChange,
  extra, onSaveFirst, onGoFix, onConfirm, onClose,
}: ReleaseGateModalProps) {
  const [gate, setGate] = useState<ReleaseGate | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);
  const [ackWarnings, setAckWarnings] = useState(false);
  const [refreshToken, setRefreshToken] = useState(0);

  useEffect(() => {
    if (!open || !asset || !document) return;
    let cancelled = false;
    setLoading(true);
    setError(undefined);
    setAckWarnings(false);
    getReleaseGate(asset, document)
      .then((result) => { if (!cancelled) setGate(result); })
      .catch((reason) => { if (!cancelled) setError(reason instanceof Error ? reason.message : '门禁检查失败'); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [open, asset, refreshToken]); // document 变化不自动重拉，由「重新检查」触发

  const blockers = gate?.blockers || [];
  const warnings = gate?.warnings || [];
  const blocked = blockers.length > 0;
  const needAck = warnings.length > 0 && !ackWarnings;

  const doConfirm = useCallback(async () => {
    if (blocked) {
      message.warning('存在阻断项，请先处理后再发布');
      return;
    }
    if (needAck) {
      message.warning('请先勾选「我已了解上述提醒」');
      return;
    }
    await onConfirm();
  }, [blocked, needAck, onConfirm]);

  return (
    <Modal
      title="发布前检查"
      open={open}
      width={680}
      onCancel={onClose}
      confirmLoading={publishing}
      okText="确认发布"
      cancelText="取消"
      okButtonProps={{ disabled: loading || blocked || needAck || !!error }}
      footer={[
        <Button key="refresh" icon={<ReloadOutlined />} loading={loading} onClick={() => setRefreshToken((token) => token + 1)}>
          重新检查
        </Button>,
        dirty && onSaveFirst ? (
          <Button key="save" loading={saving} onClick={() => { void onSaveFirst(); }}>先保存草稿</Button>
        ) : null,
        <Button key="cancel" onClick={onClose}>取消</Button>,
        <Button key="ok" type="primary" loading={publishing} disabled={loading || blocked || needAck || !!error} onClick={() => { void doConfirm(); }}>
          确认发布
        </Button>,
      ]}
    >
      {loading && (
        <div style={{ textAlign: 'center', padding: 24 }}><Spin /></div>
      )}
      {error && <Alert type="error" showIcon message="门禁检查失败" description={error} style={{ marginBottom: 12 }} />}
      {!loading && gate && (
        <>
          <Space wrap style={{ marginBottom: 10 }}>
            {gate.passed
              ? <Tag color="green" icon={<CheckCircleOutlined />}>门禁通过</Tag>
              : <Tag color="red" icon={<CloseCircleOutlined />}>{blockers.length} 项阻断</Tag>}
            {warnings.length > 0 && <Tag color="gold">{warnings.length} 项提醒</Tag>}
          </Space>
          {gate.quality && (
            <Paragraph type="secondary" style={{ fontSize: 11, marginBottom: 8 }}>
              质检扫描：error {gate.quality.errorCount} / warning {gate.quality.warningCount} / info {gate.quality.infoCount}
              {gate.quality.topErrors.length ? `（TOP：${gate.quality.topErrors.map((item) => `${item.rule}×${item.count}`).join('、')}）` : ''}
            </Paragraph>
          )}
          {gate.quality?.score && (() => {
            const score = gate.quality!.score!;
            const grade = score.grade || 'F';
            const color = grade === 'A' ? '#52c41a' : grade === 'B' ? '#1677ff' : grade === 'C' ? '#faad14' : grade === 'D' ? '#fa8c16' : '#f5222d';
            return (
              <div style={{ marginBottom: 10, padding: '8px 10px', background: '#fafafa', borderRadius: 8, border: '1px solid #f0f0f0' }}>
                <Space size={8} wrap>
                  <Text strong style={{ fontSize: 18, color }}>{score.overall === null ? '—' : score.overall}</Text>
                  <Tag color={color === '#52c41a' ? 'green' : color === '#1677ff' ? 'blue' : color === '#faad14' ? 'gold' : 'volcano'} style={{ margin: 0 }}>
                    {grade}
                  </Tag>
                  {score.blocking ? <Tag color="red" style={{ margin: 0 }}>存在阻断项</Tag> : null}
                  <Text type="secondary" style={{ fontSize: 11 }}>评分口径 {score.rulesVersion}</Text>
                </Space>
                <div style={{ fontSize: 11, color: '#86909c', marginTop: 4 }}>
                  {score.dimensions.map((dim) => `${dim.name} ${dim.skipped ? '未评估' : dim.score}`).join(' · ')}
                </div>
                {score.advice.length > 0 ? (
                  <div style={{ fontSize: 11, color: '#4e5969', marginTop: 4 }}>
                    改进建议：{score.advice.slice(0, 3).map((item) => item.label).join('；')}
                  </div>
                ) : null}
              </div>
            );
          })()}
          {dirty && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 10 }}
              message="当前有未保存的修改"
              description="门禁基于当前编辑内容计算；发布前建议先保存草稿，避免审批快照与草稿不一致。"
            />
          )}
          {extra}
          {blockers.length > 0 && (
            <div style={{ marginBottom: 10 }}>
              <Text strong style={{ fontSize: 13 }}>阻断项</Text>
              <List size="small" dataSource={blockers} renderItem={(item) => <GateItemRow item={item} onGoFix={onGoFix} />} />
            </div>
          )}
          {warnings.length > 0 && (
            <div style={{ marginBottom: 10 }}>
              <Text strong style={{ fontSize: 13 }}>提醒项（不阻断发布）</Text>
              <List size="small" dataSource={warnings} renderItem={(item) => <GateItemRow item={item} onGoFix={onGoFix} />} />
              <Checkbox checked={ackWarnings} onChange={(event) => setAckWarnings(event.target.checked)}>
                <Text style={{ fontSize: 12 }}>我已了解上述提醒，确认继续发布</Text>
              </Checkbox>
            </div>
          )}
          {nameValue !== undefined && onNameChange && (
            <div style={{ marginBottom: 8 }}>
              <Text style={{ fontSize: 12 }}>图谱名称</Text>
              <Input value={nameValue} onChange={(event) => onNameChange(event.target.value)} placeholder="图谱名称（留空自动生成）" />
            </div>
          )}
          <div>
            <Text style={{ fontSize: 12 }}>发布说明</Text>
            <Input.TextArea rows={2} value={note} onChange={(event) => onNoteChange(event.target.value)} placeholder="本次发布的内容说明（可选）" />
          </div>
        </>
      )}
    </Modal>
  );
}
