import type { AppUpdate, AutoSync, SmartLabel, LabeledEmail, CachedEmail, PickerEmailsResponse, ReviewQueueResponse, RecheckPreview, RecheckChoices, RecheckResult, TrainingStats, SyncResult, ReconcileResult, CreateLabelRequest, UpdateLabelRequest, SyncProgressEvent } from "../types";

const BASE_URL = "/api/labels";

export async function fetchAutoSync(): Promise<AutoSync> {
  const r = await fetch("/api/auto-sync");
  if (!r.ok) throw new Error(`Failed to read auto-sync: ${r.status}`);
  return r.json();
}

export async function setAutoSync(update: {
  enabled: boolean;
  intervalMinutes?: number;
  dailyAt?: string;
}): Promise<AutoSync> {
  const r = await fetch("/api/auto-sync", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(update),
  });
  if (!r.ok) throw new Error(`Failed to change auto-sync: ${r.status}`);
  return r.json();
}

export async function fetchUpdate(): Promise<AppUpdate> {
  const r = await fetch("/api/update");
  if (!r.ok) throw new Error(`Failed to check for a new version: ${r.status}`);
  return r.json();
}

export async function installUpdate(): Promise<AppUpdate> {
  const r = await fetch("/api/update", { method: "POST" });
  if (!r.ok) throw new Error(`Failed to start the update: ${r.status}`);
  return r.json();
}

export async function fetchLabels(): Promise<SmartLabel[]> {
  const r = await fetch(BASE_URL);
  if (!r.ok) throw new Error(`Failed to fetch labels: ${r.status}`);
  return r.json();
}

export async function fetchLabelEmails(labelId: number): Promise<LabeledEmail[]> {
  const r = await fetch(`${BASE_URL}/${labelId}/emails`);
  if (!r.ok) throw new Error(`Failed to fetch emails: ${r.status}`);
  return r.json();
}

export async function syncLabel(labelId: number, max = 50): Promise<SyncResult> {
  const r = await fetch(`${BASE_URL}/${labelId}/sync?max=${max}`, { method: "POST" });
  if (!r.ok) throw new Error(`Sync failed: ${r.status}`);
  return r.json();
}

export function syncLabelStream(
  labelId: number,
  onEvent: (event: SyncProgressEvent) => void,
  onError: (err: any) => void,
  onDone: () => void,
  maxCandidates = 100,
  targetMatches = 25
): () => void {
  const url = `${BASE_URL}/${labelId}/sync-stream?maxCandidates=${maxCandidates}&targetMatches=${targetMatches}`;
  const es = new EventSource(url);
  let isDone = false;

  es.onmessage = (e) => {
    try {
      const data: SyncProgressEvent = JSON.parse(e.data);
      onEvent(data);
      if (data.type === "complete") {
        isDone = true;
        es.close();
        onDone();
      }
    } catch (err) {
      console.error("Failed to parse sync event", err);
    }
  };

  es.addEventListener("error", (e: any) => {
    if (isDone) return;
    if (e.data) {
      isDone = true;
      es.close();
      onError(new Error(typeof e.data === "string" ? e.data : "Sync stream error"));
      return;
    }
    if (es.readyState === EventSource.CLOSED) {
      isDone = true;
      es.close();
      onDone();
      return;
    }
    isDone = true;
    es.close();
    onError(new Error("Sync stream disconnected"));
  });

  return () => {
    isDone = true;
    es.close();
  };
}

export async function untagEmail(labelId: number, messageId: string): Promise<void> {
  const r = await fetch(`${BASE_URL}/${labelId}/emails/${messageId}`, { method: "DELETE" });
  if (!r.ok) throw new Error(`Failed to untag email: ${r.status}`);
}

export async function confirmEmail(labelId: number, messageId: string): Promise<LabeledEmail> {
  const r = await fetch(`${BASE_URL}/${labelId}/emails/${messageId}/confirm`, { method: "POST" });
  if (!r.ok) throw new Error(`Failed to confirm email: ${r.status}`);
  return r.json();
}

export async function fetchPickerEmails(q = "", max = 50): Promise<PickerEmailsResponse> {
  const params = new URLSearchParams();
  if (q.trim()) params.set("q", q.trim());
  params.set("max", String(max));
  const r = await fetch(`${BASE_URL}/picker-emails?${params.toString()}`);
  if (!r.ok) {
    let msg = `Failed to load Gmail emails: ${r.status}`;
    try {
      const err = await r.json();
      if (err.message) msg = err.message;
      else if (err.error) msg = err.error;
    } catch {}
    throw new Error(msg);
  }
  return r.json();
}

export async function fetchCachedEmails(): Promise<CachedEmail[]> {
  const r = await fetch(`${BASE_URL}/cached-emails`);
  if (!r.ok) throw new Error(`Failed to fetch cached emails: ${r.status}`);
  return r.json();
}

export async function refreshEmailCache(max = 100): Promise<CachedEmail[]> {
  const r = await fetch(`${BASE_URL}/refresh-cache?max=${max}`, { method: "POST" });
  if (!r.ok) throw new Error(`Failed to load recent Gmail emails: ${r.status}`);
  return r.json();
}

