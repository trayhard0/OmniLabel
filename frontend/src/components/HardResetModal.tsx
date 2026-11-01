import React, { useState } from "react";
import { CloseIcon, ResetIcon } from "./Icons";

interface HardResetModalProps {
  isOpen: boolean;
  onClose: () => void;
  onConfirm: (clearEmails: boolean) => Promise<void>;
  customLabelsCount: number;
}

export function HardResetModal({
  isOpen,
  onClose,
  onConfirm,
  customLabelsCount,
}: HardResetModalProps) {
  const [clearEmails, setClearEmails] = useState(true);
  const [isSubmitting, setIsSubmitting] = useState(false);

  if (!isOpen) return null;

  const handleReset = async () => {
    setIsSubmitting(true);
    try {
      await onConfirm(clearEmails);
      onClose();
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-xs animate-in fade-in duration-150">
      <div className="relative w-full max-w-md bg-[#18181b] border border-[#27272a] rounded-xl shadow-2xl p-6 text-[#f4f4f5]">
        {/* Header */}
        <div className="flex items-center justify-between pb-4 border-b border-[#27272a]">
          <div className="flex items-center gap-2.5">
            <div className="p-1.5 rounded-md bg-red-500/10 text-red-400 border border-red-500/20">
              <ResetIcon className="w-4 h-4" />
            </div>
            <div>
              <h2 className="text-sm font-semibold text-white">Full System Hard Reset</h2>
              <p className="text-[11px] text-[#71717a]">Wipes cache, databases, models & restores 4 defaults</p>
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

        {/* Body Description */}
        <div className="mt-4 space-y-3 text-xs">
          <p className="text-[#a1a1aa] leading-relaxed">
            This will perform a comprehensive hard reset across the entire application:
          </p>

          <div className="space-y-1.5 p-3 rounded-lg bg-[#121214] border border-[#27272a] text-[11px] text-[#a1a1aa]">
            <div className="flex items-center gap-2 text-white">
              <span>🧹</span> <span>Clears all database records & global email cache table</span>
            </div>
            <div className="flex items-center gap-2 text-white">
              <span>🧠</span> <span>Deletes all trained ML models & training datasets</span>
            </div>
            <div className="flex items-center gap-2 text-white">
              <span>🏷️</span> <span>Deletes all tracked category labels from Gmail itself</span>
            </div>
            <div className="flex items-center gap-2 text-white">
              <span>🔄</span> <span>Restores the 4 canonical presets in clean untrained state</span>
            </div>
          </div>

          <div className="grid grid-cols-2 gap-2 p-2.5 rounded-lg bg-[#121214] border border-[#27272a] text-[#e4e4e7]">
            <div className="flex items-center gap-2">
              <span className="w-1.5 h-1.5 rounded-full bg-indigo-500 shrink-0" />
              <span>Job Applications</span>
            </div>
            <div className="flex items-center gap-2">
              <span className="w-1.5 h-1.5 rounded-full bg-indigo-500 shrink-0" />
              <span>Orders & Tracking</span>
            </div>
            <div className="flex items-center gap-2">
              <span className="w-1.5 h-1.5 rounded-full bg-indigo-500 shrink-0" />
              <span>Appointments</span>
            </div>
            <div className="flex items-center gap-2">
              <span className="w-1.5 h-1.5 rounded-full bg-indigo-500 shrink-0" />
              <span>School & Courses</span>
            </div>
          </div>

          {customLabelsCount > 0 && (
            <div className="p-2.5 rounded-md bg-red-500/10 border border-red-500/20 text-red-300 text-[11px]">
              ⚠️ <span className="font-semibold">{customLabelsCount} custom category</span> will be completely deleted from the database and Gmail.
            </div>
          )}

          {/* Option: Clear All Synced Emails */}
          <label className="flex items-start gap-2.5 p-3 rounded-lg bg-[#141416] border border-[#27272a] cursor-pointer hover:border-[#3f3f46] transition-colors">
            <input
              type="checkbox"
              checked={clearEmails}
              onChange={(e) => setClearEmails(e.target.checked)}
              className="mt-0.5 rounded bg-[#1c1c1f] border-[#27272a] text-red-500 focus:ring-0"
            />
            <div className="text-[11px]">
              <span className="font-medium text-white block">
                Clear all synced emails & wipe cache DB
              </span>
              <span className="text-[#71717a]">
                Deletes tracked labels from Gmail, wipes local cache & DBs, and resets sample counters to 0/25.
              </span>
            </div>
          </label>
        </div>

        {/* Footer Actions */}
        <div className="mt-6 pt-4 border-t border-[#27272a] flex items-center justify-end gap-2.5">
          <button
            type="button"
            onClick={onClose}
            disabled={isSubmitting}
            className="px-3 py-1.5 text-xs text-[#a1a1aa] hover:text-white rounded-md transition-colors"
          >
            Cancel
          </button>
          <button
            type="button"
            onClick={handleReset}
            disabled={isSubmitting}
            className="flex items-center gap-1.5 px-3.5 py-1.5 text-xs font-medium text-white bg-red-600 hover:bg-red-500 rounded-md transition-colors disabled:opacity-50 shadow-xs"
          >
            <ResetIcon className={`w-3.5 h-3.5 ${isSubmitting ? "animate-spin" : ""}`} />
            <span>{isSubmitting ? "Resetting..." : "Hard Reset Tracking"}</span>
          </button>
        </div>
      </div>
    </div>
  );
}

