import { useCallback, useEffect, useState } from "react";
import { Check, Copy, KeyRound, Lock, RefreshCw, Smartphone, Sparkles } from "lucide-react";

interface AuthStatus {
  configured: boolean;
  envManaged: boolean;
  geminiConfigured: boolean;
  model: string;
}

interface StepLog {
  id: string;
  timestamp: string;
  goal: string;
  action: string;
  speech: string;
  foregroundApp: string;
}

export default function App() {
  const [status, setStatus] = useState<AuthStatus | null>(null);
  const [token, setToken] = useState<string>("");
  const [passcode, setPasscode] = useState("");
  const [newPasscode, setNewPasscode] = useState("");
  const [authError, setAuthError] = useState("");
  const [authBusy, setAuthBusy] = useState(false);

  const [testResult, setTestResult] = useState<string>("");
  const [testError, setTestError] = useState<string>("");
  const [testBusy, setTestBusy] = useState(false);

  const [steps, setSteps] = useState<StepLog[]>([]);
  const [stepsLoading, setStepsLoading] = useState(false);
  const [copiedUrl, setCopiedUrl] = useState(false);
  const [passcodeSavedMsg, setPasscodeSavedMsg] = useState("");

  const serverUrl = typeof window !== "undefined" ? window.location.origin : "";

  const loadStatus = useCallback(async () => {
    try {
      const res = await fetch("/api/auth/status");
      if (!res.ok) return;
      const data = (await res.json()) as AuthStatus;
      setStatus(data);
    } catch {
      // Ignore transient network errors
    }
  }, []);

  const loadRecentSteps = useCallback(async (activeToken: string) => {
    if (!activeToken) return;
    setStepsLoading(true);
    try {
      const res = await fetch("/api/sessions/recent", {
        headers: { Authorization: `Bearer ${activeToken}` },
      });
      if (res.status === 401) {
        setToken("");
        return;
      }
      if (!res.ok) return;
      const data = (await res.json()) as { steps: StepLog[] };
      setSteps(data.steps || []);
    } finally {
      setStepsLoading(false);
    }
  }, []);

  useEffect(() => {
    loadStatus();
  }, [loadStatus]);

  useEffect(() => {
    if (token) loadRecentSteps(token);
  }, [token, loadRecentSteps]);

  async function handleSetup(e: React.FormEvent) {
    e.preventDefault();
    setAuthError("");
    setAuthBusy(true);
    try {
      const res = await fetch("/api/auth/setup", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ passcode }),
      });
      const data = (await res.json()) as { token?: string; error?: string };
      if (!res.ok || !data.token) {
        setAuthError(data.error || "Could not save pairing passcode.");
        await loadStatus();
        return;
      }
      setToken(data.token);
      setPasscode("");
      await loadStatus();
    } catch {
      setAuthError("Network error while contacting the bridge.");
    } finally {
      setAuthBusy(false);
    }
  }

  async function handleUnlock(e: React.FormEvent) {
    e.preventDefault();
    setAuthError("");
    setAuthBusy(true);
    try {
      const res = await fetch("/api/pair", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ passcode }),
      });
      const data = (await res.json()) as { token?: string; error?: string };
      if (!res.ok || !data.token) {
        setAuthError(data.error || "Incorrect pairing passcode.");
        return;
      }
      setToken(data.token);
      setPasscode("");
    } catch {
      setAuthError("Network error while unlocking.");
    } finally {
      setAuthBusy(false);
    }
  }

  async function handleUpdatePasscode(e: React.FormEvent) {
    e.preventDefault();
    if (!token) return;
    setPasscodeSavedMsg("");
    setAuthError("");
    const res = await fetch("/api/auth/update-passcode", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      body: JSON.stringify({ passcode: newPasscode }),
    });
    const data = (await res.json()) as { token?: string; error?: string };
    if (!res.ok || !data.token) {
      setAuthError(data.error || "Could not update passcode.");
      return;
    }
    setToken(data.token);
    setNewPasscode("");
    setPasscodeSavedMsg("Pairing passcode updated.");
  }

  async function handleRunCheck() {
    if (!token) return;
    setTestBusy(true);
    setTestError("");
    setTestResult("");
    try {
      const res = await fetch("/api/gemini/test", {
        method: "POST",
        headers: { Authorization: `Bearer ${token}` },
      });
      const data = (await res.json()) as { reply?: string; error?: string };
      if (!res.ok) {
        setTestError(data.error || "Gemini check failed.");
      } else {
        setTestResult(data.reply || "Ready.");
      }
    } catch {
      setTestError("Could not reach the server.");
    } finally {
      setTestBusy(false);
    }
  }

  async function copyServerUrl() {
    try {
      await navigator.clipboard.writeText(serverUrl);
      setCopiedUrl(true);
      setTimeout(() => setCopiedUrl(false), 1800);
    } catch {
      // Ignore clipboard permission errors
    }
  }

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-5xl items-center justify-between gap-8 px-6 py-4">
          <span className="text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0">
            Joyride
          </span>
          <nav className="hidden md:flex items-center gap-6 text-sm font-medium text-slate-600">
            <a href="#pairing" className="hover:text-slate-900 transition-colors whitespace-nowrap shrink-0">
              Device Pairing
            </a>
            <a href="#activity" className="hover:text-slate-900 transition-colors whitespace-nowrap shrink-0">
              Recent Actions
            </a>
          </nav>
          <div className="flex items-center gap-3 shrink-0">
            {token ? (
              <button
                type="button"
                onClick={handleRunCheck}
                disabled={testBusy}
                className="inline-flex items-center gap-2 rounded-lg bg-slate-900 px-4 py-2 text-xs font-medium text-white hover:bg-slate-800 disabled:opacity-60 transition-colors whitespace-nowrap shrink-0"
              >
                <Sparkles className="h-3.5 w-3.5" />
                {testBusy ? "Checking..." : "Test Gemini"}
              </button>
            ) : (
              <button
                type="button"
                onClick={copyServerUrl}
                className="inline-flex items-center gap-2 rounded-lg border border-slate-200 bg-white px-4 py-2 text-xs font-medium text-slate-700 hover:bg-slate-50 transition-colors whitespace-nowrap shrink-0"
              >
                {copiedUrl ? <Check className="h-3.5 w-3.5 text-emerald-600" /> : <Copy className="h-3.5 w-3.5" />}
                {copiedUrl ? "Copied URL" : "Copy Server URL"}
              </button>
            )}
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-5xl px-6 py-10 space-y-8">
        <section className="flex flex-col gap-2">
          <h1 className="text-2xl font-bold tracking-tight text-slate-900">
            Gemini Phone Assistant Bridge
          </h1>
          <div className="flex flex-wrap items-center gap-2 text-sm text-slate-600">
            <span>Model: {status?.model || "gemini-4-hydrogen"}</span>
            <span aria-hidden="true">·</span>
            <span>
              Server API Key: {status ? (status.geminiConfigured ? "Configured" : "Waiting for GEMINI_API_KEY") : "Checking..."}
            </span>
          </div>
        </section>

        <section id="pairing" className="grid gap-6 md:grid-cols-2">
          <div className="rounded-xl border border-slate-200 bg-white p-6 space-y-5">
            <div className="flex items-start justify-between gap-4">
              <div>
                <h2 className="text-base font-semibold text-slate-900">1. Bridge URL for Android</h2>
                <p className="mt-1 text-sm text-slate-600">
                  Publish this app so your phone can reach it over HTTPS, then enter this URL inside Joyride on Android.
                </p>
              </div>
              <Smartphone className="h-5 w-5 text-slate-400 shrink-0" />
            </div>

            <div className="flex items-center justify-between gap-3 rounded-lg border border-slate-200 bg-slate-50 px-3.5 py-2.5">
              <code className="truncate text-xs text-slate-800 font-mono">{serverUrl}</code>
              <button
                type="button"
                onClick={copyServerUrl}
                className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-2.5 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-100 whitespace-nowrap shrink-0"
              >
                {copiedUrl ? <Check className="h-3.5 w-3.5 text-emerald-600" /> : <Copy className="h-3.5 w-3.5" />}
                {copiedUrl ? "Copied" : "Copy"}
              </button>
            </div>

            {testResult && (
              <p className="rounded-lg border border-emerald-200 bg-emerald-50 px-3.5 py-2.5 text-sm text-emerald-800">
                {testResult}
              </p>
            )}
            {testError && (
              <p className="rounded-lg border border-red-200 bg-red-50 px-3.5 py-2.5 text-sm text-red-700">
                {testError}
              </p>
            )}
          </div>

          <div className="rounded-xl border border-slate-200 bg-white p-6 space-y-5">
            <div className="flex items-start justify-between gap-4">
              <div>
                <h2 className="text-base font-semibold text-slate-900">
                  {!status?.configured
                    ? "2. Create Device Pairing Passcode"
                    : token
                      ? "2. Bridge Unlocked"
                      : "2. Unlock Bridge Console"}
                </h2>
                <p className="mt-1 text-sm text-slate-600">
                  {!status?.configured
                    ? "Choose a pairing passcode (4+ characters). You will enter this same passcode on your phone so only your device can use this bridge."
                    : token
                      ? "Your bridge is ready. Use your pairing passcode in Joyride on your phone."
                      : "Enter your pairing passcode to test Gemini or review recent phone steps."}
                </p>
              </div>
              {token ? <KeyRound className="h-5 w-5 text-emerald-600 shrink-0" /> : <Lock className="h-5 w-5 text-slate-400 shrink-0" />}
            </div>

            {!token && (
              <form onSubmit={status?.configured ? handleUnlock : handleSetup} className="space-y-3">
                <input
                  type="password"
                  value={passcode}
                  onChange={(e) => setPasscode(e.target.value)}
                  placeholder={status?.configured ? "Enter pairing passcode" : "Choose a pairing passcode (e.g. 482910)"}
                  minLength={4}
                  maxLength={64}
                  required
                  className="w-full rounded-lg border border-slate-300 bg-white px-3.5 py-2.5 text-sm text-slate-900 placeholder:text-slate-400 focus:border-slate-900 focus:outline-none"
                />
                {authError && <p className="text-sm text-red-600">{authError}</p>}
                <button
                  type="submit"
                  disabled={authBusy}
                  className="w-full rounded-lg bg-slate-900 px-4 py-2.5 text-sm font-medium text-white hover:bg-slate-800 disabled:opacity-60 transition-colors"
                >
                  {authBusy ? "Verifying..." : status?.configured ? "Unlock Bridge" : "Save Pairing Passcode"}
                </button>
              </form>
            )}

            {token && !status?.envManaged && (
              <form onSubmit={handleUpdatePasscode} className="space-y-3">
                <div className="flex gap-2">
                  <input
                    type="password"
                    value={newPasscode}
                    onChange={(e) => setNewPasscode(e.target.value)}
                    placeholder="New pairing passcode"
                    minLength={4}
                    maxLength={64}
                    required
                    className="flex-1 rounded-lg border border-slate-300 bg-white px-3.5 py-2 text-sm text-slate-900 placeholder:text-slate-400 focus:border-slate-900 focus:outline-none"
                  />
                  <button
                    type="submit"
                    className="rounded-lg border border-slate-300 bg-white px-4 py-2 text-sm font-medium text-slate-800 hover:bg-slate-50 whitespace-nowrap shrink-0"
                  >
                    Rotate Passcode
                  </button>
                </div>
                {passcodeSavedMsg && <p className="text-sm text-emerald-700">{passcodeSavedMsg}</p>}
                {authError && <p className="text-sm text-red-600">{authError}</p>}
              </form>
            )}
          </div>
        </section>

        <section id="activity" className="rounded-xl border border-slate-200 bg-white">
          <div className="flex items-center justify-between border-b border-slate-200 px-6 py-4">
            <h2 className="text-base font-semibold text-slate-900">Recent Phone Actions</h2>
            {token && (
              <button
                type="button"
                onClick={() => loadRecentSteps(token)}
                disabled={stepsLoading}
                className="inline-flex items-center gap-1.5 rounded-lg border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 whitespace-nowrap shrink-0"
              >
                <RefreshCw className={`h-3.5 w-3.5 ${stepsLoading ? "animate-spin" : ""}`} />
                Refresh
              </button>
            )}
          </div>

          {!token ? (
            <div className="px-6 py-10 text-center text-sm text-slate-500">
              Unlock the bridge above to view recent Gemini actions sent to your device.
            </div>
          ) : steps.length === 0 ? (
            <div className="px-6 py-10 text-center text-sm text-slate-500">
              No device actions recorded yet. Start a task from Joyride on your phone to see step history here.
            </div>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left text-sm">
                <thead className="border-b border-slate-200 bg-slate-50 text-xs font-medium text-slate-500">
                  <tr>
                    <th className="px-6 py-3">Time</th>
                    <th className="px-6 py-3">Action</th>
                    <th className="px-6 py-3">App</th>
                    <th className="px-6 py-3">Goal &amp; Spoken Reply</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-200">
                  {steps.map((step) => (
                    <tr key={step.id} className="hover:bg-slate-50">
                      <td className="px-6 py-3 font-mono text-xs text-slate-500 tabular-nums whitespace-nowrap">
                        {new Date(step.timestamp).toLocaleTimeString()}
                      </td>
                      <td className="px-6 py-3 font-mono text-xs font-medium text-slate-800 whitespace-nowrap">
                        {step.action}
                      </td>
                      <td className="px-6 py-3 font-mono text-xs text-slate-600 whitespace-nowrap">
                        {step.foregroundApp || "unknown"}
                      </td>
                      <td className="px-6 py-3 text-slate-700">
                        <div className="font-medium text-slate-900">{step.goal}</div>
                        {step.speech && <div className="text-xs text-slate-500 mt-0.5">{step.speech}</div>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      </main>
    </div>
  );
}
