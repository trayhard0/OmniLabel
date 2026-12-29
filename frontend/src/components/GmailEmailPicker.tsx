import React, { useState, useEffect, useCallback, useRef } from "react";
import type { CachedEmail } from "../types";
import { fetchPickerEmails } from "../api/client";
import { SearchIcon, RefreshIcon, CloseIcon } from "./Icons";
import { decodeHtmlEntities, formatEmailDate } from "../utils/format";

interface GmailEmailPickerProps {
  isActive: boolean;
  selectedIds: Set<string>;
  onToggle: (id: string) => void;
  maxResults?: number;
  listMaxHeightClass?: string;
  initialQuery?: string;
}

export function GmailEmailPicker({
  isActive,
  selectedIds,
  onToggle,
  maxResults = 50,
  listMaxHeightClass = "max-h-80",
  initialQuery = "",
}: GmailEmailPickerProps) {
  const [emails, setEmails] = useState<CachedEmail[]>([]);
  const [queryInput, setQueryInput] = useState(initialQuery);
  const [appliedQuery, setAppliedQuery] = useState(initialQuery);
  const [source, setSource] = useState<"gmail-live" | "cache-fallback" | null>(null);
  const [warning, setWarning] = useState<string | null>(null);
  const [isLoading, setIsLoading] = useState(false);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const requestIdRef = useRef(0);
  const debounceRef = useRef<number | null>(null);

  const loadEmails = useCallback(
    async (q: string) => {
      const reqId = ++requestIdRef.current;
      setIsLoading(true);
      setFetchError(null);
      try {
        const res = await fetchPickerEmails(q, maxResults);
        if (reqId !== requestIdRef.current) return;
        setEmails(res.emails || []);
        setSource(res.source);
        setWarning(res.warning || null);
        setAppliedQuery(res.query || "");
      } catch (err: any) {
        if (reqId !== requestIdRef.current) return;
        setEmails([]);
        setSource(null);
        setWarning(null);
        setFetchError(err.message || "Failed to load emails from Gmail");
      } finally {
        if (reqId === requestIdRef.current) {
          setIsLoading(false);
        }
      }
    },
    [maxResults]
  );

  // Fetch live recent Gmail emails every time the picker opens
  useEffect(() => {
    if (!isActive) return;
    setQueryInput(initialQuery);
    setAppliedQuery(initialQuery);
    loadEmails(initialQuery);
    return () => {
      if (debounceRef.current) {
        window.clearTimeout(debounceRef.current);
        debounceRef.current = null;
      }
    };
  }, [isActive, initialQuery, loadEmails]);

  const handleInputChange = (value: string) => {
    setQueryInput(value);
    if (debounceRef.current) {
      window.clearTimeout(debounceRef.current);
    }
    debounceRef.current = window.setTimeout(() => {
      loadEmails(value);
    }, 450);
  };

  const handleSearchSubmit = () => {
    if (debounceRef.current) {
      window.clearTimeout(debounceRef.current);
      debounceRef.current = null;
    }
    loadEmails(queryInput);
  };

  const handleClearSearch = () => {
    if (debounceRef.current) {
      window.clearTimeout(debounceRef.current);
      debounceRef.current = null;
    }
    setQueryInput("");
    loadEmails("");
  };

  return (
    <div className="flex flex-col min-h-0">
      {/* Search Bar (queries Gmail live using q) */}
      <div className="flex items-center gap-2 mb-2">
        <div className="relative flex-1">
          <SearchIcon className="absolute left-2.5 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-gray-500" />
          <input
            type="text"
            placeholder="Search Gmail (e.g. job applications, from:linkedin, subject:interview)"
            value={queryInput}
            onChange={(e) => handleInputChange(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") {
                e.preventDefault();
                handleSearchSubmit();
              }
            }}
            className="w-full bg-white border border-gray-300 rounded pl-8 pr-7 py-1.5 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a]"
          />
          {queryInput && (
            <button
              type="button"
              onClick={handleClearSearch}
              title="Clear search"
              className="absolute right-2 top-1/2 -translate-y-1/2 text-gray-400 hover:text-gray-700"
            >
              <CloseIcon className="w-3.5 h-3.5" />
            </button>
          )}
        </div>
        <button
          type="button"
          onClick={handleSearchSubmit}
          disabled={isLoading}
          className="px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50 shrink-0"
        >
          Search
        </button>
        <button
          type="button"
          onClick={() => loadEmails(queryInput)}
          disabled={isLoading}
          title="Refresh live from Gmail"
          className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50 shrink-0"
        >
          <RefreshIcon className={`w-3.5 h-3.5 ${isLoading ? "animate-spin" : ""}`} />
          <span className="hidden sm:inline">Refresh</span>
        </button>
      </div>

      {/* Source Status Line */}
      <div className="flex flex-wrap items-center justify-between gap-2 mb-2 text-[11px]">
        <div className="flex items-center gap-2 min-w-0">
          {isLoading ? (
            <span className="text-gray-600">Loading live from Gmail...</span>
          ) : source === "gmail-live" ? (
            <span className="inline-flex items-center gap-1.5 text-gray-700">
              <span className="px-1.5 py-0.5 rounded bg-emerald-50 text-emerald-800 border border-emerald-200 font-medium">
                Live Gmail
              </span>
              <span>
                {appliedQuery
                  ? `${emails.length} match${emails.length === 1 ? "" : "es"} for "${appliedQuery}" · newest first`
                  : `${emails.length} recent email${emails.length === 1 ? "" : "s"} · newest first`}
              </span>
            </span>
          ) : source === "cache-fallback" ? (
            <span className="inline-flex items-center gap-1.5 text-amber-900">
              <span className="px-1.5 py-0.5 rounded bg-amber-50 text-amber-900 border border-amber-300 font-medium">
                Cache fallback
              </span>
              <span>{emails.length} cached result{emails.length === 1 ? "" : "s"} · newest first</span>
            </span>
          ) : null}
        </div>
        <span className="font-mono text-gray-700 shrink-0">{selectedIds.size} selected</span>
      </div>

      {warning && (
        <div className="mb-2 p-2 text-[11px] text-amber-900 bg-amber-50 border border-amber-300 rounded">
          {warning}
        </div>
      )}

      {fetchError && (
        <div className="mb-2 p-2 text-[11px] text-red-800 bg-red-50 border border-red-200 rounded">
          {fetchError}
        </div>
      )}

      {/* Email Rows */}
      <div className={`border border-gray-300 rounded bg-white overflow-y-auto divide-y divide-gray-200 ${listMaxHeightClass}`}>
        {isLoading && emails.length === 0 ? (
          <div className="px-4 py-8 text-center text-xs text-gray-500">
            Fetching recent emails from Gmail...
          </div>
        ) : emails.length === 0 ? (
          <div className="px-4 py-8 text-center text-xs text-gray-500">
            {appliedQuery
              ? `No Gmail messages found for "${appliedQuery}". Try another query.`
              : "No Gmail messages returned. Click Refresh to try again."}
          </div>
        ) : (
          emails.map((e) => {
            const checked = selectedIds.has(e.id);
            const sender = decodeHtmlEntities(
              (e.sender || "").replace(/<.*?>/, "").trim() || e.sender || "Unknown"
            );
            const dateStr = formatEmailDate(e.emailDate);
            return (
              <label
                key={e.id}
                className={`flex items-start gap-2.5 px-3 py-2 cursor-pointer text-xs ${
                  checked ? "bg-slate-100" : "hover:bg-gray-50"
                }`}
              >
                <input
                  type="checkbox"
                  checked={checked}
                  onChange={() => onToggle(e.id)}
                  className="mt-0.5 accent-[#1b2a4a] shrink-0"
                />
                <div className="min-w-0 flex-1">
                  <div className="flex items-baseline justify-between gap-3">
                    <span className="font-semibold text-gray-900 truncate">{sender}</span>
                    <span className="text-[11px] text-gray-500 font-mono whitespace-nowrap shrink-0">
                      {dateStr}
                    </span>
                  </div>
                  <div className="text-gray-800 truncate">
                    {decodeHtmlEntities(e.subject || "(No subject)")}
                  </div>
                  {e.snippet && (
                    <div className="text-[11px] text-gray-500 truncate mt-0.5">
                      {decodeHtmlEntities(e.snippet)}
                    </div>
                  )}
                </div>
              </label>
            );
          })
        )}
      </div>
    </div>
  );
}
