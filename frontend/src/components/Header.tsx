import React, { useState } from "react";
import type { SmartLabel } from "../types";
import { AutoSyncMenu } from "./AutoSyncMenu";
import { PlusIcon, RefreshIcon, ResetIcon, CloseIcon } from "./Icons";

interface HeaderProps {
  labels: SmartLabel[];
  activeLabelId: number | null;
  onSelectLabel: (id: number) => void;
  onOpenCreateModal: () => void;
  onOpenHardResetModal: () => void;
  onDeleteLabel: (label: SmartLabel) => void;
  onAddEmails: (maxCandidates?: number) => void;
  onAutoSyncChange: () => void;
  isSyncing: boolean;
}

export function Header({
  labels,
  activeLabelId,
  onSelectLabel,
  onOpenCreateModal,
  onOpenHardResetModal,
  onDeleteLabel,
  onAddEmails,
  onAutoSyncChange,
  isSyncing,
}: HeaderProps) {
  const [isMenuOpen, setIsMenuOpen] = useState(false);

  return (
    <header className="sticky top-0 z-40 bg-white border-b border-gray-300 w-full">
      <div className="max-w-5xl mx-auto px-4 sm:px-6 flex items-center justify-between h-14 gap-3">
        {/* Brand & Tabs */}
        <div className="flex items-center gap-5 min-w-0 flex-1">
          <div className="flex items-center gap-2 shrink-0">
            <div className="w-6 h-6 rounded bg-[#1b2a4a] flex items-center justify-center text-white font-bold text-xs">
              O
            </div>
            <span className="font-bold text-sm text-gray-900 hidden sm:inline">
              OmniLabel
            </span>
          </div>

          {/* Label Tabs */}
          <nav className="flex items-center gap-1 overflow-x-auto no-scrollbar py-1">
            {labels.map((l) => {
              const isActive = l.id === activeLabelId;
              return (
                <div
                  key={l.id}
                  className={`group flex items-center rounded border whitespace-nowrap shrink-0 ${
                    isActive
                      ? "bg-[#1b2a4a] text-white border-[#1b2a4a]"
                      : "bg-white text-gray-700 border-transparent hover:bg-gray-100 hover:text-gray-900"
                  }`}
                >
                  <button
                    onClick={() => onSelectLabel(l.id)}
                    className="flex items-center gap-1.5 px-2.5 py-1 text-xs font-medium"
                  >
                    {!l.usesTrainedModel && (
                      <span
                        className={`w-1.5 h-1.5 rounded-full shrink-0 ${
                          isActive ? "bg-amber-300" : "bg-amber-500"
                        }`}
                        title="Needs examples before adding emails"
                      />
                    )}
                    <span>{l.name}</span>
                    {l.emailCount > 0 && (
                      <span
                        className={`px-1.5 rounded text-[10px] font-mono ${
                          isActive
                            ? "bg-white/20 text-white"
                            : "bg-gray-200 text-gray-700"
                        }`}
                      >
                        {l.emailCount}
                      </span>
                    )}
                  </button>

                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      onDeleteLabel(l);
                    }}
                    title={`Stop tracking "${l.name}"`}
                    className={`opacity-0 group-hover:opacity-100 pr-1.5 py-1 ${
                      isActive
                        ? "text-white/70 hover:text-white"
                        : "text-gray-400 hover:text-red-700"
                    }`}
                  >
                    <CloseIcon className="w-3 h-3" />
                  </button>
                </div>
              );
            })}

            <button
              onClick={onOpenCreateModal}
              title="Create a new label"
              className="flex items-center gap-1 px-2.5 py-1 text-xs font-medium text-gray-700 hover:text-gray-900 hover:bg-gray-100 border border-gray-300 rounded shrink-0 whitespace-nowrap ml-1"
            >
              <PlusIcon className="w-3.5 h-3.5" />
              <span>New</span>
            </button>

            <button
              onClick={onOpenHardResetModal}
              title="Hard Reset: restore the original 4 default labels"
              className="flex items-center gap-1 px-2.5 py-1 text-xs font-medium text-gray-600 hover:text-red-700 hover:bg-red-50 border border-transparent hover:border-red-200 rounded shrink-0 whitespace-nowrap"
            >
              <ResetIcon className="w-3.5 h-3.5" />
              <span>Reset</span>
            </button>
          </nav>
        </div>

        <AutoSyncMenu onNewLabels={onAutoSyncChange} />

        {/* Add emails split button */}
        <div className="relative inline-flex items-center shrink-0">
          <div className="inline-flex rounded">
            <button
              onClick={() => onAddEmails(100)}
              disabled={isSyncing}
              className="flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded-l disabled:opacity-50 whitespace-nowrap"
            >
              <RefreshIcon className={`w-3.5 h-3.5 ${isSyncing ? "animate-spin" : ""}`} />
              <span>{isSyncing ? "Scanning..." : "Add emails"}</span>
            </button>
            <button
              onClick={() => setIsMenuOpen(!isMenuOpen)}
              disabled={isSyncing}
              title="Add emails options (100 or 500)"
              className="px-2 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] border-l border-white/25 rounded-r disabled:opacity-50"
            >
              ▾
            </button>
          </div>

          {isMenuOpen && (
            <>
              <div
                className="fixed inset-0 z-40"
                onClick={() => setIsMenuOpen(false)}
              />
              <div className="absolute right-0 top-full mt-1 w-56 bg-white border border-gray-300 rounded shadow-md p-1 z-50 text-xs text-gray-900">
                <button
                  onClick={() => {
                    setIsMenuOpen(false);
                    onAddEmails(100);
                  }}
                  className="w-full text-left px-3 py-2 rounded hover:bg-gray-100 flex flex-col gap-0.5"
                >
                  <div className="font-semibold text-gray-900 flex items-center justify-between">
                    <span>Recent scan</span>
                    <span className="text-[10px] font-mono text-gray-600">100 emails</span>
                  </div>
                  <span className="text-[11px] text-gray-500">Quick check (up to 20 sec the first time)</span>
                </button>

                <button
                  onClick={() => {
                    setIsMenuOpen(false);
                    onAddEmails(500);
                  }}
                  className="w-full text-left px-3 py-2 rounded hover:bg-gray-100 flex flex-col gap-0.5"
                >
                  <div className="font-semibold text-gray-900 flex items-center justify-between">
                    <span>Deeper scan</span>
                    <span className="text-[10px] font-mono text-gray-700 font-semibold">500 emails</span>
                  </div>
                  <span className="text-[11px] text-gray-500">More past emails (about 2 min the first time)</span>
                </button>
              </div>
            </>
          )}
        </div>
      </div>
    </header>
  );
}
