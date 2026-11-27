import { createServer, request } from 'node:http';
import { readFile } from 'node:fs/promises';
import { resolve, sep, extname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('./dist/devdynamics/browser', import.meta.url));
const backend = Number(process.env.DD_BACKEND_PORT);
const key = process.env.DEVDYNAMICS_ADMIN_KEY;
const operator = /^[!-~]+$/.test(key ?? '');
const publicRoute = /^\/api\/demo\/(?:repositories|system|search|analytics\/(?:summary|commit-trends|pr-cycle-time|contributors|activity))$/;
const reads = /^\/api\/v1\/(?:repositories(?:\/\d+(?:\/sync)?)?|analytics\/(?:summary|commit-trends|pr-cycle-time|contributors|activity)|search)$/;
const writes = {
  POST: /^\/api\/v1\/repositories(?:\/\d+\/sync)?$/,
  PUT: /^\/api\/v1\/repositories\/\d+$/,
  PATCH: /^\/api\/v1\/repositories\/\d+\/activation$/,
};
const contentTypes = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.woff2': 'font/woff2', '.ico': 'image/x-icon' };
if (!Number.isInteger(backend) || backend < 1 || backend > 65535) throw new Error('Set the local backend port.');

const server = createServer(async (req, res) => {
  const host = `127.0.0.1:${server.address().port}`;
  const origin = `http://${host}`;
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('Content-Security-Policy', "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; form-action 'self'; frame-ancestors 'none'; base-uri 'self'");
  if (req.headers.host !== host || req.headers['sec-fetch-site'] === 'cross-site') {
    res.writeHead(403).end();
    return;
  }
  const url = new URL(req.url, origin);
  if (url.origin !== origin) { res.writeHead(403).end(); return; }
  const path = url.pathname;
  if (path === '/workspace.json' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }).end(JSON.stringify({ operator }));
    return;
  }
  if (path.startsWith('/api/')) {
    const normalRead = req.method === 'GET';
    const isPublic = normalRead && publicRoute.test(path);
    const sameOrigin = req.headers['sec-fetch-site'] === 'same-origin' && (!req.headers.origin || req.headers.origin === origin);
    const isPrivate = operator && sameOrigin && (normalRead ? reads.test(path)
      : req.headers.origin === origin && writes[req.method]?.test(path));
    if (!isPublic && !isPrivate) { res.writeHead(403).end(); return; }
    const headers = { Accept: 'application/json' };
    if (isPrivate) headers['X-Admin-Key'] = key;
    if (req.headers['content-type']) headers['Content-Type'] = req.headers['content-type'];
    const upstream = request({ host: '127.0.0.1', port: backend, path: path + url.search, method: req.method, headers },
      (reply) => {
        res.writeHead(reply.statusCode, { 'Content-Type': reply.headers['content-type'] ?? 'application/json', 'Cache-Control': 'no-store' });
        reply.pipe(res);
      });
    upstream.setTimeout(35_000, () => upstream.destroy());
    upstream.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end(); });
    req.on('aborted', () => upstream.destroy());
    req.pipe(upstream);
    return;
  }
  if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405).end(); return; }
  try {
    const asset = extname(path) ? resolve(root, '.' + decodeURIComponent(path)) : resolve(root, 'index.html');
    if (!asset.startsWith(root + sep)) { res.writeHead(403).end(); return; }
    const data = await readFile(asset);
    res.writeHead(200, { 'Content-Type': contentTypes[extname(asset)] ?? 'application/octet-stream' });
    res.end(req.method === 'HEAD' ? undefined : data);
  } catch {
    res.writeHead(404).end();
  }
});
server.on('error', (error) => {
  if (error.code === 'EADDRINUSE') server.listen(0, '127.0.0.1');
  else throw error;
});
server.on('listening', () => console.log(`Frontend ready at http://127.0.0.1:${server.address().port}`));
server.listen(Number(process.env.DD_FRONTEND_PORT ?? 4200), '127.0.0.1');
