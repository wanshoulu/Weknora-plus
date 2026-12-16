/**
 * 自动建图材料库纯函数：填充取证文本
 */

/** 一份上传材料（解析+体检后入库；text 是抽取与填充的原文依据，sheets 只在 xlsx 有值） */
export interface BuildMaterial {
  id: string;
  name: string;
  chars: number;
  text: string;
  sheets: { name: string; headers: string[]; rows: number; data?: string[][]; dataTruncated?: boolean }[] | null;
  triageMode: 'extract' | 'suggest_tabular' | 'low_relevance' | 'reject';
  addedAt: number;
}

/** 填充取证文本：材料按上传顺序拼接（带名称标记），总量截断到 cap（服务端 buildFillPrompt 30k） */
export function buildFillSourceText(materials: BuildMaterial[], cap = 30000): string {
  const parts: string[] = [];
  let total = 0;
  for (const m of materials) {
    if (total >= cap) break;
    const body = m.text.slice(0, cap - total);
    const header = `【材料：${m.name}】\n`;
    parts.push(header + body);
    total += header.length + body.length;
  }
  return parts.join('\n\n');
}
