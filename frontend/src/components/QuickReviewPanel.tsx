import React, { useState, useEffect, useCallback } from "react";
import type { ReviewQueueItem, SmartLabel } from "../types";
import * as api from "../api/client";
import { CloseIcon } from "./Icons";
import { decodeHtmlEntities, formatEmailDate } from "../utils/format";

interface QuickReviewPanelProps {
  label: SmartLabel;
  refreshKey: number;
  onHide: () => void;
  onAnswered: (updatedLabel: SmartLabel, decision: "yes" | "no") => void;
}

export function QuickReviewPanel({
  label,
  refreshKey,
  onHide,
  onAnswered,
}: QuickReviewPanelProps) {
  const [items, setItems] = useState<ReviewQueueItem[]>([]);
  const [skippedIds, setSkippedIds] = useState<string[]>([]);
  const [isLoading, setIsLoading] = useState(false);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [answeredCount, setAnsweredCount] = useState(0);

  const loadQueue = useCallback(
    async (excludes: string[]) => {
      if (!label.usesTrainedModel) {
        setItems([]);
        return;
      }
      setIsLoading(true);
      setError(null);
      try {
        const res = await api.fetchReviewQueue(label.id, 5, excludes);
        setItems(res.items || []);
      } catch (err: any) {
        setError(err.message || "Could not load emails to review.");
      } finally {
        setIsLoading(false);
      }
    },
    [label.id, label.usesTrainedModel]
  );

  // Reset skips when switching labels
  useEffect(() => {
    setSkippedIds([]);
    setAnsweredCount(0);
    loadQueue([]);
  }, [label.id, label.usesTrainedModel, refreshKey, loadQueue]);

  const handleDecision = async (item: ReviewQueueItem, decision: "yes" | "no") => {
    setBusyId(item.id);
    setError(null);
    try {
      const updated = await api.answerReviewItem(label.id, item.id, decision);
      setItems((prev) => prev.filter((i) => i.id !== item.id));
      setAnsweredCount((c) => c + 1);
      onAnswered(updated, decision);
    } catch (err: any) {
      setError(err.message || "Could not save your answer.");
    } finally {
      setBusyId(null);
    }
  };

  const handleSkip = (item: ReviewQueueItem) => {
    const nextSkips = [...skippedIds, item.id];
    setSkippedIds(nextSkips);
    setItems((prev) => prev.filter((i) => i.id !== item.id));
  };

  if (!label.usesTrainedModel) return null;

  return (
    <section className="bg-white border border-gray-300 rounded-md p-4">
      <div className="flex items-start justify-between gap-3 pb-3 border-b border-gray-200">
        <div>
          <h2 className="text-sm font-bold text-gray-900">
            Help improve &ldquo;{label.name}&rdquo;
          </h2>
          <p className="text-xs text-gray-600 mt-0.5">
            Does each email belong in this label? Quick answers help it catch more emails without adding wrong ones.
          </p>
        </div>
        <div className="flex items-center gap-2 shrink-0">
          {answeredCount > 0 && (
            <span className="text-[11px] font-mono text-gray-600">
              {answeredCount} answered
            </span>
          )}
          <button
            type="button"
            onClick={onHide}
            title="Hide quick review"
            className="inline-flex items-center gap-1 px-2 py-1 text-xs text-gray-600 hover:text-gray-900 bg-white hover:bg-gray-100 border border-gray-300 rounded"
          >
            <CloseIcon className="w-3 h-3" />
            <span>Hide</span>
          </button>
        </div>
      </div>

      {error && (
        <div className="mt-3 p-2 text-xs text-red-800 bg-red-50 border border-red-200 rounded">
          {error}
        </div>
      )}

      {isLoading && items.length === 0 ? (
        <div className="py-6 text-center text-xs text-gray-500">
          Checking recent emails...
        </div>
      ) : items.length === 0 ? (
        <div className="py-5 flex flex-wrap items-center justify-between gap-3 text-xs text-gray-600">
          <span>
            {answeredCount > 0
              ? "Nice — batch finished. Load another 5 anytime."
              : "No unchecked emails right now. Use Add emails to pull newer Gmail messages."}
          </span>
          <button
            type="button"
            onClick={() => loadQueue(skippedIds)}
            disabled={isLoading}
            className="px-3 py-1.5 text-xs font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
          >
            {isLoading ? "Loading..." : "Load 5 more"}
          </button>
        </div>
      ) : (
        <div className="divide-y divide-gray-200 mt-1">
          {items.map((item) => {
            const sender = decodeHtmlEntities(
              (item.sender || "").replace(/<.*?>/, "").trim() || item.sender || "Unknown"
            );
            const busy = busyId === item.id;
            return (
              <div
                key={item.id}
                className="py-2.5 flex flex-col sm:flex-row sm:items-center justify-between gap-3"
              >
                <div className="min-w-0 flex-1">
                  <div className="flex items-baseline gap-2">
                    <span className="text-xs font-semibold text-gray-900 truncate">
                      {sender}
                    </span>
                    <span className="text-[11px] font-mono text-gray-500 whitespace-nowrap shrink-0">
                      {formatEmailDate(item.emailDate)}
                    </span>
                  </div>
                  <div className="text-xs text-gray-800 truncate">
                    {decodeHtmlEntities(item.subject || "(No subject)")}
                  </div>
                  {item.snippet && (
                    <div className="text-[11px] text-gray-500 truncate mt-0.5">
                      {decodeHtmlEntities(item.snippet)}
                    </div>
                  )}
                </div>

                <div className="flex items-center gap-1.5 shrink-0">
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => handleDecision(item, "yes")}
                    className="px-3 py-1 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                  >
                    Yes
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => handleDecision(item, "no")}
                    className="px-3 py-1 text-xs font-medium text-red-700 bg-white hover:bg-red-50 border border-gray-300 hover:border-red-200 rounded disabled:opacity-50"
                  >
                    No
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => handleSkip(item)}
                    className="px-2 py-1 text-xs text-gray-500 hover:text-gray-900 rounded disabled:opacity-50"
                  >
                    Skip
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
