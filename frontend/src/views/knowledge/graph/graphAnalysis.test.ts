import assert from 'node:assert/strict'
import test from 'node:test'
import { findShortestPath } from './graphAnalysis'
import type { GraphEdge, GraphNode } from '@/api/graph-builder'

const nodes: GraphNode[] = ['A', 'B', 'C', 'D', 'E'].map(id => ({ id, type: 'entity', name: id }))
const edges: GraphEdge[] = [
  { id: 'r1', type: 'KNOWS', source: 'A', target: 'B' },
  { id: 'r2', type: 'WORKS_WITH', source: 'B', target: 'C' },
  { id: 'r3', type: 'KNOWS', source: 'C', target: 'D' },
  { id: 'r4', type: 'KNOWS', source: 'A', target: 'E' },
  { id: 'r5', type: 'SELF', source: 'E', target: 'E' },
]

test('finds the shortest undirected path and keeps edge ids', () => {
  const result = findShortestPath(nodes, edges, 'A', 'D')
  assert.equal(result.found, true)
  assert.deepEqual(result.nodeIds, ['A', 'B', 'C', 'D'])
  assert.deepEqual(result.edgeIds, ['r1', 'r2', 'r3'])
  assert.equal(result.hops, 3)
})

test('traverses edges against their stored direction', () => {
  const result = findShortestPath(nodes, edges, 'D', 'A')
  assert.equal(result.found, true)
  assert.deepEqual(result.nodeIds, ['D', 'C', 'B', 'A'])
  assert.deepEqual(result.edgeIds, ['r3', 'r2', 'r1'])
})

test('returns a zero-hop path for the same node', () => {
  const result = findShortestPath(nodes, edges, 'A', 'A')
  assert.deepEqual(result, { found: true, nodeIds: ['A'], edgeIds: [], hops: 0 })
})

test('reports not found for missing nodes, disconnected nodes, and depth limits', () => {
  assert.equal(findShortestPath(nodes, edges, 'A', 'missing').found, false)
  assert.equal(findShortestPath(nodes, edges, 'A', 'D', 2).found, false)
  assert.equal(findShortestPath(nodes, edges, 'A', 'D', 0).found, false)
  const disconnected: GraphEdge[] = [{ id: 'x', type: 'X', source: 'A', target: 'B' }]
  assert.equal(findShortestPath(nodes, disconnected, 'A', 'E').found, false)
})
