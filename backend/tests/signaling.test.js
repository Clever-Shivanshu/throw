'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('os');
const path = require('path');
const fs = require('fs');
const http = require('http');

const { ALPHABET, generateShareCode, normalizeShareCode } = require('../src/codeGen');
const { createStore } = require('../src/db');
const { createApp } = require('../src/server');

function startTestServer(storePath, overrides = {}) {
  return createStore({ fallbackPath: storePath, ...overrides }).then(store => {
    const app = createApp(store);
    return new Promise(resolve => {
      const server = http.createServer(app);
      server.listen(0, '127.0.0.1', () => {
        const addr = server.address();
        resolve({
          server,
          store,
          baseUrl: `http://127.0.0.1:${addr.port}`,
        });
      });
    });
  });
}

async function reqJson(url, opts = {}) {
  const res = await fetch(url, {
    method: opts.method || 'GET',
    headers: {
      'Content-Type': 'application/json',
      ...(opts.headers || {}),
    },
    body: opts.body ? JSON.stringify(opts.body) : undefined,
  });
  const data = await res.json();
  return { status: res.status, data };
}

test('8-char code uses strict 32-char alphabet without O, 0, I, 1', () => {
  assert.equal(ALPHABET.length, 32);
  assert.ok(!/[O0I1]/.test(ALPHABET));

  const seen = new Set();
  for (let i = 0; i < 200; i++) {
    const { canonical, formatted } = generateShareCode();
    assert.match(formatted, /^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/);
    assert.equal(normalizeShareCode(formatted), canonical);
    assert.equal(normalizeShareCode(formatted.toLowerCase()), canonical);
    seen.add(canonical);
  }
  assert.equal(seen.size, 200);
  assert.equal(normalizeShareCode('O0I1-ABCD'), null);
  assert.equal(normalizeShareCode('SHORT'), null);
});

test('End-to-end signaling: create, single-use join, hijack reject, cursor polling, restart persistence, complete, health', async () => {
  const storePath = path.join(os.tmpdir(), `throw-test-${Date.now()}.json`);
  let srv = await startTestServer(storePath);

  try {
    // Health endpoint returns 200 without creating rooms
    const health = await reqJson(`${srv.baseUrl}/health`);
    assert.equal(health.status, 200);
    assert.equal(health.data.ok, true);
    assert.equal(health.data.db.connected, true);

    // Sender creates share room
    const createRes = await reqJson(`${srv.baseUrl}/api/v1/rooms`, {
      method: 'POST',
      body: {
        senderName: 'Galaxy M21',
        files: [{ name: 'holiday.mp4', size: 734003200, mimeType: 'video/mp4' }],
      },
    });
    assert.equal(createRes.status, 201);
    const { roomId, code, senderToken } = createRes.data;
    assert.match(code, /^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$/);
    assert.ok(senderToken.length >= 32);

    // Receiver joins cleanly
    const joinRes = await reqJson(`${srv.baseUrl}/api/v1/rooms/join`, {
      method: 'POST',
      body: { code, receiverName: 'OnePlus Nord' },
    });
    assert.equal(joinRes.status, 200);
    assert.equal(joinRes.data.roomId, roomId);
    assert.equal(joinRes.data.senderName, 'Galaxy M21');
    assert.equal(joinRes.data.files[0].name, 'holiday.mp4');
    assert.equal(joinRes.data.senderToken, undefined);
    const { receiverToken } = joinRes.data;

    // Second receiver hijack attempt MUST fail (409)
    const hijack = await reqJson(`${srv.baseUrl}/api/v1/rooms/join`, {
      method: 'POST',
      body: { code, receiverName: 'Attacker Phone' },
    });
    assert.equal(hijack.status, 409);
    assert.equal(hijack.data.error, 'CODE_ALREADY_USED');

    // Unauthorized signal post rejected (401)
    const unauth = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/signals`, {
      method: 'POST',
      headers: { Authorization: 'Bearer fake_token' },
      body: { type: 'offer', payload: { sdp: 'v=0' } },
    });
    assert.equal(unauth.status, 401);

    // Sender posts WebRTC SDP offer
    const offerPost = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/signals`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${senderToken}` },
      body: { type: 'offer', payload: { sdp: 'v=0-offer-sdp' } },
    });
    assert.equal(offerPost.status, 201);

    // Simulate backend restart while session is active -> persistent DB/store retains room & signals!
    await new Promise(r => srv.server.close(r));
    srv = await startTestServer(storePath);

    // Receiver polls after restart using cursor=0
    const rxPoll = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/signals?cursor=0`, {
      headers: { Authorization: `Bearer ${receiverToken}` },
    });
    assert.equal(rxPoll.status, 200);
    assert.equal(rxPoll.data.messages.length, 1);
    assert.equal(rxPoll.data.messages[0].type, 'offer');
    assert.equal(rxPoll.data.messages[0].payload.sdp, 'v=0-offer-sdp');

    // Receiver polls again with updated cursor -> 0 duplicates
    const rxPoll2 = await reqJson(
      `${srv.baseUrl}/api/v1/rooms/${roomId}/signals?cursor=${rxPoll.data.nextCursor}`,
      { headers: { Authorization: `Bearer ${receiverToken}` } },
    );
    assert.equal(rxPoll2.data.messages.length, 0);

    // Receiver sends answer + ICE candidate, sender receives them
    await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/signals`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${receiverToken}` },
      body: { type: 'answer', payload: { sdp: 'v=0-answer-sdp' } },
    });
    const txPoll = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/signals?cursor=0`, {
      headers: { Authorization: `Bearer ${senderToken}` },
    });
    assert.equal(txPoll.data.peerJoined, true);
    assert.equal(txPoll.data.peerName, 'OnePlus Nord');
    assert.equal(txPoll.data.messages.length, 1);
    assert.equal(txPoll.data.messages[0].type, 'answer');

    // Heartbeat & complete
    const hb = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/heartbeat`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${senderToken}` },
    });
    assert.equal(hb.status, 200);

    const comp = await reqJson(`${srv.baseUrl}/api/v1/rooms/${roomId}/complete`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${receiverToken}` },
    });
    assert.equal(comp.status, 200);
  } finally {
    await new Promise(r => srv.server.close(r));
    try {
      fs.unlinkSync(storePath);
    } catch (_) {}
  }
});

