import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { ConnectStore } from './store.mjs';
import { ERROR_CODES, PROTOCOL_VERSION } from './protocol.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_WEB_DIR = path.resolve(__dirname, '..', 'web');

const MIME_TYPES = Object.freeze({
  '.html': 'text/html; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.ttf': 'font/ttf',
  '.woff2': 'font/woff2',
  '.txt': 'text/plain; charset=utf-8',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
});

const MAX_JSON_BODY_BYTES = 512 * 1024;

function isLoopbackHost(host) {
  return host === '127.0.0.1' || host === '::1' || host === 'localhost';
}

function securityHeaders(extra = {}) {
  return {
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Referrer-Policy': 'no-referrer',
    'Permissions-Policy': 'geolocation=(), camera=(), microphone=()',
    ...extra,
  };
}

function sendJson(res, status, data) {
  const payload = JSON.stringify(data);
  res.writeHead(status, securityHeaders({
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(payload),
  }));
  res.end(payload);
}

function extractBearer(req, url) {
  const auth = req.headers.authorization || '';
  if (auth.startsWith('Bearer ')) {
    return auth.slice(7).trim();
  }
  const headerToken = req.headers['x-ouvira-token'];
  if (typeof headerToken === 'string' && headerToken.trim()) {
    return headerToken.trim();
  }
  return '';
}

async function readJsonBody(req) {
  let size = 0;
  const chunks = [];
  for await (const chunk of req) {
    size += chunk.length;
    if (size > MAX_JSON_BODY_BYTES) {
      const err = new Error('Corpo JSON excede o limite permitido.');
      err.status = 413;
      throw err;
    }
    chunks.push(chunk);
  }
  if (chunks.length === 0) return {};
  const raw = Buffer.concat(chunks).toString('utf8').trim();
  if (!raw) return {};
  try {
    return JSON.parse(raw);
  } catch {
    const err = new Error('JSON malformado.');
    err.status = 400;
    throw err;
  }
}

async function serveStaticFile(res, webDir, relPath) {
  const safePath = path.normalize(relPath).replace(/^(\.\.[/\\])+/, '');
  const fullPath = path.resolve(webDir, safePath);
  if (!fullPath.startsWith(path.resolve(webDir) + path.sep)) {
    sendJson(res, 403, { ok: false, code: ERROR_CODES.FORBIDDEN, message: 'Acesso negado.' });
    return;
  }
  try {
    const stat = await fs.stat(fullPath);
    if (!stat.isFile()) {
      sendJson(res, 404, { ok: false, code: ERROR_CODES.NOT_FOUND, message: 'Arquivo não encontrado.' });
      return;
    }
    const ext = path.extname(fullPath).toLowerCase();
    const contentType = MIME_TYPES[ext] || 'application/octet-stream';
    const data = await fs.readFile(fullPath);
    const cache = ext === '.ttf' || ext === '.woff2' || ext === '.svg'
      ? 'public, max-age=3600'
      : 'no-store';
    res.writeHead(200, securityHeaders({
      'Content-Type': contentType,
      'Cache-Control': cache,
      'Content-Length': data.length,
    }));
    res.end(data);
  } catch (err) {
    if (err && err.code === 'ENOENT') {
      sendJson(res, 404, { ok: false, code: ERROR_CODES.NOT_FOUND, message: 'Recurso não encontrado.' });
    } else {
      sendJson(res, 500, { ok: false, code: 'INTERNAL_ERROR', message: 'Erro ao ler recurso estático.' });
    }
  }
}

function writeSse(res, eventName, payload) {
  res.write(`event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`);
}

/**
 * Cria o servidor local do Ouvira Connect v1 + entrega estática do Player Web e do Controle Remoto.
 * Por padrão escuta ESTRITAMENTE em 127.0.0.1 (loopback local, sem exposição na rede).
 */
