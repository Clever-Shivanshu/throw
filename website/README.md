# THROW Website (`website/`) — Vercel Static Deployment

Static landing page and Android deep-link portal for **https://throwsb.vercel.app/**.

- Signaling API (MongoDB + WebRTC rooms): `backend/` running on Hostinger (`https://assured-yellow-armadillo-23.hostingersite.com`)
- Landing Page & Deep Links: this `website/` folder deployed on Vercel (`https://throwsb.vercel.app/`)

## Deploy to Vercel (`throwsb`)
1. Push or upload this `website/` folder to your Vercel project `throwsb` (if connecting the whole Git repository, set **Root Directory** = `website`, **Framework Preset** = `Other`, and leave Build Command empty).
2. Live routes once deployed:
   - `https://throwsb.vercel.app/` — THROW Landing Page + Code Launcher
   - `https://throwsb.vercel.app/join/WE4C-DCLW` — Deep link & fallback `Open in THROW App` page
   - `https://throwsb.vercel.app/.well-known/assetlinks.json` — Android App Links verification (`com.throwapp`)
