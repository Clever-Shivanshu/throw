# THROW Anywhere — Signaling Backend (Hostinger Managed Node.js + MongoDB)

Lightweight, short-request HTTPS REST signaling backend for **THROW Anywhere**.
Acts strictly as a signaling and room-pairing coordinator — **never receives, relays, or stores file bytes**. File payloads flow directly peer-to-peer between phones over an encrypted WebRTC `RTCDataChannel` (DTLS).

## Hostinger Managed Node.js + MongoDB Compatibility
- Zero incoming WebSockets or Socket.IO (works behind Hostinger HTTP reverse proxies).
- Zero long-running background workers (uses MongoDB TTL indexes + throttled lazy cleanup).
- Persistent temporary room & signaling state in **MongoDB** (e.g., free MongoDB Atlas cluster connected over `MONGODB_URI`, surviving server restarts).
- Short HTTP requests (`< 25s` timeout) safely within Hostinger's 120-second cap.

## 1. Deploy on Hostinger Managed Node.js with MongoDB
1. Create a free MongoDB Atlas cluster (or any MongoDB instance) and copy your connection string (`MONGODB_URI`). Allow access from your Hostinger outbound IP (`0.0.0.0/0` with strong credentials if Hostinger IPs rotate).
2. Create / connect a **Node.js Web App** in Hostinger hPanel pointing to `backend/` (`npm install`, start script `npm start`).
3. Add Environment Variables in hPanel:
   ```env
   NODE_ENV=production
   TRUST_PROXY=true
   MONGODB_URI=mongodb+srv://user:pass@cluster0.example.mongodb.net/?retryWrites=true&w=majority
   MONGODB_DB_NAME=throw_anywhere
   ```
4. Collections & indexes (`throw_rooms`, `throw_signals`, `throw_counters`, `throw_rate_limits`, including automatic MongoDB TTL indexes) are created automatically on first boot.
5. Set the **Signaling Server URL** inside THROW (`Settings → THROW Anywhere`) to your HTTPS Hostinger domain (e.g., `https://throw.yourdomain.com`).

## 2. Configure TURN Relay (Independent of Hostinger)
STUN handles direct NAT traversal on many networks, while **TURN** is required when both devices sit behind strict symmetric NATs or carrier CGNAT.
Enter your TURN URI (`turn:your-turn-host:3478` or `turns:your-turn-host:5349`), username, and credential inside **THROW → Settings → THROW Anywhere**.

## 3. UptimeRobot Monitor Setup
1. In UptimeRobot, create an **HTTP(s)** monitor.
2. URL: `https://your-hostinger-domain.com/health`
3. Interval: `5 minutes`
4. Expected keyword / HTTP status: `HTTP 200` and `"operational"`.
`GET /health` runs a read-only MongoDB `ping` without creating rooms or exposing credentials.

## REST API Endpoints
- `GET /health` — Service & MongoDB connectivity check
- `POST /api/v1/rooms` — Create room & generate CSPRNG 8-char `XXXX-XXXX` code
- `POST /api/v1/rooms/join` — Single-use atomic room join & rate-limited validation
- `POST /api/v1/rooms/:id/signals` — Submit SDP offer/answer or ICE candidate
- `GET /api/v1/rooms/:id/signals?cursor=0` — Short cursor-based signaling poll
- `POST /api/v1/rooms/:id/heartbeat` — Renew active transfer session expiry
- `POST /api/v1/rooms/:id/complete` — Mark session completed
- `DELETE /api/v1/rooms/:id` — Destroy room & signaling messages