export function createConnectServer({
  host = '127.0.0.1',
  port = 47821,
  webDir = DEFAULT_WEB_DIR,
  store = new ConnectStore(),
} = {}) {
  if (!isLoopbackHost(host)) {
    throw new Error(
      `Segurança local: bind em "${host}" bloqueado por padrão. Use 127.0.0.1 ou a ponte HTTPS.`,
    );
  }

  const startedAt = Date.now();
  const sseClients = new Set();

  function getBaseUrl(req) {
    const addr = server.address();
    const actualPort = typeof addr === 'object' && addr ? addr.port : port;
    const hostHeader = req?.headers?.host;
    if (hostHeader && /^[a-zA-Z0-9.:\-[\]]+$/.test(hostHeader)) {
      return `http://${hostHeader}`;
    }
    return `http://${host}:${actualPort}`;
  }

  const server = http.createServer(async (req, res) => {
    if (!/^(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/i.test(req.headers.host || '') ||
        (req.headers.origin && req.headers.origin !== 'http://' + req.headers.host)) {
      sendJson(res, 403, { ok: false });
      return;
    }
    let url;
    try { url = new URL(req.url || '/', 'http://localhost'); }
    catch { return sendJson(res, 400, { ok: false }); }
    const method = (req.method || 'GET').toUpperCase();
    const pathname = url.pathname;

    // Permite CORS apenas para origens loopback locais (ex.: Windows app ou outra porta local)
    const origin = req.headers.origin;
    if (origin && /^https?:\/\/(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$/i.test(origin)) {
      res.setHeader('Access-Control-Allow-Origin', origin);
      res.setHeader('Vary', 'Origin');
      res.setHeader('Access-Control-Allow-Headers', 'Authorization, Content-Type, X-Ouvira-Token');
      res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PUT, DELETE, OPTIONS');
    }
    if (method === 'OPTIONS') {
      res.writeHead(204, securityHeaders());
      res.end();
      return;
    }

    try {
      // ===== API v1 =====
      if (pathname === '/api/v1/health' && method === 'GET') {
        const addr = server.address();
        sendJson(res, 200, {
          ok: true,
          service: 'ouvira-connect-local',
          protocolVersion: PROTOCOL_VERSION,
          host,
          port: typeof addr === 'object' && addr ? addr.port : port,
          loopbackOnly: isLoopbackHost(host),
          sessionCount: store.sessions.size,
          uptimeMs: Date.now() - startedAt,
        });
        return;
      }

      if (pathname === '/api/v1/sessions' && method === 'POST') {
        const body = await readJsonBody(req);
        const result = store.registerSession(body);
        sendJson(res, 201, { ok: true, ...result });
        return;
      }

      if (pathname === '/api/v1/sessions' && method === 'GET') {
        sendJson(res, 200, { ok: true, sessions: store.listSessions() });
        return;
      }

      // /api/v1/sessions/:id/...
      const sessionMatch = pathname.match(/^\/api\/v1\/sessions\/([^/]+)(\/.*)?$/);
      if (sessionMatch) {
        const sessionId = decodeURIComponent(sessionMatch[1]);
        const sub = sessionMatch[2] || '';
        const token = extractBearer(req, url);

        if (sub === '' && method === 'GET') {
          const session = store.getSession(sessionId);
          if (!session) {
            sendJson(res, 404, { ok: false, code: ERROR_CODES.NOT_FOUND, message: 'Sessão não encontrada.' });
            return;
          }
          sendJson(res, 200, { ok: true, session });
          return;
        }

        if (sub === '/state' && method === 'PUT') {
          const body = await readJsonBody(req);
          const result = store.updateSessionState(sessionId, token, body);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        if (sub === '/heartbeat' && method === 'POST') {
          const result = store.heartbeatSession(sessionId, token);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        if (sub === '/pair-codes' && method === 'POST') {
          const body = await readJsonBody(req);
          const result = store.createPairCode(sessionId, token, body);
          if (!result.ok) {
            sendJson(res, result.status, result);
            return;
          }
          const baseUrl = getBaseUrl(req);
          const fragment = `pair=${encodeURIComponent(result.pairingCode.code)}&target=${encodeURIComponent(sessionId)}`;
          const remoteUrl = `${baseUrl}/remote#${fragment}`;
          sendJson(res, 201, {
            ok: true,
            pairingCode: {
              ...result.pairingCode,
              remoteUrl,
            },
          });
          return;
        }

        if (sub === '/pairings' && method === 'GET') {
          const result = store.listPairings(sessionId, token);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        if (sub === '/pairings' && method === 'DELETE') {
          const result = store.revokeAllPairings(sessionId, token);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        const revokeMatch = sub.match(/^\/pairings\/([^/]+)$/);
        if (revokeMatch && method === 'DELETE') {
          const pairingId = decodeURIComponent(revokeMatch[1]);
          const result = store.revokePairing(sessionId, token, pairingId);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        if (sub === '/commands/pending' && method === 'GET') {
          const result = store.pollPendingCommands(sessionId, token);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        const ackMatch = sub.match(/^\/commands\/([^/]+)\/ack$/);
        if (ackMatch && method === 'POST') {
          const commandId = decodeURIComponent(ackMatch[1]);
          const body = await readJsonBody(req);
          const result = store.acknowledgeCommand(sessionId, token, { ...body, commandId });
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        const receiptMatch = sub.match(/^\/commands\/([^/]+)$/);
        if (receiptMatch && method === 'GET') {
          const commandId = decodeURIComponent(receiptMatch[1]);
          const result = store.getCommandReceipt(sessionId, commandId, token);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }

        if (sub === '/restore-previous' && method === 'POST') {
          const body = await readJsonBody(req);
          const result = store.restorePreviousSession(sessionId, token, body.snapshotId || null);
          sendJson(res, result.ok ? 200 : result.status, result);
          return;
        }
      }

      if (pathname === '/api/v1/pairings/claim' && method === 'POST') {
        const body = await readJsonBody(req);
        const result = store.claimPairCode(body);
        sendJson(res, result.ok ? 201 : result.status, result);
        return;
      }

      if (pathname === '/api/v1/pairings/current' && method === 'DELETE') {
        const token = extractBearer(req, url);
        const result = store.revokeSelfPairing(token);
        sendJson(res, result.ok ? 200 : result.status, result);
        return;
      }

      if (pathname === '/api/v1/remote/session' && method === 'GET') {
        const token = extractBearer(req, url);
        const result = store.getControlledSession(token);
        sendJson(res, result.ok ? 200 : result.status, result);
        return;
      }

      if (pathname === '/api/v1/commands' && method === 'POST') {
        const token = extractBearer(req, url);
        const body = await readJsonBody(req);
        const result = store.dispatchCommand(token, body);
        sendJson(res, result.ok ? 200 : result.status, result);
        return;
      }

      if (pathname === '/api/v1/transfers' && method === 'POST') {
        const token = extractBearer(req, url);
        const body = await readJsonBody(req);
        const result = store.transferSession(token, body);
        sendJson(res, result.ok ? 200 : result.status, result);
        return;
      }

      // ===== SSE Streams =====
      if (pathname === '/api/v1/events/host' && method === 'GET') {
        const sessionId = url.searchParams.get('sessionId') || '';
        const token = extractBearer(req, url);
        const session = store.authenticateHost(token, sessionId);
        if (!session) {
          sendJson(res, 401, { ok: false, code: ERROR_CODES.UNAUTHORIZED, message: 'Host não autenticado.' });
          return;
        }
        res.writeHead(200, securityHeaders({
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache, no-store',
          Connection: 'keep-alive',
        }));
        writeSse(res, 'connected', {
          protocolVersion: PROTOCOL_VERSION,
          role: 'host',
          sessionId: session.sessionId,
        });

        // Entrega comandos pendentes ainda válidos imediatamente na reconexão
        const pending = store.pollPendingCommands(session.sessionId, token);
        if (pending.ok) {
          for (const cmd of pending.commands) {
            writeSse(res, 'command', cmd);
          }
        }

        const unsub = store.subscribe((ev) => {
          if (ev.sessionId !== session.sessionId) return;
          if (ev.type === 'command') writeSse(res, 'command', ev.command);
          if (ev.type === 'pairing_created') writeSse(res, 'pairing_created', ev.pairing);
          if (ev.type === 'pairing_revoked') writeSse(res, 'pairing_revoked', ev.pairing);
          if (ev.type === 'transfer') writeSse(res, 'transfer', { transfer: ev.transfer, targetState: ev.targetState });
        });
        const keepalive = setInterval(() => res.write(': ping\n\n'), 15_000);
        const closeClient = () => {
          clearInterval(keepalive);
          unsub();
          sseClients.delete(closeClient);
          if (!res.writableEnded) res.end();
        };
        sseClients.add(closeClient);
        req.on('close', closeClient);
        return;
      }

      if (pathname === '/api/v1/events/remote' && method === 'GET') {
        const token = extractBearer(req, url);
        const auth = store.validateController(token);
        if (!auth.ok) {
          sendJson(res, auth.status, auth);
          return;
        }
        const pairing = auth.pairing;
        res.writeHead(200, securityHeaders({
          'Content-Type': 'text/event-stream; charset=utf-8',
          'Cache-Control': 'no-cache, no-store',
          Connection: 'keep-alive',
        }));
        const current = store.getSession(pairing.targetSessionId);
        writeSse(res, 'connected', {
          protocolVersion: PROTOCOL_VERSION,
          role: 'remote',
          pairing: store.publicPairing(pairing),
          session: current,
        });

        const unsub = store.subscribe((ev) => {
          if (ev.sessionId !== pairing.targetSessionId) return;
          if (ev.type === 'pairing_revoked' && ev.pairingId === pairing.pairingId) {
            writeSse(res, 'revoked', { pairingId: pairing.pairingId, message: 'Pareamento revogado pelo aparelho de destino.' });
            closeClient();
            return;
          }
          if (ev.type === 'session_updated') writeSse(res, 'session_updated', ev.session);
          if (ev.type === 'command_ack') writeSse(res, 'command_ack', { receipt: ev.receipt, session: ev.session });
        });
        const keepalive = setInterval(() => res.write(': ping\n\n'), 15_000);
        const closeClient = () => {
          clearInterval(keepalive);
          unsub();
          sseClients.delete(closeClient);
          if (!res.writableEnded) res.end();
        };
        sseClients.add(closeClient);
        req.on('close', closeClient);
        return;
      }

      if (pathname.startsWith('/api/')) {
        sendJson(res, 404, { ok: false, code: ERROR_CODES.NOT_FOUND, message: 'Endpoint API não encontrado.' });
        return;
      }

      // ===== Arquivos estáticos do Player Web e Controle Remoto =====
      if (method !== 'GET' && method !== 'HEAD') {
        sendJson(res, 405, { ok: false, code: ERROR_CODES.BAD_REQUEST, message: 'Método não permitido.' });
        return;
      }

      if (pathname === '/' || pathname === '/index.html') {
        await serveStaticFile(res, webDir, 'index.html');
        return;
      }
      if (pathname === '/remote' || pathname === '/remote/' || pathname === '/remote.html') {
        await serveStaticFile(res, webDir, 'remote.html');
        return;
      }

      const rel = pathname.replace(/^\/+/, '');
      await serveStaticFile(res, webDir, rel);
    } catch (err) {
      const status = err?.status || 500;
      sendJson(res, status, {
        ok: false,
        code: status === 400 ? ERROR_CODES.BAD_REQUEST : 'INTERNAL_ERROR',
        message: err?.message || 'Erro interno no servidor local Ouvira Connect.',
      });
    }
  });

  return {
    server,
    store,
    async listen() {
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(port, host, () => {
          server.off('error', reject);
          resolve();
        });
      });
      const addr = server.address();
      const actualPort = typeof addr === 'object' && addr ? addr.port : port;
      return {
        host,
        port: actualPort,
        baseUrl: `http://${host}:${actualPort}`,
        remoteUrl: `http://${host}:${actualPort}/remote`,
      };
    },
    async close() {
      for (const closeClient of [...sseClients]) {
        closeClient();
      }
      await new Promise((resolve) => server.close(resolve));
    },
  };
}
