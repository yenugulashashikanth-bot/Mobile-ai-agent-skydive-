# Gemini Live Ephemeral Token Server

Minimal Node.js/Express backend that provisions single-use, short-lived ephemeral tokens from `POST https://generativelanguage.googleapis.com/v1beta/auth_tokens` so your Android app never embeds `GEMINI_API_KEY`.

## Setup

```bash
cd token-server
npm install
cp .env.example .env
# Populate GEMINI_API_KEY and TOKEN_SERVER_BEARER_SECRET in .env
npm start
```

## Endpoint

- `GET /health` → `{ "ok": true }`
- `POST /api/live-token`
  - Header: `Authorization: Bearer <TOKEN_SERVER_BEARER_SECRET>`
  - Provisions token with `uses: 1`, `newSessionExpireTime` (default `60s`), and `expireTime` (default `30m`).
  - Returns only:
    ```json
    {
      "token": "auth_tokens/...",
      "uses": 1,
      "newSessionExpireTime": "2026-12-19T07:01:00.000Z",
      "expireTime": "2026-12-19T07:30:00.000Z"
    }
    ```

## Optional Model Lock

Set `LIVE_MODEL` in `.env` (for example `gemini-live-duplex-1`) to bind each minted token to that specific Live API model on the server side.

## Verify

```bash
curl -X POST http://localhost:8787/api/live-token \
  -H "Authorization: Bearer $TOKEN_SERVER_BEARER_SECRET"
```
