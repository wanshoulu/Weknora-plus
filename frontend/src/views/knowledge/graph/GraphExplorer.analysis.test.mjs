// GraphExplorer 图谱分析数据源契约（静态源码门禁）
//
// native 与 schema 图谱都优先使用服务端有界快照；服务端不可用或返回空图时
// 回退到画布本地算法。schema 模式曾只在本地计算，导致大图分析口径与后端不一致。
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const src = readFileSync(join(here, 'GraphExplorer.vue'), 'utf8')
const script = src.split('<script setup lang="ts">')[1]?.split('</script>')[0] ?? ''
const analysisStart = script.indexOf('const runServerAnalysis')
const analysisEnd = script.indexOf('const onAnalysisItemClick')
const analysisBlock = script.slice(analysisStart, analysisEnd)

test('native 与 schema 图谱统一优先走服务端分析 API', () => {
  assert.ok(analysisStart > 0, '必须定义服务端分析入口')
  assert.match(analysisBlock, /getKbGraphAnalytics\(kbId, 15\)/, '中心性/度分布必须调用服务端分析')
  assert.match(analysisBlock, /getKbGraphAnalytics\(kbId, 50\)/, '社区发现必须调用服务端分析')
  assert.match(analysisBlock, /getKbGraphPath\(kbId, \{/, '最短路径必须调用服务端接口')
  assert.match(analysisBlock, /if \(!demoMode\.value\)/, '仅演示模式跳过服务端分析')
  assert.match(analysisBlock, /runServerAnalysis\(doc, truncatedSuffix\)/, '分析入口必须调用服务端实现')
  assert.doesNotMatch(analysisBlock, /isNative\.value/, '服务端分析不得再按 native 开关分流')
})

test('服务端分析失败或返回空图时回退本地算法', () => {
  assert.match(analysisBlock, /r\.node_count === 0 && doc\.nodes\.length > 0\) return null/,
    '服务端空图不得覆盖本地画布结果')
  assert.match(analysisBlock, /catch \(error\) \{[\s\S]*?server graph analysis failed, falling back to local/,
    '服务端异常必须降级到本地算法')
  assert.match(analysisBlock, /computeCentrality\(doc\.nodes, doc\.edges\)/, '本地中心性降级路径必须保留')
  assert.match(analysisBlock, /detectCommunities\(doc\.nodes, doc\.edges\)/, '本地社区降级路径必须保留')
  assert.match(analysisBlock, /findShortestPath\(doc\.nodes, doc\.edges/, '本地最短路径降级路径必须保留')
  assert.match(analysisBlock, /computeDegreeDistribution\(doc\.nodes, doc\.edges\)/, '本地度分布降级路径必须保留')
})
