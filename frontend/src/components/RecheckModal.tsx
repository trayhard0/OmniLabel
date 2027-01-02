import { useEffect, useState } from "react";
import type { RecheckChoices, RecheckPreview, RecheckSuggestion, SmartLabel } from "../types";
import * as api from "../api/client";
import { useEscape } from "../utils/useEscape";
import { decodeHtmlEntities, formatShortDate, senderName } from "../utils/format";
import { CloseIcon } from "./Icons";

interface RecheckModalProps {
  label: SmartLabel;
  onClose: () => void;
  onApply: (labelId: number, choices: RecheckChoices) => Promise<void>;
}

/** Says exactly what the click will do. */
function actionText(additions: number, added: number, removed: number): string {
  const emails = (n: number) => `${n} email${n === 1 ? "" : "s"}`;
  if (added > 0) return removed > 0 ? `Add ${added}, remove ${removed}` : `Add ${emails(added)}`;
  if (additions === 0) return `Remove ${emails(removed)}`;
  return removed > 0 ? `Add none, remove ${removed}` : "None should be added";
}

function SuggestionList({
  title,
  hint,
  items,
  ticked,
  onToggle,
  isDisabled,
}: {
  title: string;
  hint: string;
  items: RecheckSuggestion[];
  ticked: Set<string>;
  onToggle: (id: string) => void;
  isDisabled: boolean;
}) {
  if (items.length === 0) return null;
  return (
    <fieldset disabled={isDisabled} className="mt-4 min-w-0">
      <legend className="text-sm font-semibold text-gray-900">{title}</legend>
      <p className="text-xs text-gray-500">{hint}</p>
      <div className="mt-2 border border-gray-300 rounded divide-y divide-gray-200 overflow-hidden">
        {items.map((e) => (
          <label
            key={e.id}
            className={`flex items-start gap-2.5 px-3 py-2 cursor-pointer text-sm ${
              ticked.has(e.id) ? "bg-slate-100" : "hover:bg-gray-50"
            }`}
          >
            <input
              type="checkbox"
              checked={ticked.has(e.id)}
              onChange={() => onToggle(e.id)}
              className="mt-0.5 accent-[#1b2a4a] shrink-0"
            />
            <div className="min-w-0 flex-1">
              <div className="flex items-baseline justify-between gap-3">
                <span className="font-semibold text-gray-900 truncate">{senderName(e.sender)}</span>
                <span className="text-xs text-gray-500 whitespace-nowrap shrink-0">{formatShortDate(e.emailDate)}</span>
              </div>
              <div className="text-gray-800 truncate">{decodeHtmlEntities(e.subject) || "(No subject)"}</div>
              <div className="text-xs text-gray-500 truncate mt-0.5">{decodeHtmlEntities(e.snippet)}</div>
            </div>
          </label>
        ))}
      </div>
    </fieldset>
  );
}

/**
 * Additions start ticked and unticking one teaches the label. Removals start unticked, so nobody can remove
 * an email without choosing it, and leaving one alone teaches nothing.
 */
