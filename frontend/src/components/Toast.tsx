import React from "react";
import { CheckIcon, CloseIcon } from "./Icons";

export interface ToastMessage {
  id: string;
  type: "success" | "info" | "error";
  text: string;
}

interface ToastProps {
  toasts: ToastMessage[];
  onDismiss: (id: string) => void;
}

export function ToastContainer({ toasts, onDismiss }: ToastProps) {
  if (toasts.length === 0) return null;

  return (
    <div className="flex flex-col gap-2 max-w-sm pointer-events-auto">
      {toasts.map((t) => (
        <div
          key={t.id}
          className="flex items-center justify-between gap-3 px-3.5 py-2.5 bg-[#202024] border border-[#2e2e33] rounded-lg shadow-xl text-xs text-white animate-in fade-in slide-in-from-bottom-2 duration-150"
        >
          <div className="flex items-center gap-2">
            <div
              className={`p-1 rounded-full ${
                t.type === "error"
                  ? "bg-red-500/10 text-red-400"
                  : t.type === "info"
                  ? "bg-blue-500/10 text-blue-400"
                  : "bg-emerald-500/10 text-emerald-400"
              }`}
            >
              <CheckIcon className="w-3.5 h-3.5" />
            </div>
            <span>{t.text}</span>
          </div>

          <button
            onClick={() => onDismiss(t.id)}
            className="p-0.5 text-[#71717a] hover:text-white rounded"
          >
            <CloseIcon className="w-3.5 h-3.5" />
          </button>
        </div>
      ))}
    </div>
  );
}

