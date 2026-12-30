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

const DOT: Record<AutoSync["status"], string> = {
  off: "bg-gray-300",
  waiting: "bg-gray-400",
  ok: "bg-green-600",
  retrying: "bg-amber-500",
  "sign-in-needed": "bg-red-600",
};

/** Header button that shows whether new mail is labeled automatically, and turns it on or off. */
export function AutoSyncMenu({ onNewLabels }: { onNewLabels: () => void }) {
  const [state, setState] = useState<AutoSync | null>(null);
  const [isOpen, setIsOpen] = useState(false);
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

  const toggle = async () => {
    setIsSaving(true);
    setError("");
    try {
      apply(await api.setAutoSync(!state.enabled));
    } catch {
      setError("Could not save. Check that the backend is running.");
    } finally {
      setIsSaving(false);
    }
  };

  return (
    <div className="relative shrink-0">
      <button
        onClick={() => setIsOpen(!isOpen)}
        aria-expanded={isOpen}
        className="flex items-center gap-1.5 px-2.5 py-1.5 text-sm font-medium text-gray-700 hover:bg-gray-100 border border-gray-300 rounded whitespace-nowrap"
      >
        <span className={`w-2 h-2 rounded-full ${DOT[state.status]}`} />
        <span>Auto-sync {state.enabled ? "on" : "off"}</span>
      </button>

      {isOpen && (
        <>
          <div className="fixed inset-0 z-40" onClick={() => setIsOpen(false)} />
          <div className="absolute right-0 top-full mt-1 w-80 max-w-[calc(100vw-2rem)] bg-white border border-gray-300 rounded shadow-md p-3 z-50 text-sm text-gray-700 space-y-2">
            <div className="flex items-center justify-between">
              <span id="auto-sync-label" className="font-semibold text-gray-900">
                Label new emails automatically
              </span>
              <button
                role="switch"
                aria-checked={state.enabled}
                aria-labelledby="auto-sync-label"
                onClick={toggle}
                disabled={isSaving}
                className={`w-9 h-5 rounded-full p-0.5 shrink-0 disabled:opacity-50 ${state.enabled ? "bg-[#1b2a4a]" : "bg-gray-300"}`}
              >
                <span className={`block w-4 h-4 rounded-full bg-white transition-transform ${state.enabled ? "translate-x-4" : ""}`} />
              </button>
            </div>

            {state.enabled ? (
              <>
                <p>{state.running ? "Checking for new emails..." : state.message}</p>
                {state.lastSuccessAt && <p className="text-gray-500">Last checked {ago(state.lastSuccessAt)}</p>}
                <p className="text-gray-500">
                  {state.startsWithWindows
                    ? "Starts when you log in to Windows."
                    : "Runs while OmniLabel is open. It could not be set to start with Windows."}
                </p>
              </>
            ) : (
              <p>
                Checks Gmail every {state.intervalMinutes} minutes, starts when you log in to Windows, and catches up on
                emails that arrived while your computer was off.
              </p>
            )}
            {error && <p className="text-red-700">{error}</p>}
          </div>
        </>
      )}
    </div>
  );
}
