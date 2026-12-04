#!/usr/bin/env node
/**
 * 跳跳失败上报的参考服务端（Node 18+，零依赖）。
 *
 * 用法：
 *   node tools/fail-report-server.mjs --port 8787 --dir ./reports [--token TOKEN]
 *
 * 接口：
 *   POST /report   接收 app 上传的失败 JSON，落盘到 <dir>/<时间戳>_<包名>.json
 *   GET  /rules    返回 <dir>/../rules.json（不存在时返回空规则）
 *   GET  /health   健康检查
 *
 * 手机连法（同一局域网）：
 *   设置 → 失败自动上报 → 服务器地址 http://<PC 局域网 IP>:8787
 * 或者用 adb 反代（免局域网）：
 *   adb reverse tcp:8787 tcp:8787
 *   服务器地址填 http://127.0.0.1:8787
 *
 * 生成规则包（让 app 自动"学会"）：
 *   node tools/build-rules.mjs --reports ./reports --out ./rules.json
 */

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const args = process.argv.slice(2);
const arg = (name, def) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && args[i + 1] ? args[i + 1] : def;
};

const PORT = Number(arg('port', 8787));
const DIR = path.resolve(arg('dir', './reports'));
const TOKEN = arg('token', process.env.SKIPAD_TOKEN || '');

fs.mkdirSync(DIR, { recursive: true });

const json = (res, code, obj) => {
  const body = Buffer.from(JSON.stringify(obj), 'utf-8');
  res.writeHead(code, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
  });
  res.end(body);
};

const safe = (s) => String(s || 'unknown').replace(/[^A-Za-z0-9._-]/g, '_');

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://${req.headers.host}`);

  if (req.method === 'GET' && url.pathname === '/health') {
    return json(res, 200, { ok: true, time: Date.now() });
  }

  if (req.method === 'GET' && url.pathname === '/rules') {
    const candidates = [
      path.join(path.dirname(DIR), 'rules.json'),
      path.join(DIR, 'rules.json'),
    ];
    for (const f of candidates) {
      if (fs.existsSync(f)) {
        try {
          // 兼容带 BOM 的 rules.json（Windows 编辑器常见）
          const text = fs.readFileSync(f, 'utf-8').replace(/^\uFEFF/, '');
          return json(res, 200, JSON.parse(text));
        } catch {
          return json(res, 500, { ok: false, error: 'rules.json 解析失败' });
        }
      }
    }
    return json(res, 200, { version: 0, packages: {} });
  }

  if (req.method === 'POST' && url.pathname === '/report') {
    if (TOKEN && req.headers['x-token'] !== TOKEN) {
      return json(res, 403, { ok: false, error: 'bad token' });
    }
    let raw = '';
    req.setEncoding('utf-8');
    req.on('data', (c) => (raw += c));
    req.on('end', () => {
      let payload;
      try {
        payload = JSON.parse(raw);
      } catch (e) {
        return json(res, 400, { ok: false, error: `bad json: ${e.message}` });
      }
      const pkg = safe(payload?.target?.pkg);
      const name = `${Date.now()}_${pkg}.json`;
      fs.writeFileSync(path.join(DIR, name), JSON.stringify(payload, null, 1), 'utf-8');
      const fail = payload.failure || {};
      console.log(`[report] ${name} type=${fail.type} best=${JSON.stringify(fail.bestLabel)}/${JSON.stringify(fail.bestId)} score=${fail.bestScore}`);
      json(res, 200, { ok: true, saved: name });
    });
    return;
  }

  json(res, 404, { ok: false, error: 'not found' });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`listening on 0.0.0.0:${PORT}  dir=${DIR}  token=${TOKEN ? 'on' : 'off'}`);
  console.log(`rules candidates: ${path.join(path.dirname(DIR), 'rules.json')} | ${path.join(DIR, 'rules.json')}`);
});
