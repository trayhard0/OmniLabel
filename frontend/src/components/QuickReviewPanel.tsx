import { useCallback, useEffect, useRef, useState } from "react";
import type { ReviewQueueItem, SmartLabel } from "../types";
import * as api from "../api/client";
import { decodeHtmlEntities, formatShortDate, senderName } from "../utils/format";

const BATCH = 5;

interface QuickReviewPanelProps {
  label: SmartLabel;
  refreshKey: number;
  isHidden: boolean;
  onToggleHidden: () => void;
  onAnswered: (updatedLabel: SmartLabel) => void;
}

/** Asks about emails the model nearly labeled. Shows nothing at all when it is not unsure about any. */
export function QuickReviewPanel({ label, refreshKey, isHidden, onToggleHidden, onAnswered }: QuickReviewPanelProps) {
  const [items, setItems] = useState<ReviewQueueItem[]>([]);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [answeredCount, setAnsweredCount] = useState(0);
  const skippedIds = useRef<string[]>([]);
  const latestRequest = useRef(0);

  const loadQuestions = useCallback(async () => {
    const request = ++latestRequest.current;
    try {
      const res = await api.fetchReviewQueue(label.id, BATCH, skippedIds.current);
      if (request === latestRequest.current) setItems(res.items || []);
    } catch (err) {
      // Questions are optional, so a failure just means none are shown
      console.error("Could not load questions:", err);
    }
  }, [label.id]);

  useEffect(() => {
    loadQuestions();
    return () => {
      latestRequest.current++;
    };
  }, [refreshKey, loadQuestions]);

  const settle = (item: ReviewQueueItem) => {
    const left = items.filter((i) => i.id !== item.id);
    setItems(left);
    if (left.length === 0) loadQuestions();
  };

  const handleAnswer = async (item: ReviewQueueItem, decision: "yes" | "no") => {
    setBusyId(item.id);
    setError(null);
    try {
      const updated = await api.answerReviewItem(label.id, item.id, decision);
      setAnsweredCount((c) => c + 1);
      settle(item);
      onAnswered(updated);
    } catch (err: any) {
      setError(err.message || "Could not save your answer.");
    } finally {
      setBusyId(null);
    }
  };

  const handleSkip = (item: ReviewQueueItem) => {
    skippedIds.current = [...skippedIds.current, item.id];
    settle(item);
  };

  if (items.length === 0) return null;

  return (
    <section className="bg-white border border-gray-300 rounded-md p-4">
      <div className="flex items-start justify-between gap-3">
        <div>
          <h2 className="text-base font-bold text-gray-900">
            {items.length === 1 ? "Does this" : "Do these"} belong in &ldquo;{label.name}&rdquo;?
          </h2>
          {!isHidden && (
            <p className="text-sm text-gray-600 mt-0.5">
              OmniLabel wasn&rsquo;t sure, so it left {items.length === 1 ? "it" : "them"} out. &ldquo;Yes&rdquo; adds the label.
            </p>
          )}
        </div>
        <div className="flex items-center gap-3 shrink-0">
          {answeredCount > 0 && <span className="text-sm text-gray-600">{answeredCount} answered</span>}
          <button
            type="button"
            onClick={onToggleHidden}
            aria-expanded={!isHidden}
            className="text-sm text-gray-600 hover:text-gray-900 hover:underline"
          >
            {isHidden ? "Show" : "Hide"}
          </button>
        </div>
      </div>

      {!isHidden && (
        <>
          {error && (
            <div role="alert" className="mt-3 p-2 text-sm text-red-800 bg-red-50 border border-red-200 rounded">
              {error}
            </div>
          )}
          <ul className="mt-3 border-t border-gray-200 divide-y divide-gray-200">
            {items.map((item) => (
              <li key={item.id} className="py-2.5 flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                <div className="min-w-0 flex-1">
                  <div className="flex items-baseline gap-2">
                    <span className="text-sm font-semibold text-gray-900 truncate">{senderName(item.sender)}</span>
                    <span className="text-xs text-gray-500 whitespace-nowrap shrink-0">
                      {formatShortDate(item.emailDate)}
                    </span>
                  </div>
                  <div className="text-sm text-gray-800 truncate">
                    {decodeHtmlEntities(item.subject) || "(No subject)"}
                  </div>
                  {item.snippet && (
                    <div className="text-xs text-gray-500 truncate mt-0.5">{decodeHtmlEntities(item.snippet)}</div>
                  )}
                </div>

                <div className="flex items-center gap-1.5 shrink-0">
                  <button
                    type="button"
                    disabled={busyId !== null}
                    onClick={() => handleAnswer(item, "yes")}
                    className="px-4 py-1.5 text-sm font-medium text-emerald-800 bg-white hover:bg-emerald-50 border border-gray-300 hover:border-emerald-300 rounded disabled:opacity-50"
                  >
                    Yes
                  </button>
                  <button
                    type="button"
                    disabled={busyId !== null}
                    onClick={() => handleAnswer(item, "no")}
                    className="px-4 py-1.5 text-sm font-medium text-red-700 bg-white hover:bg-red-50 border border-gray-300 hover:border-red-200 rounded disabled:opacity-50"
                  >
                    No
                  </button>
                  <button
                    type="button"
                    disabled={busyId !== null}
                    onClick={() => handleSkip(item)}
                    className="px-2 py-1.5 text-sm text-gray-500 hover:text-gray-900 rounded disabled:opacity-50"
                  >
                    Skip
                  </button>
                </div>
              </li>
            ))}
          </ul>
        </>
      )}
    </section>
  );
}
