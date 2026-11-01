import React, { useState } from "react";
import type { CreateLabelRequest } from "../types";
import { CloseIcon, PlusIcon } from "./Icons";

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
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (!isOpen) return null;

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
      });
      setName("");
      setPrompt("");
      setGmailQuery("");
      onClose();
    } catch (err: any) {
      setError(err.message || "Failed to create label");
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-xs">
      <div className="relative w-full max-w-md bg-[#18181b] border border-[#27272a] rounded-xl shadow-2xl p-6 text-[#f4f4f5]">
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

        {error && (
          <div className="mt-3 p-2.5 text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded-md">
            {error}
          </div>
        )}

        <form onSubmit={handleSubmit} className="mt-4 space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              Label Name (created in Gmail upon first sync)
            </label>
            <input
              type="text"
              placeholder="e.g. Apartment Hunting, Vet & Pets, Kickstarter"
              value={name}
              onChange={(e) => setName(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500"
              autoFocus
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              What should match? (Prompt / Instructions)
            </label>
            <textarea
              rows={3}
              placeholder="Describe what kind of emails belong here. The AI will use this to classify emails."
              value={prompt}
              onChange={(e) => setPrompt(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500 resize-none"
            />
          </div>

          <div>
            <label className="block text-xs font-medium text-[#a1a1aa] mb-1">
              Cold-Start Gmail Search Query (Optional)
            </label>
            <input
              type="text"
              placeholder="e.g. subject:(apartment OR lease OR zillow OR rent)"
              value={gmailQuery}
              onChange={(e) => setGmailQuery(e.target.value)}
              className="w-full bg-[#121214] border border-[#27272a] rounded-md px-3 py-2 text-xs text-white placeholder-[#52525b] focus:outline-none focus:border-indigo-500 font-mono"
            />
            <p className="mt-1 text-[11px] text-[#71717a]">
              Used to quickly pre-filter candidate emails from Gmail before semantic evaluation.
            </p>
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

