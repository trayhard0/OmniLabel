import React, { useState, useMemo } from "react";
import type { EmailAuditItem } from "../types";
import { CloseIcon, SearchIcon } from "./Icons";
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
  const [filter, setFilter] = useState<"all" | "matches" | "model" | "cached">("all");
  const [search, setSearch] = useState("");

  const safeSource = (s?: string) => (s || "label-lr").toLowerCase();

  const filtered = useMemo(() => {
    return (auditItems || []).filter((item) => {
      const s = safeSource(item.source);
      if (filter === "matches" && !item.isMatch) return false;
      if (filter === "cached" && s !== "cached" && s !== "already-labeled" && s !== "ignored") return false;
      if (filter === "model" && (s === "cached" || s === "already-labeled" || s === "ignored")) return false;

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

  const total = auditItems.length;
  const matches = auditItems.filter((i) => Boolean(i.isMatch)).length;
  const cachedCount = auditItems.filter((i) => {
    const s = safeSource(i.source);
    return s === "cached" || s === "already-labeled" || s === "ignored";
  }).length;
  const modelCount = total - cachedCount;

  const getSourceBadge = (source?: string) => {
    const s = safeSource(source);
    if (s === "cached" || s === "already-labeled") {
      return (
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-blue-500/10 text-blue-400 border border-blue-500/20">
          cached
        </span>
      );
    }
    if (s === "ignored") {
      return (
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-zinc-800 text-zinc-400 border border-zinc-700">
          ignored
        </span>
      );
    }
    return (
      <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-indigo-500/10 text-indigo-400 border border-indigo-500/20">
        {s}
      </span>
    );
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm animate-in fade-in duration-150">
      <div className="bg-[#141416] border border-[#27272a] rounded-xl shadow-2xl w-full max-w-4xl max-h-[88vh] flex flex-col text-[#f4f4f5] overflow-hidden">
        {/* Modal Header */}
        <div className="flex items-center justify-between px-6 py-4 border-b border-[#27272a] bg-[#18181b]">
          <div>
            <h2 className="text-sm font-semibold text-white">Sync Audit Report</h2>
            <p className="text-xs text-[#71717a]">
              Label: <span className="text-[#a1a1aa] font-medium">{labelName}</span> · {total} candidate emails processed
            </p>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 text-[#71717a] hover:text-white hover:bg-[#27272a] rounded-lg transition-colors"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {/* Summary Counts */}
        <div className="p-6 border-b border-[#27272a] bg-[#111113] grid grid-cols-3 gap-3 text-xs">
          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Total Scanned</span>
            <span className="text-lg font-bold font-mono text-white">{total}</span>
          </div>

          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Matches Tagged</span>
            <span className="text-lg font-bold font-mono text-emerald-400">{matches}</span>
          </div>

          <div className="bg-[#18181b] p-3 rounded-lg border border-[#27272a]">
            <span className="text-[#71717a] block text-[11px] mb-1">Scored / Cached</span>
            <div className="flex items-baseline gap-1.5 font-mono text-sm mt-1">
              <span className="text-indigo-400">{modelCount}</span>
              <span className="text-[#52525b]">/</span>
              <span className="text-blue-400">{cachedCount}</span>
            </div>
          </div>
        </div>

        {/* Search Query Fallback Warning Banner */}
        {Boolean(queryWarning || (fallbackCount && fallbackCount > 0)) && (
          <div className="mx-6 my-3 p-3.5 rounded-lg bg-amber-500/10 border border-amber-500/30 text-amber-300 text-xs flex items-start justify-between gap-3">
            <div>
              <div className="font-semibold text-amber-200 text-xs">
                {queryMatchCount ?? 0} results from search query, {fallbackCount ?? 0} from recent inbox fallback.
              </div>
              <p className="text-[11px] text-amber-400/80 mt-0.5 leading-relaxed">
                Consider updating your optional search query to retrieve more targeted candidates.
              </p>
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
            <button
              onClick={() => setFilter("model")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "model"
                  ? "bg-indigo-600 text-white font-medium"
                  : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              Scored ({modelCount})
            </button>
            <button
              onClick={() => setFilter("cached")}
              className={`px-2.5 py-1 rounded-md transition-colors ${
                filter === "cached"
                  ? "bg-indigo-600 text-white font-medium"
                  : "text-[#71717a] hover:text-white hover:bg-[#27272a]"
              }`}
            >
              Cached/Ignored ({cachedCount})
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

        {/* Email Audit List */}
        <div className="flex-1 overflow-y-auto divide-y divide-[#27272a]/50 p-2 sm:p-4 space-y-1">
          {filtered.length === 0 ? (
            <div className="py-12 text-center text-xs text-[#71717a]">
              No audit items found matching your filter criteria.
            </div>
          ) : (
            filtered.map((item, idx) => {
              const s = safeSource(item.source);
              const showScore = s !== "cached" && s !== "already-labeled" && s !== "ignored";
              return (
                <div
                  key={item.id + "-" + idx}
                  className="p-3 rounded-lg hover:bg-[#18181b] transition-colors flex items-center justify-between gap-4 text-xs"
                >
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

                  {/* Source & raw model score only (no fake % or latency) */}
                  <div className="flex items-center gap-2.5 shrink-0">
                    {getSourceBadge(item.source)}
                    {showScore && (
                      <span
                        className={`px-1.5 py-0.5 rounded text-[10px] font-mono font-medium border ${
                          item.isMatch
                            ? "bg-emerald-500/10 text-emerald-400 border-emerald-500/20"
                            : "bg-zinc-800 text-zinc-400 border-[#2e2e33]"
                        }`}
                      >
                        {Number(item.score).toFixed(3)}
                      </span>
                    )}
                  </div>
                </div>
              );
            })
          )}
        </div>

        {/* Modal Footer */}
        <div className="px-6 py-3 border-t border-[#27272a] bg-[#18181b] flex items-center justify-between text-xs text-[#71717a]">
          <span>Showing {filtered.length} of {total} emails evaluated</span>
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
