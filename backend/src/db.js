'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');

const CLEANUP_THROTTLE_MS = 30 * 1000;

class MongoStore {
  constructor(client, dbName) {
    this.client = client;
    this.db = client.db(dbName);
    this.rooms = this.db.collection('throw_rooms');
    this.signals = this.db.collection('throw_signals');
    this.counters = this.db.collection('throw_counters');
    this.rateLimits = this.db.collection('throw_rate_limits');
    this.engine = 'mongodb';
    this.lastCleanupMs = 0;
  }

  async init() {
    await this.rooms.createIndex({ roomId: 1 }, { unique: true });
    await this.rooms.createIndex({ codeCanonical: 1 }, { unique: true });
    // MongoDB native TTL index removes expired documents automatically
    await this.rooms.createIndex({ expiresDate: 1 }, { expireAfterSeconds: 60 });

    await this.signals.createIndex({ roomId: 1, targetRole: 1, seq: 1 });
    await this.signals.createIndex({ expiresDate: 1 }, { expireAfterSeconds: 60 });

    await this.rateLimits.createIndex({ rateKey: 1 }, { unique: true });
    await this.rateLimits.createIndex({ expiresDate: 1 }, { expireAfterSeconds: 0 });
  }

  async ping() {
    await this.db.command({ ping: 1 });
    return true;
  }

  async lazyCleanup(nowMs) {
    if (nowMs - this.lastCleanupMs < CLEANUP_THROTTLE_MS) return;
    this.lastCleanupMs = nowMs;
    try {
      await this.rooms.deleteMany({ expiresAtMs: { $lt: nowMs - 60000 } });
      await this.signals.deleteMany({ expiresAtMs: { $lt: nowMs - 60000 } });
    } catch (_) {
      // Non-fatal; MongoDB TTL index also sweeps expired records
    }
  }

  async createRoom(room) {
    try {
      await this.rooms.insertOne({
        roomId: room.roomId,
        codeCanonical: room.codeCanonical,
        codeFormatted: room.codeFormatted,
        senderName: room.senderName,
        senderTokenHash: room.senderTokenHash,
        receiverName: null,
        receiverTokenHash: null,
        files: room.files,
        status: 'waiting',
        createdAtMs: room.createdAtMs,
        expiresAtMs: room.expiresAtMs,
        expiresDate: new Date(room.expiresAtMs),
        updatedAtMs: room.createdAtMs,
      });
    } catch (err) {
      if (err && err.code === 11000) {
        const dup = new Error('ER_DUP_ENTRY');
        dup.code = 'ER_DUP_ENTRY';
        throw dup;
      }
      throw err;
    }
  }

  async getRoomById(roomId) {
    const doc = await this.rooms.findOne({ roomId });
    return doc ? this._mapDoc(doc) : null;
  }

  async getRoomByCode(codeCanonical) {
    const doc = await this.rooms.findOne({ codeCanonical });
    return doc ? this._mapDoc(doc) : null;
  }

  /**
   * Atomically locks single-use receiver join via MongoDB findOneAndUpdate.
   */
  async atomicJoinRoom(codeCanonical, receiverName, receiverTokenHash, nowMs, nextExpiresAtMs) {
    const updated = await this.rooms.findOneAndUpdate(
      {
        codeCanonical,
        status: 'waiting',
        receiverTokenHash: null,
        expiresAtMs: { $gt: nowMs },
      },
      {
        $set: {
          receiverName,
          receiverTokenHash,
          status: 'paired',
          updatedAtMs: nowMs,
          expiresAtMs: nextExpiresAtMs,
          expiresDate: new Date(nextExpiresAtMs),
        },
      },
      { returnDocument: 'after' },
    );

    if (updated) {
      return { ok: true, room: this._mapDoc(updated) };
    }

    const existing = await this.getRoomByCode(codeCanonical);
    if (!existing) return { ok: false, reason: 'NOT_FOUND' };
    if (existing.expiresAtMs <= nowMs || existing.status === 'expired') {
      return { ok: false, reason: 'EXPIRED' };
    }
    if (existing.status === 'closed' || existing.status === 'completed') {
      return { ok: false, reason: 'USED' };
    }
    return { ok: false, reason: 'OCCUPIED' };
  }

  async _nextSignalSeq(roomId) {
    const res = await this.counters.findOneAndUpdate(
      { _id: `sig:${roomId}` },
      { $inc: { seq: 1 } },
      { upsert: true, returnDocument: 'after' },
    );
    return Number(res.seq);
  }

  async appendSignal(roomId, fromRole, targetRole, signalType, payloadObj, nowMs) {
    const seq = await this._nextSignalSeq(roomId);
    const room = await this.rooms.findOne({ roomId }, { projection: { expiresAtMs: 1, status: 1 } });
    const expMs = room?.expiresAtMs || nowMs + 600000;

    await this.signals.insertOne({
      seq,
      roomId,
      fromRole,
      targetRole,
      type: signalType,
      payload: payloadObj,
      createdAtMs: nowMs,
      expiresAtMs: expMs,
      expiresDate: new Date(expMs),
    });

    await this.rooms.updateOne(
      { roomId, status: { $in: ['waiting', 'paired'] } },
      { $set: { status: 'active', updatedAtMs: nowMs } },
    );
    return seq;
  }