export async function addLabelExamples(labelId: number, exampleEmailIds: string[]): Promise<SmartLabel> {
  const r = await fetch(`${BASE_URL}/${labelId}/examples`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ exampleEmailIds }),
  });
  if (!r.ok) {
    let msg = `Failed to save examples: ${r.status}`;
    try {
      const err = await r.json();
      if (err.message) msg = err.message;
      else if (err.error) msg = err.error;
    } catch {}
    throw new Error(msg);
  }
  return r.json();
}

export async function fetchReviewQueue(labelId: number, limit = 5, excludeIds: string[] = []): Promise<ReviewQueueResponse> {
  const params = new URLSearchParams();
  params.set("limit", String(limit));
  if (excludeIds.length > 0) params.set("excludeIds", excludeIds.join(","));
  const r = await fetch(`${BASE_URL}/${labelId}/review-queue?${params.toString()}`);
  if (!r.ok) throw new Error(`Failed to load review queue: ${r.status}`);
  return r.json();
}

export async function answerReviewItem(labelId: number, messageId: string, decision: "yes" | "no"): Promise<SmartLabel> {
  const r = await fetch(`${BASE_URL}/${labelId}/review-queue/${encodeURIComponent(messageId)}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ decision }),
  });
  if (!r.ok) {
    let msg = `Failed to save answer: ${r.status}`;
    try {
      const err = await r.json();
      if (err.message) msg = err.message;
      else if (err.error) msg = err.error;
    } catch {}
    throw new Error(msg);
  }
  return r.json();
}

export async function fetchRecheck(labelId: number): Promise<RecheckPreview> {
  const r = await fetch(`${BASE_URL}/${labelId}/recheck`);
  if (!r.ok) throw new Error(`Failed to re-check: ${r.status}`);
  return r.json();
}

export async function applyRecheck(labelId: number, choices: RecheckChoices): Promise<RecheckResult> {
  const r = await fetch(`${BASE_URL}/${labelId}/recheck`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(choices),
  });
  if (r.status === 409) throw new Error("These suggestions are out of date. Close this and re-check again.");
  if (r.status === 503) throw new Error("OmniLabel is busy labeling emails. Try again in a moment.");
  if (!r.ok) throw new Error("Something went wrong. Close this and re-check to see where things stand.");
  return r.json();
}

export async function undoRecheck(labelId: number): Promise<void> {
  const r = await fetch(`${BASE_URL}/${labelId}/recheck/undo`, { method: "POST" });
  if (r.status === 502) throw new Error("Could not reach Gmail, so nothing was undone.");
  if (!r.ok) throw new Error("Could not undo the re-check.");
}

export async function fetchTrainingStats(labelId: number): Promise<TrainingStats> {
  const r = await fetch(`${BASE_URL}/${labelId}/training-stats`);
  if (!r.ok) throw new Error(`Failed to fetch training stats: ${r.status}`);
  return r.json();
}

export async function createLabel(data: CreateLabelRequest): Promise<SmartLabel> {
  const r = await fetch(BASE_URL, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
  if (!r.ok) {
    let msg = `Failed to create label: ${r.status}`;
    try {
      const err = await r.json();
      if (err.message) msg = err.message;
      else if (err.error) msg = err.error;
    } catch {}
    throw new Error(msg);
  }
  return r.json();
}

export async function updateLabel(labelId: number, data: UpdateLabelRequest): Promise<SmartLabel> {
  const r = await fetch(`${BASE_URL}/${labelId}`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
  if (!r.ok) {
    let msg = `Failed to update label: ${r.status}`;
    try {
      const err = await r.json();
      if (err.message) msg = err.message;
      else if (err.error) msg = err.error;
    } catch {}
    throw new Error(msg);
  }
  return r.json();
}

export async function deleteLabel(labelId: number): Promise<void> {
  const r = await fetch(`${BASE_URL}/${labelId}`, { method: "DELETE" });
  if (!r.ok) throw new Error(`Failed to delete label: ${r.status}`);
}

export async function clearLabel(labelId: number): Promise<void> {
  const r = await fetch(`${BASE_URL}/${labelId}/clear`, { method: "POST" });
  if (!r.ok) throw new Error(`Failed to clear label: ${r.status}`);
}

export async function reconcileLabel(labelId: number): Promise<ReconcileResult> {
  const r = await fetch(`${BASE_URL}/${labelId}/reconcile`, { method: "POST" });
  if (!r.ok) throw new Error(`Failed to sync with Gmail: ${r.status}`);
  return r.json();
}

export async function hardReset(clearEmails = false): Promise<SmartLabel[]> {
  const r = await fetch(`${BASE_URL}/hard-reset?clearEmails=${clearEmails}`, { method: "POST" });
  if (!r.ok) throw new Error(`Hard reset failed: ${r.status}`);
  return r.json();
}

export async function applyToGmail(labelId: number): Promise<number> {
  const r = await fetch(`${BASE_URL}/${labelId}/apply-gmail`, { method: "POST" });
  if (!r.ok) throw new Error(`Failed to apply labels in Gmail: ${r.status}`);
  return r.json();
}

export interface GmailLabelStats {
  id: string;
  name: string;
  messagesTotal: number;
  messagesUnread: number;
  threadsTotal: number;
  threadsUnread: number;
}

export async function fetchGmailStats(labelId: number): Promise<GmailLabelStats | null> {
  try {
    const r = await fetch(`${BASE_URL}/${labelId}/gmail-stats`);
    if (!r.ok) return null;
    return r.json();
  } catch {
    return null;
  }
}

