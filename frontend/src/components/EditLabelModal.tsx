import React, { useState, useEffect } from "react";
import type { SmartLabel, UpdateLabelRequest } from "../types";
import { CloseIcon, PencilIcon } from "./Icons";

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

  // Sync state whenever active label changes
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
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-xs animate-in fade-in duration-150">
      <div className="relative w-full max-w-lg bg-[#18181b] border border-[#27272a] rounded-xl shadow-2xl p-6 text-[#f4f4f5]">
        {/* Header */}
        <div className="flex items-center justify-between pb-4 border-b border-[#27272a]">
          <div className="flex items-center gap-2.5">
            <div className="p-1.5 rounded-md bg-indigo-500/10 text-indigo-400 border border-indigo-500/20">
              <PencilIcon className="w-4 h-4" />
            </div>
            <div>
              <h2 className="text-sm font-semibold text-white">Edit Category Details</h2>
              <p className="text-[11px] text-[#71717a]">
                Update category definition, prompt, or cold start query
              </p>
            </div>
          </div>
          <button
            onClick={onClose}
            disabled={isSubmitting}
            className="p-1 text-[#71717a] hover:text-white rounded transition-colors"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded-md">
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
          {/* Label Name */}
          <div>
            <label className="block text-[11px] font-medium text-[#a1a1aa] mb-1">
              Category Name
            </label>
            <input
              type="text"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-1.5 text-xs text-[#f4f4f5] focus:outline-none focus:border-indigo-500 transition-colors"
              placeholder="e.g. Job Applications, Receipts..."
              required
            />
          </div>

          {/* Prompt */}
          <div>
            <label className="block text-[11px] font-medium text-[#a1a1aa] mb-1">
              Category Definition (Prompt)
            </label>
            <textarea
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              rows={3}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-1.5 text-xs text-[#f4f4f5] focus:outline-none focus:border-indigo-500 transition-colors resize-none leading-relaxed"
              placeholder="Clear semantic definition of what qualifies for this category..."
              required
            />
            <p className="text-[10px] text-[#71717a] mt-0.5">
              Used by the local Sentence Transformer to determine semantic similarity.
            </p>
          </div>

          {/* Cold Start Gmail Query */}
          <div>
            <label className="block text-[11px] font-medium text-[#a1a1aa] mb-1">
              Cold Start Search Query (Gmail Filter)
            </label>
            <input
              type="text"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-1.5 text-xs font-mono text-[#f4f4f5] focus:outline-none focus:border-indigo-500 transition-colors"
              placeholder='e.g. subject:(doctor OR dentist OR appointment)'
            />
            <p className="text-[10px] text-[#71717a] mt-0.5">
              Gmail search expression used to pre-filter candidate emails before semantic evaluation.
            </p>
          </div>

          {/* Retraining Warning Alert */}
          {needsRetrain && (
            <div className="p-3 rounded-lg bg-amber-500/10 border border-amber-500/30 text-amber-300 text-xs flex items-start gap-2.5 animate-in fade-in duration-150">
              <span className="text-base shrink-0 mt-0.5">⚠️</span>
              <div>
                <span className="font-semibold text-amber-200 block text-xs">Re-sync Recommended</span>
                <span className="text-[11px] text-amber-400/80 leading-relaxed block mt-0.5">
                  Changing the category prompt or search query alters the semantic classification criteria.
                  Sync now to re-evaluate emails with the updated prompt.
                </span>
              </div>
            </div>
          )}

          {/* Footer Actions */}
          <div className="pt-4 border-t border-[#27272a] flex flex-wrap items-center justify-end gap-2">
            <button
              type="button"
              onClick={onClose}
              disabled={isSubmitting}
              className="px-3 py-1.5 text-xs text-[#a1a1aa] hover:text-white rounded-md transition-colors"
            >
              Cancel
            </button>

            {needsRetrain ? (
              <>
                <button
                  type="button"
                  onClick={() => handleAction(undefined)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-[#d4d4d8] bg-[#27272a] hover:bg-[#3f3f46] rounded-md transition-colors disabled:opacity-50"
                  title="Save updates without triggering an immediate sync"
                >
                  Save Only
                </button>
                <button
                  type="button"
                  onClick={() => handleAction(100)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-md transition-colors disabled:opacity-50 shadow-xs"
                >
                  Save & Quick Sync (100)
                </button>
                <button
                  type="button"
                  onClick={() => handleAction(500)}
                  disabled={isSubmitting}
                  className="px-3 py-1.5 text-xs font-medium text-purple-200 bg-purple-700 hover:bg-purple-600 rounded-md transition-colors disabled:opacity-50 shadow-xs"
                >
                  Save & Deep Sync (500)
                </button>
              </>
            ) : (
              <button
                type="button"
                onClick={() => handleAction(undefined)}
                disabled={isSubmitting}
                className="px-3.5 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-md transition-colors disabled:opacity-50 shadow-xs"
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

