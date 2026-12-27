import React, { useState, useEffect } from "react";
import type { CreateLabelRequest } from "../types";
import { CloseIcon } from "./Icons";
import { GmailEmailPicker } from "./GmailEmailPicker";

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
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!isOpen) return;
    setSelectedIds(new Set());
    setError(null);
  }, [isOpen]);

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
      setSelectedIds(new Set());
      onClose();
    } catch (err: any) {
      setError(err.message || "Failed to create label");
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-2xl max-h-[90vh] overflow-y-auto bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <h2 className="text-base font-bold text-gray-900">Create Label</h2>
          <button
            onClick={onClose}
            className="p-1 text-gray-500 hover:text-gray-900 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        <div className="mt-3 p-2.5 text-xs text-gray-700 bg-gray-50 border border-gray-200 rounded">
          <span className="font-semibold text-gray-900">Tip:</span> Broad labels work best
          (Job Applications, School, Receipts). You can pick 5–10 live Gmail examples below.
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-800 bg-red-50 border border-red-200 rounded">
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} className="mt-4 space-y-4">
          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Label Name
            </label>
            <input
              type="text"
              placeholder="e.g. Job Applications, School, Newsletters"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a]"
              autoFocus
            />
          </div>

          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Short Description
            </label>
            <textarea
              rows={2}
              placeholder="Describe what belongs in this label."
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a] resize-none"
            />
          </div>

          <div>
            <div className="flex items-center justify-between mb-1">
              <label className="text-xs font-semibold text-gray-700">
                Pick Example Emails (5–10 recommended)
              </label>
              <span className="text-[11px] font-mono text-gray-600">
                {selectedIds.size} / 10 selected
              </span>
            </div>

            <GmailEmailPicker
              isActive={isOpen}
              selectedIds={selectedIds}
              onToggle={toggleExample}
              maxResults={50}
              listMaxHeightClass="max-h-56"
            />
          </div>

          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Optional Gmail Search Query (for faster Add emails scans)
            </label>
            <input
              type="text"
              placeholder="e.g. subject:(application OR interview)"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a] font-mono"
            />
          </div>

          <div className="pt-3 flex justify-end gap-2 border-t border-gray-200">
            <button
              type="button"
              onClick={onClose}
              className="px-3 py-1.5 text-xs font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={isSubmitting}
              className="px-4 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
            >
              {isSubmitting ? "Creating..." : "Create Label"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
