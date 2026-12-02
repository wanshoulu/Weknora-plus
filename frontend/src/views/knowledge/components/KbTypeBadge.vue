<template>
  <span class="kb-type-badge-wrap">
    <span class="kb-type-badge" :class="'is-' + normalizedType">{{ t(labelKey) }}</span>
    <span v-if="wiki" class="kb-type-badge is-wiki">Wiki</span>
  </span>
</template>

<script setup lang="ts">
/**
 * 知识库类型标签（列表卡片头部）：彩色胶囊一眼区分类型。
 * 类型取值与后端 KnowledgeBaseType 对齐（internal/types/knowledgebase.go）：
 *   document=向量/文档知识库 · faq=问答 · graph=知识图谱
 * wiki 不是独立 type，而是 indexing_strategy.wiki_enabled 特性 → 叠加一枚 Wiki 徽标
 * （文档型+Wiki 的知识库会同时显示两枚）。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ type?: string; wiki?: boolean }>()
const { t } = useI18n()

const normalizedType = computed(() => {
  const ty = props.type || 'document'
  return ['document', 'faq', 'graph'].includes(ty) ? ty : 'document'
})
const labelKey = computed(() => `knowledgeList.typeBadge.${normalizedType.value}`)
</script>

<style scoped lang="less">
.kb-type-badge-wrap {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  min-width: 0;
  /* card-title 是 flex:1，会把标签推到卡片最右缘；
     margin-right:auto 吃掉剩余空间，让标签紧贴标题右侧 */
  margin-right: auto;
}
.kb-type-badge {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 7px;
  border-radius: 9px;
  font-size: var(--app-text-2xs);
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  letter-spacing: 0.02em;
  user-select: none;

  &.is-document {
    color: var(--td-brand-color-active, #0052d9);
    background: color-mix(in srgb, var(--td-brand-color, #0052d9) 10%, transparent);
    border: 1px solid color-mix(in srgb, var(--td-brand-color, #0052d9) 22%, transparent);
  }
  &.is-faq {
    color: var(--weknora-faq-color, #0052d9);
    background: color-mix(in srgb, var(--weknora-faq-color, #0052d9) 10%, transparent);
    border: 1px solid color-mix(in srgb, var(--weknora-faq-color, #0052d9) 22%, transparent);
  }
  &.is-graph {
    color: var(--weknora-graph-color, #6b5bd2);
    background: color-mix(in srgb, var(--weknora-graph-color, #6b5bd2) 12%, transparent);
    border: 1px solid color-mix(in srgb, var(--weknora-graph-color, #6b5bd2) 26%, transparent);
  }
  &.is-wiki {
    /* 不用 success 绿：本主题 --td-brand-color 即绿色，会与向量知识库标签撞色；
       改用青色与四种类型色拉开区分度 */
    color: #08979c;
    background: rgba(8, 151, 156, 0.1);
    border: 1px solid rgba(8, 151, 156, 0.26);
  }
}
</style>
