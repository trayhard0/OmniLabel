import React, { useState } from "react";
import { useEscape } from "../utils/useEscape";

export interface MenuItem {
  label: string;
  hint?: string;
  onSelect: () => void;
  danger?: boolean;
  disabled?: boolean;
}

interface MenuProps {
  label: string;
  trigger: React.ReactNode;
  triggerClassName: string;
  items: MenuItem[];
  disabled?: boolean;
}

/** A button that opens a short list of actions. `label` names it for screen readers. */
export function Menu({ label, trigger, triggerClassName, items, disabled }: MenuProps) {
  const [isOpen, setIsOpen] = useState(false);
  useEscape(isOpen, () => setIsOpen(false));

  return (
    <div className="relative shrink-0">
      <button
        type="button"
        onClick={() => setIsOpen(!isOpen)}
        disabled={disabled}
        aria-label={label}
        aria-expanded={isOpen}
        title={label}
        className={triggerClassName}
      >
        {trigger}
      </button>

      {isOpen && (
        <>
          <div className="fixed inset-0 z-40" onClick={() => setIsOpen(false)} />
          <div className="absolute right-0 top-full mt-1 w-64 max-w-[calc(100vw-2rem)] bg-white border border-gray-300 rounded-md shadow-lg p-1 z-50">
            {items.map((item) => (
              <button
                key={item.label}
                type="button"
                disabled={item.disabled}
                onClick={() => {
                  setIsOpen(false);
                  item.onSelect();
                }}
                className={`block w-full text-left px-3 py-2 rounded disabled:opacity-40 ${
                  item.danger ? "text-red-700 hover:bg-red-50" : "text-gray-900 hover:bg-gray-100"
                }`}
              >
                <span className="block text-sm font-medium">{item.label}</span>
                {item.hint && <span className="block text-xs text-gray-500 mt-0.5">{item.hint}</span>}
              </button>
            ))}
          </div>
        </>
      )}
    </div>
  );
}