export function RecheckModal({ label, onClose, onApply }: RecheckModalProps) {
  const [preview, setPreview] = useState<RecheckPreview | null>(null);
  const [ticked, setTicked] = useState<Set<string>>(new Set());
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEscape(!isSaving, onClose);

  useEffect(() => {
    let isCurrent = true;
    api
      .fetchRecheck(label.id)
      .then((p) => {
        if (!isCurrent) return;
        setPreview(p);
        setTicked(new Set(p.add.map((e) => e.id)));
      })
      .catch((err: any) => {
        console.error("Re-check failed:", err);
        if (isCurrent) setError("Could not re-check. Make sure OmniLabel is fully started, then try again.");
      });
    return () => {
      isCurrent = false;
    };
  }, [label.id]);

  const toggle = (id: string) => {
    setTicked((prev) => {
      const next = new Set(prev);
      if (!next.delete(id)) next.add(id);
      return next;
    });
  };

  const add = preview?.add.filter((e) => ticked.has(e.id)) ?? [];
  const reject = preview?.add.filter((e) => !ticked.has(e.id)) ?? [];
  const remove = preview?.remove.filter((e) => ticked.has(e.id)) ?? [];
  const hasSuggestions = preview !== null && preview.add.length + preview.remove.length > 0;
  const canApply = add.length + reject.length + remove.length > 0;

  const handleApply = async () => {
    setIsSaving(true);
    setError(null);
    try {
      const ids = (list: RecheckSuggestion[]) => list.map((e) => e.id);
      await onApply(label.id, { add: ids(add), reject: ids(reject), remove: ids(remove) });
      onClose();
    } catch (err: any) {
      console.error("Applying the re-check failed:", err);
      setError(err.message);
      setIsSaving(false);
    }
  };

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-labelledby="recheck-title"
      className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/40"
    >
      <div className="w-full max-w-2xl max-h-[88vh] flex flex-col bg-white border border-gray-300 rounded-md shadow-lg p-6 text-gray-900">
        <div className="flex items-start justify-between pb-3 border-b border-gray-200">
          <div>
            <h2 id="recheck-title" className="text-base font-bold">
              Re-check &ldquo;{label.name}&rdquo;
            </h2>
            <p className="text-sm text-gray-600 mt-0.5">Nothing changes until you choose.</p>
          </div>
          <button
            type="button"
            aria-label="Close"
            onClick={onClose}
            disabled={isSaving}
            className="p-1 text-gray-500 hover:text-gray-900 rounded"
          >
            <CloseIcon className="w-4 h-4" />
          </button>
        </div>

        {error && (
          <div role="alert" className="mt-3 p-2.5 text-sm text-red-800 bg-red-50 border border-red-200 rounded">
            {error}
          </div>
        )}

        <div className="flex-1 min-h-0 overflow-y-auto">
          {!preview && !error && (
            <p className="py-8 text-center text-sm text-gray-600">Checking with what this label has learned...</p>
          )}
          {preview && !hasSuggestions && (
            <p className="py-8 text-center text-sm text-gray-600">
              Checked {preview.checked.toLocaleString()} email{preview.checked === 1 ? "" : "s"}. Nothing to change.
            </p>
          )}
          {preview && hasSuggestions && (
            <>
              <SuggestionList
                title="Add to this label"
                hint="These look like a match now. Untick any that don’t belong."
                items={preview.add}
                ticked={ticked}
                onToggle={toggle}
                isDisabled={isSaving}
              />
              <SuggestionList
                title="Still belong here?"
                hint="OmniLabel is less sure about these. Tick any you want to remove."
                items={preview.remove}
                ticked={ticked}
                onToggle={toggle}
                isDisabled={isSaving}
              />
            </>
          )}
        </div>

        <div className="pt-4 mt-4 flex items-center justify-end gap-2 border-t border-gray-200">
          <button
            type="button"
            onClick={onClose}
            disabled={isSaving}
            className="px-3 py-1.5 text-sm font-medium text-gray-700 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
          >
            {hasSuggestions ? "Cancel" : "Close"}
          </button>
          {hasSuggestions && (
            <button
              type="button"
              onClick={handleApply}
              disabled={isSaving || !canApply}
              className={`px-4 py-1.5 text-sm font-medium rounded disabled:opacity-50 ${
                add.length + remove.length > 0 || !canApply
                  ? "text-white bg-[#1b2a4a] hover:bg-[#111c33]"
                  : "text-gray-700 bg-white hover:bg-gray-50 border border-gray-300"
              }`}
            >
              {isSaving ? "Saving..." : canApply ? actionText(preview!.add.length, add.length, remove.length) : "Remove"}
            </button>
          )}
        </div>
      </div>
    </div>
  );
}
