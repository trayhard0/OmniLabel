import { AutoSyncMenu } from "./AutoSyncMenu";
import { MoreIcon } from "./Icons";
import { Menu } from "./Menu";
import { UpdateButton } from "./UpdateButton";

interface HeaderProps {
  onOpenHardResetModal: () => void;
  onAutoSyncChange: () => void;
  isSyncing: boolean;
}

export function Header({ onOpenHardResetModal, onAutoSyncChange, isSyncing }: HeaderProps) {
  return (
    <header className="sticky top-0 z-40 bg-white border-b border-gray-300 w-full">
      <div className="max-w-6xl mx-auto px-4 sm:px-6 flex items-center h-14 gap-2">
        <div className="flex items-center gap-2 mr-auto">
          <div className="w-7 h-7 rounded bg-[#1b2a4a] flex items-center justify-center text-white font-bold text-sm">
            O
          </div>
          <span className="font-bold text-base text-gray-900">OmniLabel</span>
        </div>

        <UpdateButton />
        <AutoSyncMenu onNewLabels={onAutoSyncChange} />
        <Menu
          label="More options"
          trigger={<MoreIcon className="w-5 h-5" />}
          triggerClassName="p-1.5 text-gray-600 hover:text-gray-900 hover:bg-gray-100 rounded"
          items={[
            {
              label: "Reset OmniLabel…",
              hint: "Delete all labels and training, and start over",
              onSelect: onOpenHardResetModal,
              danger: true,
              disabled: isSyncing,
            },
          ]}
        />
      </div>
    </header>
  );
}
