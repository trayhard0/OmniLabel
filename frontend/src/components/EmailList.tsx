import React, { useState, useMemo, useEffect } from "react";
import type { LabeledEmail } from "../types";
import { EmailCard } from "./EmailCard";
import { SearchIcon } from "./Icons";

const PAGE_SIZE = 50;

interface EmailListProps {
  emails: LabeledEmail[];
  onUntag: (messageId: string) => void;
  onConfirm?: (messageId: string) => void;
  onViewAudit?: () => void;
  onRecheck?: () => void;
  hasAudit?: boolean;
  isLoading: boolean;
  labelName: string;
}

export function EmailList({
  emails,
  onUntag,
  onConfirm,
  onViewAudit,
  onRecheck,
  hasAudit,
  isLoading,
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

  useEffect(() => {
    setSearch("");
    setShowUnverifiedOnly(false);
  }, [labelName]);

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

  const unconfirmedCount = emails.filter((e) => !e.isExample && !e.isUserCorrected).length;

  const handlePageChange = (newPage: number) => {
    setCurrentPage(newPage);
    window.scrollTo({ top: 0, behavior: "smooth" });
  };

  if (emails.length === 0) {
    return (
      <div className="text-center py-10 px-4 border border-gray-300 rounded-md bg-white text-sm text-gray-600">
        {isLoading ? "Loading emails..." : `No emails here yet. Use Add emails to scan your recent mail.`}
      </div>
    );
  }

  return (
    <div className="space-y-3">
      {/* Toolbar */}
      <div className="flex flex-wrap items-center gap-2">
        <h2 className="text-base font-bold text-gray-900 mr-auto">
          Labeled emails <span className="font-normal text-gray-500">({emails.length})</span>
        </h2>

        {hasAudit && onViewAudit && (
          <button onClick={onViewAudit} className="px-2 py-1.5 text-sm text-gray-700 hover:text-gray-900 hover:underline">
            Last scan
          </button>
        )}
        {onRecheck && (
          <button
            onClick={onRecheck}
            title="Score your emails again with what this label has learned since"
            className="text-sm px-3 py-1.5 rounded border text-gray-700 bg-white border-gray-300 hover:bg-gray-50"
          >
            Re-check emails
          </button>
        )}
        {(unconfirmedCount > 0 || showUnverifiedOnly) && (
          <button
            onClick={() => setShowUnverifiedOnly((v) => !v)}
            aria-pressed={showUnverifiedOnly}
            title="Show only emails you have not checked yet"
            className={`text-sm px-3 py-1.5 rounded border ${
              showUnverifiedOnly
                ? "text-white bg-[#1b2a4a] border-[#1b2a4a]"
                : "text-gray-700 bg-white border-gray-300 hover:bg-gray-50"
            }`}
          >
            Unconfirmed ({unconfirmedCount})
          </button>
        )}
        <div className="relative w-full sm:w-60">
          <SearchIcon className="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-gray-500" />
          <input
            type="text"
            aria-label={`Search emails in ${labelName}`}
            placeholder="Search these emails"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            className="w-full bg-white border border-gray-300 rounded pl-9 pr-3 py-1.5 text-sm text-gray-900 placeholder-gray-500 focus:outline-none focus:border-[#1b2a4a]"
          />
        </div>
      </div>

      {/* Email Stream */}
      {filteredEmails.length === 0 ? (
        <div className="text-center py-10 px-4 border border-gray-300 rounded-md bg-white text-sm text-gray-600">
          {search ? `No emails match "${search}".` : "You have checked every email here."}
        </div>
      ) : (
        <>
          <ul className="bg-white border border-gray-300 rounded-md divide-y divide-gray-200 overflow-hidden">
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
          </ul>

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
