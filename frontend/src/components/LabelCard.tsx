import type { SmartLabel } from "../types";
import { MoreIcon, PlusIcon } from "./Icons";
import { Menu } from "./Menu";

interface LabelCardProps {
  label: SmartLabel;
  isSyncing: boolean;
  isReconciling: boolean;
  onAddEmails: (maxCandidates: number) => void;
  onPickExamples: () => void;
  onEdit: () => void;
  onImportFromGmail: () => void;
  onClearAll: () => void;
  onDelete: () => void;
}

const SETUP_STEPS = [
  ["Pick 5–10 example emails", "Show OmniLabel what belongs in this label."],
  ["Add emails", "It scans your recent mail and labels the ones that match."],
  ["Correct its mistakes", "Every answer teaches it what you mean."],
];

/** Most of the improvement in the benchmark comes before this point. See "How many questions are enough?" there. */
const EXAMPLE_GOAL = 10;
const ANSWER_GOAL = 20;

function GoalBar({ name, count, goal }: { name: string; count: number; goal: number }) {
  const isReached = count >= goal;
  return (
    <div className="flex items-center gap-3">
      <span className="w-32 shrink-0">{name}</span>
      <div
        role="progressbar"
        aria-label={name}
        aria-valuenow={Math.min(count, goal)}
        aria-valuemin={0}
        aria-valuemax={goal}
        aria-valuetext={`${count}, goal ${goal}`}
        className="w-24 sm:w-32 h-2 bg-gray-200 rounded-full overflow-hidden"
      >
        <div
          className={`h-full ${isReached ? "bg-emerald-600" : "bg-[#1b2a4a]"}`}
          style={{ width: `${Math.min(100, (count / goal) * 100)}%` }}
        />
      </div>
      <span className="whitespace-nowrap">{isReached ? `${count} ✓` : `${count} of ${goal}`}</span>
    </div>
  );
}

export function LabelCard({
  label,
  isSyncing,
  isReconciling,
  onAddEmails,
  onPickExamples,
  onEdit,
  onImportFromGmail,
  onClearAll,
  onDelete,
}: LabelCardProps) {
  const isTrained = label.usesTrainedModel;
  const answerCount = label.confirmedCount + label.unlabelCount;

  return (
    <section className="bg-white border border-gray-300 rounded-md p-5">
      <div className="flex flex-col sm:flex-row sm:items-start justify-between gap-4">
        <div className="min-w-0">
          <h1 className="text-xl font-bold text-gray-900 break-words">{label.name}</h1>
          {label.prompt && label.prompt !== label.name && (
            <p className="text-sm text-gray-600 mt-1 max-w-xl leading-relaxed">{label.prompt}</p>
          )}
        </div>

        <div className="shrink-0 flex items-center gap-2">
          {isTrained && (
            <>
              <div className="flex">
                <button
                  onClick={() => onAddEmails(100)}
                  disabled={isSyncing}
                  title="Scan your 100 most recent matching emails"
                  className="flex items-center gap-1.5 px-3 py-2 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded-l disabled:opacity-50 whitespace-nowrap"
                >
                  <PlusIcon className="w-4 h-4" />
                  {isSyncing ? "Scanning..." : "Add emails"}
                </button>
                <Menu
                  label="Choose how many emails to scan"
                  trigger="▾"
                  disabled={isSyncing}
                  triggerClassName="h-full px-2.5 text-sm text-white bg-[#1b2a4a] hover:bg-[#111c33] border-l border-white/25 rounded-r disabled:opacity-50"
                  items={[
                    {
                      label: "Scan 100 emails",
                      hint: "Up to 20 seconds the first time",
                      onSelect: () => onAddEmails(100),
                    },
                    {
                      label: "Scan 500 emails",
                      hint: "About 2 minutes the first time",
                      onSelect: () => onAddEmails(500),
                    },
                  ]}
                />
              </div>
              <button
                onClick={onPickExamples}
                disabled={isSyncing}
                className="px-3 py-2 text-sm font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50 whitespace-nowrap"
              >
                Add examples
              </button>
            </>
          )}
          <Menu
            label="Label options"
            trigger={<MoreIcon className="w-5 h-5" />}
            triggerClassName="p-2 text-gray-600 hover:text-gray-900 hover:bg-gray-100 rounded"
            items={[
              { label: "Edit label", hint: "Name, description and Gmail search", onSelect: onEdit },
              {
                label: isReconciling ? "Importing..." : "Import changes from Gmail",
                hint: "Pick up emails you labeled or unlabeled there",
                onSelect: onImportFromGmail,
                disabled: isSyncing || isReconciling,
              },
              {
                label: "Remove all emails…",
                hint: "Keep the label, but empty it",
                onSelect: onClearAll,
                danger: true,
                disabled: isSyncing || label.emailCount === 0,
              },
              {
                label: "Delete label…",
                hint: "Also deletes it from Gmail",
                onSelect: onDelete,
                danger: true,
                disabled: isSyncing,
              },
            ]}
          />
        </div>
      </div>

      {isTrained ? (
        <div className="mt-4 space-y-1.5 text-sm text-gray-700">
          <GoalBar name="Examples" count={label.exampleCount} goal={EXAMPLE_GOAL} />
          <GoalBar name="Yes or no answers" count={answerCount} goal={ANSWER_GOAL} />
        </div>
      ) : (
        <div className="mt-5 pt-5 border-t border-gray-200">
          <ol className="grid gap-4 sm:grid-cols-3">
            {SETUP_STEPS.map(([title, detail], i) => (
              <li key={title} className="flex gap-3">
                <span
                  className={`w-6 h-6 rounded-full flex items-center justify-center text-xs font-bold shrink-0 ${
                    i === 0 ? "bg-[#1b2a4a] text-white" : "bg-gray-200 text-gray-600"
                  }`}
                >
                  {i + 1}
                </span>
                <div>
                  <div className="text-sm font-semibold text-gray-900">{title}</div>
                  <p className="text-sm text-gray-600 mt-0.5">{detail}</p>
                </div>
              </li>
            ))}
          </ol>
          <button
            onClick={onPickExamples}
            disabled={isSyncing}
            className="mt-5 px-4 py-2 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
          >
            Pick examples
          </button>
        </div>
      )}
    </section>
  );
}
