import React from "react";
import type { SyncProgressEvent } from "../types";
import { RefreshIcon, CheckIcon, CloseIcon } from "./Icons";
import { decodeHtmlEntities, senderName } from "../utils/format";

interface SyncProgressDrawerProps {
  progress: SyncProgressEvent | null;
  onStop: () => void;
  onClose: () => void;
  onViewReport: () => void;
  labelName: string;
}

export function SyncProgressDrawer({ progress, onStop, onClose, onViewReport, labelName }: SyncProgressDrawerProps) {
  if (!progress) return null;

  const targetCandidates = typeof progress.targetMatches === "number" && !isNaN(progress.targetMatches)
    ? Math.max(progress.targetMatches, 1)
    : 100;
  const isComplete = progress.type === "complete";
  const pct = isComplete
    ? 100
    : Math.min(100, Math.round((progress.evaluated / targetCandidates) * 100));

  const isWaiting = progress.source === "network" || progress.type === "init";

  return (
    <div className="w-96 max-w-[calc(100vw-2rem)] bg-white border border-gray-300 rounded-md shadow-md p-4 text-gray-900 pointer-events-auto">
      <div className="flex items-center justify-between pb-2.5 border-b border-gray-200">
        <div className="flex items-center gap-2 min-w-0">
          {isComplete ? (
            <CheckIcon className="w-4 h-4 text-emerald-700 shrink-0" />
          ) : (
            <RefreshIcon className="w-4 h-4 text-[#1b2a4a] animate-spin shrink-0" />
          )}
          <span className="text-sm font-bold text-gray-900 truncate">
            {isComplete ? `Finished "${labelName}"` : `Adding emails to "${labelName}"`}
          </span>
        </div>
        {isComplete ? (
          <button onClick={onClose} aria-label="Close" className="p-1 text-gray-500 hover:text-gray-900 rounded shrink-0">
            <CloseIcon className="w-4 h-4" />
          </button>
        ) : (
          <button
            onClick={onStop}
            className="text-xs text-gray-700 hover:text-gray-900 px-2 py-0.5 rounded bg-white hover:bg-gray-100 border border-gray-300 shrink-0"
          >
            Stop
          </button>
        )}
      </div>

      {isComplete ? (
        <div className="mt-3 flex items-center justify-between gap-3 text-sm">
          <span className="text-gray-700">
            {(progress.message || "").replace(/^Sync (complete|incomplete)\. /, "").replace(/^1 new emails/, "1 new email")} {progress.matched} in this label now.
          </span>
          <button onClick={onViewReport} className="font-semibold text-[#1b2a4a] hover:underline shrink-0">
            See details
          </button>
        </div>
      ) : (
        <>
          <div className="mt-3 flex items-center justify-between text-sm text-gray-600 mb-1.5">
            <span>
              Checked {progress.evaluated} of {targetCandidates}
            </span>
            <span>{progress.matched} in this label</span>
          </div>
          <div className="w-full h-2 bg-gray-200 rounded-full overflow-hidden">
            <div className="h-full bg-[#1b2a4a] transition-[width]" style={{ width: `${pct}%` }} />
          </div>
          {progress.currentSubject && (
            <p className="mt-2 text-xs text-gray-500 truncate">
              {isWaiting
                ? progress.currentSubject
                : `${senderName(progress.currentSender)}: ${decodeHtmlEntities(progress.currentSubject)}`}
            </p>
          )}
        </>
      )}
    </div>
  );
}
