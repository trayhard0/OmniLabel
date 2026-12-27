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
  onViewAudit?: () => void;
  hasAudit?: boolean;
  isSyncing: boolean;
  isUntrained?: boolean;
  onAddEmails: (maxCandidates?: number) => void;
  onPickExamples?: () => void;
  labelName: string;
}

export function EmailList({
  emails,
  onUntag,
  onConfirm,
  onClearAll,
  onViewAudit,
  hasAudit,
  isSyncing,
  isUntrained = false,
  onAddEmails,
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

  useEffect(() => {
    setCurrentPage(1);
  }, [labelName, search, showUnverifiedOnly]);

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
    <div className="space-y-3">
      {/* Toolbar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="relative flex-1 min-w-[220px] max-w-md">
          <SearchIcon className="absolute left-3 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-gray-500" />
          <input
            type="text"
            placeholder={`Filter ${emails.length} ${labelName.toLowerCase()} emails...`}
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            className="w-full bg-white border border-gray-300 rounded pl-8 pr-3 py-1.5 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a]"
          />
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <button
            onClick={() => setShowUnverifiedOnly((v) => !v)}
            className={`text-xs px-2.5 py-1 rounded border font-medium ${
              showUnverifiedOnly
                ? "text-white bg-[#1b2a4a] border-[#1b2a4a]"
                : "text-gray-700 bg-white border-gray-300 hover:bg-gray-50"
            }`}
            title="Show only unconfirmed matches for quick review"
          >
            Needs review
          </button>

          <span className="text-xs text-gray-600">
            {filteredEmails.length > 0 ? `${startIndex + 1}–${endIndex}` : 0} of {filteredEmails.length}
            {search && ` (from ${emails.length})`}
          </span>

          {hasAudit && onViewAudit && (
            <button
              onClick={onViewAudit}
              className="text-xs px-2.5 py-1 text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded font-medium"
              title="View breakdown of the last Add emails run"
            >
              Last Run
            </button>
          )}

          {emails.length > 0 && onClearAll && (
            <button
              onClick={onClearAll}
              disabled={isSyncing}
              className="text-xs px-2.5 py-1 text-amber-900 bg-amber-50 hover:bg-amber-100 border border-amber-300 rounded font-medium disabled:opacity-40"
              title="Remove all labeled emails and strip this label in Gmail"
            >
              Clear All
            </button>
          )}
        </div>
      </div>

      {/* Email Stream */}
      {filteredEmails.length === 0 ? (
        <div className="text-center py-14 px-4 border border-gray-300 rounded-md bg-white">
          <div className="text-sm font-semibold text-gray-900 mb-1">
            {search ? "No matching emails found" : `No emails labeled as "${labelName}" yet`}
          </div>
          <p className="text-xs text-gray-600 max-w-sm mx-auto mb-4">
            {search
              ? "Try adjusting your filter keywords."
              : "Use Add emails to scan recent Gmail messages and tag matching ones."}
          </p>
          {!search && isUntrained && onPickExamples ? (
            <button
              onClick={onPickExamples}
              className="inline-flex items-center px-3.5 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded"
            >
              Pick Examples (5–10)
            </button>
          ) : !search ? (
            <button
              onClick={() => onAddEmails(100)}
              disabled={isSyncing}
              className="inline-flex items-center px-3.5 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
            >
              {isSyncing ? "Scanning Gmail..." : "Add emails"}
            </button>
          ) : null}
        </div>
      ) : (
        <>
          <div className="grid gap-2">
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

          {totalPages > 1 && (
            <div className="flex flex-wrap items-center justify-between gap-2 bg-white border border-gray-300 rounded-md px-4 py-3 mt-4">
              <div className="text-xs text-gray-600">
                Page <span className="text-gray-900 font-semibold">{safePage}</span> of{" "}
                <span className="text-gray-900 font-semibold">{totalPages}</span>
                <span className="ml-2 text-gray-500">
                  ({startIndex + 1}–{endIndex} of {filteredEmails.length})
                </span>
              </div>

              <div className="flex items-center gap-1.5">
                <button
                  onClick={() => handlePageChange(Math.max(1, safePage - 1))}
                  disabled={safePage <= 1}
                  className="px-3 py-1 text-xs font-medium bg-white hover:bg-gray-50 border border-gray-300 text-gray-800 rounded disabled:opacity-40"
                >
                  Previous
                </button>

                <div className="flex items-center gap-1">
                  {Array.from({ length: totalPages }, (_, i) => i + 1)
                    .filter((p) => p === 1 || p === totalPages || Math.abs(p - safePage) <= 1)
                    .map((p, idx, arr) => {
                      const prev = arr[idx - 1];
                      const showEllipsis = prev && p - prev > 1;
                      return (
                        <React.Fragment key={p}>
                          {showEllipsis && <span className="text-xs text-gray-400 px-1">…</span>}
                          <button
                            onClick={() => handlePageChange(p)}
                            className={`w-7 h-7 text-xs rounded font-medium border ${
                              p === safePage
                                ? "bg-[#1b2a4a] text-white border-[#1b2a4a]"
                                : "bg-white text-gray-700 hover:bg-gray-50 border-gray-300"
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
                  className="px-3 py-1 text-xs font-medium bg-white hover:bg-gray-50 border border-gray-300 text-gray-800 rounded disabled:opacity-40"
                >
                  Next
                </button>
              </div>
            </div>
          )}
        </>
      )}
    </div>
  );
}
