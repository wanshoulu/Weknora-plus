/**
 * V4.1 意图图谱节点 id 派生与资源注册表读取（纯函数，可单测）
 *
 * 对齐 docs/intent-graph-schema-v4.md v4.1：
 *   层级       → 子 id = 父 id + '.' + slug（无 ASCII 字符时退回 hash）
 *   资源注册表 → document.metadata.v4ResourceRegistries = {capabilities,faqs,policies,skillBindings}
 */
import type { GraphDocument } from '@/api/orgGraph';

export const V4_CAPABILITY_KINDS = ['mcp-tool', 'skill', 'workflow', 'agent', 'menu-nav'] as const;

/** V4.1 资源注册表（§7） */
export interface V41Registries {
  capabilities: Record<string, unknown>[];
  faqs: Record<string, unknown>[];
  policies: Record<string, unknown>[];
  skillBindings: Record<string, unknown>[];
}

/** 从标题派生 ASCII slug（id 只允许 ^[a-z0-9.-]+$；无 ASCII 字符时退回 base36 hash） */
function asciiSlug(title: string): string {
  const slug = String(title || '').toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 40);
  return slug;
}

function shortHash(text: string): string {
  let h = 5381;
  for (let i = 0; i < text.length; i += 1) h = ((h << 5) + h + text.charCodeAt(i)) | 0;
  return (h >>> 0).toString(36);
}

/**
 * V4 规范的新节点 id：子 id = 父id + '.' + slug（无 ASCII 时用 hash）；ROOT 无父时用根段。
 * existingIds 用于保证全图唯一（冲突时追加 -hash 短后缀）。
 */
export function deriveV4NodeId(nodeType: string, parentId: string | null, title: string, existingIds: Set<string>): string {
  const base = asciiSlug(title) || shortHash(String(title || '') + nodeType);
  const prefix = parentId && parentId.trim() ? parentId.trim() + '.' : (nodeType === 'ROOT' ? 'root' : 'n') + '.';
  let id = prefix + base;
  if (!existingIds.has(id)) return id;
  id = prefix + base + '-' + shortHash(base + String(existingIds.size));
  let n = 2;
  while (existingIds.has(id)) { id = prefix + base + '-' + n; n += 1; }
  return id;
}

/** 读文档 metadata.v4ResourceRegistries（缺省补空表） */
export function readRegistries(document: GraphDocument): V41Registries {
  const reg = ((document.metadata || {}) as Record<string, unknown>).v4ResourceRegistries as Partial<V41Registries> | undefined;
  return {
    capabilities: Array.isArray(reg?.capabilities) ? reg!.capabilities! : [],
    faqs: Array.isArray(reg?.faqs) ? reg!.faqs! : [],
    policies: Array.isArray(reg?.policies) ? reg!.policies! : [],
    skillBindings: Array.isArray(reg?.skillBindings) ? reg!.skillBindings! : [],
  };
}
