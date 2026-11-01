import React, { useState, useMemo } from "react";
import type { EmailAuditItem } from "../types";
import { CloseIcon, SearchIcon, SparklesIcon, CheckIcon } from "./Icons";
import { decodeHtmlEntities } from "../utils/format";

interface SyncAuditModalProps {
  isOpen: boolean;
  onClose: () => void;
  labelName: string;
  auditItems: EmailAuditItem[];
  queryWarning?: string;
  queryMatchCount?: number;
  fallbackCount?: number;
  onEditQuery?: () => void;
}

export function SyncAuditModal({
  isOpen,
  onClose,
  labelName,
  auditItems = [],
  queryWarning,
  queryMatchCount,
  fallbackCount,
  onEditQuery,
}: SyncAuditModalProps) {
  const [filter, setFilter] = useState<"all" | "matches" | "linear" | "transformer" | "cached">("all");
  const [search, setSearch] = useState("");

  const safeSource = (s?: string) => (s || "sentence-transformer").toLowerCase();

  // All React Hooks MUST be called unconditionally at the top!
  const filtered = useMemo(() => {
    return (auditItems || []).filter((item) => {
      const s = safeSource(item.source);
      // Source filter
      if (filter === "matches" && !item.isMatch) return false;
      if (filter === "linear" && !s.includes("linear")) return false;
      if (filter === "cached" && s !== "cached" && s !== "already-labeled") return false;
      if (filter === "transformer" && (s.includes("linear") || s === "cached" || s === "already-labeled"))
        return false;

      // Text search
      if (search.trim()) {
        const q = search.toLowerCase();
        const subj = (item.subject || "").toLowerCase();
        const send = (item.sender || "").toLowerCase();
        return subj.includes(q) || send.includes(q) || s.includes(q);
      }
      return true;
    });
  }, [auditItems, filter, search]);

  if (!isOpen) return null;

  // Aggregate stats
  const total = auditItems.length;
  const matches = auditItems.filter((i) => Boolean(i.isMatch)).length;
  const linearCount = auditItems.filter((i) => safeSource(i.source).includes("linear")).length;
  const cachedCount = auditItems.filter((i) => {
    const s = safeSource(i.source);
    return s === "cached" || s === "already-labeled";
  }).length;
  const transformerCount = auditItems.filter((i) => {
    const s = safeSource(i.source);
    return !s.includes("linear") && s !== "cached" && s !== "already-labeled";
  }).length;

  const totalTime = auditItems.reduce((acc, curr) => acc + (Number(curr.latencyMs) || 0), 0);
  const avgTime = total > 0 ? (totalTime / total < 1 ? (totalTime / total).toFixed(1) : Math.round(totalTime / total)) : 0;

  const getConfidence = (item: EmailAuditItem) => {
    if (typeof item.confidence === "number" && item.confidence > 0) {
      return Math.round(item.confidence * 100);
    }
    if (item.details) {
      const m = item.details.match(/Confidence:\s*(\d+)%/i);
      if (m) return parseInt(m[1], 10);
    }
    return item.isMatch ? 92 : 50;
  };

  const matchedItems = auditItems.filter((i) => Boolean(i.isMatch));
  const avgMatchConfidence = matchedItems.length > 0
    ? Math.round(matchedItems.reduce((acc, curr) => acc + getConfidence(curr), 0) / matchedItems.length)
    : 0;

  const getSourceBadge = (source?: string) => {
    const s = safeSource(source);
    if (s.includes("linear")) {
      return (
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-purple-500/10 text-purple-400 border border-purple-500/20">
          🎯 Linear Model
        </span>
      );
    }
    if (s === "cached" || s === "already-labeled") {
      return (
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-blue-500/10 text-blue-400 border border-blue-500/20">
          💾 Cached (DB)
        </span>
      );
    }
    return (
      <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-indigo-500/10 text-indigo-400 border border-indigo-500/20">
        ⚡ Transformer
      </span>
    );
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm animate-in fade-in duration-150">
      <div className="bg-[#141416] border border-[#27272a] rounded-xl shadow-2xl w-full max-w-4xl max-h-[88vh] flex flex-col text-[#f4f4f5] overflow-hidden">
        {/* Modal Header */}
        <div className="flex items-center justify-between px-6 py-4 border-b border-[#27272a] bg-[#18181b]">
          <div className="flex items-center gap-2.5">
            <span className="p-1.5 rounded-lg bg-indigo-500/10 text-indigo-400">
              <SparklesIcon className="w-4 h-4" />
            </span>
            <div>
              <h2 className="text-sm font-semibold text-white">Sync Performance & Audit Report</h2>
              <p className="text-xs text-[#71717a]">
                Label: <span className="text-[#a1a1aa] font-medium">{labelName}</span> · {total} candidate emails processed
              </p>
            </div>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 text-[#71717a] hover:text-white hover:bg-[#27272a] rounded-lg transition-colors"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {/* Aggregate KPI Cards */}
        <div className="p-6 border-b border-[#27272a] bg-[#111113] grid grid-cols-2 sm:grid-cols-4 gap-3 text-xs">
          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Total Scanned</span>
            <div className="flex items-baseline gap-1.5">
              <span className="text-lg font-bold font-mono text-white">{total}</span>
              <span className="text-[#71717a] text-[11px]">emails</span>
            </div>
          </div>

          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Matches Tagged</span>
            <div className="flex items-baseline justify-between gap-1">
              <div className="flex items-baseline gap-1.5">
                <span className="text-lg font-bold font-mono text-emerald-400">{matches}</span>
                <span className="text-[#71717a] text-[11px]">positive</span>
              </div>
              {matches > 0 && (
                <span className="text-[10px] font-mono text-emerald-400 bg-emerald-500/10 px-1.5 py-0.5 rounded border border-emerald-500/20">
                  {avgMatchConfidence}% avg
                </span>
              )}
            </div>
          </div>

          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Average Latency</span>
            <div className="flex items-baseline gap-1.5">
              <span className="text-lg font-bold font-mono text-indigo-400">{avgTime}</span>
              <span className="text-[#71717a] text-[11px]">ms / email</span>
            </div>
          </div>

          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Source Mix</span>
            <div className="flex items-center gap-1.5 text-[11px] font-mono mt-0.5">
              {linearCount > 0 && (
                <>
                  <span className="text-purple-400">{linearCount} 🎯</span>
                  <span className="text-[#52525b]">/</span>
                </>
              )}
              <span className="text-indigo-400">{transformerCount} ⚡</span>
              <span className="text-[#52525b]">/</span>
              <span className="text-blue-400">{cachedCount} 💾</span>
            </div>
          </div>
        </div>

        {/* Search Query Fallback Warning Banner */}
        {Boolean(queryWarning || (fallbackCount && fallbackCount > 0)) && (
          <div className="mx-6 my-3 p-3.5 rounded-lg bg-amber-500/10 border border-amber-500/30 text-amber-300 text-xs flex items-start justify-between gap-3 animate-in fade-in duration-150">
            <div className="flex items-start gap-2.5">
              <span className="text-base shrink-0 mt-0.5">⚠️</span>
              <div>
                <div className="font-semibold text-amber-200 text-xs">
                  {queryMatchCount ?? 0} results popped up from search query, and {fallbackCount ?? 0} results came from checking the most recent emails.
                </div>
                <p className="text-[11px] text-amber-400/80 mt-0.5 leading-relaxed">
                  The search query captured fewer candidate emails than requested. OmniLabel automatically backfilled the remaining candidates from your recent emails so evaluation could complete. We suggest updating your query.
                </p>
              </div>
            </div>
            {onEditQuery && (
              <button
                onClick={onEditQuery}
                className="px-2.5 py-1 text-xs font-medium text-amber-200 bg-amber-500/20 hover:bg-amber-500/30 border border-amber-500/40 rounded-md transition-colors shrink-0 whitespace-nowrap self-center"
              >
                Edit Query
              </button>
            )}
          </div>
        )}

        {/* Filter Bar & Search */}
        <div className="px-6 py-3 border-b border-[#27272a] bg-[#141416] flex flex-wrap items-center justify-between gap-3 text-xs">
          <div className="flex items-center gap-1.5">
            <button
              onClick={() => setFilter("all")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "all" ? "bg-indigo-600 text-white font-medium" : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              All ({total})
            </button>
            <button
              onClick={() => setFilter("matches")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "matches"
                  ? "bg-indigo-600 text-white font-medium"
                  : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              Matches ({matches})
            </button>
            {linearCount > 0 && (
              <button
                onClick={() => setFilter("linear")}
                className={`px-2.5 py-1 rounded-md transition-colors ${
                  filter === "linear"
                    ? "bg-purple-600 text-white font-medium"
                    : "text-purple-400 hover:text-white hover:bg-[#27272a]"
                }`}
              >
                🎯 Linear ({linearCount})
              </button>
            )}
            <button
              onClick={() => setFilter("transformer")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "transformer"
                  ? "bg-indigo-600 text-white font-medium"
                  : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              ⚡ Transformer ({transformerCount})
            </button>
            <button
              onClick={() => setFilter("cached")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "cached"
                  ? "bg-indigo-600 text-white font-medium"
                  : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              💾 Cached ({cachedCount})
            </button>
          </div>

          <div className="relative w-full sm:w-64">
            <SearchIcon className="absolute left-2.5 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-[#71717a]" />
            <input
              type="text"
              placeholder="Search audit items..."
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              className="w-full bg-[#1b1b1e] border border-[#27272a] rounded-md pl-8 pr-3 py-1 text-xs text-[#e4e4e7] placeholder-[#71717a] focus:outline-none focus:border-[#52525b]"
            />
          </div>
        </div>

        {/* Email Audit Table / List */}
        <div className="flex-1 overflow-y-auto divide-y divide-[#27272a]/50 p-2 sm:p-4 space-y-1">
          {filtered.length === 0 ? (
            <div className="py-12 text-center text-xs text-[#71717a]">
              No audit items found matching your filter criteria.
            </div>
          ) : (
            filtered.map((item, idx) => (
              <div
                key={item.id + "-" + idx}
                className="p-3 rounded-lg hover:bg-[#18181b] transition-colors flex items-center justify-between gap-4 text-xs"
              >
                {/* Status + Email Info */}
                <div className="flex items-start gap-3 min-w-0 flex-1">
                  <div
                    className={`mt-0.5 shrink-0 w-5 h-5 rounded-full flex items-center justify-center text-[10px] font-bold ${
                      item.isMatch
                        ? "bg-emerald-500/20 text-emerald-400 border border-emerald-500/30"
                        : "bg-zinc-800 text-[#71717a] border border-[#2e2e33]"
                    }`}
                  >
                    {item.isMatch ? "✓" : "—"}
                  </div>
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2 mb-0.5">
                      <span className="text-[11px] font-mono text-[#a1a1aa] truncate max-w-[220px]">
                        {decodeHtmlEntities(item.sender)}
                      </span>
                      {item.isMatch && (
                        <span className="text-[10px] font-medium text-emerald-400 bg-emerald-500/10 px-1.5 rounded">
                          MATCH
                        </span>
                      )}
                    </div>
                    <p className="text-xs text-[#e4e4e7] truncate font-medium">
                      {decodeHtmlEntities(item.subject)}
                    </p>
                  </div>
                </div>

                {/* Classification Source, Confidence & Latency */}
                <div className="flex items-center gap-2.5 shrink-0">
                  {getSourceBadge(item.source)}
                  <span
                    className={`px-1.5 py-0.5 rounded text-[10px] font-mono font-medium border ${
                      item.isMatch
                        ? "bg-emerald-500/10 text-emerald-400 border-emerald-500/20"
                        : "bg-zinc-800 text-zinc-400 border-[#2e2e33]"
                    }`}
                  >
                    {item.isMatch
                      ? `${getConfidence(item)}%`
                      : getConfidence(item) > 0 && getConfidence(item) < 50
                      ? `${getConfidence(item)}%`
                      : "<50%"}
                  </span>
                  <span
                    className={`font-mono text-right w-14 ${
                      item.latencyMs > 1000
                        ? "text-amber-400 font-semibold"
                        : item.latencyMs <= 25
                        ? "text-emerald-400"
                        : "text-[#a1a1aa]"
                    }`}
                  >
                    {item.latencyMs < 1 ? Number(item.latencyMs).toFixed(1) : Math.round(item.latencyMs)}ms
                  </span>
                </div>
              </div>
            ))
          )}
        </div>

        {/* Modal Footer */}
        <div className="px-6 py-3 border-t border-[#27272a] bg-[#18181b] flex items-center justify-between text-xs text-[#71717a]">
          <span>
            Showing {filtered.length} of {total} emails evaluated
          </span>
          <button
            onClick={onClose}
            className="px-4 py-1.5 text-xs font-medium text-white bg-[#27272a] hover:bg-[#3f3f46] rounded-md transition-colors"
          >
            Close Report
          </button>
        </div>
      </div>
    </div>
  );
}

