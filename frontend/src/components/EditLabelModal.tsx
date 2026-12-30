import React, { useState, useEffect } from "react";
import type { SmartLabel, UpdateLabelRequest } from "../types";
import { useEscape } from "../utils/useEscape";
import { CloseIcon } from "./Icons";

interface EditLabelModalProps {
  isOpen: boolean;
  onClose: () => void;
  label: SmartLabel;
  onSave: (req: UpdateLabelRequest, syncMax?: number) => Promise<void>;
  existingNames?: string[];
}

export function EditLabelModal({ isOpen, onClose, label, onSave, existingNames }: EditLabelModalProps) {
  const [name, setName] = useState(label.name);
  const [prompt, setPrompt] = useState(label.prompt);
  const [gmailQuery, setGmailQuery] = useState(label.gmailQuery || "");
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEscape(isOpen && !isSubmitting, onClose);

  useEffect(() => {
    if (label) {
      setName(label.name);
      setPrompt(label.prompt);
      setGmailQuery(label.gmailQuery || "");
      setError(null);
    }
  }, [label, isOpen]);

  if (!isOpen) return null;

  const queryChanged = gmailQuery.trim() !== (label.gmailQuery || "").trim();

  const handleAction = async (syncMax?: number) => {
    const trimmed = name.trim();
    if (!trimmed) {
      setError("Label name cannot be empty.");
      return;
    }
    if (
      existingNames &&
      trimmed.toLowerCase() !== label.name.trim().toLowerCase() &&
      existingNames.some((n) => n.trim().toLowerCase() === trimmed.toLowerCase())
    ) {
      setError(`A label named "${trimmed}" already exists. Please choose a unique name.`);
      return;
    }
    setIsSubmitting(true);
    setError(null);
    try {
      await onSave(
        {
          name: trimmed,
          prompt: prompt.trim() || trimmed,
          gmailQuery: gmailQuery.trim(),
        },
        syncMax
      );
      onClose();
    } catch (err: any) {
      setError(err.message || "Failed to update label");
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div role="dialog" aria-modal="true" className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-lg bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 className="text-base font-bold text-gray-900">Edit label</h2>
          </div>
          <button
            type="button"
            aria-label="Close"
            onClick={onClose}
            disabled={isSubmitting}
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

        <form
          onSubmit={(e) => {
            e.preventDefault();
            handleAction();
          }}
          className="mt-4 space-y-4 text-sm"
        >
          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Name
            </label>
            <input
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 focus:outline-none focus:border-[#1b2a4a]"
              placeholder="e.g. Job Applications, Receipts..."
              required
            />
          </div>

          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Description <span className="font-normal text-gray-500">(a note for yourself)</span>
            </label>
            <textarea
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              rows={3}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 focus:outline-none focus:border-[#1b2a4a] resize-none leading-relaxed"
              placeholder="What belongs in this label?"
            />
          </div>

          <div>
            <label className="block text-sm font-semibold text-gray-700 mb-1">
              Gmail search <span className="font-normal text-gray-500">(optional)</span>
            </label>
            <input
              type="text"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-sm text-gray-900 focus:outline-none focus:border-[#1b2a4a]"
              placeholder="e.g. subject:(doctor OR dentist OR appointment)"
            />
            <p className="text-xs text-gray-500 mt-1">
              Add emails looks at these results first.
            </p>
          </div>

          <div className="pt-4 border-t border-gray-200 flex flex-wrap items-center justify-end gap-2">
            <button
              type="button"
              onClick={onClose}
              disabled={isSubmitting}
              className="px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
            >
              Cancel
            </button>

            {queryChanged ? (
              <>
                <button
                  type="button"
                  onClick={() => handleAction(undefined)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-sm font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
                >
                  Save
                </button>
                <button
                  type="button"
                  onClick={() => handleAction(100)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                >
                  Save and add emails
                </button>
              </>
            ) : (
              <button
                type="button"
                onClick={() => handleAction(undefined)}
                disabled={isSubmitting}
                className="px-3.5 py-1.5 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
              >
                {isSubmitting ? "Saving..." : "Save"}
              </button>
            )}
          </div>
        </form>
      </div>
    </div>
  );
}
