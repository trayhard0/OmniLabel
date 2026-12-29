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
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-gray-100 text-gray-700 border border-gray-300">
          cached
        </span>
      );
    }
    if (s === "ignored") {
      return (
        <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-gray-100 text-gray-600 border border-gray-300">
          ignored
        </span>
      );
    }
    return (
      <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-slate-100 text-slate-800 border border-slate-300">
        {s}
      </span>
    );
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="bg-white border border-gray-300 rounded-md shadow-lg w-full max-w-4xl max-h-[88vh] flex flex-col text-gray-900 overflow-hidden">
        {/* Header */}
        <div className="flex items-center justify-between px-6 py-4 border-b border-gray-200 bg-white">
          <div>
            <h2 className="text-base font-bold text-gray-900">Run Report</h2>
            <p className="text-xs text-gray-600">
              Label: <span className="text-gray-900 font-semibold">{labelName}</span> · {total} emails processed
            </p>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 text-gray-500 hover:text-gray-900 hover:bg-gray-100 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {/* Summary Counts */}
        <div className="px-6 py-4 border-b border-gray-200 bg-gray-50 grid grid-cols-3 gap-3 text-xs">
          <div className="bg-white p-3 rounded border border-gray-300">
            <span className="text-gray-600 block text-[11px] mb-1">Total Scanned</span>
            <span className="text-lg font-bold font-mono text-gray-900">{total}</span>
          </div>

          <div className="bg-white p-3 rounded border border-gray-300">
            <span className="text-gray-600 block text-[11px] mb-1">Matches Tagged</span>
            <span className="text-lg font-bold font-mono text-emerald-800">{matches}</span>
          </div>

          <div className="bg-white p-3 rounded border border-gray-300">
            <span className="text-gray-600 block text-[11px] mb-1">Scored / Cached</span>
            <div className="flex items-baseline gap-1.5 font-mono text-lg font-bold">
              <span className="text-[#1b2a4a]">{modelCount}</span>
              <span className="text-gray-400 font-normal">/</span>
              <span className="text-gray-700">{cachedCount}</span>
            </div>
          </div>
        </div>

        {/* Fallback Warning Banner */}
        {Boolean(queryWarning || (fallbackCount && fallbackCount > 0)) && (
          <div className="mx-6 my-3 p-3 rounded bg-amber-50 border border-amber-300 text-amber-900 text-xs flex items-start justify-between gap-3">
            <div>
              <div className="font-semibold">
                {queryMatchCount ?? 0} results from search query, {fallbackCount ?? 0} from recent inbox fallback.
              </div>
              <p className="text-[11px] mt-0.5 leading-relaxed">
                Consider updating the optional search query to retrieve more targeted candidates.
              </p>
            </div>
            {onEditQuery && (
              <button
                onClick={onEditQuery}
                className="px-2.5 py-1 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded shrink-0 whitespace-nowrap self-center"
              >
                Edit Query
              </button>
            )}
          </div>
        )}

        {/* Filter Bar & Search */}
        <div className="px-6 py-3 border-b border-gray-200 bg-white flex flex-wrap items-center justify-between gap-3 text-xs">
          <div className="flex flex-wrap items-center gap-1.5">
            {(
              [
                ["all", `All (${total})`],
                ["matches", `Matches (${matches})`],
                ["model", `Scored (${modelCount})`],
                ["cached", `Cached/Ignored (${cachedCount})`],
              ] as const
            ).map(([key, label]) => (
              <button
                key={key}
                onClick={() => setFilter(key)}
                className={`px-2.5 py-1 rounded border font-medium ${
                  filter === key
                    ? "bg-[#1b2a4a] text-white border-[#1b2a4a]"
                    : "bg-white text-gray-700 border-gray-300 hover:bg-gray-50"
                }`}
              >
                {label}
              </button>
            ))}
          </div>

          <div className="relative w-full sm:w-64">
            <SearchIcon className="absolute left-2.5 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-gray-500" />
            <input
              type="text"
              placeholder="Filter report items..."
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded pl-8 pr-3 py-1 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a]"
            />
          </div>
        </div>

        {/* Email Audit List */}
        <div className="flex-1 overflow-y-auto divide-y divide-gray-200 bg-white">
          {filtered.length === 0 ? (
            <div className="py-12 text-center text-xs text-gray-500">
              No items match that filter.
            </div>
          ) : (
            filtered.map((item, idx) => {
              const s = safeSource(item.source);
              const showScore = s !== "cached" && s !== "already-labeled" && s !== "ignored";
              return (
                <div
                  key={item.id + "-" + idx}
                  className="px-6 py-2.5 hover:bg-gray-50 flex items-center justify-between gap-4 text-xs"
                >
                  <div className="flex items-start gap-3 min-w-0 flex-1">
                    <div
                      className={`mt-0.5 shrink-0 w-5 h-5 rounded-full flex items-center justify-center text-[10px] font-bold border ${
                        item.isMatch
                          ? "bg-emerald-50 text-emerald-800 border-emerald-200"
                          : "bg-gray-100 text-gray-500 border-gray-300"
                      }`}
                    >
                      {item.isMatch ? "✓" : "—"}
                    </div>
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center gap-2 mb-0.5">
                        <span className="text-[11px] font-mono text-gray-600 truncate max-w-[240px]">
                          {decodeHtmlEntities(item.sender)}
                        </span>
                        {item.isMatch && (
                          <span className="text-[10px] font-semibold text-emerald-800 bg-emerald-50 border border-emerald-200 px-1.5 rounded">
                            MATCH
                          </span>
                        )}
                      </div>
                      <p className="text-xs text-gray-900 truncate font-medium">
                        {decodeHtmlEntities(item.subject)}
                      </p>
                    </div>
                  </div>

                  <div className="flex items-center gap-2 shrink-0">
                    {getSourceBadge(item.source)}
                    {showScore && (
                      <span
                        className={`px-1.5 py-0.5 rounded text-[10px] font-mono font-medium border ${
                          item.isMatch
                            ? "bg-emerald-50 text-emerald-800 border-emerald-200"
                            : "bg-gray-100 text-gray-700 border-gray-300"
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

        {/* Footer */}
        <div className="px-6 py-3 border-t border-gray-200 bg-gray-50 flex items-center justify-between text-xs text-gray-600">
          <span>Showing {filtered.length} of {total} emails</span>
          <button
            onClick={onClose}
            className="px-4 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded"
          >
            Close
          </button>
        </div>
      </div>
    </div>
  );
}
