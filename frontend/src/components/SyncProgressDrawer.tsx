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

  return (
    <div className="w-96 bg-[#18181b] border border-[#2e2e33] rounded-xl shadow-2xl p-4 text-[#f4f4f5] pointer-events-auto animate-in fade-in slide-in-from-bottom-4 duration-200">
      {/* Header */}
      <div className="flex items-center justify-between pb-3 border-b border-[#27272a]">
        <div className="flex items-center gap-2">
          {isComplete ? (
            <CheckIcon className="w-4 h-4 text-emerald-400" />
          ) : (
            <RefreshIcon className="w-4 h-4 text-indigo-400 animate-spin" />
          )}
          <span className="text-xs font-semibold text-white">
            {isComplete ? `Sync Complete: "${labelName}"` : `Scanning for "${labelName}"`}
          </span>
        </div>
        {!isComplete && (
          <button
            onClick={onStop}
            className="text-xs text-[#71717a] hover:text-white px-2 py-0.5 rounded bg-[#27272a] hover:bg-[#3f3f46] transition-colors"
          >
            Stop
          </button>
        )}
      </div>

      {/* Main Counter & Bar */}
      <div className="mt-3">
        <div className="flex items-center justify-between text-xs mb-1.5">
          <span className="text-[#a1a1aa]">
            Scanned: <span className="text-white font-mono font-semibold">{progress.evaluated}</span> / {targetCandidates} emails
          </span>
          <span className="text-[#71717a] font-mono">
            <span className="text-emerald-400 font-semibold">{progress.matched}</span> matches · <span className="text-zinc-400">{pct}%</span>
          </span>
        </div>

        <div className="w-full h-2 bg-[#27272a] rounded-full overflow-hidden">
          <div
            className="h-full bg-gradient-to-r from-indigo-500 to-emerald-400 rounded-full transition-all duration-300"
            style={{ width: `${pct}%` }}
          />
        </div>
      </div>

      {/* Live Email Inspector */}
      {progress.currentSubject && (
        <div className="mt-3 p-2.5 rounded-lg bg-[#121214] border border-[#27272a] text-xs">
          <div className="flex items-center justify-between mb-1">
            <span className="text-[11px] text-[#71717a] truncate max-w-[200px]">
              {decodeHtmlEntities(progress.currentSender) || "Evaluating email..."}
            </span>
            <div className="flex items-center gap-1.5">
              {progress.confidence !== undefined && progress.confidence > 0 && (
                <span className="text-[10px] px-1.5 py-0.2 rounded font-mono text-zinc-300 bg-zinc-800/80 border border-zinc-700">
                  {Math.round(progress.confidence * 100)}%
                </span>
              )}
              <span
                className={`text-[10px] px-1.5 py-0.2 rounded font-mono ${
                  progress.source === "already-labeled" || progress.source === "cached"
                    ? "bg-indigo-500/20 text-indigo-300 font-medium"
                    : progress.source === "network"
                    ? "bg-amber-500/20 text-amber-300 font-medium animate-pulse"
                    : progress.isMatch
                    ? "bg-emerald-500/20 text-emerald-400 font-bold"
                    : "bg-zinc-800 text-[#71717a]"
                }`}
              >
                {progress.source === "already-labeled" || progress.source === "cached"
                  ? "SYNCED"
                  : progress.source === "network"
                  ? "FETCHING..."
                  : progress.isMatch
                  ? "MATCH ✓"
                  : "OTHER"}
              </span>
            </div>
          </div>
          <p className="text-xs text-[#e4e4e7] truncate font-medium">
            {decodeHtmlEntities(progress.currentSubject)}
          </p>
        </div>
      )}

      {/* Performance Metrics & Bottleneck */}
      <div className="mt-3 pt-2.5 border-t border-[#27272a]/70 grid grid-cols-2 gap-2 text-[11px]">
        <div className="bg-[#121214] p-2 rounded border border-[#27272a]">
          <span className="text-[#71717a] block text-[10px]">Processing Speed</span>
          <span className="font-mono font-semibold text-emerald-400">
            {progress.source === "already-labeled" || progress.source === "cached"
              ? `${progress.latencyMs < 1 ? Number(progress.latencyMs).toFixed(1) : Math.round(progress.latencyMs)}ms (cached)`
              : progress.latencyMs > 0
              ? `${progress.latencyMs < 1 ? Number(progress.latencyMs).toFixed(1) : Math.round(progress.latencyMs)}ms`
              : "Benchmarking..."}
          </span>
        </div>

        <div className="bg-[#121214] p-2 rounded border border-[#27272a]">
          <span className="text-[#71717a] block text-[10px]">Evaluated</span>
          <span className="font-mono font-semibold text-[#e4e4e7]">
            {progress.evaluated} total scanned
          </span>
        </div>
      </div>

      <div className="mt-2 text-[10px] text-[#71717a] flex items-center gap-1.5">
        <span
          className={`w-1.5 h-1.5 rounded-full shrink-0 ${
            progress.source === "cached" || progress.source === "already-labeled"
              ? "bg-blue-400"
              : progress.source === "network"
              ? "bg-amber-400 animate-pulse"
              : "bg-emerald-400"
          }`}
        />
        <span className="truncate">
          {progress.source === "cached" || progress.source === "already-labeled"
            ? "Inference: Database Cache (Instant)"
            : progress.source === "network"
            ? "Network: Fetching candidate batch from Gmail..."
            : "Inference: Sentence-Transformer active"}
        </span>
      </div>

      {Boolean(progress.fallbackCount && progress.fallbackCount > 0) && (
        <div className="mt-2 text-[10px] text-amber-300 bg-amber-500/10 border border-amber-500/20 px-2 py-1 rounded flex items-center justify-between gap-1">
          <span>⚠️ Query yielded {progress.queryMatchCount} emails</span>
          <span className="font-mono text-amber-200">+{progress.fallbackCount} recent fallback</span>
        </div>
      )}
    </div>
  );
}
