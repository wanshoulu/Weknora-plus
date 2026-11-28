/**
 * 图谱演示数据开关。
 *
 * 默认关闭：graph-builder 不可用时界面必须显示真实错误态，不能把一次
 * 失败伪装成「构建完成 + 新版本 + 一张图」。只有显式以
 * VITE_GRAPH_DEMO_MODE=true 构建的演示包才允许回退到 mock.ts 的内置数据。
 *
 * 判断逻辑单独导出成纯函数，便于 `tsx --test` 在不加载 import.meta.env
 * 的情况下覆盖各取值（与 GraphSettings.test.ts 的约定一致）。
 */
export function isGraphDemoEnabled(value: unknown): boolean {
  return value === true || value === 'true';
}
