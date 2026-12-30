import { useEffect, useRef, useState } from "react";
import type { AutoSync } from "../types";
import * as api from "../api/client";

const POLL_MS = 15_000;

function ago(iso: string): string {
  const minutes = Math.floor((Date.now() - new Date(iso).getTime()) / 60_000);
  if (minutes < 1) return "just now";
  if (minutes < 60) return `${minutes} min ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} hr ago`;
  return new Date(iso).toLocaleString();
}

function nextCheck(iso: string): string {
  const at = new Date(iso);
  if (at.getTime() - Date.now() < 60_000) return "Next check in under a minute";
  const time = at.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  const tomorrow = new Date();
  tomorrow.setDate(tomorrow.getDate() + 1);
  if (at.toDateString() === new Date().toDateString()) return `Next check today at ${time}`;
  if (at.toDateString() === tomorrow.toDateString()) return `Next check tomorrow at ${time}`;
  return `Next check ${at.toLocaleDateString()} at ${time}`;
}

const INTERVALS = [
  [10, "10 minutes"],
  [30, "30 minutes"],
  [60, "hour"],
  [120, "2 hours"],
  [240, "4 hours"],
  [480, "8 hours"],
  [720, "12 hours"],
] as const;

type Mode = "off" | "interval" | "daily";
type Schedule = { mode: Mode; minutes: number; time: string };

const scheduleOf = (s: AutoSync): Schedule => ({
  mode: !s.enabled ? "off" : s.dailyAt ? "daily" : "interval",
  minutes: s.intervalMinutes,
  time: s.dailyAt ?? "08:50",
});

const FIELD = "bg-white border border-gray-300 rounded px-2 py-1 text-sm text-gray-900";

const DOT: Record<AutoSync["status"], string> = {
  off: "bg-gray-300",
  waiting: "bg-gray-400",
  ok: "bg-green-600",
  retrying: "bg-amber-500",
  "sign-in-needed": "bg-red-600",
};