  async fetchSignals(roomId, targetRole, cursor) {
    const docs = await this.signals
      .find({ roomId, targetRole, seq: { $gt: cursor } })
      .sort({ seq: 1 })
      .limit(100)
      .toArray();
    return docs.map(d => ({
      seq: Number(d.seq),
      fromRole: d.fromRole,
      type: d.type,
      payload: d.payload,
      createdAtMs: Number(d.createdAtMs),
    }));
  }

  async renewRoom(roomId, newExpiresAtMs, nowMs) {
    await this.rooms.updateOne(
      { roomId, status: { $nin: ['completed', 'closed'] } },
      {
        $set: {
          expiresAtMs: newExpiresAtMs,
          expiresDate: new Date(newExpiresAtMs),
          updatedAtMs: nowMs,
        },
      },
    );
  }

  async setRoomStatus(roomId, status, nowMs) {
    await this.rooms.updateOne(
      { roomId },
      { $set: { status, updatedAtMs: nowMs } },
    );
  }

  async deleteRoom(roomId) {
    await this.signals.deleteMany({ roomId });
    await this.counters.deleteOne({ _id: `sig:${roomId}` });
    await this.rooms.deleteOne({ roomId });
  }

  async checkAndRecordRateLimit(rateKey, limit, windowMs, nowMs, increment) {
    const existing = await this.rateLimits.findOne({ rateKey });
    let failCount = 0;
    let windowStartMs = nowMs;
    if (existing && nowMs - existing.windowStartMs < windowMs) {
      failCount = Number(existing.failCount);
      windowStartMs = Number(existing.windowStartMs);
    }
    const blocked = failCount >= limit;
    if (increment && !blocked) {
      failCount += 1;
      await this.rateLimits.updateOne(
        { rateKey },
        {
          $set: {
            rateKey,
            failCount,
            windowStartMs,
            expiresDate: new Date(windowStartMs + windowMs),
          },
        },
        { upsert: true },
      );
    }
    return {
      allowed: !blocked,
      retryAfterSec: blocked ? Math.max(1, Math.ceil((windowStartMs + windowMs - nowMs) / 1000)) : 0,
    };
  }

  async resetRateLimit(rateKey) {
    await this.rateLimits.deleteOne({ rateKey });
  }

  _mapDoc(doc) {
    return {
      roomId: doc.roomId,
      codeCanonical: doc.codeCanonical,
      codeFormatted: doc.codeFormatted,
      senderName: doc.senderName,
      senderTokenHash: doc.senderTokenHash,
      receiverName: doc.receiverName || null,
      receiverTokenHash: doc.receiverTokenHash || null,
      files: Array.isArray(doc.files) ? doc.files : [],
      status: doc.status,
      createdAtMs: Number(doc.createdAtMs),
      expiresAtMs: Number(doc.expiresAtMs),
      updatedAtMs: Number(doc.updatedAtMs),
    };
  }
}

class FileFallbackStore {
  constructor(filePath) {
    this.filePath = filePath;
    this.engine = 'file-persistent';
    this.lastCleanupMs = 0;
    this.state = { nextSeq: 1, rooms: {}, signals: [], rateLimits: {} };
  }

