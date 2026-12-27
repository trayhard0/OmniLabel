import React, { useState, useEffect, useMemo } from "react";
import type { CachedEmail, SmartLabel } from "../types";
import { fetchCachedEmails, refreshEmailCache } from "../api/client";
import { CloseIcon, SearchIcon, RefreshIcon } from "./Icons";
import { decodeHtmlEntities } from "../utils/format";

interface PickExamplesModalProps {
  isOpen: boolean;
  label: SmartLabel | null;
  onClose: () => void;
  onSave: (labelId: number, exampleEmailIds: string[]) => Promise<void>;
}

export function PickExamplesModal({ isOpen, label, onClose, onSave }: PickExamplesModalProps) {
  const [candidates, setCandidates] = useState<CachedEmail[]>([]);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [search, setSearch] = useState("");
  const [isLoading, setIsLoading] = useState(false);
  const [isRefreshing, setIsRefreshing] = useState(false);
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!isOpen || !label) return;
    setSelectedIds(new Set());
    setSearch("");
    setError(null);
    setIsLoading(true);
    fetchCachedEmails()
      .then((data) => setCandidates(data))
      .catch(() => setCandidates([]))
      .finally(() => setIsLoading(false));
  }, [isOpen, label?.id]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    const list = q
      ? candidates.filter(
          (e) =>
            (e.sender || "").toLowerCase().includes(q) ||
            (e.subject || "").toLowerCase().includes(q) ||
            (e.snippet || "").toLowerCase().includes(q)
        )
      : candidates;
    return list.slice(0, 60);
  }, [candidates, search]);

  if (!isOpen || !label) return null;

  const toggle = (id: string) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const handleLoadFromGmail = async () => {
    setIsRefreshing(true);
    setError(null);
    try {
      const data = await refreshEmailCache(100);
      setCandidates(data);
    } catch (err: any) {
      setError(err.message || "Failed to load emails from Gmail");
    } finally {
      setIsRefreshing(false);
    }
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (selectedIds.size === 0) {
      setError("Pick at least 1 matching email (5–10 recommended).");
      return;
    }
    setIsSaving(true);
    setError(null);
    try {
      await onSave(label.id, Array.from(selectedIds));
      onClose();
    } catch (err: any) {
      setError(err.message || "Failed to train label with examples");
    } finally {
      setIsSaving(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/70 backdrop-blur-xs">
      <div className="relative w-full max-w-xl max-h-[88vh] flex flex-col bg-[#18181b] border border-[#27272a] rounded-xl shadow-2xl p-6 text-[#f4f4f5]">
        <div className="flex items-center justify-between pb-4 border-b border-[#27272a]">
          <div>
            <h2 className="text-sm font-semibold text-white">
              Pick Examples for &ldquo;{label.name}&rdquo;
            </h2>
            <p className="text-[11px] text-[#a1a1aa] mt-0.5">
              Choose 5–10 emails that belong in this label. No tagging happens until you train it.
            </p>
          </div>
          <button
            onClick={onClose}
            className="p-1 text-[#71717a] hover:text-white rounded transition-colors"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        <div className="mt-3 p-2.5 text-[11px] text-[#a1a1aa] bg-[#121214] border border-[#27272a] rounded-md flex items-center justify-between gap-3">
          <span>
            Broad labels work best. You currently have{" "}
            <span className="font-mono text-white">{label.positiveCount}</span> saved examples.
          </span>
          <button
            type="button"
            onClick={handleLoadFromGmail}
            disabled={isRefreshing}
            className="shrink-0 inline-flex items-center gap-1.5 px-2.5 py-1 text-[11px] font-medium text-indigo-300 bg-indigo-500/10 hover:bg-indigo-500/20 border border-indigo-500/30 rounded transition-colors disabled:opacity-50"
          >
            <RefreshIcon className={`w-3 h-3 ${isRefreshing ? "animate-spin" : ""}`} />
            <span>{isRefreshing ? "Loading..." : "Load recent Gmail"}</span>
          </button>
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded-md">
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} className="mt-3 flex flex-col flex-1 min-h-0">
          <div className="flex items-center justify-between mb-1.5 text-[11px]">
            <span className="text-[#a1a1aa]">Candidate emails ({candidates.length} cached)</span>
            <span className="font-mono text-white">{selectedIds.size} / 10 selected</span>
          </div>

          <div className="border border-[#27272a] rounded-md bg-[#121214] flex flex-col flex-1 min-h-[200px] overflow-hidden">
            <div className="relative border-b border-[#27272a]">
              <SearchIcon className="absolute left-2.5 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-[#52525b]" />
              <input
                type="text"
                placeholder="Search by sender, subject, or snippet..."
                value={search}
                onChange={(e) => setSearch(e.target.value)}
                className="w-full bg-transparent pl-8 pr-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none"
              />
            </div>

            <div className="flex-1 overflow-y-auto divide-y divide-[#27272a]/60">
              {isLoading ? (
                <div className="px-4 py-8 text-center text-xs text-[#71717a]">
                  Loading cached emails...
                </div>
              ) : filtered.length === 0 ? (
                <div className="px-4 py-8 text-center text-xs text-[#71717a]">
                  {candidates.length === 0
                    ? "No cached emails yet. Click 'Load recent Gmail' above to pull candidates without tagging anything."
                    : "No cached emails match that search."}
                </div>
              ) : (
                filtered.map((e) => {
                  const checked = selectedIds.has(e.id);
                  const sender = decodeHtmlEntities(
                    (e.sender || "").replace(/<.*?>/, "").trim() || e.sender || "Unknown"
                  );
                  return (
                    <label
                      key={e.id}
                      className={`flex items-start gap-2.5 px-3 py-2.5 cursor-pointer text-xs transition-colors ${
                        checked ? "bg-indigo-500/10" : "hover:bg-[#1c1c1f]"
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={() => toggle(e.id)}
                        className="mt-0.5 accent-indigo-500 shrink-0"
                      />
                      <div className="min-w-0 flex-1">
                        <div className="font-medium text-[#e4e4e7] truncate">{sender}</div>
                        <div className="text-[#a1a1aa] truncate">
                          {decodeHtmlEntities(e.subject || "(No subject)")}
                        </div>
                        {e.snippet && (
                          <div className="text-[11px] text-[#71717a] truncate mt-0.5">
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

          <div className="pt-4 flex justify-end gap-2 border-t border-[#27272a] mt-4">
            <button
              type="button"
              onClick={onClose}
              className="px-3 py-1.5 text-xs text-[#a1a1aa] hover:text-white bg-[#27272a] hover:bg-[#3f3f46] rounded-md transition-colors"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={isSaving || selectedIds.size === 0}
              className="px-4 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-md transition-colors disabled:opacity-50"
            >
              {isSaving ? "Training..." : `Train with ${selectedIds.size} Example${selectedIds.size === 1 ? "" : "s"}`}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
