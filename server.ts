import express from "express";
import type { Request, Response, NextFunction } from "express";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { GoogleGenAI } from "@google/genai";

const MODEL = "gemini-4-hydrogen";
const PORT = Number(process.env.PORT || 3000);
const AUTH_FILE = path.resolve(process.cwd(), ".joyride-auth.json");
const SESSION_SECRET = process.env.SESSION_SECRET?.trim() || crypto.randomBytes(32).toString("hex");
const TOKEN_TTL_MS = 30 * 24 * 60 * 60 * 1000;

interface StoredAuth {
  salt: string;
  hash: string;
  createdAt: string;
}

interface SessionStepLog {
  id: string;
  timestamp: string;
  goal: string;
  action: string;
  speech: string;
  foregroundApp: string;
}

interface AuthenticatedRequest extends Request {
  pairedAt?: number;
}

const recentSteps: SessionStepLog[] = [];

function recordStep(entry: SessionStepLog) {
  recentSteps.unshift(entry);
  if (recentSteps.length > 20) recentSteps.length = 20;
}

function getEnvPasscode(): string {
  return process.env.JOYRIDE_PASSCODE?.trim() || "";
}

function readStoredAuth(): StoredAuth | null {
  try {
    if (!fs.existsSync(AUTH_FILE)) return null;
    const raw = fs.readFileSync(AUTH_FILE, "utf8");
    const parsed = JSON.parse(raw) as Partial<StoredAuth>;
    if (typeof parsed.salt === "string" && typeof parsed.hash === "string") {
      return {
        salt: parsed.salt,
        hash: parsed.hash,
        createdAt: typeof parsed.createdAt === "string" ? parsed.createdAt : new Date().toISOString(),
      };
    }
    return null;
  } catch {
    return null;
  }
}

function writeStoredAuth(passcode: string): StoredAuth {
  const salt = crypto.randomBytes(16).toString("hex");
  const hash = crypto.scryptSync(passcode, salt, 64).toString("hex");
  const record: StoredAuth = { salt, hash, createdAt: new Date().toISOString() };
  fs.writeFileSync(AUTH_FILE, JSON.stringify(record, null, 2), { mode: 0o600 });
  return record;
}

function verifyPasscode(candidate: string): boolean {
  const envCode = getEnvPasscode();
  if (envCode) {
    const a = crypto.createHmac("sha256", SESSION_SECRET).update(candidate).digest();
    const b = crypto.createHmac("sha256", SESSION_SECRET).update(envCode).digest();
    return crypto.timingSafeEqual(a, b);
  }
  const stored = readStoredAuth();
  if (!stored) return false;
  const derived = crypto.scryptSync(candidate, stored.salt, 64);
  const expected = Buffer.from(stored.hash, "hex");
  if (derived.length !== expected.length) return false;
  return crypto.timingSafeEqual(derived, expected);
}

function issueToken(): { token: string; expiresAt: number } {
  const expiresAt = Date.now() + TOKEN_TTL_MS;
  const payloadObj = { exp: expiresAt, iat: Date.now(), jti: crypto.randomBytes(12).toString("hex") };
  const payload = Buffer.from(JSON.stringify(payloadObj)).toString("base64url");
  const sig = crypto.createHmac("sha256", SESSION_SECRET).update(payload).digest("base64url");
  return { token: `${payload}.${sig}`, expiresAt };
}

function verifyToken(token: string): { iat: number; exp: number } | null {
  const parts = token.split(".");
  if (parts.length !== 2) return null;
  const [payload, sig] = parts;
  if (!payload || !sig) return null;
  const expectedSig = crypto.createHmac("sha256", SESSION_SECRET).update(payload).digest();
  let suppliedSig: Buffer;
  try {
    suppliedSig = Buffer.from(sig, "base64url");
  } catch {
    return null;
  }
  if (suppliedSig.length !== expectedSig.length || !crypto.timingSafeEqual(suppliedSig, expectedSig)) {
    return null;
  }
  try {
    const parsed = JSON.parse(Buffer.from(payload, "base64url").toString("utf8")) as {
      exp?: number;
      iat?: number;
    };
    if (typeof parsed.exp !== "number" || typeof parsed.iat !== "number") return null;
    if (Date.now() > parsed.exp) return null;
    return { iat: parsed.iat, exp: parsed.exp };
  } catch {
    return null;
  }
}

