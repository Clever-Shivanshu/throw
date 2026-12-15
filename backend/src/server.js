'use strict';

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const express = require('express');
const helmet = require('helmet');
const {
  generateShareCode,
  normalizeShareCode,
  generateSecretToken,
  hashToken,
  tokensEqual,
} = require('./codeGen');
const { createStore } = require('./db');

const BACKEND_VERSION = '1.0.0';
const DEFAULT_ROOM_TTL_MS = Number(process.env.ROOM_TTL_MS) || 10 * 60 * 1000;
const MAX_SIGNAL_BYTES = Number(process.env.MAX_SIGNAL_BYTES) || 64 * 1024;
const RATE_LIMIT_WINDOW_MS = Number(process.env.RATE_LIMIT_WINDOW_MS) || 10 * 60 * 1000;
const JOIN_MAX_FAILURES_PER_IP = Number(process.env.JOIN_MAX_FAILURES_PER_IP) || 10;
const CREATE_MAX_PER_IP = Number(process.env.CREATE_MAX_PER_IP) || 30;

const ALLOWED_SIGNAL_TYPES = new Set([
  'offer',
  'answer',
  'candidate',
  'ready',
  'accept',
  'reject',
  'bye',
]);

function getClientIp(req) {
  const xff = req.headers['x-forwarded-for'];
  if (typeof xff === 'string' && xff.trim()) {
    return xff.split(',')[0].trim().slice(0, 64);
  }
  return (req.ip || req.socket?.remoteAddress || 'unknown').slice(0, 64);
}

function sanitizeDeviceName(raw, fallback) {
  if (typeof raw !== 'string') return fallback;
  const cleaned = raw.replace(/[\x00-\x1f\x7f]/g, '').trim().slice(0, 64);
  return cleaned || fallback;
}

function sanitizeFilesList(rawFiles) {
  if (!Array.isArray(rawFiles) || rawFiles.length === 0 || rawFiles.length > 50) {
    return null;
  }
  const out = [];
  for (const item of rawFiles) {
    if (!item || typeof item !== 'object') return null;
    const name = typeof item.name === 'string'
      ? item.name.replace(/[\x00-\x1f\x7f/\\]/g, '_').trim().slice(0, 180)
      : '';
    const size = Number(item.size);
    const mimeType = typeof item.mimeType === 'string' && item.mimeType.trim()
      ? item.mimeType.trim().slice(0, 120)
      : 'application/octet-stream';
    if (!name || !Number.isFinite(size) || size <= 0) {
      return null;
    }
    out.push({ name, size: Math.floor(size), mimeType });
  }
  return out;
}

function extractBearerToken(req) {
  const header = req.headers.authorization;
  if (typeof header !== 'string' || !header.startsWith('Bearer ')) return null;
  return header.slice(7).trim();
}

function authenticateRoomPeer(room, token) {
  if (!token) return null;
  if (tokensEqual(token, room.senderTokenHash)) return 'sender';
  if (room.receiverTokenHash && tokensEqual(token, room.receiverTokenHash)) return 'receiver';
  return null;
}

function sanitizeDbError(err) {
  if (!err) return null;
  const raw = String(err.message || err);
  // Strip credentials if present in any URI
  return raw.replace(/mongodb(\+srv)?:\/\/[^\s@]+@/gi, 'mongodb$1://***@').slice(0, 180);
}

function sanitizeErrorDetail(err) {
  if (!err) return null;
  const stackLines = String(err.stack || '')
    .split(/\r?\n/)
    .slice(1, 7)
    .map(line => line.trim().replace(/mongodb(\+srv)?:\/\/[^\s@]+@/gi, 'mongodb$1://***@').slice(0, 160))
    .filter(Boolean);
  return {
    name: err.name || 'Error',
    code: err.code || null,
    syscall: err.syscall || null,
    nodeVersion: process.version,
    stackTop: stackLines,
  };
}

class StoreManager {
  constructor() {
    this.store = null;
    this.connectingPromise = null;
    this.lastAttemptMs = 0;
    this.lastError = null;
    this.lastErrorDetail = null;
    this.engine = process.env.MONGODB_URI || process.env.MONGO_URI ? 'mongodb' : 'file-persistent';
  }

