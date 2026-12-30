import React, { useState } from "react";
import { useEscape } from "../utils/useEscape";
import { CloseIcon, ResetIcon } from "./Icons";

interface HardResetModalProps {
  isOpen: boolean;
  onClose: () => void;
  onConfirm: () => Promise<void>;
  customLabelsCount: number;
}

export function HardResetModal({
  isOpen,
  onClose,
  onConfirm,
  customLabelsCount,
}: HardResetModalProps) {
  const [isSubmitting, setIsSubmitting] = useState(false);

  useEscape(isOpen && !isSubmitting, onClose);

  if (!isOpen) return null;

  const handleReset = async () => {
    setIsSubmitting(true);
    try {
      await onConfirm();
      onClose();
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div role="dialog" aria-modal="true" className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-md bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 className="text-base font-bold text-gray-900">Reset OmniLabel?</h2>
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

        <div className="mt-4 space-y-3 text-sm">
          <p className="text-gray-700 leading-relaxed">
            This deletes every label OmniLabel tracks, here and in Gmail, along with all your examples and answers. You
            start again with Job Applications, Orders &amp; Tracking, Appointments, and School &amp; Courses.
          </p>
          <p className="text-gray-700">Your emails are not deleted. This cannot be undone.</p>

          {customLabelsCount > 0 && (
            <div className="p-2.5 rounded bg-red-50 border border-red-200 text-red-800">
              <span className="font-semibold">{customLabelsCount} label{customLabelsCount === 1 ? "" : "s"} you created</span>{" "}
              will be deleted for good.
            </div>
          )}
        </div>

        <div className="mt-5 pt-4 border-t border-gray-200 flex items-center justify-end gap-2">
          <button
            type="button"
            onClick={onClose}
            disabled={isSubmitting}
            className="px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
          >
            Cancel
          </button>
          <button
            type="button"
            onClick={handleReset}
            disabled={isSubmitting}
            className="flex items-center gap-1.5 px-3.5 py-1.5 text-sm font-medium text-white bg-red-700 hover:bg-red-800 rounded disabled:opacity-50"
          >
            <ResetIcon className={`w-3.5 h-3.5 ${isSubmitting ? "animate-spin" : ""}`} />
            <span>{isSubmitting ? "Resetting..." : "Delete everything and reset"}</span>
          </button>
        </div>
      </div>
    </div>
  );
}