function requireAuth(req: AuthenticatedRequest, res: Response, next: NextFunction) {
  const header = req.headers.authorization || "";
  const token = header.startsWith("Bearer ") ? header.slice(7).trim() : "";
  const claims = token ? verifyToken(token) : null;
  if (!claims) {
    res.status(401).json({ error: "Device pairing authentication required." });
    return;
  }
  req.pairedAt = claims.iat;
  next();
}

function getAi(): GoogleGenAI | null {
  const apiKey = process.env.GEMINI_API_KEY?.trim();
  if (!apiKey) return null;
  return new GoogleGenAI({
    apiKey,
    httpOptions: { headers: { "User-Agent": "aistudio-build" } },
  });
}

function classifyGeminiError(err: unknown): { status: number; message: string } {
  const raw = err instanceof Error ? err.message : String(err);
  const lower = raw.toLowerCase();
  if (lower.includes("api_key_invalid") || lower.includes("permission_denied") || lower.includes("api key")) {
    return { status: 403, message: "Gemini API key on the server was rejected. Check Settings > Secrets." };
  }
  if (lower.includes("resource_exhausted") || lower.includes("429") || lower.includes("quota") || lower.includes("rate limit")) {
    return { status: 429, message: "Gemini quota or rate limit reached. Wait a moment and try again." };
  }
  return { status: 502, message: "Gemini request failed. Please try again." };
}

const STEP_SCHEMA = {
  type: "object",
  properties: {
    action: {
      type: "string",
      enum: ["tap", "long_press", "swipe", "type_text", "press_key", "wait", "done", "ask_user"],
      description: "The next UI control action to run on the Android device.",
    },
    x: {
      type: "integer",
      description: "Target X coordinate in screenshot pixels for tap, long_press, or swipe start.",
    },
    y: {
      type: "integer",
      description: "Target Y coordinate in screenshot pixels for tap, long_press, or swipe start.",
    },
    to_x: {
      type: "integer",
      description: "End X coordinate in screenshot pixels for swipe.",
    },
    to_y: {
      type: "integer",
      description: "End Y coordinate in screenshot pixels for swipe.",
    },
    text: {
      type: "string",
      description: "Text to type when action is type_text.",
    },
    key: {
      type: "string",
      enum: ["back", "home", "enter", "tab", "backspace", "spotlight", "recents"],
      description: "System or editor key when action is press_key.",
    },
    speech: {
      type: "string",
      description: "Short spoken phrase or bubble status for the user (under 120 characters).",
    },
    reason: {
      type: "string",
      description: "Brief 1-line summary of why this step is being taken.",
    },
  },
  required: ["action", "speech", "reason"],
};

const SYSTEM_PROMPT = [
  "You are Joy, an Android phone automation assistant looking at a live screenshot of the user's Android screen.",
  "Your job is to pick the single best next action to accomplish the user's goal safely and accurately.",
  "Coordinate system: (0, 0) is the top-left corner of the provided screenshot; (screenWidth, screenHeight) is bottom-right.",
  "Guidelines:",
  "- Return tap(x, y) on the visual center of buttons, icons, links, or text fields.",
  "- Use swipe(x, y, to_x, to_y) to scroll lists or pages (e.g. swipe from bottom-center up to scroll down).",
  "- Only use type_text when an input field is already focused; otherwise tap the input field first.",
  "- Use press_key with key='spotlight' to open the launcher's all-apps drawer if you need to find an app not on the home screen, or key='home' / key='back' / key='enter'.",
  "- Never enter passwords, delete personal data, or confirm financial purchases without stopping with action='ask_user'.",
  "- When the goal is complete, return action='done' with a helpful spoken summary in speech.",
  "- Keep speech short, natural, and conversational.",
].join("\n");

