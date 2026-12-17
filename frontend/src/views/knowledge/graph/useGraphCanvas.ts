/**
 * 图谱画布 postMessage 白名单桥（composable）。
 *
 * 画布是 public/tools/graph-intent-visual.html（vis-network）的 iframe，
 * embed=1 模式下由父页面下发数据与指令。这里参考 graph-builder-java/web
 * 的 frameBridge.ts 重写为 Vue composable：只信任同源、iframe 自身窗口、
 * 且类型在白名单内的消息。
 */
import { onMounted, onUnmounted, ref, type Ref } from 'vue';

const TRUSTED_MESSAGE_TYPES = new Set([
  'graphReady',
  'graphLoaded',
  'graphError',
  'nodeSelected',
  'edgeSelected',
  'selectionChanged',
  'positionsData',
  'imageData',
  'imageError',
  'connectRequest',
  'connectToCanvasRequest',
  'addNodeRequest',
  'contextMenu',
  'dragEnd',
  'copyRequest',
  'pasteRequest',
  'deleteSelectionRequest',
  'graphData',
]);

export type GraphCanvasMessage = Record<string, unknown> & { type: string };

export function useGraphCanvas(iframeRef: Ref<HTMLIFrameElement | null>) {
  const frameReady = ref(false);
  const frameError = ref('');
  const nodeCount = ref(0);
  const selectedNode = ref<Record<string, unknown> | null>(null);

  const handlers: Array<(msg: GraphCanvasMessage) => void> = [];

  const handleMessage = (event: MessageEvent) => {
    if (event.origin !== window.location.origin) return;
    if (!event.source || event.source !== iframeRef.value?.contentWindow) return;
    const data = event.data as GraphCanvasMessage | null;
    if (!data || typeof data !== 'object') return;
    if (typeof data.type !== 'string' || !TRUSTED_MESSAGE_TYPES.has(data.type)) return;

    if (data.type === 'graphReady') frameReady.value = true;
    if (data.type === 'graphLoaded') nodeCount.value = Number(data.nodeCount) || 0;
    if (data.type === 'graphError') frameError.value = String(data.error || '');
    if (data.type === 'nodeSelected') {
      selectedNode.value = (data.nodeData as Record<string, unknown> | null) || null;
    }
    handlers.forEach((handler) => handler(data));
  };

  /** 向 iframe 下发消息；画布未就绪时返回 false。
   *  统一做 plain 化：调用方传 Vue reactive Proxy（ref/computed 数据）时
   *  postMessage 结构化克隆会抛 DataCloneError（模板插入实测），在源头兜底护住所有调用点。 */
  const post = (message: Record<string, unknown>): boolean => {
    const win = iframeRef.value?.contentWindow;
    if (!frameReady.value || !win) return false;
    let plain = message;
    try {
      win.postMessage(plain, window.location.origin);
      return true;
    } catch (e) {
      // Proxy 无法克隆：JSON 序列化转 plain 后重发（无法序列化的内容本来就不该跨 iframe）
      try {
        plain = JSON.parse(JSON.stringify(message));
        win.postMessage(plain, window.location.origin);
        return true;
      } catch (e2) {
        console.error('[GraphCanvas] post failed (not serializable):', e2);
        return false;
      }
    }
  };

  const onCanvasMessage = (handler: (msg: GraphCanvasMessage) => void) => {
    handlers.push(handler);
  };

  onMounted(() => window.addEventListener('message', handleMessage));
  onUnmounted(() => window.removeEventListener('message', handleMessage));

  return { frameReady, frameError, nodeCount, selectedNode, post, onCanvasMessage };
}
