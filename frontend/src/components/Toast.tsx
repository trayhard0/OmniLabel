import React from "react";
import { CheckIcon, CloseIcon } from "./Icons";

export interface ToastMessage {
  id: string;
  type: "success" | "info" | "error";
  text: string;
  onUndo?: () => void;
}

interface ToastProps {
  toasts: ToastMessage[];
  onDismiss: (id: string) => void;
}

function AlertIcon({ className = "w-3.5 h-3.5" }: { className?: string }) {
  return (
    <svg className={className} fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M12 9v3.75m9-.75a9 9 0 11-18 0 9 9 0 0118 0zm-9 3.75h.008v.008H12v-.008z" />
    </svg>
  );
}

export function ToastContainer({ toasts, onDismiss }: ToastProps) {
  if (toasts.length === 0) return null;

  return (
    <div role="status" className="flex flex-col gap-2 max-w-sm pointer-events-auto">
      {toasts.map((t) => (
        <div
          key={t.id}
          className={`flex items-center justify-between gap-3 px-3.5 py-2.5 bg-white border rounded-md shadow-sm text-sm text-gray-900 ${
            t.type === "error"
              ? "border-red-300"
              : t.type === "info"
              ? "border-gray-300"
              : "border-emerald-300"
          }`}
        >
          <div className="flex items-center gap-2 min-w-0">
            <div
              className={`p-1 rounded-full shrink-0 ${
                t.type === "error"
                  ? "bg-red-50 text-red-700"
                  : t.type === "info"
                  ? "bg-gray-100 text-gray-700"
                  : "bg-emerald-50 text-emerald-700"
              }`}
            >
              {t.type === "error" ? (
                <AlertIcon className="w-3.5 h-3.5" />
              ) : (
                <CheckIcon className="w-3.5 h-3.5" />
              )}
            </div>
            <span className="break-words">{t.text}</span>
          </div>

          {t.onUndo && (
            <button
              onClick={() => {
                onDismiss(t.id);
                t.onUndo?.();
              }}
              className="font-semibold text-[#1b2a4a] hover:underline shrink-0"
            >
              Undo
            </button>
          )}
          <button
            aria-label="Dismiss"
            onClick={() => onDismiss(t.id)}
            className="p-0.5 text-gray-500 hover:text-gray-900 rounded shrink-0"
          >
            <CloseIcon className="w-3.5 h-3.5" />
          </button>
        </div>
      ))}
    </div>
  );
}