async function createApp() {
  const app = express();
  app.set("trust proxy", true);
  app.use(express.json({ limit: "6mb" }));

  app.get("/api/health", (_req, res) => {
    res.json({
      ok: true,
      model: MODEL,
      geminiConfigured: Boolean(process.env.GEMINI_API_KEY?.trim()),
    });
  });

  app.get("/api/auth/status", (_req, res) => {
    const envManaged = Boolean(getEnvPasscode());
    const stored = readStoredAuth();
    res.json({
      configured: envManaged || Boolean(stored),
      envManaged,
      geminiConfigured: Boolean(process.env.GEMINI_API_KEY?.trim()),
      model: MODEL,
    });
  });

  app.post("/api/auth/setup", (req, res) => {
    if (getEnvPasscode() || readStoredAuth()) {
      res.status(409).json({ error: "Pairing passcode is already configured." });
      return;
    }
    const passcode = typeof req.body?.passcode === "string" ? req.body.passcode.trim() : "";
    if (passcode.length < 4 || passcode.length > 64) {
      res.status(400).json({ error: "Choose a pairing passcode between 4 and 64 characters." });
      return;
    }
    writeStoredAuth(passcode);
    const issued = issueToken();
    res.json(issued);
  });

  app.post("/api/pair", (req, res) => {
    const envManaged = Boolean(getEnvPasscode());
    if (!envManaged && !readStoredAuth()) {
      res.status(409).json({ error: "Set up a pairing passcode on the Joyride Bridge page first." });
      return;
    }
    const passcode = typeof req.body?.passcode === "string" ? req.body.passcode.trim() : "";
    if (!passcode || !verifyPasscode(passcode)) {
      res.status(401).json({ error: "Incorrect pairing passcode." });
      return;
    }
    const issued = issueToken();
    res.json({
      token: issued.token,
      expiresAt: issued.expiresAt,
      model: MODEL,
      geminiConfigured: Boolean(process.env.GEMINI_API_KEY?.trim()),
    });
  });

  app.post("/api/auth/update-passcode", requireAuth, (req, res) => {
    if (getEnvPasscode()) {
      res.status(400).json({ error: "Passcode is managed via JOYRIDE_PASSCODE environment variable." });
      return;
    }
    const passcode = typeof req.body?.passcode === "string" ? req.body.passcode.trim() : "";
    if (passcode.length < 4 || passcode.length > 64) {
      res.status(400).json({ error: "Passcode must be between 4 and 64 characters." });
      return;
    }
    writeStoredAuth(passcode);
    const issued = issueToken();
    res.json(issued);
  });

  app.get("/api/sessions/recent", requireAuth, (_req, res) => {
    res.json({ steps: recentSteps });
  });

  app.post("/api/gemini/test", requireAuth, async (_req, res) => {
    const ai = getAi();
    if (!ai) {
      res.status(503).json({ error: "GEMINI_API_KEY is not configured on the server yet." });
      return;
    }
    try {
      const interaction = await ai.interactions.create({
        model: MODEL,
        input: "Reply with exactly: Joyride Gemini bridge is ready.",
        generation_config: { thinking_level: "low" },
        store: false,
      });
      res.json({
        ok: true,
        model: MODEL,
        reply: interaction.output_text?.trim() || "Joyride Gemini bridge is ready.",
      });
    } catch (err) {
      const mapped = classifyGeminiError(err);
      res.status(mapped.status).json({ error: mapped.message });
    }
  });

  app.post("/api/gemini/transcribe", requireAuth, async (req, res) => {
    const ai = getAi();
    if (!ai) {
      res.status(503).json({ error: "GEMINI_API_KEY is not configured on the server." });
      return;
    }
    const audioBase64 = typeof req.body?.audioBase64 === "string" ? req.body.audioBase64.trim() : "";
    const mimeType = typeof req.body?.mimeType === "string" ? req.body.mimeType.trim() : "audio/wav";
    if (!audioBase64 || audioBase64.length > 5_000_000) {
      res.status(400).json({ error: "Invalid audio clip." });
      return;
    }
    if (!["audio/wav", "audio/mpeg", "audio/mp4", "audio/aac", "audio/webm", "audio/ogg"].includes(mimeType)) {
      res.status(400).json({ error: "Unsupported audio MIME type." });
      return;
    }
    try {
      const interaction = await ai.interactions.create({
        model: MODEL,
        input: [
          { type: "audio", mime_type: mimeType, data: audioBase64 },
          {
            type: "text",
            text: "Transcribe the spoken phone command cleanly into plain text. Return only the words spoken, or EMPTY if silent.",
          },
        ],
        generation_config: { thinking_level: "low" },
        store: false,
      });
      const text = (interaction.output_text || "").trim();
      res.json({ text: text === "EMPTY" ? "" : text });
    } catch (err) {
      const mapped = classifyGeminiError(err);
      res.status(mapped.status).json({ error: mapped.message });
    }
  });

  app.post("/api/gemini/step", requireAuth, async (req, res) => {
    const ai = getAi();
    if (!ai) {
      res.status(503).json({ error: "GEMINI_API_KEY is not configured on the server." });
      return;
    }
    const goal = typeof req.body?.goal === "string" ? req.body.goal.trim().slice(0, 2000) : "";
    const screenshotBase64 = typeof req.body?.screenshotBase64 === "string" ? req.body.screenshotBase64.trim() : "";
    const screenWidth = Number(req.body?.screenWidth);
    const screenHeight = Number(req.body?.screenHeight);
    const foregroundApp = typeof req.body?.foregroundApp === "string" ? req.body.foregroundApp.slice(0, 120) : "unknown";
    const stepIndex = Number(req.body?.stepIndex || 0);
    const lastActionOk = req.body?.lastActionOk !== false;
    const rawHistory = Array.isArray(req.body?.history) ? req.body.history.slice(-10) : [];
    const historyLines = rawHistory
      .filter((item: unknown): item is string => typeof item === "string")
      .map((line: string) => line.slice(0, 220));

    if (!goal) {
      res.status(400).json({ error: "Goal is required." });
      return;
    }
    if (!screenshotBase64 || screenshotBase64.length > 4_000_000) {
      res.status(400).json({ error: "Valid screenshot is required." });
      return;
    }
    if (!Number.isFinite(screenWidth) || !Number.isFinite(screenHeight) || screenWidth < 100 || screenHeight < 100) {
      res.status(400).json({ error: "Invalid screen dimensions." });
      return;
    }

    const contextPrompt = [
      `User goal: ${goal}`,
      `Step: ${stepIndex + 1}`,
      `Screenshot dimensions: ${Math.round(screenWidth)}x${Math.round(screenHeight)} pixels`,
      `Foreground app package: ${foregroundApp || "unknown"}`,
      `Previous action succeeded: ${lastActionOk ? "yes" : "no (adjust or recover)"}`,
      historyLines.length > 0 ? `Recent steps:\n${historyLines.map((l: string, i: number) => `${i + 1}. ${l}`).join("\n")}` : "No prior steps yet.",
      "Inspect the screenshot carefully and return the next JSON action.",
    ].join("\n\n");

    try {
      const interaction = await ai.interactions.create({
        model: MODEL,
        system_instruction: SYSTEM_PROMPT,
        input: [
          { type: "image", mime_type: "image/jpeg", data: screenshotBase64 },
          { type: "text", text: contextPrompt },
        ],
        response_format: {
          type: "text",
          mime_type: "application/json",
          schema: STEP_SCHEMA,
        },
        generation_config: { thinking_level: "low" },
        store: false,
      });

      const rawText = interaction.output_text?.trim() || "{}";
      const parsed = JSON.parse(rawText) as {
        action?: string;
        x?: number;
        y?: number;
        to_x?: number;
        to_y?: number;
        text?: string;
        key?: string;
        speech?: string;
        reason?: string;
      };

      const clampX = (n: unknown) => Math.max(0, Math.min(Math.round(screenWidth) - 1, Math.round(Number(n) || 0)));
      const clampY = (n: unknown) => Math.max(0, Math.min(Math.round(screenHeight) - 1, Math.round(Number(n) || 0)));
      const action = parsed.action || "wait";
      const result = {
        action,
        x: clampX(parsed.x),
        y: clampY(parsed.y),
        to_x: clampX(parsed.to_x),
        to_y: clampY(parsed.to_y),
        text: typeof parsed.text === "string" ? parsed.text.slice(0, 2000) : "",
        key: typeof parsed.key === "string" ? parsed.key : "",
        speech: (typeof parsed.speech === "string" ? parsed.speech : "").slice(0, 140),
        reason: (typeof parsed.reason === "string" ? parsed.reason : "").slice(0, 180),
      };

      recordStep({
        id: crypto.randomUUID(),
        timestamp: new Date().toISOString(),
        goal: goal.slice(0, 80),
        action: result.action,
        speech: result.speech || result.reason,
        foregroundApp,
      });

      res.json(result);
    } catch (err) {
      const mapped = classifyGeminiError(err);
      res.status(mapped.status).json({ error: mapped.message });
    }
  });

  if (process.env.NODE_ENV === "production") {
    const distDir = path.resolve(process.cwd(), "dist");
    app.use(express.static(distDir));
    app.get("*path", (_req, res) => {
      res.sendFile(path.join(distDir, "index.html"));
    });
  } else {
    const { createServer: createViteServer } = await import("vite");
    const vite = await createViteServer({
      server: { middlewareMode: true },
      appType: "spa",
    });
    app.use(vite.middlewares);
  }

  app.listen(PORT, "0.0.0.0", () => {
    console.log(`Joyride Gemini Bridge listening on http://0.0.0.0:${PORT}`);
  });
}

createApp();
