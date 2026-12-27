import React, { useState, useEffect } from "react";
import type { SmartLabel, UpdateLabelRequest } from "../types";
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

  useEffect(() => {
    if (label) {
      setName(label.name);
      setPrompt(label.prompt);
      setGmailQuery(label.gmailQuery || "");
      setError(null);
    }
  }, [label, isOpen]);

  if (!isOpen) return null;

  const promptChanged = prompt.trim() !== (label.prompt || "").trim();
  const queryChanged = gmailQuery.trim() !== (label.gmailQuery || "").trim();
  const needsRetrain = promptChanged || queryChanged;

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
          resetModel: needsRetrain,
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
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-lg bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 className="text-base font-bold text-gray-900">Edit Label</h2>
            <p className="text-xs text-gray-600">
              Update label name, description, or Gmail search query
            </p>
          </div>
          <button
            onClick={onClose}
            disabled={isSubmitting}
            className="p-1 text-gray-500 hover:text-gray-900 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-800 bg-red-50 border border-red-200 rounded">
            {error}
          </div>
        )}

        <form
          onSubmit={(e) => {
            e.preventDefault();
            handleAction();
          }}
          className="mt-4 space-y-4 text-xs"
        >
          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Label Name
            </label>
            <input
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs text-gray-900 focus:outline-none focus:border-[#1b2a4a]"
              placeholder="e.g. Job Applications, Receipts..."
              required
            />
          </div>

          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Description
            </label>
            <textarea
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              rows={3}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs text-gray-900 focus:outline-none focus:border-[#1b2a4a] resize-none leading-relaxed"
              placeholder="Short description of what belongs in this label..."
              required
            />
          </div>

          <div>
            <label className="block text-xs font-semibold text-gray-700 mb-1">
              Optional Gmail Search Query
            </label>
            <input
              type="text"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-white border border-gray-300 rounded px-3 py-1.5 text-xs font-mono text-gray-900 focus:outline-none focus:border-[#1b2a4a]"
              placeholder="e.g. subject:(doctor OR dentist OR appointment)"
            />
            <p className="text-[11px] text-gray-500 mt-1">
              Pre-filters candidate emails during Add emails.
            </p>
          </div>

          {needsRetrain && (
            <div className="p-3 rounded bg-amber-50 border border-amber-300 text-amber-900 text-xs">
              <span className="font-semibold block">Criteria changed</span>
              <span className="text-[11px] block mt-0.5">
                You can save now, or save and immediately run Add emails with the updated query.
              </span>
            </div>
          )}

          <div className="pt-4 border-t border-gray-200 flex flex-wrap items-center justify-end gap-2">
            <button
              type="button"
              onClick={onClose}
              disabled={isSubmitting}
              className="px-3 py-1.5 text-xs font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
            >
              Cancel
            </button>

            {needsRetrain ? (
              <>
                <button
                  type="button"
                  onClick={() => handleAction(undefined)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
                >
                  Save Only
                </button>
                <button
                  type="button"
                  onClick={() => handleAction(100)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                >
                  Save &amp; Add 100
                </button>
                <button
                  type="button"
                  onClick={() => handleAction(500)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                >
                  Save &amp; Add 500
                </button>
              </>
            ) : (
              <button
                type="button"
                onClick={() => handleAction(undefined)}
                disabled={isSubmitting}
                className="px-3.5 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
              >
                {isSubmitting ? "Saving..." : "Save Changes"}
              </button>
            )}
          </div>
        </form>
      </div>
    </div>
  );
}
