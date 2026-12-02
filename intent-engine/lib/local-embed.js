// 本地 bge embedding 适配器：把宿主机 bge-small-zh 服务（WeKnora embedding 模型
// 同源部署）适配成 intent-draft-trial 的 dependencies.embed 接口（texts -> vectors）。
// 这样语义召回不依赖任何云端 key：LOCAL_EMBED_TOKEN 从容器 env 注入。
'use strict';
const http = require('http');

const EMBED_HOST = process.env.LOCAL_EMBED_HOST || '172.20.0.1';
const EMBED_PORT = Number(process.env.LOCAL_EMBED_PORT || 61462);
const EMBED_MODEL = process.env.LOCAL_EMBED_MODEL || 'BAAI/bge-small-zh-v1.5';
const EMBED_TOKEN = process.env.LOCAL_EMBED_TOKEN || '';

function localEmbedTexts(texts) {
  return new Promise((resolve, reject) => {
    const body = JSON.stringify({ model: EMBED_MODEL, input: texts });
    const req = http.request({
      host: EMBED_HOST, port: EMBED_PORT, path: '/v1/embeddings', method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(body),
        Authorization: 'Bearer ' + EMBED_TOKEN,
      },
      timeout: 30000,
    }, (res) => {
      let buf = '';
      res.on('data', (c) => {
        buf += c;
        if (buf.length > 8 * 1024 * 1024) req.destroy(new Error('embedding response too large'));
      });
      res.on('end', () => {
        if (res.statusCode !== 200) return reject(new Error('本地向量服务返回 ' + res.statusCode));
        try {
          const d = JSON.parse(buf);
          if (!Array.isArray(d.data) || d.data.length !== texts.length) {
            return reject(new Error('向量数量不一致'));
          }
          resolve(d.data.map((item) => item.embedding));
        } catch (e) { reject(e); }
      });
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('本地向量服务超时')));
    req.write(body); req.end();
  });
}

module.exports = { localEmbedTexts };
