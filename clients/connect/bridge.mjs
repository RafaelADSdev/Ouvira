import https from 'node:https';
import { readFileSync } from 'node:fs';
import { isIPv4 } from 'node:net';
import { pathToFileURL } from 'node:url';

const routes = new Set(['POST /api/v1/pairings/claim', 'GET /api/v1/remote/session', 'POST /api/v1/commands']);

// Only the three calls used by the native remote. Never forward cookies, Host,
// redirects, query strings, host registrations or a caller-chosen destination.
export function makeBridge({ key, cert, player = 'web', upstreamPort }) {
  const port = upstreamPort ?? ({ web: 47821, windows: 47822 })[player];
  if (!Number.isInteger(port) || !key || !cert) throw Error('Informe certificado, chave e player web ou windows.');
  let attempts = 0, reset = 0;
  return https.createServer({ key, cert, minVersion: 'TLSv1.2', requestTimeout: 10000 }, async (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('Content-Type', 'application/json');
    const fail = status => { res.writeHead(status); res.end('{"ok":false}'); };
    if (req.headers.origin || !routes.has(req.method + ' ' + req.url)) return fail(403);
    const headers = {};
    if (req.url.endsWith('/claim')) {
      const now = Date.now();
      if (reset <= now) { attempts = 0; reset = now + 60000; }
      if (++attempts > 10) return fail(429);
    } else {
      const auth = req.headers.authorization;
      if (!auth?.startsWith('Bearer ')) return fail(401);
      headers.Authorization = auth;
    }
    try {
      let body;
      if (req.method === 'POST') {
        headers['Content-Type'] = 'application/json';
        const chunks = [];
        let size = 0;
        for await (const chunk of req) {
          size += chunk.length;
          if (size > 8192) return fail(413);
          chunks.push(chunk);
        }
        body = Buffer.concat(chunks);
      }
      const reply = await fetch('http://127.0.0.1:' + port + req.url, {
        method: req.method, headers, body, redirect: 'error', signal: AbortSignal.timeout(6000)
      });
      const data = await reply.json();
      res.writeHead(reply.status);
      res.end(JSON.stringify(data));
    } catch { fail(502); }
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [host, player, certPath, keyPath] = process.argv.slice(2);
  if (!isIPv4(host) || !/^(127\.0\.0\.1$|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(host) ||
      !['web', 'windows'].includes(player) || !certPath || !keyPath) {
    throw Error('Uso: node clients/connect/bridge.mjs <IPv4 privado> web|windows <certificado.pem> <chave.pem>');
  }
  makeBridge({ player, cert: readFileSync(certPath), key: readFileSync(keyPath) })
    .listen(47823, host, () => console.log('Ponte HTTPS ativa no endereço escolhido, porta 47823.'));
}
