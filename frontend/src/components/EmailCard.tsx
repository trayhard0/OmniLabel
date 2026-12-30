import type { LabeledEmail } from "../types";
import { CheckIcon, CloseIcon, ExternalLinkIcon } from "./Icons";
import { decodeHtmlEntities, formatEmailDateTime, formatShortDate, senderName } from "../utils/format";

interface EmailCardProps {
  email: LabeledEmail;
  onUntag: (messageId: string) => void;
  onConfirm?: (messageId: string) => void;
  isUntagging?: boolean;
  isConfirming?: boolean;
}

/** Why the email is here, in words. The exact score stays available on hover. */
function describe(email: LabeledEmail): { text: string; title?: string; className: string } {
  if (email.isExample) return { text: "Your example", className: "text-[#1b2a4a] bg-slate-100" };
  if (email.isUserCorrected) return { text: "Confirmed", className: "text-emerald-800 bg-emerald-50" };
  if (email.classificationSource === "gmail-sync") {
    return { text: "Labeled in Gmail", className: "text-gray-700 bg-gray-100" };
  }
  const score = Number(email.confidence);
  const title = `Score ${score.toFixed(3)} out of 1`;
  if (score >= 0.8) return { text: "Strong match", title, className: "text-gray-700 bg-gray-100" };
  if (score >= 0.6) return { text: "Likely match", title, className: "text-gray-700 bg-gray-100" };
  return { text: "Not sure", title, className: "text-amber-800 bg-amber-50" };
}

export function EmailCard({
  email,
  onUntag,
  onConfirm,
  isUntagging = false,
  isConfirming = false,
}: EmailCardProps) {
  const status = describe(email);
  const canConfirm = !email.isExample && !email.isUserCorrected && onConfirm;
  const isBusy = isUntagging || isConfirming;

  return (
    <li className="px-4 py-3 hover:bg-gray-50 flex flex-col sm:flex-row sm:items-center gap-2 sm:gap-4">
      <div className="flex-1 min-w-0">
        <div className="flex items-baseline gap-2">
          <span className="font-semibold text-sm text-gray-900 truncate">{senderName(email.sender)}</span>
          <span
            className="text-xs text-gray-500 whitespace-nowrap ml-auto sm:ml-0"
            title={formatEmailDateTime(email.emailDate)}
          >
            {formatShortDate(email.emailDate)}
          </span>
        </div>
        <a
          href={`https://mail.google.com/mail/u/0/#all/${email.id}`}
          target="_blank"
          rel="noreferrer"
          title="Open in Gmail"
          className="flex items-center gap-1.5 text-sm text-gray-900 hover:underline w-fit max-w-full"
        >
          <span className="truncate">{decodeHtmlEntities(email.subject) || "(No subject)"}</span>
          <ExternalLinkIcon className="w-3.5 h-3.5 text-gray-400 shrink-0" />
        </a>
        <p className="text-xs text-gray-500 truncate mt-0.5">{decodeHtmlEntities(email.snippet)}</p>
      </div>

      <div className="flex items-center gap-1.5 shrink-0">
        <span
          title={status.title}
          className={`px-2 py-0.5 rounded text-xs font-medium whitespace-nowrap mr-auto sm:mr-1 ${status.className}`}
        >
          {status.text}
        </span>
        {canConfirm && (
          <button
            onClick={() => onConfirm(email.id)}
            disabled={isBusy}
            title="This email belongs here"
            className="flex items-center gap-1 px-2 py-1 text-xs font-medium text-emerald-800 bg-white hover:bg-emerald-50 border border-gray-300 hover:border-emerald-300 rounded disabled:opacity-50"
          >
            <CheckIcon className="w-3.5 h-3.5" />
            Correct
          </button>
        )}
        <button
          onClick={() => onUntag(email.id)}
          disabled={isBusy}
          title="This email does not belong here. Removes the label in Gmail too."
          className="flex items-center gap-1 px-2 py-1 text-xs font-medium text-gray-700 hover:text-red-700 bg-white hover:bg-red-50 border border-gray-300 hover:border-red-300 rounded disabled:opacity-50"
        >
          <CloseIcon className="w-3.5 h-3.5" />
          Remove
        </button>
      </div>
    </li>
  );
}
