import type { SmartLabel } from "../types";
import { PlusIcon } from "./Icons";

interface LabelNavProps {
  labels: SmartLabel[];
  activeLabelId: number | null;
  onSelect: (id: number) => void;
  onCreate: () => void;
}

/** Label list: a sidebar on wide screens, a scrolling strip on narrow ones. */
export function LabelNav({ labels, activeLabelId, onSelect, onCreate }: LabelNavProps) {
  return (
    <nav aria-label="Labels" className="md:w-56 md:shrink-0 md:sticky md:top-20 md:self-start">
      <div className="flex items-center gap-2 md:block">
        <div className="flex md:flex-col gap-1 overflow-x-auto no-scrollbar min-w-0 flex-1 md:max-h-[calc(100vh-10rem)] md:overflow-y-auto">
          {labels.map((l) => {
            const isActive = l.id === activeLabelId;
            return (
              <button
                key={l.id}
                onClick={() => onSelect(l.id)}
                aria-current={isActive ? "page" : undefined}
                className={`flex items-center justify-between gap-2 px-3 py-2 rounded-md text-sm text-left shrink-0 ${
                  isActive
                    ? "bg-[#1b2a4a] text-white font-semibold"
                    : "text-gray-700 hover:bg-gray-200 hover:text-gray-900"
                }`}
              >
                <span className="whitespace-nowrap md:whitespace-normal md:break-words min-w-0">{l.name}</span>
                {l.usesTrainedModel ? (
                  <span className={`text-xs tabular-nums ${isActive ? "text-white/80" : "text-gray-500"}`}>
                    {l.emailCount}
                  </span>
                ) : (
                  <span
                    className={`text-xs whitespace-nowrap ${isActive ? "text-amber-200" : "text-amber-700"}`}
                    title="Needs example emails before it can label anything"
                  >
                    Set up
                  </span>
                )}
              </button>
            );
          })}
        </div>

        <button
          onClick={onCreate}
          className="flex items-center gap-1.5 px-3 py-2 md:mt-2 md:w-full rounded-md text-sm font-medium text-gray-700 hover:text-gray-900 bg-white hover:bg-gray-50 border border-gray-300 shrink-0"
        >
          <PlusIcon className="w-4 h-4" />
          <span>New label</span>
        </button>
      </div>
    </nav>
  );
}