  async init() {
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      fs.accessSync(path.dirname(this.filePath), fs.constants.W_OK);
    } catch (_) {
      this.filePath = path.join(os.tmpdir(), 'throw-anywhere-signaling-store.json');
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
    }
    if (fs.existsSync(this.filePath)) {
      try {
        const parsed = JSON.parse(fs.readFileSync(this.filePath, 'utf8'));
        if (parsed && typeof parsed === 'object') {
          this.state = {
            nextSeq: Number(parsed.nextSeq) || 1,
            rooms: parsed.rooms || {},
            signals: Array.isArray(parsed.signals) ? parsed.signals : [],
            rateLimits: parsed.rateLimits || {},
          };
        }
      } catch (_) {
        this.state = { nextSeq: 1, rooms: {}, signals: [], rateLimits: {} };
      }
    }
  }

  _flush() {
    const tmp = `${this.filePath}.${crypto.randomBytes(4).toString('hex')}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(this.state), 'utf8');
    fs.renameSync(tmp, this.filePath);
  }

  async ping() {
    return true;
  }

  async lazyCleanup(nowMs) {
    if (nowMs - this.lastCleanupMs < CLEANUP_THROTTLE_MS) return;
    this.lastCleanupMs = nowMs;
    let changed = false;
    const expiredRoomIds = new Set();
    for (const [id, r] of Object.entries(this.state.rooms)) {
      if (r.expiresAtMs < nowMs - 60000) {
        delete this.state.rooms[id];
        expiredRoomIds.add(id);
        changed = true;
      }
    }
    if (expiredRoomIds.size > 0) {
      this.state.signals = this.state.signals.filter(s => !expiredRoomIds.has(s.roomId));
    }
    for (const [k, v] of Object.entries(this.state.rateLimits)) {
      if (v.windowStartMs < nowMs - 3600000) {
        delete this.state.rateLimits[k];
        changed = true;
      }
    }
    if (changed) this._flush();
  }

  async createRoom(room) {
    for (const existing of Object.values(this.state.rooms)) {
      if (existing.codeCanonical === room.codeCanonical) {
        const err = new Error('ER_DUP_ENTRY');
        err.code = 'ER_DUP_ENTRY';
        throw err;
      }
    }
    this.state.rooms[room.roomId] = { ...room, status: 'waiting', receiverName: null, receiverTokenHash: null };
    this._flush();
  }

  async getRoomById(roomId) {
    return this.state.rooms[roomId] || null;
  }

  async getRoomByCode(codeCanonical) {
    return Object.values(this.state.rooms).find(r => r.codeCanonical === codeCanonical) || null;
  }

  async atomicJoinRoom(codeCanonical, receiverName, receiverTokenHash, nowMs, nextExpiresAtMs) {
    const room = await this.getRoomByCode(codeCanonical);
    if (!room) return { ok: false, reason: 'NOT_FOUND' };
    if (room.expiresAtMs <= nowMs || room.status === 'expired') return { ok: false, reason: 'EXPIRED' };
    if (room.status === 'closed' || room.status === 'completed') return { ok: false, reason: 'USED' };
    if (room.status !== 'waiting' || room.receiverTokenHash) return { ok: false, reason: 'OCCUPIED' };

    room.receiverName = receiverName;
    room.receiverTokenHash = receiverTokenHash;
    room.status = 'paired';
    room.expiresAtMs = Math.max(room.expiresAtMs, nextExpiresAtMs);
    room.updatedAtMs = nowMs;
    this._flush();
    return { ok: true, room };
  }

  async appendSignal(roomId, fromRole, targetRole, signalType, payloadObj, nowMs) {
    const seq = this.state.nextSeq++;
    this.state.signals.push({
      seq,
      roomId,
      fromRole,
      targetRole,
      type: signalType,
      payload: payloadObj,
      createdAtMs: nowMs,
    });
    const room = this.state.rooms[roomId];
    if (room) {
      if (room.status === 'waiting' || room.status === 'paired') {
        room.status = 'active';
      }
      room.updatedAtMs = nowMs;
    }
    this._flush();
    return seq;
  }

  async fetchSignals(roomId, targetRole, cursor) {
    return this.state.signals
      .filter(s => s.roomId === roomId && s.targetRole === targetRole && s.seq > cursor)
      .slice(0, 100);
  }

  async renewRoom(roomId, newExpiresAtMs, nowMs) {
    const room = this.state.rooms[roomId];
    if (room && room.status !== 'completed' && room.status !== 'closed') {
      room.expiresAtMs = newExpiresAtMs;
      room.updatedAtMs = nowMs;
      this._flush();
    }
  }

  async setRoomStatus(roomId, status, nowMs) {
    const room = this.state.rooms[roomId];
    if (room) {
      room.status = status;
      room.updatedAtMs = nowMs;
      this._flush();
    }
  }

  async deleteRoom(roomId) {
    delete this.state.rooms[roomId];
    this.state.signals = this.state.signals.filter(s => s.roomId !== roomId);
    this._flush();
  }

  async checkAndRecordRateLimit(rateKey, limit, windowMs, nowMs, increment) {
    const rec = this.state.rateLimits[rateKey];
    let failCount = 0;
    let windowStartMs = nowMs;
    if (rec && nowMs - rec.windowStartMs < windowMs) {
      failCount = rec.failCount;
      windowStartMs = rec.windowStartMs;
    }
    const blocked = failCount >= limit;
    if (increment && !blocked) {
      failCount += 1;
      this.state.rateLimits[rateKey] = { failCount, windowStartMs };
      this._flush();
    }
    return {
      allowed: !blocked,
      retryAfterSec: blocked ? Math.max(1, Math.ceil((windowStartMs + windowMs - nowMs) / 1000)) : 0,
    };
  }

  async resetRateLimit(rateKey) {
    if (this.state.rateLimits[rateKey]) {
      delete this.state.rateLimits[rateKey];
      this._flush();
    }
  }
}

async function createStore(options = {}) {
  const mongoUri = options.mongoUri ?? process.env.MONGODB_URI ?? process.env.MONGO_URI;
  const dbName = options.dbName ?? process.env.MONGODB_DB_NAME ?? 'throw_anywhere';

  if (mongoUri) {
    const { MongoClient } = require('mongodb');
    const client = new MongoClient(mongoUri, {
      maxPoolSize: 10,
      serverSelectionTimeoutMS: 6000,
      connectTimeoutMS: 8000,
    });
    await client.connect();
    const store = new MongoStore(client, dbName);
    await store.init();
    return store;
  }

  const fallbackPath =
    options.fallbackPath ||
    process.env.FALLBACK_STORE_PATH ||
    path.join(__dirname, '..', 'data', 'signaling-store.json');
  const store = new FileFallbackStore(fallbackPath);
  await store.init();
  return store;
}

module.exports = {
  createStore,
  MongoStore,
  FileFallbackStore,
};
