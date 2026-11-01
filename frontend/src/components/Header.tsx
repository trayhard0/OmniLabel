import React, { useState } from "react";
import type { SmartLabel } from "../types";
import { PlusIcon, RefreshIcon, ResetIcon, CloseIcon, LockIcon } from "./Icons";

interface HeaderProps {
  labels: SmartLabel[];
  activeLabelId: number | null;
  onSelectLabel: (id: number) => void;
  onOpenCreateModal: () => void;
  onOpenHardResetModal: () => void;
  onDeleteLabel: (label: SmartLabel) => void;
  onSync: (maxCandidates?: number) => void;
  isSyncing: boolean;
  useLinearClassifier: boolean;
  onToggleLinearClassifier: (enabled: boolean) => void;
}

export function Header({
  labels,
  activeLabelId,
  onSelectLabel,
  onOpenCreateModal,
  onOpenHardResetModal,
  onDeleteLabel,
  onSync,
  isSyncing,
  useLinearClassifier,
  onToggleLinearClassifier,
}: HeaderProps) {
  const [isMenuOpen, setIsMenuOpen] = useState(false);

  const activeLabel = labels.find((l) => l.id === activeLabelId);
  const sampleCount = activeLabel?.emailCount ?? activeLabel?.sampleCount ?? 0;
  const isLinearUnlocked = Boolean(activeLabel && activeLabel.isTrained && sampleCount >= 25);

  return (
    <header className="sticky top-0 z-40 bg-[#121214]/90 backdrop-blur-md border-b border-[#27272a] w-full">
      <div className="w-full px-4 sm:px-6 lg:px-8 flex items-center justify-between h-14">
        {/* Brand & Tabs */}
        <div className="flex items-center gap-6 min-w-0 flex-1 mr-4">
          <div className="flex items-center gap-2 shrink-0">
            <div className="w-5 h-5 rounded bg-indigo-600 flex items-center justify-center text-white font-bold text-xs shadow-sm">
              O
            </div>
            <span className="font-semibold text-sm tracking-tight text-white hidden sm:inline">
              OmniLabel
            </span>
          </div>

          {/* Smart Labels Tabs */}
          <nav className="flex items-center gap-1.5 overflow-x-auto no-scrollbar py-1">
            {labels.map((l) => {
              const isActive = l.id === activeLabelId;
              return (
                <div
                  key={l.id}
                  className={`group relative flex items-center rounded-md transition-all whitespace-nowrap shrink-0 ${
                    isActive
                      ? "bg-[#27272a] text-white shadow-xs"
                      : "text-[#a1a1aa] hover:text-[#e4e4e7] hover:bg-[#1c1c1f]"
                  }`}
                >
                  <button
                    onClick={() => onSelectLabel(l.id)}
                    className="flex items-center gap-2 px-3 py-1.5 text-xs font-medium"
                  >
                    <span>{l.name}</span>
                    {l.emailCount > 0 && (
                      <span
                        className={`px-1.5 py-0.2 rounded-full text-[10px] font-mono ${
                          isActive
                            ? "bg-[#3f3f46] text-white"
                            : "bg-[#202024] text-[#71717a]"
                        }`}
                      >
                        {l.emailCount}
                      </span>
                    )}
                  </button>

                  {/* Remove tracking button on tab hover */}
                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      onDeleteLabel(l);
                    }}
                    title={`Remove tracking for "${l.name}"`}
                    className="opacity-0 group-hover:opacity-100 pr-2 pl-0.5 py-1 text-[#71717a] hover:text-red-400 transition-opacity"
                  >
                    <CloseIcon className="w-3 h-3" />
                  </button>
                </div>
              );
            })}

            <button
              onClick={onOpenCreateModal}
              title="Add New Smart Label"
              className="flex items-center gap-1 px-2.5 py-1.5 text-xs text-[#71717a] hover:text-white hover:bg-[#1c1c1f] rounded-md transition-colors shrink-0 whitespace-nowrap"
            >
              <PlusIcon className="w-3.5 h-3.5" />
              <span>New</span>
            </button>

            <button
              onClick={onOpenHardResetModal}
              title="Hard Reset: Bring tracking back to the original 4 default categories"
              className="flex items-center gap-1 px-2.5 py-1.5 text-xs text-[#71717a] hover:text-red-400 hover:bg-red-500/10 rounded-md transition-colors shrink-0 whitespace-nowrap"
            >
              <ResetIcon className="w-3.5 h-3.5" />
              <span>Hard Reset</span>
            </button>
          </nav>
        </div>

        {/* Global Actions: Model Selector + Split Sync Button */}
        <div className="flex items-center gap-3 shrink-0">
          {/* Classifier Mode Switcher */}
          <div className="flex items-center bg-[#18181b] p-0.5 rounded-lg border border-[#27272a]">
            <button
              type="button"
              onClick={() => onToggleLinearClassifier(false)}
              disabled={isSyncing}
              className={`px-2.5 py-1 text-xs font-medium rounded-md transition-all flex items-center gap-1.5 whitespace-nowrap ${
                !useLinearClassifier
                  ? "bg-[#27272a] text-indigo-400 font-semibold shadow-xs"
                  : "text-[#71717a] hover:text-[#e4e4e7]"
              }`}
              title="Zero-Shot Sentence Transformer semantic matching"
            >
              <span>⚡</span>
              <span>Zero-Shot</span>
            </button>
            <button
              type="button"
              onClick={() => {
                if (!isLinearUnlocked) return;
                onToggleLinearClassifier(true);
              }}
              disabled={isSyncing || !isLinearUnlocked}
              className={`px-2.5 py-1 text-xs font-medium rounded-md transition-all flex items-center gap-1.5 whitespace-nowrap ${
                !isLinearUnlocked
                  ? "text-[#52525b] opacity-50 cursor-not-allowed bg-transparent"
                  : useLinearClassifier
                  ? "bg-purple-500/20 text-purple-300 border border-purple-500/30 font-semibold shadow-xs"
                  : "text-[#71717a] hover:text-[#e4e4e7]"
              }`}
              title={
                !isLinearUnlocked
                  ? `Locked: Collect 25 valid emails first to train the local model (${sampleCount}/25 collected)`
                  : "Local Linear Classifier: High-accuracy balanced logistic regression trained on local embeddings (<1ms)"
              }
            >
              {isLinearUnlocked ? (
                <span>🎯</span>
              ) : (
                <LockIcon className="w-3.5 h-3.5 text-zinc-500" />
              )}
              <span>Linear Model</span>
              {!isLinearUnlocked && (
                <span className="text-[10px] font-mono text-[#71717a] bg-[#27272a] px-1 py-0.2 rounded">
                  {sampleCount}/25
                </span>
              )}
            </button>
          </div>

          {/* Split Sync Button with Deep Sync */}
          <div className="relative inline-flex items-center">
            <div className="inline-flex rounded-md shadow-xs">
              <button
                onClick={() => onSync(100)}
                disabled={isSyncing}
                className="flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 rounded-l-md transition-colors disabled:opacity-50 whitespace-nowrap"
              >
                <RefreshIcon className={`w-3.5 h-3.5 ${isSyncing ? "animate-spin" : ""}`} />
                <span>{isSyncing ? "Scanning..." : "Sync Gmail"}</span>
              </button>
              <button
                onClick={() => setIsMenuOpen(!isMenuOpen)}
                disabled={isSyncing}
                title="Sync Options (Quick or Deep Sync)"
                className="px-2 py-1.5 text-xs font-medium text-white bg-indigo-600 hover:bg-indigo-500 border-l border-indigo-700/60 rounded-r-md transition-colors disabled:opacity-50"
              >
                ▾
              </button>
            </div>

            {/* Sync Dropdown Menu - anchored directly to the split button */}
            {isMenuOpen && (
              <>
                {/* Backdrop to close dropdown on click outside */}
                <div
                  className="fixed inset-0 z-40"
                  onClick={() => setIsMenuOpen(false)}
                />
                <div className="absolute right-0 top-full mt-1.5 w-60 bg-[#18181b] border border-[#27272a] rounded-lg shadow-xl p-1 z-50 text-xs text-[#e4e4e7] animate-in fade-in slide-in-from-top-1 duration-150">
                  <button
                    onClick={() => {
                      setIsMenuOpen(false);
                      onSync(100);
                    }}
                    className="w-full text-left px-3 py-2 rounded-md hover:bg-[#27272a] transition-colors flex flex-col gap-0.5"
                  >
                    <div className="font-semibold text-white flex items-center justify-between">
                      <span>Quick Sync</span>
                      <span className="text-[10px] font-mono text-[#a1a1aa]">100 emails</span>
                    </div>
                    <span className="text-[11px] text-[#71717a]">Recent emails (~3-5 sec)</span>
                  </button>

                  <button
                    onClick={() => {
                      setIsMenuOpen(false);
                      onSync(500);
                    }}
                    className="w-full text-left px-3 py-2 rounded-md hover:bg-[#27272a] transition-colors flex flex-col gap-0.5"
                  >
                    <div className="font-semibold text-white flex items-center justify-between">
                      <span>Extended Deep Sync</span>
                      <span className="text-[10px] font-mono text-indigo-400 font-bold">500 emails</span>
                    </div>
                    <span className="text-[11px] text-[#71717a]">Deep archive history (~12 sec)</span>
                  </button>
                </div>
              </>
            )}
          </div>
        </div>
      </div>
    </header>
  );
}

