// B7: PoC 콘솔 빌드물(console/)을 127.0.0.1:5182에서 내고, /api는 실제 clips-server(127.0.0.1:8080)로 그대로 넘긴다.
// SSE(/api/v1/ops/*/stream)가 끊기지 않게 응답을 버퍼링하지 않고 흘려보낸다. 루프백에만 연다(인증 없음).
// 사용: node <실행 폴더>\scripts\serve-console.mjs
import { createServer, request } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(fileURLToPath(new URL('../console', import.meta.url)));
const PORT = Number(process.env.CONSOLE_PORT ?? 5182);
const API = new URL(process.env.API_TARGET ?? 'http://127.0.0.1:8080');
const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.json': 'application/json', '.map': 'application/json', '.woff2': 'font/woff2', '.png': 'image/png' };

createServer(async (req, res) => {
  if (req.url.startsWith('/api/')) {
    const upstream = request({ host: API.hostname, port: API.port, path: req.url, method: req.method,
      headers: { ...req.headers, host: API.host } }, (up) => {
      res.writeHead(up.statusCode ?? 502, up.headers);
      up.pipe(res);
    });
    upstream.on('error', () => { res.writeHead(502).end('server unavailable'); });
    req.pipe(upstream);
    return;
  }
  // 경로 조작 방지: 정규화한 경로가 ROOT 밖이면 index.html을 준다(SPA 라우팅과 같은 처리).
  const path = normalize(decodeURIComponent(new URL(req.url, 'http://x').pathname));
  let file = join(ROOT, path);
  if (!file.startsWith(ROOT) || path === '/' || !extname(file)) file = join(ROOT, 'index.html');
  try {
    const body = await readFile(file);
    res.writeHead(200, { 'content-type': TYPES[extname(file)] ?? 'application/octet-stream' }).end(body);
  } catch {
    res.writeHead(200, { 'content-type': TYPES['.html'] }).end(await readFile(join(ROOT, 'index.html')));
  }
}).listen(PORT, '127.0.0.1', () => console.log(`console http://127.0.0.1:${PORT} -> api ${API.href}`));