/** Header button that shows whether new mail is labeled automatically, and sets how often. */
export function AutoSyncMenu({ onNewLabels }: { onNewLabels: () => void }) {
  const [state, setState] = useState<AutoSync | null>(null);
  const [isOpen, setIsOpen] = useState(false);
  const [draft, setDraft] = useState<Schedule | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState("");
  const seenChanges = useRef<number | null>(null);
  const onNewLabelsRef = useRef(onNewLabels);
  onNewLabelsRef.current = onNewLabels;

  const apply = (next: AutoSync) => {
    if (seenChanges.current !== null && next.changes !== seenChanges.current) onNewLabelsRef.current();
    seenChanges.current = next.changes;
    setState(next);
  };

  useEffect(() => {
    const load = () => api.fetchAutoSync().then(apply).catch(() => {});
    load();
    const timer = setInterval(load, POLL_MS);
    return () => clearInterval(timer);
  }, []);

  if (!state) return null;

  const saved = scheduleOf(state);
  const chosen = draft ?? saved;
  const isChanged =
    chosen.mode !== saved.mode ||
    (chosen.mode === "interval" && chosen.minutes !== saved.minutes) ||
    (chosen.mode === "daily" && chosen.time !== saved.time);
  const change = (part: Partial<Schedule>) => setDraft({ ...chosen, ...part });

  const close = () => {
    setIsOpen(false);
    setDraft(null);
    setError("");
  };

  const save = async () => {
    setIsSaving(true);
    setError("");
    try {
      apply(
        await api.setAutoSync({
          enabled: chosen.mode !== "off",
          ...(chosen.mode === "interval" && { intervalMinutes: chosen.minutes }),
          ...(chosen.mode === "daily" && { dailyAt: chosen.time }),
        })
      );
      setDraft(null);
    } catch {
      setError("Could not save. Check that the backend is running.");
    } finally {
      setIsSaving(false);
    }
  };

  const option = (mode: Mode, text: string) => (
    <label className="flex items-center gap-2 cursor-pointer">
      <input
        type="radio"
        name="auto-sync"
        checked={chosen.mode === mode}
        onChange={() => change({ mode })}
        className="accent-[#1b2a4a]"
      />
      <span>{text}</span>
    </label>
  );

  return (
    <div className="relative shrink-0">
      <button
        onClick={() => (isOpen ? close() : setIsOpen(true))}
        aria-expanded={isOpen}
        className="flex items-center gap-1.5 px-2.5 py-1.5 text-sm font-medium text-gray-700 hover:bg-gray-100 border border-gray-300 rounded whitespace-nowrap"
      >
        <span className={`w-2 h-2 rounded-full ${DOT[state.status]}`} />
        <span>Auto-sync {state.enabled ? "on" : "off"}</span>
      </button>

      {isOpen && (
        <>
          <div className="fixed inset-0 z-40" onClick={close} />
          <div className="absolute right-0 top-full mt-1 w-80 max-w-[calc(100vw-2rem)] bg-white border border-gray-300 rounded shadow-md p-3 z-50 text-sm text-gray-700 space-y-2">
            <fieldset disabled={isSaving} className="space-y-2">
              <legend className="font-semibold text-gray-900 mb-2">Label new emails automatically</legend>
              <div className="flex items-center min-h-8">{option("off", "Off")}</div>
              <div className="flex items-center gap-2 min-h-8">
                {option("interval", "Every")}
                <select
                  aria-label="How often to check"
                  value={chosen.minutes}
                  onChange={(e) => change({ mode: "interval", minutes: Number(e.target.value) })}
                  className={FIELD}
                >
                  {INTERVALS.map(([minutes, text]) => (
                    <option key={minutes} value={minutes}>
                      {text}
                    </option>
                  ))}
                  {!INTERVALS.some(([m]) => m === chosen.minutes) && (
                    <option value={chosen.minutes}>{chosen.minutes} minutes</option>
                  )}
                </select>
              </div>
              <div className="flex items-center gap-2 min-h-8">
                {option("daily", "Every day at")}
                <input
                  type="time"
                  aria-label="Time of day to check"
                  value={chosen.time}
                  onChange={(e) => change({ mode: "daily", time: e.target.value })}
                  className={FIELD}
                />
              </div>
            </fieldset>

            {isChanged ? (
              <>
                {chosen.mode !== "off" && (
                  <p className="text-gray-500">
                    Starts when you log in to Windows. If your computer is off or asleep at check time, it catches up when
                    you&rsquo;re back.
                  </p>
                )}
                <div className="flex justify-end gap-2">
                  <button onClick={() => setDraft(null)} className="px-3 py-1.5 text-gray-600 hover:text-gray-900">
                    Cancel
                  </button>
                  <button
                    onClick={save}
                    disabled={isSaving || (chosen.mode === "daily" && !chosen.time)}
                    className="px-3 py-1.5 font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                  >
                    {isSaving ? "Saving..." : "Save"}
                  </button>
                </div>
              </>
            ) : (
              state.enabled && (
                <div className="border-t border-gray-200 pt-2 space-y-1">
                  {state.running ? <p>Checking for new emails...</p> : state.message && <p>{state.message}</p>}
                  {state.lastSuccessAt && <p className="text-gray-500">Last checked {ago(state.lastSuccessAt)}</p>}
                  {!state.running && state.nextCheckAt && (state.status === "ok" || (state.status === "waiting" && !state.message)) && (
                    <p className="text-gray-500">{nextCheck(state.nextCheckAt)}</p>
                  )}
                  {!state.startsWithWindows && (
                    <p className="text-gray-500">Runs while OmniLabel is open. It could not be set to start with Windows.</p>
                  )}
                </div>
              )
            )}
            {error && <p className="text-red-700">{error}</p>}
          </div>
        </>
      )}
    </div>
  );
}
