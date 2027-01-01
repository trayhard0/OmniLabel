import { useEffect, useState } from "react";
import type { AppUpdate } from "../types";
import * as api from "../api/client";

const POLL_MS = 60_000;

/** Link to the download page, shown only when there is a newer version. */
export function UpdateButton() {
  const [update, setUpdate] = useState<AppUpdate | null>(null);

  useEffect(() => {
    // The page often stays open for days, and the backend may not have its answer yet when it opens
    const check = () => api.fetchUpdate().then(setUpdate).catch(() => {});
    check();
    const timer = setInterval(check, POLL_MS);
    return () => clearInterval(timer);
  }, []);

  if (!update?.version || !update.url) return null;
  return (
    <a
      href={update.url}
      target="_blank"
      rel="noreferrer"
      title={`Version ${update.version} is out. Opens the download page.`}
      className="px-2.5 py-1 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded whitespace-nowrap"
    >
      Update<span className="hidden sm:inline"> available: {update.version}</span>
    </a>
  );
}
