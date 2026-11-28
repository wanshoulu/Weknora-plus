/**
 * 前端统一日志工具。
 *
 * 生产默认只输出 warn/error（避免控制台刷屏），排查问题时在浏览器控制台执行
 * `localStorage.setItem('gb:logLevel', 'debug')` 并刷新，即可看到请求明细与慢请求。
 *
 * 约定：不打印请求体/图谱全文（可能很大且含业务数据），只打路径、状态、耗时、requestId，
 * 同一个 requestId 会随 X-Request-Id 发给后端，便于前后端日志串联。
 */

type Level = 'debug' | 'info' | 'warn' | 'error';

const LEVEL_ORDER: Record<Level, number> = { debug: 10, info: 20, warn: 30, error: 40 };

function resolveLevel(): Level {
  try {
    const configured = (localStorage.getItem('gb:logLevel') || '').toLowerCase();
    if (configured === 'debug' || configured === 'info' || configured === 'warn' || configured === 'error') {
      return configured;
    }
  } catch {
    /* 隐私模式禁用 localStorage 时忽略 */
  }
  return import.meta.env.DEV ? 'debug' : 'warn';
}

function write(level: Level, module: string, message: string, meta?: unknown): void {
  if (LEVEL_ORDER[level] < LEVEL_ORDER[resolveLevel()]) return;
  const line = `[gb:${module}] ${message}`;
  if (meta === undefined) {
    console[level](line);
    return;
  }
  console[level](line, meta);
}

export interface Logger {
  debug: (message: string, meta?: unknown) => void;
  info: (message: string, meta?: unknown) => void;
  warn: (message: string, meta?: unknown) => void;
  error: (message: string, meta?: unknown) => void;
}

export function createLogger(module: string): Logger {
  return {
    debug: (message, meta) => write('debug', module, message, meta),
    info: (message, meta) => write('info', module, message, meta),
    warn: (message, meta) => write('warn', module, message, meta),
    error: (message, meta) => write('error', module, message, meta),
  };
}

/** 生成本次请求的关联 id（8 位），随 X-Request-Id 发给后端，便于串起前后端日志 */
export function newRequestId(): string {
  return 'web-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6);
}