test('Expired codes and brute-force code guessing are rejected', async () => {
  const storePath = path.join(os.tmpdir(), `throw-exp-${Date.now()}.json`);
  const srv = await startTestServer(storePath);
  try {
    // Insert already-expired room directly into store
    await srv.store.createRoom({
      roomId: 'expired-room-1',
      codeCanonical: 'K7M4P9QX',
      codeFormatted: 'K7M4-P9QX',
      senderName: 'Test Phone',
      senderTokenHash: 'deadbeef',
      files: [{ name: 'doc.pdf', size: 1024, mimeType: 'application/pdf' }],
      createdAtMs: Date.now() - 900000,
      expiresAtMs: Date.now() - 1000,
    });

    const expRes = await reqJson(`${srv.baseUrl}/api/v1/rooms/join`, {
      method: 'POST',
      body: { code: 'K7M4-P9QX', receiverName: 'Rx' },
    });
    assert.equal(expRes.status, 410);
    assert.equal(expRes.data.error, 'CODE_EXPIRED');

    // Rate limit incorrect guesses (10 failures -> 429 on 11th)
    for (let i = 0; i < 10; i++) {
      const wrong = await reqJson(`${srv.baseUrl}/api/v1/rooms/join`, {
        method: 'POST',
        body: { code: 'AAAA-2222', receiverName: 'Guesser' },
      });
      assert.equal(wrong.status, 404);
    }
    const blocked = await reqJson(`${srv.baseUrl}/api/v1/rooms/join`, {
      method: 'POST',
      body: { code: 'AAAA-2222', receiverName: 'Guesser' },
    });
    assert.equal(blocked.status, 429);
    assert.equal(blocked.data.error, 'RATE_LIMITED');
  } finally {
    await new Promise(r => srv.server.close(r));
    try {
      fs.unlinkSync(storePath);
    } catch (_) {}
  }
});

test('Root status endpoint (/) responds HTTP 200 for Hostinger & browser checks', async () => {
  const storePath = path.join(os.tmpdir(), `throw-root-${Date.now()}.json`);
  const srv = await startTestServer(storePath);
  try {
    const htmlRes = await fetch(`${srv.baseUrl}/`, { headers: { Accept: 'text/html' } });
    assert.equal(htmlRes.status, 200);
    const htmlBody = await htmlRes.text();
    assert.match(htmlBody, /Pick it\. Throw it\. Share it\./i);
    assert.match(htmlBody, /logo\.png/i);

    const jsonRes = await reqJson(`${srv.baseUrl}/?format=json`);
    assert.equal(jsonRes.status, 200);
    assert.equal(jsonRes.data.status, 'operational');
    assert.equal(jsonRes.data.db.connected, true);

    const joinRes = await fetch(`${srv.baseUrl}/join/WE4C-DCLW`, { headers: { Accept: 'text/html' } });
    assert.equal(joinRes.status, 200);
    const joinHtml = await joinRes.text();
    assert.match(joinHtml, /WE4C-DCLW/);
    assert.match(joinHtml, /throw:\/\/join\/WE4C-DCLW/);
  } finally {
    await new Promise(r => srv.server.close(r));
    try {
      fs.unlinkSync(storePath);
    } catch (_) {}
  }
});
