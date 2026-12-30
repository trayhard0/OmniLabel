import React, { useState, useEffect } from "react";
import type { SmartLabel } from "../types";
import { useEscape } from "../utils/useEscape";
import { CloseIcon } from "./Icons";
import { GmailEmailPicker } from "./GmailEmailPicker";

interface PickExamplesModalProps {
  isOpen: boolean;
  label: SmartLabel | null;
  onClose: () => void;
  onSave: (labelId: number, exampleEmailIds: string[]) => Promise<void>;
}

export function PickExamplesModal({ isOpen, label, onClose, onSave }: PickExamplesModalProps) {
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEscape(isOpen && !isSaving, onClose);

  useEffect(() => {
    if (!isOpen || !label) return;
    setSelectedIds(new Set());
    setError(null);
  }, [isOpen, label?.id]);

  if (!isOpen || !label) return null;

  const toggle = (id: string) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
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
    <div role="dialog" aria-modal="true" className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-2xl max-h-[88vh] flex flex-col bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-start justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 className="text-base font-bold text-gray-900">
              Pick examples for &ldquo;{label.name}&rdquo;
            </h2>
            <p className="text-sm text-gray-600 mt-0.5">
              Tick 5–10 emails that belong here, as varied as you can.
              {label.positiveCount > 0 && ` It already has ${label.positiveCount}.`}
            </p>
          </div>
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

        <form onSubmit={handleSubmit} className="mt-4 flex flex-col flex-1 min-h-0">
          <GmailEmailPicker
            isActive={isOpen}
            selectedIds={selectedIds}
            onToggle={toggle}
            maxResults={50}
            initialQuery={label.gmailQuery || ""}
            listMaxHeightClass="max-h-96"
          />

          <div className="pt-4 flex items-center justify-end gap-2 border-t border-gray-200 mt-4">
            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={onClose}
                className="px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
              >
                Cancel
              </button>
              <button
                type="submit"
                disabled={isSaving || selectedIds.size === 0}
                className="px-4 py-1.5 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
              >
                {isSaving
                  ? "Learning..."
                  : selectedIds.size === 0
                    ? "Use as examples"
                    : `Use ${selectedIds.size} example${selectedIds.size === 1 ? "" : "s"}`}
              </button>
            </div>
          </div>
        </form>
      </div>
    </div>
  );
}
