// Static files only. All business APIs must be fulfilled by each test's routes.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const root = process.env.ZMALL_BROWSER_HTML_DIR
  ? path.resolve(process.env.ZMALL_BROWSER_HTML_DIR)
  : path.resolve(__dirname, '../../zmall-nginx/html');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png', '.jpg': 'image/jpeg', '.svg': 'image/svg+xml', '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf' };
const server = http.createServer((req, res) => {
  let url;
  try { url = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname); }
  catch (_) { res.writeHead(400).end(); return; }
  if (url === '/__health') { res.writeHead(200).end('ready'); return; }
  if (req.method !== 'GET' || url.startsWith('/api/')) { res.writeHead(503).end('API must be mocked by the test'); return; }
  const isShared = url.startsWith('/shared/');
  const merchantPrefix = ['/zm-refresh-admin/', '/admin/'].find(prefix => url.startsWith(prefix));
  const prefix = isShared ? 'shared' : merchantPrefix ? 'zm-refresh-admin'
    : url.startsWith('/legacy-admin/') ? 'zmall-admin' : 'zmall-portal';
  const relative = isShared ? url.slice('/shared/'.length)
    : merchantPrefix ? url.slice(merchantPrefix.length)
    : url.startsWith('/legacy-admin/') ? url.slice('/legacy-admin/'.length) : url.slice(1);
  const base = path.join(root, prefix);
  const file = path.resolve(base, relative || 'index.html');
  if (!file.startsWith(base + path.sep)) { res.writeHead(403).end(); return; }
  fs.readFile(file, (error, data) => {
    if (error) { res.writeHead(404).end(); return; }
    res.writeHead(200, { 'Content-Type': (mime[path.extname(file)] || 'application/octet-stream') + (['.html', '.js', '.css'].includes(path.extname(file)) ? '; charset=utf-8' : ''), 'Cache-Control': 'no-store' });
    res.end(data);
  });
});
async function startServer() {
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(18910, '127.0.0.1', resolve);
  });
  return () => new Promise(resolve => {
    server.close(resolve);
    server.closeAllConnections();
  });
}
module.exports = { startServer };
if (require.main === module) startServer().then(close => {
  for (const signal of ['SIGTERM', 'SIGINT']) process.on(signal, () => close().then(() => process.exit(0)));
}).catch(error => { console.error(error); process.exitCode = 1; });
