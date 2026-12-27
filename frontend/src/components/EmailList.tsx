import React, { useState, useMemo, useEffect } from "react";
import type { LabeledEmail } from "../types";
import { EmailCard } from "./EmailCard";
import { SearchIcon } from "./Icons";

const PAGE_SIZE = 50;

interface EmailListProps {
  emails: LabeledEmail[];
  onUntag: (messageId: string) => void;
  onConfirm?: (messageId: string) => void;
  onClearAll?: () => void;
  onDeleteLabel?: () => void;
  onViewAudit?: () => void;
  hasAudit?: boolean;
  isSyncing: boolean;
  isUntrained?: boolean;
  onSync: (maxCandidates?: number) => void;
  onPickExamples?: () => void;
  labelName: string;
}

export function EmailList({
  emails,
  onUntag,
  onConfirm,
  onClearAll,
  onDeleteLabel,
  onViewAudit,
  hasAudit,
  isSyncing,
  isUntrained = false,
  onSync,
  onPickExamples,
  labelName,
}: EmailListProps) {
  const [search, setSearch] = useState("");
  const [untaggingId, setUntaggingId] = useState<string | null>(null);
  const [confirmingId, setConfirmingId] = useState<string | null>(null);
  const [showUnverifiedOnly, setShowUnverifiedOnly] = useState(false);
  const [currentPage, setCurrentPage] = useState(1);

  const filteredEmails = useMemo(() => {
    let base = emails;
    if (showUnverifiedOnly) {
      base = base.filter((e) => !e.isExample && !e.isUserCorrected);
    }
    if (!search.trim()) return base;
    const q = search.toLowerCase();
    return base.filter(
      (e) =>
        e.sender.toLowerCase().includes(q) ||
        e.subject.toLowerCase().includes(q) ||
        e.snippet.toLowerCase().includes(q)
    );
  }, [emails, search, showUnverifiedOnly]);

  // Reset to page 1 whenever category or search filter changes
  useEffect(() => {
    setCurrentPage(1);
  }, [labelName, search]);

  // 50 emails per page pagination logic
  const totalPages = Math.max(1, Math.ceil(filteredEmails.length / PAGE_SIZE));
  const safePage = Math.min(currentPage, totalPages);
  const startIndex = (safePage - 1) * PAGE_SIZE;
  const endIndex = Math.min(startIndex + PAGE_SIZE, filteredEmails.length);
  const paginatedEmails = useMemo(() => {
    return filteredEmails.slice(startIndex, endIndex);
  }, [filteredEmails, startIndex, endIndex]);

  const handleUntag = async (messageId: string) => {
    setUntaggingId(messageId);
    try {
      await onUntag(messageId);
    } finally {
      setUntaggingId(null);
    }
  };

  const handleConfirm = async (messageId: string) => {
    if (!onConfirm) return;
    setConfirmingId(messageId);
    try {
      await onConfirm(messageId);
    } finally {
      setConfirmingId(null);
    }
  };

  const handlePageChange = (newPage: number) => {
    setCurrentPage(newPage);
    window.scrollTo({ top: 0, behavior: "smooth" });
  };

  return (
    <div className="space-y-4">
      {/* Subheader Toolbar */}
      <div className="flex items-center justify-between gap-4 pb-2">
        {/* Search Input (searches all emails in category) */}
        <div className="relative flex-1 max-w-md">
          <SearchIcon className="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[#71717a]" />
          <input
            type="text"
            placeholder={`Search all ${emails.length} ${labelName.toLowerCase()} emails...`}
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            className="w-full bg-[#18181b] border border-[#27272a] rounded-md pl-9 pr-3 py-1.5 text-xs text-[#e4e4e7] placeholder-[#71717a] focus:outline-none focus:border-[#52525b] transition-colors"
          />
        </div>

        <div className="flex items-center gap-3">
          <button
            onClick={() => setShowUnverifiedOnly((v) => !v)}
            className={`text-xs px-2.5 py-1 rounded border transition-colors ${
              showUnverifiedOnly
                ? "text-indigo-300 bg-indigo-500/15 border-indigo-500/40"
                : "text-[#a1a1aa] hover:text-white bg-[#18181b] border-[#27272a]"
            }`}
            title="Show only unconfirmed matches for quick review / cleanup"
          >
            Needs review
          </button>

          <div className="text-xs text-[#71717a] flex items-center gap-1.5">
            <span>
              Showing {filteredEmails.length > 0 ? `${startIndex + 1}–${endIndex}` : 0} of {filteredEmails.length}
              {search && ` (filtered from ${emails.length})`}
            </span>
          </div>

          {hasAudit && onViewAudit && (
            <button
              onClick={onViewAudit}
              className="text-xs px-2.5 py-1 text-indigo-400 hover:text-indigo-300 hover:bg-indigo-500/10 border border-indigo-500/20 rounded transition-colors flex items-center gap-1.5"
              title="View latency breakdown and classification audit of last sync"
            >
              <span>📊</span>
              <span>Sync Audit</span>
            </button>
          )}

          {emails.length > 0 && onClearAll && (
            <button
              onClick={onClearAll}
              disabled={isSyncing}
              className="text-xs px-2.5 py-1 text-amber-400 hover:text-amber-300 hover:bg-amber-500/10 border border-amber-500/20 rounded transition-colors disabled:opacity-40"
              title="Remove all labeled emails and strip this label in Gmail"
            >
              Clear All
            </button>
          )}

          {onDeleteLabel && (
            <button
              onClick={onDeleteLabel}
              disabled={isSyncing}
              className="text-xs px-2.5 py-1 text-[#71717a] hover:text-red-400 hover:bg-red-500/10 border border-[#27272a] rounded transition-colors disabled:opacity-40"
              title="Stop tracking this category and remove this smart label"
            >
              Stop Tracking
            </button>
          )}
        </div>
      </div>

      {/* Email Stream */}
      {filteredEmails.length === 0 ? (
        <div className="text-center py-16 px-4 border border-dashed border-[#27272a] rounded-lg bg-[#141416]">
          <div className="text-sm font-medium text-[#a1a1aa] mb-1">
            {search ? "No matching emails found" : `No emails labeled as "${labelName}" yet`}
          </div>
          <p className="text-xs text-[#71717a] max-w-sm mx-auto mb-4">
            {search
              ? "Try adjusting your search keywords."
              : "Sync your Gmail to search past emails and classify incoming ones automatically."}
          </p>
          {!search && isUntrained && onPickExamples ? (
            <button
              onClick={onPickExamples}
              className="inline-flex items-center gap-2 px-3 py-1.5 text-xs font-medium text-white bg-amber-600 hover:bg-amber-500 rounded-md transition-colors"
            >
              Pick Examples (5–10)
            </button>
          ) : !search ? (
            <button
              onClick={() => onSync(100)}
              disabled={isSyncing}
              className="inline-flex items-center gap-2 px-3 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-md transition-colors disabled:opacity-50"
            >
              {isSyncing ? "Scanning Gmail..." : "Scan & Label Gmail"}
            </button>
          ) : null}
        </div>
      ) : (
        <>
          <div className="grid gap-2.5">
            {paginatedEmails.map((email) => (
              <EmailCard
                key={email.id}
                email={email}
                onUntag={handleUntag}
                onConfirm={onConfirm ? handleConfirm : undefined}
                isUntagging={untaggingId === email.id}
                isConfirming={confirmingId === email.id}
              />
            ))}
          </div>

          {/* Bottom Pagination Controls */}
          {totalPages > 1 && (
            <div className="flex items-center justify-between border-t border-[#27272a] pt-4 mt-6">
              <div className="text-xs text-[#71717a]">
                Page <span className="text-[#e4e4e7] font-medium">{safePage}</span> of{" "}
                <span className="text-[#e4e4e7] font-medium">{totalPages}</span>
                <span className="ml-2 text-[#52525b]">
                  ({startIndex + 1}–{endIndex} of {filteredEmails.length} emails)
                </span>
              </div>

              <div className="flex items-center gap-1.5">
                <button
                  onClick={() => handlePageChange(Math.max(1, safePage - 1))}
                  disabled={safePage <= 1}
                  className="px-3 py-1.5 text-xs font-medium bg-[#18181b] hover:bg-[#27272a] border border-[#27272a] hover:border-[#3f3f46] text-[#e4e4e7] rounded-md transition-colors disabled:opacity-30 disabled:pointer-events-none flex items-center gap-1"
                >
                  <span>←</span>
                  <span>Previous</span>
                </button>

                {/* Page number buttons */}
                <div className="flex items-center gap-1 px-1">
                  {Array.from({ length: totalPages }, (_, i) => i + 1)
                    .filter((p) => p === 1 || p === totalPages || Math.abs(p - safePage) <= 1)
                    .map((p, idx, arr) => {
                      const prev = arr[idx - 1];
                      const showEllipsis = prev && p - prev > 1;
                      return (
                        <React.Fragment key={p}>
                          {showEllipsis && <span className="text-xs text-[#52525b] px-1">...</span>}
                          <button
                            onClick={() => handlePageChange(p)}
                            className={`w-7 h-7 text-xs rounded font-medium transition-colors ${
                              p === safePage
                                ? "bg-indigo-600 text-white"
                                : "bg-[#18181b] text-[#a1a1aa] hover:text-[#e4e4e7] hover:bg-[#27272a] border border-[#27272a]"
                            }`}
                          >
                            {p}
                          </button>
                        </React.Fragment>
                      );
                    })}
                </div>

                <button
                  onClick={() => handlePageChange(Math.min(totalPages, safePage + 1))}
                  disabled={safePage >= totalPages}
                  className="px-3 py-1.5 text-xs font-medium bg-[#18181b] hover:bg-[#27272a] border border-[#27272a] hover:border-[#3f3f46] text-[#e4e4e7] rounded-md transition-colors disabled:opacity-30 disabled:pointer-events-none flex items-center gap-1"
                >
                  <span>Next</span>
                  <span>→</span>
                </button>
              </div>
            </div>
          )}
        </>
      )}
    </div>
  );
}