  ensureConnected() {
    if (this.store) return Promise.resolve(this.store);
    const now = Date.now();
    if (this.connectingPromise) return this.connectingPromise;
    if (now - this.lastAttemptMs < 5000 && this.lastError) {
      return Promise.reject(new Error(this.lastError));
    }
    this.lastAttemptMs = now;
    this.connectingPromise = createStore()
      .then(s => {
        this.store = s;
        this.engine = s.engine;
        this.lastError = null;
        this.lastErrorDetail = null;
        this.connectingPromise = null;
        console.log(`[THROW-SIGNALING] Connected datastore (${s.engine})`);
        return s;
      })
      .catch(err => {
        this.lastError = sanitizeDbError(err);
        this.lastErrorDetail = sanitizeErrorDetail(err);
        this.connectingPromise = null;
        console.error(`[THROW-SIGNALING] Datastore connection error: ${this.lastError}`, this.lastErrorDetail);
        throw err;
      });
    return this.connectingPromise;
  }
}

function asyncRoute(fn) {
  return (req, res, next) => {
    Promise.resolve(fn(req, res, next)).catch(next);
  };
}

function renderStatusHtml({ healthy, engine, dbConnected, dbError }) {
  const badgeColor = healthy && dbConnected ? '#1D6BFF' : '#F59E0B';
  const statusLabel = healthy && dbConnected
    ? 'Signaling Live · E2EE Ready'
    : `Service Online · ${dbConnected ? 'Connected' : `DB Reconnecting (${engine})`}`;

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>THROW — Pick it. Throw it. Share it.</title>
  <link rel="icon" href="/logo.png" type="image/png" />
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background:
        radial-gradient(circle at 14% 8%, rgba(242, 38, 62, 0.24), transparent 46%),
        radial-gradient(circle at 86% 12%, rgba(29, 107, 255, 0.28), transparent 48%),
        #07070A;
      color: #FFFFFF;
      padding: 24px 18px 40px;
    }
    .shell {
      max-width: 920px;
      margin: 0 auto;
    }
    .nav {
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 42px;
    }
    .brand {
      display: inline-flex;
      align-items: center;
      gap: 10px;
      text-decoration: none;
      color: #FFFFFF;
    }
    .brandIcon {
      width: 38px;
      height: 38px;
      border-radius: 19px;
      background: #FFFFFF;
      display: flex;
      align-items: center;
      justify-content: center;
      overflow: hidden;
      padding: 5px;
    }
    .brandIcon img {
      width: 100%;
      height: 100%;
      object-fit: contain;
    }
    .brandWord {
      font-size: 16px;
      font-weight: 900;
      letter-spacing: 2.2px;
    }
    .statusPill {
      display: inline-flex;
      align-items: center;
      gap: 8px;
      padding: 7px 14px;
      border-radius: 999px;
      background: rgba(255, 255, 255, 0.08);
      border: 1px solid rgba(255, 255, 255, 0.14);
      font-size: 12px;
      font-weight: 700;
      color: #E4E7EF;
      text-decoration: none;
    }
    .dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: ${badgeColor};
    }
    .hero {
      text-align: center;
      padding: 12px 0 30px;
    }
    .tagline {
      display: inline-block;
      padding: 6px 14px;
      border-radius: 999px;
      background: rgba(29, 107, 255, 0.16);
      border: 1px solid rgba(29, 107, 255, 0.36);
      color: #84B5FF;
      font-size: 12px;
      font-weight: 700;
      letter-spacing: 0.4px;
      margin-bottom: 16px;
    }
    h1 {
      margin: 0 auto 14px;
      max-width: 680px;
      font-size: clamp(34px, 6vw, 54px);
      font-weight: 800;
      line-height: 1.05;
      letter-spacing: -0.03em;
    }
    .lead {
      margin: 0 auto 28px;
      max-width: 560px;
      color: #A2AAB9;
      font-size: 16px;
      line-height: 1.55;
    }
    .joinBox {
      max-width: 470px;
      margin: 0 auto 40px;
      padding: 8px;
      border-radius: 999px;
      background: #101521;
      border: 1px solid #22304A;
      display: flex;
      gap: 8px;
      align-items: center;
    }
    .joinInput {
      flex: 1;
      min-width: 0;
      background: transparent;
      border: none;
      outline: none;
      color: #FFFFFF;
      font-size: 16px;
      font-weight: 700;
      letter-spacing: 2px;
      text-transform: uppercase;
      padding: 10px 14px;
    }
    .joinInput::placeholder {
      color: #5D6A82;
      letter-spacing: 0.5px;
      font-weight: 600;
      text-transform: none;
    }
    .joinBtn {
      border: none;
      border-radius: 999px;
      background: #1D6BFF;
      color: #FFFFFF;
      font-size: 14px;
      font-weight: 700;
      padding: 12px 22px;
      cursor: pointer;
    }
    .modes {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(270px, 1fr));
      gap: 16px;
      margin-bottom: 20px;
    }
    .modeCard {
      border-radius: 24px;
      padding: 24px;
      border: 1px solid;
    }
    .nearbyCard {
      background: linear-gradient(180deg, rgba(242, 38, 62, 0.14) 0%, #140D0F 58%);
      border-color: rgba(242, 38, 62, 0.34);
    }
    .anywhereCard {
      background: linear-gradient(180deg, rgba(29, 107, 255, 0.15) 0%, #0D1320 58%);
      border-color: rgba(29, 107, 255, 0.36);
    }
    .kicker {
      font-size: 11px;
      font-weight: 800;
      letter-spacing: 1.2px;
      text-transform: uppercase;
      margin-bottom: 8px;
    }
    .redText { color: #FF5B70; }
    .blueText { color: #6AA4FF; }
    .modeTitle {
      margin: 0 0 8px;
      font-size: 22px;
      font-weight: 800;
      letter-spacing: -0.02em;
    }
    .modeDesc {
      margin: 0 0 14px;
      font-size: 14px;
      color: #A9B1C0;
      line-height: 1.5;
    }
    .list {
      margin: 0;
      padding-left: 18px;
      color: #D2D8E4;
      font-size: 13px;
      line-height: 1.7;
    }
    .metaCard {
      border-radius: 20px;
      background: rgba(255, 255, 255, 0.03);
      border: 1px solid rgba(255, 255, 255, 0.09);
      padding: 16px 20px;
      display: flex;
      flex-wrap: wrap;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      font-size: 13px;
      color: #8E97A8;
    }
    .metaCard strong { color: #FFFFFF; }
    .metaLinks { display: flex; gap: 16px; }
    a.link { color: #6AA4FF; text-decoration: none; font-weight: 600; }
  </style>
</head>
<body>
  <div class="shell">
    <header class="nav">
      <a class="brand" href="/">
        <span class="brandIcon"><img src="/logo.png" alt="THROW" /></span>
        <span class="brandWord">THROW</span>
      </a>
      <a class="statusPill" href="/health"><span class="dot"></span>${statusLabel}</a>
    </header>

    <section class="hero">
      <div class="tagline">Pick it. Throw it. Share it.</div>
      <h1>Fast. Private.<br />Offline &amp; Global P2P.</h1>
      <p class="lead">Send full-resolution videos, photos, PDFs, and links directly between Android phones with ephemeral ECDH AES-256-GCM encryption. Zero accounts. Zero cloud file storage.</p>

      <form class="joinBox" action="/join" method="GET">
        <input class="joinInput" type="text" name="code" maxlength="9" placeholder="Enter 8-char code (WE4C-DCLW)" aria-label="Share code" />
        <button class="joinBtn" type="submit">Receive</button>
      </form>
    </section>

    <section class="modes">
      <article class="modeCard nearbyCard">
        <div class="kicker redText">Nearby Mode · Offline</div>
        <h2 class="modeTitle">Direct Wi-Fi &amp; Air Gestures</h2>
        <p class="modeDesc">Transfer 500 MB–1 GB+ original videos offline over Google Nearby Connections with zero internet or pairing dialogs.</p>
        <ul class="list">
          <li>Open → Close palm to Throw from Gallery, PDF, Spotify or YouTube</li>
          <li>Fist → Open palm on the receiving phone to Catch</li>
          <li>Ephemeral ECDH P-256 + AES-256-GCM stream encryption</li>
        </ul>
      </article>

      <article class="modeCard anywhereCard">
        <div class="kicker blueText">Far Away Mode · Global</div>
        <h2 class="modeTitle">8-Char WebRTC P2P</h2>
        <p class="modeDesc">Send directly across networks and countries via encrypted WebRTC DataChannels, single-use codes, and clickable join links.</p>
        <ul class="list">
          <li>Single-use XXXX-XXXX codes + deep links on throwsb.vercel.app</li>
          <li>STUN/TURN NAT traversal with zero server-side file storage</li>
          <li>DTLS + AES-256-GCM + SHA-256 byte integrity verification</li>
        </ul>
      </article>
    </section>

    <footer class="metaCard">
      <div><strong>THROW v${BACKEND_VERSION}</strong> · Datastore: ${engine}${dbConnected ? ' (connected)' : dbError ? ` (${dbError})` : ''}</div>
      <div class="metaLinks">
        <a class="link" href="/join">Open Join Link</a>
        <a class="link" href="/health">Health JSON</a>
      </div>
    </footer>
  </div>
</body>
</html>`;
}

function renderJoinHtml(formattedCode) {
  const safeCode = formattedCode || '';
  const deepLink = safeCode ? `throw://join/${encodeURIComponent(safeCode)}` : 'throw://join';
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Receive on THROW${safeCode ? ` · ${safeCode}` : ''}</title>
  <link rel="icon" href="/logo.png" type="image/png" />
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      background: radial-gradient(circle at top center, rgba(29,107,255,0.32), transparent 58%), #05080F;
      color: #FFFFFF;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 24px;
    }
    .card {
      width: 100%;
      max-width: 440px;
      background: #101622;
      border: 1px solid #1E283B;
      border-radius: 26px;
      padding: 28px;
      text-align: center;
      box-shadow: 0 24px 60px rgba(0,0,0,0.5);
    }
    .logoWrap {
      width: 52px;
      height: 52px;
      border-radius: 26px;
      background: #FFFFFF;
      margin: 0 auto 14px;
      display: flex;
      align-items: center;
      justify-content: center;
      padding: 7px;
    }
    .logoWrap img {
      width: 100%;
      height: 100%;
      object-fit: contain;
    }
    .kicker {
      font-size: 11px;
      font-weight: 800;
      letter-spacing: 1.4px;
      color: #6AA4FF;
      text-transform: uppercase;
    }
    h1 {
      margin: 10px 0 6px;
      font-size: 24px;
      letter-spacing: -0.02em;
    }
    .sub {
      margin: 0 0 22px;
      font-size: 14px;
      color: #9CA9BF;
      line-height: 1.5;
    }
    .codeBox {
      padding: 18px 16px;
      border-radius: 18px;
      background: #192233;
      border: 1px solid #1E3C73;
      font-size: 30px;
      font-weight: 800;
      letter-spacing: 4px;
      margin-bottom: 20px;
    }
    .cta {
      display: block;
      width: 100%;
      padding: 15px 20px;
      border-radius: 999px;
      background: #1D6BFF;
      color: #FFFFFF;
      font-size: 15px;
      font-weight: 700;
      text-decoration: none;
    }
    .hint {
      margin-top: 16px;
      font-size: 12px;
      color: #687790;
      line-height: 1.5;
    }
  </style>
</head>
<body>
  <main class="card">
    <div class="logoWrap"><img src="/logo.png" alt="THROW" /></div>
    <div class="kicker">THROW Anywhere · End-to-End Encrypted</div>
    <h1>Ready to Receive</h1>
    <p class="sub">Open this link in the THROW Android app to connect peer-to-peer and download directly to your phone.</p>
    ${safeCode ? `<div class="codeBox">${safeCode}</div>` : ''}
    <a class="cta" href="${deepLink}">Open in THROW App</a>
    <p class="hint">If the app does not open automatically, open THROW → Far Away → Receive and enter the 8-character code above.</p>
  </main>
</body>
</html>`;
}

function createApp(storeOrManager) {
  const app = express();
  app.set('trust proxy', process.env.TRUST_PROXY !== 'false');

  const isManager = storeOrManager instanceof StoreManager;
  const resolveStore = async () => {
    if (!isManager) return storeOrManager;
    try {
      return await storeOrManager.ensureConnected();
    } catch (err) {
      const e = new Error('Signaling database is unavailable. Check MONGODB_URI and IP allowlist.');
      e.statusCode = 503;
      e.code = 'DB_UNAVAILABLE';
      throw e;
    }
  };

  app.use(helmet({
    contentSecurityPolicy: {
      directives: {
        defaultSrc: ["'self'"],
        styleSrc: ["'self'", "'unsafe-inline'"],
      },
    },
  }));
  app.use(express.json({ limit: '128kb' }));

  // Ensure every request runs within < 25s on managed hosting (well under 120s Hostinger cap)
  app.use((req, res, next) => {
    res.setTimeout(25000);
    next();
  });

  app.get('/logo.png', (_req, res) => {
    const logoPath = path.join(__dirname, '..', 'public', 'logo.png');
    if (fs.existsSync(logoPath)) {
      res.setHeader('Cache-Control', 'public, max-age=86400');
      return res.sendFile(logoPath);
    }
    return res.status(404).end();
  });

  /**
   * Deep-link landing & Android App Links verification endpoints.
   */
  app.get(['/join', '/join/:code'], (req, res) => {
    const raw = req.params.code || req.query.code || '';
    const canonical = normalizeShareCode(String(raw));
    const formatted = canonical ? `${canonical.slice(0, 4)}-${canonical.slice(4)}` : '';
    return res.status(200).type('html').send(renderJoinHtml(formatted));
  });

  app.get('/.well-known/assetlinks.json', (_req, res) => {
    const raw = process.env.ANDROID_SHA256_CERT_FINGERPRINTS || '';
    const fingerprints = raw
      .split(',')
      .map(s => s.trim())
      .filter(Boolean);
    if (fingerprints.length === 0) {
      return res.status(200).json([]);
    }
    return res.status(200).json([
      {
        relation: ['delegate_permission/common.handle_all_urls'],
        target: {
          namespace: 'android_app',
          package_name: 'com.throwapp',
          sha256_cert_fingerprints: fingerprints,
        },
      },
    ]);
  });

  /**
   * GET /
   * Lightweight root status endpoint (HTTP 200) for Hostinger probes and browser checks.
   * Never creates rooms, never exposes credentials.
   */
  app.get('/', asyncRoute(async (req, res) => {
    let dbConnected = false;
    let engine = isManager ? storeOrManager.engine : storeOrManager.engine;
    let dbError = null;
    try {
      const store = isManager
        ? (storeOrManager.store || await Promise.race([
            storeOrManager.ensureConnected(),
            new Promise((_, rej) => setTimeout(() => rej(new Error('Connecting to database...')), 1500)),
          ]))
        : storeOrManager;
      engine = store.engine;
      dbConnected = Boolean(await store.ping());
    } catch (err) {
      dbError = isManager && storeOrManager.lastError ? storeOrManager.lastError : sanitizeDbError(err);
    }

    const wantsJson = req.query.format === 'json'
      || (!req.accepts(['html', 'json']) || req.accepts(['html', 'json']) === 'json');
    if (wantsJson) {
      return res.status(200).json({
        service: 'THROW Anywhere Signaling',
        status: dbConnected ? 'operational' : 'degraded',
        version: BACKEND_VERSION,
        db: { connected: dbConnected, engine, ...(dbError ? { reason: dbError } : {}) },
      });
    }
    return res.status(200).type('html').send(renderStatusHtml({
      healthy: true,
      engine,
      dbConnected,
      dbError,
    }));
  }));

  /**
   * UptimeRobot-safe lightweight health endpoint.
   * Never creates rooms, never modifies state, never exposes DB credentials.
   */
  app.get('/health', asyncRoute(async (_req, res) => {
    const engine = isManager ? storeOrManager.engine : storeOrManager.engine;
    try {
      const store = isManager
        ? (storeOrManager.store || await Promise.race([
            storeOrManager.ensureConnected(),
            new Promise((_, rej) => setTimeout(() => rej(new Error('Database connection timeout')), 2500)),
          ]))
        : storeOrManager;
      const dbOk = await store.ping();
      return res.status(200).json({
        ok: Boolean(dbOk),
        status: 'operational',
        version: BACKEND_VERSION,
        db: {
          connected: Boolean(dbOk),
          engine: store.engine,
        },
        timestampMs: Date.now(),
      });
    } catch (err) {
      return res.status(503).json({
        ok: false,
        status: 'degraded',
        version: BACKEND_VERSION,
        db: {
          connected: false,
          engine,
          reason: isManager && storeOrManager.lastError ? storeOrManager.lastError : sanitizeDbError(err),
          detail: isManager && storeOrManager.lastErrorDetail ? storeOrManager.lastErrorDetail : sanitizeErrorDetail(err),
        },
      });
    }
  }));

  /**
   * POST /api/v1/rooms
   * Sender creates a temporary room and receives a cryptographically random XXXX-XXXX code + senderToken.
   */
  app.post('/api/v1/rooms', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    await store.lazyCleanup(nowMs);

    const ip = getClientIp(req);
    const rateCheck = await store.checkAndRecordRateLimit(
      `create:${ip}`,
      CREATE_MAX_PER_IP,
      RATE_LIMIT_WINDOW_MS,
      nowMs,
      true,
    );
    if (!rateCheck.allowed) {
      res.set('Retry-After', String(rateCheck.retryAfterSec));
      return res.status(429).json({
        error: 'RATE_LIMITED',
        message: 'Too many share rooms created. Try again shortly.',
      });
    }

    const files = sanitizeFilesList(req.body?.files);
    if (!files) {
      return res.status(400).json({
        error: 'INVALID_FILES',
        message: 'Provide at least one valid file metadata entry (name and positive size).',
      });
    }

    const senderName = sanitizeDeviceName(req.body?.senderName, 'Sender Device');
    const roomId = crypto.randomUUID();
    const senderToken = generateSecretToken();
    const senderTokenHash = hashToken(senderToken);
    const expiresAtMs = nowMs + DEFAULT_ROOM_TTL_MS;

    // Retry code generation on rare collision
    let generated = null;
    for (let attempt = 0; attempt < 5; attempt++) {
      const candidate = generateShareCode();
      try {
        await store.createRoom({
          roomId,
          codeCanonical: candidate.canonical,
          codeFormatted: candidate.formatted,
          senderName,
          senderTokenHash,
          files,
          createdAtMs: nowMs,
          expiresAtMs,
        });
        generated = candidate;
        break;
      } catch (err) {
        if (err && (err.code === 'ER_DUP_ENTRY' || err.message === 'ER_DUP_ENTRY')) {
          continue;
        }
        throw err;
      }
    }

    if (!generated) {
      return res.status(503).json({
        error: 'CODE_GENERATION_FAILED',
        message: 'Could not allocate unique share code. Retry.',
      });
    }

    return res.status(201).json({
      roomId,
      code: generated.formatted,
      senderToken,
      expiresAtMs,
      ttlSeconds: Math.floor(DEFAULT_ROOM_TTL_MS / 1000),
    });
  }));

  /**
   * POST /api/v1/rooms/join
   * Receiver validates the 8-character code and atomically claims the single receiver slot.
   */
  app.post('/api/v1/rooms/join', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    await store.lazyCleanup(nowMs);

    const ip = getClientIp(req);
    const joinKey = `join:${ip}`;
    const preCheck = await store.checkAndRecordRateLimit(
      joinKey,
      JOIN_MAX_FAILURES_PER_IP,
      RATE_LIMIT_WINDOW_MS,
      nowMs,
      false,
    );
    if (!preCheck.allowed) {
      res.set('Retry-After', String(preCheck.retryAfterSec));
      return res.status(429).json({
        error: 'RATE_LIMITED',
        message: `Too many incorrect code attempts. Wait ${preCheck.retryAfterSec}s before trying again.`,
      });
    }

    const canonical = normalizeShareCode(req.body?.code);
    if (!canonical) {
      await store.checkAndRecordRateLimit(
        joinKey,
        JOIN_MAX_FAILURES_PER_IP,
        RATE_LIMIT_WINDOW_MS,
        nowMs,
        true,
      );
      return res.status(400).json({
        error: 'INVALID_CODE_FORMAT',
        message: 'Enter a valid 8-character THROW code (letters A-Z without O/I and digits 2-9).',
      });
    }

    const receiverName = sanitizeDeviceName(req.body?.receiverName, 'Receiver Device');
    const receiverToken = generateSecretToken();
    const receiverTokenHash = hashToken(receiverToken);

    const joinRes = await store.atomicJoinRoom(
      canonical,
      receiverName,
      receiverTokenHash,
      nowMs,
      nowMs + DEFAULT_ROOM_TTL_MS,
    );

    if (!joinRes.ok) {
      if (joinRes.reason === 'NOT_FOUND') {
        await store.checkAndRecordRateLimit(
          joinKey,
          JOIN_MAX_FAILURES_PER_IP,
          RATE_LIMIT_WINDOW_MS,
          nowMs,
          true,
        );
        return res.status(404).json({
          error: 'CODE_NOT_FOUND',
          message: 'Code not found. Check the 8 characters with the sender.',
        });
      }
      if (joinRes.reason === 'EXPIRED') {
        return res.status(410).json({
          error: 'CODE_EXPIRED',
          message: 'This share code has expired. Ask the sender for a new code.',
        });
      }
      if (joinRes.reason === 'USED' || joinRes.reason === 'OCCUPIED') {
        return res.status(409).json({
          error: 'CODE_ALREADY_USED',
          message: 'This share code is already in use by another receiver.',
        });
      }
    }

    await store.resetRateLimit(joinKey);

    const room = joinRes.room;
    return res.status(200).json({
      roomId: room.roomId,
      code: room.codeFormatted,
      receiverToken,
      senderName: room.senderName,
      files: room.files,
      expiresAtMs: room.expiresAtMs,
    });
  }));

  /**
   * POST /api/v1/rooms/:id/signals
   * Submit SDP offer/answer or trickle ICE candidate (authenticated via Bearer peerToken).
   */
  app.post('/api/v1/rooms/:id/signals', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    const room = await store.getRoomById(req.params.id);
    if (!room) {
      return res.status(404).json({ error: 'ROOM_NOT_FOUND', message: 'Share session does not exist.' });
    }
    if (room.expiresAtMs <= nowMs || room.status === 'expired') {
      return res.status(410).json({ error: 'SESSION_EXPIRED', message: 'Share session has expired.' });
    }
    if (room.status === 'closed') {
      return res.status(410).json({ error: 'SESSION_CLOSED', message: 'Share session was closed.' });
    }

    const role = authenticateRoomPeer(room, extractBearerToken(req));
    if (!role) {
      return res.status(401).json({ error: 'UNAUTHORIZED', message: 'Invalid room access token.' });
    }

    const signalType = req.body?.type;
    if (!ALLOWED_SIGNAL_TYPES.has(signalType)) {
      return res.status(400).json({ error: 'INVALID_SIGNAL_TYPE', message: 'Unsupported signal type.' });
    }

    const payload = req.body?.payload ?? {};
    if (typeof payload !== 'object' || payload === null) {
      return res.status(400).json({ error: 'INVALID_PAYLOAD', message: 'Signal payload must be a JSON object.' });
    }
    if (Buffer.byteLength(JSON.stringify(payload), 'utf8') > MAX_SIGNAL_BYTES) {
      return res.status(413).json({ error: 'SIGNAL_TOO_LARGE', message: 'Signal payload exceeds 64 KB cap.' });
    }

    const targetRole = role === 'sender' ? 'receiver' : 'sender';
    const seq = await store.appendSignal(room.roomId, role, targetRole, signalType, payload, nowMs);
    return res.status(201).json({ seq, ok: true });
  }));

  /**
   * GET /api/v1/rooms/:id/signals?cursor=0
   * Short HTTP poll for pending signaling messages & peer state.
   */
  app.get('/api/v1/rooms/:id/signals', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    const room = await store.getRoomById(req.params.id);
    if (!room) {
      return res.status(404).json({ error: 'ROOM_NOT_FOUND', message: 'Share session does not exist.' });
    }
    const role = authenticateRoomPeer(room, extractBearerToken(req));
    if (!role) {
      return res.status(401).json({ error: 'UNAUTHORIZED', message: 'Invalid room access token.' });
    }
    if (room.expiresAtMs <= nowMs) {
      return res.status(410).json({ error: 'SESSION_EXPIRED', message: 'Share session has expired.' });
    }

    const cursor = Math.max(0, Number(req.query?.cursor) || 0);
    const messages = await store.fetchSignals(room.roomId, role, cursor);
    const nextCursor = messages.length > 0 ? messages[messages.length - 1].seq : cursor;

    return res.status(200).json({
      roomId: room.roomId,
      status: room.status,
      expiresAtMs: room.expiresAtMs,
      peerJoined: Boolean(room.receiverTokenHash),
      peerName: role === 'sender' ? room.receiverName : room.senderName,
      nextCursor,
      messages,
    });
  }));

  /**
   * POST /api/v1/rooms/:id/heartbeat
   * Renews active transfer session expiry (+10 min from now).
   */
  app.post('/api/v1/rooms/:id/heartbeat', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    const room = await store.getRoomById(req.params.id);
    if (!room) {
      return res.status(404).json({ error: 'ROOM_NOT_FOUND', message: 'Share session not found.' });
    }
    const role = authenticateRoomPeer(room, extractBearerToken(req));
    if (!role) {
      return res.status(401).json({ error: 'UNAUTHORIZED', message: 'Invalid room access token.' });
    }
    if (room.expiresAtMs <= nowMs || room.status === 'closed') {
      return res.status(410).json({ error: 'SESSION_EXPIRED', message: 'Share session already expired or closed.' });
    }
    const nextExpiresAtMs = nowMs + DEFAULT_ROOM_TTL_MS;
    await store.renewRoom(room.roomId, nextExpiresAtMs, nowMs);
    return res.status(200).json({ ok: true, expiresAtMs: nextExpiresAtMs });
  }));

  /**
   * POST /api/v1/rooms/:id/complete
   * Marks transfer session completed.
   */
  app.post('/api/v1/rooms/:id/complete', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const nowMs = Date.now();
    const room = await store.getRoomById(req.params.id);
    if (!room) {
      return res.status(404).json({ error: 'ROOM_NOT_FOUND', message: 'Share session not found.' });
    }
    const role = authenticateRoomPeer(room, extractBearerToken(req));
    if (!role) {
      return res.status(401).json({ error: 'UNAUTHORIZED', message: 'Invalid room access token.' });
    }
    await store.setRoomStatus(room.roomId, 'completed', nowMs);
    return res.status(200).json({ ok: true, status: 'completed' });
  }));

  /**
   * DELETE /api/v1/rooms/:id
   * Destroys active session & signaling history.
   */
  app.delete('/api/v1/rooms/:id', asyncRoute(async (req, res) => {
    const store = await resolveStore();
    const room = await store.getRoomById(req.params.id);
    if (!room) {
      return res.status(200).json({ ok: true });
    }
    const role = authenticateRoomPeer(room, extractBearerToken(req));
    if (!role) {
      return res.status(401).json({ error: 'UNAUTHORIZED', message: 'Invalid room access token.' });
    }
    await store.deleteRoom(room.roomId);
    return res.status(200).json({ ok: true });
  }));

  app.use((err, _req, res, _next) => {
    const status = err && err.statusCode ? err.statusCode : 500;
    const code = err && err.code ? err.code : 'INTERNAL_ERROR';
    const message = status === 503
      ? err.message
      : (process.env.NODE_ENV === 'production' ? 'Unexpected server error' : (err?.message || 'Internal error'));
    return res.status(status).json({ error: code, message });
  });

  return app;
}

function loadDotEnvIfPresent() {
  try {
    const envPath = path.join(__dirname, '..', '.env');
    if (!fs.existsSync(envPath)) return;
    const content = fs.readFileSync(envPath, 'utf8');
    for (const line of content.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed || trimmed.startsWith('#')) continue;
      const eqIdx = trimmed.indexOf('=');
      if (eqIdx <= 0) continue;
      const key = trimmed.slice(0, eqIdx).trim();
      let val = trimmed.slice(eqIdx + 1).trim();
      if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
        val = val.slice(1, -1);
      }
      if (key && process.env[key] === undefined) {
        process.env[key] = val;
      }
    }
  } catch (_) {}
}

let activeServer = null;

function startServer() {
  if (activeServer) return activeServer;
  loadDotEnvIfPresent();
  const rawPort = process.env.PORT;
  const port = rawPort ? (/^\d+$/.test(String(rawPort)) ? Number(rawPort) : rawPort) : 3000;
  const manager = new StoreManager();
  const app = createApp(manager);

  // Bind HTTP socket immediately so Hostinger's reverse proxy & health probe never see 503 during DB connect
  activeServer = app.listen(port, () => {
    console.log(`[THROW-SIGNALING] v${BACKEND_VERSION} listening on ${port} (engine=${manager.engine})`);
  });

  // Connect MongoDB (or fallback file store) asynchronously without blocking startup
  manager.ensureConnected().catch(() => {});
  return activeServer;
}

const isManagedHostingerWrapper = Boolean(
  process.env.LSNODE_ROOT
  || process.env.LSNODE_SOCKET
  || process.env.PASSENGER_APP_ENV
  || process.env.IN_PASSENGER
);

if (require.main === module || isManagedHostingerWrapper) {
  startServer();
}

module.exports = { createApp, startServer, StoreManager };
