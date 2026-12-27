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
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40">
      <div className="relative w-full max-w-md bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-center justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 className="text-base font-bold text-gray-900">Hard Reset</h2>
            <p className="text-xs text-gray-600">Wipes cache, databases &amp; restores 4 defaults</p>
          </div>
          <button
            onClick={onClose}
            disabled={isSubmitting}
            className="p-1 text-gray-500 hover:text-gray-900 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        <div className="mt-4 space-y-3 text-xs">
          <p className="text-gray-700 leading-relaxed">
            This performs a full reset across OmniLabel:
          </p>

          <ul className="list-disc pl-5 space-y-1 p-3 rounded bg-gray-50 border border-gray-200 text-gray-800">
            <li>Clears database records and local email cache</li>
            <li>Resets trained models and feedback history</li>
            <li>Deletes tracked OmniLabel labels from Gmail</li>
            <li>Restores the 4 default labels</li>
          </ul>

          <div className="grid grid-cols-2 gap-2 p-2.5 rounded bg-gray-50 border border-gray-200 text-gray-800 font-medium">
            <div>Job Applications</div>
            <div>Orders &amp; Tracking</div>
            <div>Appointments</div>
            <div>School &amp; Courses</div>
          </div>

          {customLabelsCount > 0 && (
            <div className="p-2.5 rounded bg-red-50 border border-red-200 text-red-800">
              <span className="font-semibold">{customLabelsCount} custom label{customLabelsCount === 1 ? "" : "s"}</span>{" "}
              will be deleted from the database and Gmail.
            </div>
          )}

          <label className="flex items-start gap-2.5 p-3 rounded bg-white border border-gray-300 cursor-pointer hover:bg-gray-50">
            <input
              type="checkbox"
              checked={clearEmails}
              onChange={(e) => setClearEmails(e.target.checked)}
              className="mt-0.5 accent-red-700"
            />
            <div>
              <span className="font-semibold text-gray-900 block">
                Clear all labeled email records &amp; cache
              </span>
              <span className="text-gray-600">
                Deletes tracked labels from Gmail and wipes local cache.
              </span>
            </div>
          </label>
        </div>

        <div className="mt-5 pt-4 border-t border-gray-200 flex items-center justify-end gap-2">
          <button
            type="button"
            onClick={onClose}
            disabled={isSubmitting}
            className="px-3 py-1.5 text-xs font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded"
          >
            Cancel
          </button>
          <button
            type="button"
            onClick={handleReset}
            disabled={isSubmitting}
            className="flex items-center gap-1.5 px-3.5 py-1.5 text-xs font-medium text-white bg-red-700 hover:bg-red-800 rounded disabled:opacity-50"
          >
            <ResetIcon className={`w-3.5 h-3.5 ${isSubmitting ? "animate-spin" : ""}`} />
            <span>{isSubmitting ? "Resetting..." : "Hard Reset"}</span>
          </button>
        </div>
      </div>
    </div>
  );
}
