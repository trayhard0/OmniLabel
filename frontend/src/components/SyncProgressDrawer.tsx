import React from "react";
import type { SyncProgressEvent } from "../types";
import { RefreshIcon, CheckIcon } from "./Icons";
import { decodeHtmlEntities } from "../utils/format";

interface SyncProgressDrawerProps {
  progress: SyncProgressEvent | null;
  onStop: () => void;
  labelName: string;
}

export function SyncProgressDrawer({ progress, onStop, labelName }: SyncProgressDrawerProps) {
  if (!progress) return null;

  const targetCandidates = typeof progress.targetMatches === "number" && !isNaN(progress.targetMatches)
    ? Math.max(progress.targetMatches, 1)
    : 100;
  const isComplete = progress.type === "complete";
  const pct = isComplete
    ? 100
    : Math.min(100, Math.round((progress.evaluated / targetCandidates) * 100));

  const showScore =
    progress.source !== "cached" &&
    progress.source !== "ignored" &&
    progress.source !== "network" &&
    typeof progress.score === "number" &&
    progress.score > 0;

  return (
    <div className="w-96 max-w-[calc(100vw-2rem)] bg-white border border-gray-300 rounded-md shadow-md p-4 text-gray-900 pointer-events-auto">
      <div className="flex items-center justify-between pb-2.5 border-b border-gray-200">
        <div className="flex items-center gap-2 min-w-0">
          {isComplete ? (
            <CheckIcon className="w-4 h-4 text-emerald-700 shrink-0" />
          ) : (
            <RefreshIcon className="w-4 h-4 text-[#1b2a4a] animate-spin shrink-0" />
          )}
          <span className="text-xs font-bold text-gray-900 truncate">
            {isComplete ? `Done: "${labelName}"` : `Adding emails to "${labelName}"`}
          </span>
        </div>
        {!isComplete && (
          <button
            onClick={onStop}
            className="text-xs text-gray-700 hover:text-gray-900 px-2 py-0.5 rounded bg-white hover:bg-gray-100 border border-gray-300 shrink-0"
          >
            Stop
          </button>
        )}
      </div>

      <div className="mt-3">
        <div className="flex items-center justify-between text-xs mb-1.5">
          <span className="text-gray-600">
            Scanned: <span className="text-gray-900 font-mono font-semibold">{progress.evaluated}</span> / {targetCandidates}
          </span>
          <span className="text-gray-600 font-mono">
            <span className="text-emerald-800 font-semibold">{progress.matched}</span> matched
          </span>
        </div>

        <div className="w-full h-2 bg-gray-200 border border-gray-300 rounded-sm overflow-hidden">
          <div
            className="h-full bg-[#1b2a4a]"
            style={{ width: `${pct}%` }}
          />
        </div>
      </div>

      {progress.currentSubject && (
        <div className="mt-3 p-2.5 rounded bg-gray-50 border border-gray-200 text-xs">
          <div className="flex items-center justify-between mb-1 gap-2">
            <span className="text-[11px] text-gray-600 truncate">
              {decodeHtmlEntities(progress.currentSender) || "Evaluating email..."}
            </span>
            <div className="flex items-center gap-1 shrink-0">
              {showScore && (
                <span className="text-[10px] px-1.5 rounded font-mono text-gray-800 bg-white border border-gray-300">
                  {progress.score.toFixed(3)}
                </span>
              )}
              <span
                className={`text-[10px] px-1.5 rounded font-mono border ${
                  progress.source === "already-labeled" || progress.source === "cached"
                    ? "bg-gray-100 text-gray-700 border-gray-300"
                    : progress.source === "network"
                    ? "bg-amber-50 text-amber-900 border-amber-300"
                    : progress.isMatch
                    ? "bg-emerald-50 text-emerald-800 border-emerald-200 font-semibold"
                    : "bg-white text-gray-600 border-gray-300"
                }`}
              >
                {progress.source === "already-labeled" || progress.source === "cached"
                  ? "CACHED"
                  : progress.source === "network"
                  ? "FETCHING"
                  : progress.source === "ignored"
                  ? "IGNORED"
                  : progress.isMatch
                  ? "MATCH"
                  : "OTHER"}
              </span>
            </div>
          </div>
          <p className="text-xs text-gray-900 truncate font-medium">
            {decodeHtmlEntities(progress.currentSubject)}
          </p>
        </div>
      )}

      {Boolean(progress.fallbackCount && progress.fallbackCount > 0) && (
        <div className="mt-2 text-[10px] text-amber-900 bg-amber-50 border border-amber-300 px-2 py-1 rounded flex items-center justify-between gap-1">
          <span>Query: {progress.queryMatchCount}</span>
          <span className="font-mono">+{progress.fallbackCount} recent fallback</span>
        </div>
      )}
    </div>
  );
}
