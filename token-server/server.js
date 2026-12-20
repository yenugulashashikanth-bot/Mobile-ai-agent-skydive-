import crypto from "node:crypto";
import cors from "cors";
import "dotenv/config";
import express from "express";
import rateLimit from "express-rate-limit";

const GEMINI_AUTH_TOKENS_URL =
  "https://generativelanguage.googleapis.com/v1beta/auth_tokens";

const PORT = parseBoundedInt(process.env.PORT, 8787, 1, 65535);
const TRUST_PROXY = parseBoundedInt(process.env.TRUST_PROXY, 1, 0, 5);
const RATE_LIMIT_WINDOW_MS = parseBoundedInt(
  process.env.RATE_LIMIT_WINDOW_MS,
  60_000,
  1_000,
  3_600_000
);
const RATE_LIMIT_MAX_REQUESTS = parseBoundedInt(
  process.env.RATE_LIMIT_MAX_REQUESTS,
  15,
  1,
  1_000
);
const NEW_SESSION_TTL_SECONDS = parseBoundedInt(
  process.env.TOKEN_NEW_SESSION_TTL_SECONDS,
  60,
  15,
  300
);
const EXPIRE_TTL_MINUTES = parseBoundedInt(
  process.env.TOKEN_EXPIRE_TTL_MINUTES,
  30,
  1,
  120
);
const ALLOWED_ORIGINS = new Set(
  (process.env.ALLOWED_ORIGINS || "")
    .split(",")
    .map((origin) => origin.trim())
    .filter(Boolean)
);
const LIVE_MODEL = (process.env.LIVE_MODEL || "").trim();

const app = express();
app.disable("x-powered-by");
app.set("trust proxy", TRUST_PROXY);

app.use((_req, res, next) => {
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("Cache-Control", "no-store");
  res.setHeader("Pragma", "no-cache");
  next();
});

app.use(
  cors({
    origin(origin, callback) {
      // Native Android clients omit Origin; browser callers must match the explicit allowlist.
      if (!origin) {
        return callback(null, true);
      }
      if (ALLOWED_ORIGINS.has(origin)) {
        return callback(null, true);
      }
      return callback(new Error("Origin not allowed"));
    },
    methods: ["POST", "GET", "OPTIONS"],
    allowedHeaders: ["Authorization", "Content-Type"],
    credentials: false,
    maxAge: 600,
  })
);

app.use(express.json({ limit: "8kb" }));

const tokenRateLimiter = rateLimit({
  windowMs: RATE_LIMIT_WINDOW_MS,
  limit: RATE_LIMIT_MAX_REQUESTS,
  standardHeaders: true,
  legacyHeaders: false,
  handler(_req, res) {
    res.status(429).json({
      error: "Too many token requests. Please try again shortly.",
    });
  },
});

app.get("/health", (_req, res) => {
  res.status(200).json({ ok: true });
});

app.post(
  "/api/live-token",
  tokenRateLimiter,
  requireBearerAuth,
  async (_req, res) => {
    const geminiApiKey = (process.env.GEMINI_API_KEY || "").trim();
    if (!geminiApiKey) {
      res.status(503).json({ error: "Token service is not configured." });
      return;
    }

    const nowMs = Date.now();
    const newSessionExpireTime = new Date(
      nowMs + NEW_SESSION_TTL_SECONDS * 1_000
    ).toISOString();
    const expireTime = new Date(
      nowMs + EXPIRE_TTL_MINUTES * 60_000
    ).toISOString();

    const payload = {
      uses: 1,
      newSessionExpireTime,
      expireTime,
    };

    if (LIVE_MODEL) {
      payload.bidiGenerateContentSetup = {
        model: LIVE_MODEL.startsWith("models/")
          ? LIVE_MODEL
          : `models/${LIVE_MODEL}`,
      };
    }

    try {
      const upstreamRes = await fetch(GEMINI_AUTH_TOKENS_URL, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-goog-api-key": geminiApiKey,
        },
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(10_000),
      });

      if (!upstreamRes.ok) {
        console.error(
          `[live-token] Upstream auth_tokens request failed with HTTP ${upstreamRes.status}`
        );
        res
          .status(502)
          .json({ error: "Failed to provision ephemeral Live token." });
        return;
      }

      const data = await upstreamRes.json();
      const tokenString =
        typeof data?.name === "string" ? data.name.trim() : "";

      if (!tokenString) {
        console.error("[live-token] Upstream response missing token name.");
        res
          .status(502)
          .json({ error: "Upstream returned an invalid token payload." });
        return;
      }

      res.status(200).json({
        token: tokenString,
        uses: 1,
        newSessionExpireTime:
          typeof data?.newSessionExpireTime === "string"
            ? data.newSessionExpireTime
            : newSessionExpireTime,
        expireTime:
          typeof data?.expireTime === "string" ? data.expireTime : expireTime,
      });
    } catch (err) {
      const isTimeout = err?.name === "TimeoutError" || err?.name === "AbortError";
      console.error(
        `[live-token] Provisioning error: ${isTimeout ? "timeout" : "network"}`
      );
      res.status(isTimeout ? 504 : 502).json({
        error: isTimeout
          ? "Token provisioning timed out."
          : "Unable to reach token provisioning service.",
      });
    }
  }
);

app.use((_req, res) => {
  res.status(404).json({ error: "Not found" });
});

app.use((err, _req, res, _next) => {
  if (err?.message === "Origin not allowed") {
    res.status(403).json({ error: "Origin not allowed" });
    return;
  }
  if (err?.type === "entity.parse.failed") {
    res.status(400).json({ error: "Invalid JSON body" });
    return;
  }
  res.status(500).json({ error: "Internal server error" });
});

app.listen(PORT, () => {
  console.log(`Live token server listening on port ${PORT}`);
});

function requireBearerAuth(req, res, next) {
  const expectedSecret = (process.env.TOKEN_SERVER_BEARER_SECRET || "").trim();
  if (!expectedSecret) {
    res.status(503).json({ error: "Authentication secret is not configured." });
    return;
  }

  const header = req.get("authorization") || "";
  if (!header.startsWith("Bearer ")) {
    res.status(401).json({ error: "Missing Bearer authorization token." });
    return;
  }

  const presented = header.slice("Bearer ".length).trim();
  if (!presented || !timingSafeEqualString(presented, expectedSecret)) {
    res.status(401).json({ error: "Invalid authorization token." });
    return;
  }

  next();
}

function timingSafeEqualString(a, b) {
  const digestA = crypto.createHash("sha256").update(a, "utf8").digest();
  const digestB = crypto.createHash("sha256").update(b, "utf8").digest();
  return crypto.timingSafeEqual(digestA, digestB);
}

function parseBoundedInt(raw, fallback, min, max) {
  const parsed = Number.parseInt(String(raw ?? ""), 10);
  if (!Number.isFinite(parsed)) return fallback;
  return Math.min(max, Math.max(min, parsed));
}
