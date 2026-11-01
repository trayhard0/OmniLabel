import React from "react";
import type { LabeledEmail } from "../types";
import { ExternalLinkIcon, TrashIcon } from "./Icons";
import { decodeHtmlEntities } from "../utils/format";

interface EmailCardProps {
  email: LabeledEmail;
  onUntag: (messageId: string) => void;
  isUntagging?: boolean;
}

export function EmailCard({ email, onUntag, isUntagging = false }: EmailCardProps) {
  // Format sender to clean display name and decode entities
  const rawSender = email.sender
    ? email.sender.replace(/<.*?>/, "").trim() || email.sender
    : "Unknown Sender";
  const cleanSender = decodeHtmlEntities(rawSender.replace(/^"(.*)"$/, "$1"));

  // Format date safely
  const formattedDate = (() => {
    try {
      if (!email.emailDate) return "Recent";
      const num = Number(email.emailDate);
      const d = !isNaN(num) && num > 10000000000 ? new Date(num) : new Date(email.emailDate);
      if (isNaN(d.getTime())) return "Recent";
      return d.toLocaleDateString("en-US", {
        month: "short",
        day: "numeric",
        hour: "numeric",
        minute: "2-digit",
      });
    } catch {
      return "Recent";
    }
  })();

  const gmailUrl = `https://mail.google.com/mail/u/0/#all/${email.id}`;

  return (
    <div className="group relative bg-[#18181b] hover:bg-[#202024] border border-[#27272a] hover:border-[#3f3f46] rounded-lg p-4 transition-all duration-150 shadow-sm">
      <div className="flex items-start justify-between gap-4">
        {/* Left: Sender & Subject */}
        <div className="flex-1 min-w-0">
          <div className="flex items-center gap-2 mb-1">
            <span className="font-semibold text-sm text-[#f4f4f5] truncate">
              {cleanSender}
            </span>
            <span className="text-xs text-[#71717a]">·</span>
            <span className="text-xs text-[#a1a1aa] whitespace-nowrap">
              {formattedDate}
            </span>
          </div>

          <h3 className="text-sm font-medium text-[#e4e4e7] leading-snug mb-2 group-hover:text-white transition-colors">
            {decodeHtmlEntities(email.subject || "(No Subject)")}
          </h3>

          <p className="text-xs text-[#a1a1aa] line-clamp-2 leading-relaxed">
            {decodeHtmlEntities(email.snippet)}
          </p>
        </div>

        {/* Right: Actions */}
        <div className="flex items-center gap-1.5 opacity-80 group-hover:opacity-100 transition-opacity shrink-0">
          <a
            href={gmailUrl}
            target="_blank"
            rel="noreferrer"
            title="Open in Gmail"
            className="p-1.5 text-[#a1a1aa] hover:text-white hover:bg-[#27272a] rounded transition-colors"
          >
            <ExternalLinkIcon className="w-4 h-4" />
          </a>

          <button
            onClick={() => onUntag(email.id)}
            disabled={isUntagging}
            title="Untag (Remove from Gmail & correct model)"
            className="p-1.5 text-[#a1a1aa] hover:text-red-400 hover:bg-red-500/10 rounded transition-colors disabled:opacity-50"
          >
            <TrashIcon className="w-4 h-4" />
          </button>
        </div>
      </div>

      {/* Footer Info Pill */}
      <div className="mt-3 pt-2.5 border-t border-[#27272a]/60 flex items-center justify-between text-[11px] text-[#71717a]">
        <div className="flex items-center gap-2">
          <span className="px-1.5 py-0.5 rounded bg-[#27272a] text-[#a1a1aa] font-mono">
            {Math.round(email.confidence * 100)}% match
          </span>
          <span className="truncate max-w-[200px]">
            {email.classificationSource}
          </span>
        </div>

        {email.isUserCorrected && (
          <span className="text-indigo-400 font-medium">User Verified</span>
        )}
      </div>
    </div>
  );
}

