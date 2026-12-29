import React from "react";
import type { LabeledEmail } from "../types";
import { ExternalLinkIcon, TrashIcon } from "./Icons";
import { decodeHtmlEntities, formatEmailDateTime } from "../utils/format";

interface EmailCardProps {
  email: LabeledEmail;
  onUntag: (messageId: string) => void;
  onConfirm?: (messageId: string) => void;
  isUntagging?: boolean;
  isConfirming?: boolean;
}

export function EmailCard({
  email,
  onUntag,
  onConfirm,
  isUntagging = false,
  isConfirming = false,
}: EmailCardProps) {
  const rawSender = email.sender
    ? email.sender.replace(/<.*?>/, "").trim() || email.sender
    : "Unknown Sender";
  const cleanSender = decodeHtmlEntities(rawSender.replace(/^"(.*)"$/, "$1"));
  const formattedDate = formatEmailDateTime(email.emailDate);

  const gmailUrl = `https://mail.google.com/mail/u/0/#all/${email.id}`;
  const isVerified = email.isExample || email.isUserCorrected;

  return (
    <div className="bg-white border border-gray-300 hover:border-gray-400 rounded-md p-4">
      <div className="flex items-start justify-between gap-4">
        <div className="flex-1 min-w-0">
          <div className="flex items-center gap-2 mb-1">
            <span className="font-semibold text-sm text-gray-900 truncate">
              {cleanSender}
            </span>
            <span className="text-xs text-gray-400">·</span>
            <span className="text-xs text-gray-600 whitespace-nowrap font-mono">
              {formattedDate}
            </span>
          </div>

          <h3 className="text-sm font-medium text-gray-900 leading-snug mb-1.5">
            {decodeHtmlEntities(email.subject || "(No Subject)")}
          </h3>

          <p className="text-xs text-gray-600 line-clamp-2 leading-relaxed">
            {decodeHtmlEntities(email.snippet)}
          </p>
        </div>

        {/* Actions: confirm, open in Gmail, untag */}
        <div className="flex items-center gap-1 shrink-0">
          {!isVerified && onConfirm && (
            <button
              onClick={() => onConfirm(email.id)}
              disabled={isConfirming}
              title="Confirm match (adds to training examples)"
              className="px-2 py-1 text-emerald-800 hover:bg-emerald-50 border border-transparent hover:border-emerald-200 rounded disabled:opacity-50 text-xs font-bold leading-none"
            >
              ✓
            </button>
          )}

          <a
            href={gmailUrl}
            target="_blank"
            rel="noreferrer"
            title="Open in Gmail"
            className="p-1.5 text-gray-600 hover:text-gray-900 hover:bg-gray-100 rounded"
          >
            <ExternalLinkIcon className="w-4 h-4" />
          </a>

          <button
            onClick={() => onUntag(email.id)}
            disabled={isUntagging}
            title="Remove label from Gmail and use as negative example"
            className="p-1.5 text-gray-600 hover:text-red-700 hover:bg-red-50 rounded disabled:opacity-50"
          >
            <TrashIcon className="w-4 h-4" />
          </button>
        </div>
      </div>

      {/* Footer Info: raw score only */}
      <div className="mt-3 pt-2 border-t border-gray-200 flex items-center justify-between text-[11px] text-gray-600">
        <div className="flex items-center gap-2">
          {!email.isExample && (
            <span className="px-1.5 py-0.5 rounded bg-gray-100 border border-gray-200 text-gray-800 font-mono">
              score {Number(email.confidence).toFixed(3)}
            </span>
          )}
          <span className="truncate max-w-[200px] text-gray-500">
            {email.classificationSource}
          </span>
        </div>

        {email.isExample ? (
          <span className="text-[#1b2a4a] font-semibold">Seed example</span>
        ) : email.isUserCorrected ? (
          <span className="text-emerald-800 font-semibold">Confirmed</span>
        ) : null}
      </div>
    </div>
  );
}
