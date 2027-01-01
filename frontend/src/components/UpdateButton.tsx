import { useEffect, useRef, useState } from "react";
import type { AppUpdate } from "../types";
import * as api from "../api/client";
import { useEscape } from "../utils/useEscape";
import { CloseIcon } from "./Icons";

const IDLE_POLL_MS = 60_000;
const BUSY_POLL_MS = 2_000;
/** The switch is given five minutes before the old version is put back, so wait a little longer than that. */
const GIVE_UP_MS = 8 * 60_000;

const STEPS = [
  ["downloading", "Downloading"],
  ["installing", "Installing, which can take a few minutes"],
  ["restarting", "Restarting OmniLabel"],
] as const;

const PRIMARY = "px-3.5 py-1.5 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded";
const SECONDARY = "px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded";

/** Shown only when there is a newer version. Opens a window that installs it. */
export function UpdateButton() {
  const [update, setUpdate] = useState<AppUpdate | null>(null);
  const [isOpen, setIsOpen] = useState(false);
  const [error, setError] = useState("");
  const [isLost, setIsLost] = useState(false);
  const loadedVersion = useRef<string | null>(null);
  const lastAnswer = useRef(Date.now());

  const isBusy = STEPS.some(([state]) => state === update?.state);
  // The backend is a different version than the one this page came from
  const isDone = !!update && !isBusy && update.current !== loadedVersion.current;

  const apply = (next: AppUpdate) => {
    loadedVersion.current ??= next.current;
    lastAnswer.current = Date.now();
    setIsLost(false);
    setUpdate(next);
  };

  useEffect(() => {
    // The page often stays open for days, and the backend may not have its answer yet when it opens
    const check = () =>
      api.fetchUpdate().then(apply).catch(() => {
        if (!isBusy) return;
        // Not answering is normal while it restarts
        setUpdate((u) => u && { ...u, state: "restarting", message: "" });
        setIsLost(Date.now() - lastAnswer.current > GIVE_UP_MS);
      });
    check();
    const timer = setInterval(check, isBusy ? BUSY_POLL_MS : IDLE_POLL_MS);
    return () => clearInterval(timer);
  }, [isBusy]);

  useEscape(isOpen, () => setIsOpen(false));

  const install = async () => {
    setError("");
    try {
      apply(await api.installUpdate());
    } catch {
      setError("The update could not be started. Try again in a minute.");
    }
  };

  if (!update || (!update.version && !isBusy && !isDone)) return null;
  const failure = error || (update.state === "failed" ? update.message : "");
  const step = STEPS.findIndex(([state]) => state === update.state);

  return (
    <>
      <button
        type="button"
        onClick={() => setIsOpen(true)}
        className="px-2.5 py-1 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded whitespace-nowrap"
      >
        {isDone ? "Updated" : isBusy ? "Updating…" : (
          <>
            Update<span className="hidden sm:inline"> available: {update.version}</span>
          </>
        )}
      </button>

      {isOpen && (
        <div role="dialog" aria-modal="true" className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
          <div className="w-full max-w-md bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
            <div className="flex items-center justify-between pb-3 border-b border-gray-200">
              <h2 className="text-base font-bold">
                {isDone ? `OmniLabel is now ${update.current}` : isBusy ? "Updating OmniLabel" : `Update to ${update.version}`}
              </h2>
              <button
                type="button"
                aria-label="Close"
                onClick={() => setIsOpen(false)}
                className="p-1 text-gray-500 hover:text-gray-900 rounded"
              >
                <CloseIcon className="w-4 h-4" />
              </button>
            </div>

            <div className="mt-4 space-y-3 text-sm text-gray-700" aria-live="polite">
              {isDone ? (
                <p>The update worked. Your labels and training are still here.</p>
              ) : isLost ? (
                <p>OmniLabel has not come back. Close this page and double-click OmniLabel to open it again.</p>
              ) : isBusy ? (
                <>
                  <ol className="space-y-2">
                    {STEPS.map(([state, text], i) => (
                      <li key={state} className={i === step ? "font-semibold text-gray-900" : i < step ? "" : "text-gray-400"}>
                        {i + 1}. {text}
                        {i < step && " ✓"}
                        {i === step && (update.message ? ` ${update.message}` : "…")}
                      </li>
                    ))}
                  </ol>
                  <p>You can keep using OmniLabel until it restarts.</p>
                </>
              ) : (
                <>
                  {failure && <p className="p-2.5 rounded bg-red-50 border border-red-200 text-red-800">{failure}</p>}
                  {update.canInstall ? (
                    <p>
                      OmniLabel installs it and restarts, which takes a few minutes. Your labels, training and Google
                      sign-in are kept. If the new version does not start, this one is put back.
                    </p>
                  ) : (
                    <p>Download it from GitHub and open it the same way as the first time. Your labels are kept.</p>
                  )}
                  {update.url && (
                    <a href={update.url} target="_blank" rel="noreferrer" className="inline-block underline hover:text-gray-900">
                      {update.canInstall ? "See what is new, or download it yourself" : "Open the download page"}
                    </a>
                  )}
                </>
              )}
            </div>

            <div className="mt-5 pt-4 border-t border-gray-200 flex items-center justify-end gap-2">
              {isDone ? (
                <button type="button" onClick={() => location.reload()} className={PRIMARY}>Continue</button>
              ) : (
                <>
                  <button type="button" onClick={() => setIsOpen(false)} className={SECONDARY}>
                    {isBusy ? "Hide" : "Not now"}
                  </button>
                  {!isBusy && update.canInstall && (
                    <button type="button" onClick={install} className={PRIMARY}>
                      {failure ? "Try again" : "Update now"}
                    </button>
                  )}
                </>
              )}
            </div>
          </div>
        </div>
      )}
    </>
  );
}
