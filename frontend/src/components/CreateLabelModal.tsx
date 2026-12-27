import React, { useState, useEffect, useMemo } from "react";
import type { CreateLabelRequest, CachedEmail } from "../types";
import { fetchCachedEmails } from "../api/client";
import { CloseIcon, PlusIcon, SearchIcon } from "./Icons";
import { decodeHtmlEntities } from "../utils/format";

interface CreateLabelModalProps {
  isOpen: boolean;
  onClose: () => void;
  onCreate: (req: CreateLabelRequest) => Promise<void>;
  existingNames?: string[];
}

export function CreateLabelModal({ isOpen, onClose, onCreate, existingNames }: CreateLabelModalProps) {
  const [name, setName] = useState("");
  const [prompt, setPrompt] = useState("");
  const [gmailQuery, setGmailQuery] = useState("");
  const [cachedEmails, setCachedEmails] = useState<CachedEmail[]>([]);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [exampleSearch, setExampleSearch] = useState("");
  const [isLoadingExamples, setIsLoadingExamples] = useState(false);
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!isOpen) return;
    setIsLoadingExamples(true);
    fetchCachedEmails()
      .then((data) => setCachedEmails(data))
      .catch(() => setCachedEmails([]))
      .finally(() => setIsLoadingExamples(false));
  }, [isOpen]);

  const filteredCandidates = useMemo(() => {
    const q = exampleSearch.trim().toLowerCase();
    const list = q
      ? cachedEmails.filter(
          (e) =>
            (e.sender || "").toLowerCase().includes(q) ||
            (e.subject || "").toLowerCase().includes(q) ||
            (e.snippet || "").toLowerCase().includes(q)
        )
      : cachedEmails;
    return list.slice(0, 40);
  }, [cachedEmails, exampleSearch]);

  if (!isOpen) return null;

  const toggleExample = (id: string) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = name.trim();
    if (!trimmed) {
      setError("Please enter a name for the label.");
      return;
    }
    if (existingNames && existingNames.some((n) => n.trim().toLowerCase() === trimmed.toLowerCase())) {
      setError(`A label named "${trimmed}" already exists. Please choose a unique name.`);
      return;
    }
    setIsSubmitting(true);
    setError(null);
    try {
      await onCreate({
        name: trimmed,
        prompt: prompt.trim() || trimmed,
        gmailQuery: gmailQuery.trim() || undefined,
        exampleEmailIds: selectedIds.size > 0 ? Array.from(selectedIds) : undefined,
      });
      setName("");
      setPrompt("");
      setGmailQuery("");
      setExampleSearch("");
      setSelectedIds(new Set());
      onClose();
    } catch (err: any) {
      setError(err.message || "Failed to create label");
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-xs">
      <div className="relative w-full max-w-lg max-h-[90vh] overflow-y-auto bg-[#18181b] border border-[#27272a] rounded-xl shadow-2xl p-6 text-[#f4f4f5]">
        {/* Header */}
        <div className="flex items-center justify-between pb-4 border-b border-[#27272a]">
          <div className="flex items-center gap-2">
            <div className="p-1.5 rounded-md bg-indigo-500/10 text-indigo-400">
              <PlusIcon className="w-4 h-4" />
            </div>
            <h2 className="text-sm font-semibold text-white">Create Smart Label</h2>
          </div>
          <button
            onClick={onClose}
            className="p-1 text-[#71717a] hover:text-white rounded transition-colors"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {/* Broad-label guidance */}
        <div className="mt-3 p-2.5 text-[11px] text-[#a1a1aa] bg-[#121214] border border-[#27272a] rounded-md leading-relaxed">
          <span className="font-semibold text-[#e4e4e7]">Tip:</span> Broad labels work best (for example:{" "}
          <span className="text-white">Job Applications</span>, <span className="text-white">School</span>,{" "}
          <span className="text-white">Promotional Emails</span>). Very narrow splits inside the same sender
          are harder to separate until you confirm more examples.
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded-md">
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} className="mt-4 space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              Label Name (few words; created in Gmail on first sync)
            </label>
            <input
              type="text"
              placeholder="e.g. Job Applications, School, Newsletters"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500"
              autoFocus
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              Short description (used for zero-shot fallback before examples are trained)
            </label>
            <textarea
              rows={2}
              placeholder="Describe what belongs here in a few words."
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500 resize-none"
            />
          </div>

          {/* Seed example picker (5-10 recommended) */}
          <div>
            <div className="flex items-center justify-between mb-1">
              <label className="text-xs font-medium text-[#a1a1aa]">
                Pick Example Emails (5–10 recommended)
              </label>
              <span className="text-[11px] font-mono text-[#a1a1aa]">
                {selectedIds.size} / 10 selected
              </span>
            </div>

            {cachedEmails.length > 0 ? (
              <div className="border border-[#27272a] rounded-md bg-[#121214] overflow-hidden">
                <div className="relative border-b border-[#27272a]">
                  <SearchIcon className="absolute left-2.5 top-1/2 -translate-y-1/2 w-3.5 h-3.5 text-[#52525b]" />
                  <input
                    type="text"
                    placeholder="Filter cached emails by sender or subject..."
                    value={exampleSearch}
                    onChange={(e) => setExampleSearch(e.target.value)}
                    className="w-full bg-transparent pl-8 pr-3 py-1.5 text-[11px] text-white placeholder-[#52525b] focus:outline-none"
                  />
                </div>
                <div className="max-h-44 overflow-y-auto divide-y divide-[#27272a]/60">
                  {filteredCandidates.map((e) => {
                    const checked = selectedIds.has(e.id);
                    const sender = decodeHtmlEntities((e.sender || "").replace(/<.*?>/, "").trim() || e.sender || "Unknown");
                    return (
                      <label
                        key={e.id}
                        className={`flex items-start gap-2.5 px-3 py-2 cursor-pointer text-[11px] transition-colors ${
                          checked ? "bg-indigo-500/10" : "hover:bg-[#1c1c1f]"
                        }`}
                      >
                        <input
                          type="checkbox"
                          checked={checked}
                          onChange={() => toggleExample(e.id)}
                          className="mt-0.5 accent-indigo-500 shrink-0"
                        />
                        <div className="min-w-0 flex-1">
                          <div className="font-medium text-[#e4e4e7] truncate">{sender}</div>
                          <div className="text-[#a1a1aa] truncate">
                            {decodeHtmlEntities(e.subject || "(No subject)")}
                          </div>
                        </div>
                      </label>
                    );
                  })}
                  {filteredCandidates.length === 0 && (
                    <div className="px-3 py-4 text-center text-[11px] text-[#52525b]">
                      No cached emails match that filter.
                    </div>
                  )}
                </div>
              </div>
            ) : (
              <div className="p-2.5 text-[11px] text-[#71717a] bg-[#121214] border border-dashed border-[#27272a] rounded-md">
                {isLoadingExamples
                  ? "Loading cached emails..."
                  : "No cached emails yet. Run a sync first, or create the label now and confirm examples as they appear."}
              </div>
            )}
          </div>

          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              Optional Gmail Search Query (for faster initial candidate scan)
            </label>
            <input
              type="text"
              placeholder="e.g. subject:(application OR interview)"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500 font-mono"
            />
          </div>

          <div className="pt-2 flex justify-end gap-2 border-t border-[#27272a]">
            <button
              type="button"
              onClick={onClose}
              className="px-3 py-1.5 text-xs text-[#a1a1aa] hover:text-white bg-[#27272a] hover:bg-[#3f3f46] rounded-md transition-colors"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={isSubmitting}
              className="px-4 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-md transition-colors disabled:opacity-50"
            >
              {isSubmitting ? "Creating..." : "Create Label"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
