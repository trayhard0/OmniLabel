import React, { useState, useEffect } from "react";
import type { CreateLabelRequest } from "../types";
import { useEscape } from "../utils/useEscape";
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

  useEscape(isOpen && !isSubmitting, onClose);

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
    <div role="dialog" aria-modal="true" className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-2xl max-h-[90vh] overflow-y-auto bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <h2 className="text-base font-bold text-gray-900">New label</h2>
          <button
            type="button"
            aria-label="Close"
            onClick={onClose}
            className="p-1 text-gray-500 hover:text-gray-900 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-sm text-red-800 bg-red-50 border border-red-200 rounded">
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} className="mt-4 space-y-4">
          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Name
            </label>
            <input
              type="text"
              placeholder="e.g. Job Applications, School, Newsletters"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a]"
              autoFocus
            />
          </div>

          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Description <span className="font-normal text-gray-500">(optional, a note for yourself)</span>
            </label>
            <textarea
              rows={2}
              placeholder="What belongs in this label?"
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a] resize-none"
            />
          </div>

          <div>
            <h3 className="text-sm font-semibold text-gray-700 mb-1">Example emails that belong here</h3>
            <GmailEmailPicker
              isActive={isOpen}
              selectedIds={selectedIds}
              onToggle={toggleExample}
              maxResults={50}
              listMaxHeightClass="max-h-56"
            />
          </div>

          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Gmail search <span className="font-normal text-gray-500">(optional, tells Add emails where to look first)</span>
            </label>
            <input
              type="text"
              placeholder="e.g. subject:(application OR interview)"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 placeholder-gray-400 focus:outline-none focus:border-[#1b2a4a] font-mono"
            />
          </div>

          <div className="pt-3 flex justify-end gap-2 border-t border-gray-200">
            <button
              type="button"
              onClick={onClose}
              className="px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={isSubmitting}
              className="px-4 py-1.5 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
            >
              {isSubmitting ? "Creating..." : "Create label"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
