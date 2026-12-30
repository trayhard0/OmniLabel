/**
 * Cleanly decode HTML entities from email subjects and snippets.
 */
export function decodeHtmlEntities(text: string | null | undefined): string {
  if (!text) return "";
  return text
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&#x27;/g, "'")
    .replace(/&apos;/g, "'")
    .replace(/&nbsp;/g, " ")
    .replace(/&#(\d+);/g, (_, code) => {
      try {
        return String.fromCharCode(parseInt(code, 10));
      } catch {
        return _;
      }
    })
    .replace(/&#x([0-9a-f]+);/gi, (_, code) => {
      try {
        return String.fromCharCode(parseInt(code, 16));
      } catch {
        return _;
      }
    });
}

/**
 * Format an email timestamp (ISO string or epoch ms) into a clear readable date
 * that always shows the year so users can immediately spot fresh vs. stale mail.
 */
export function formatEmailDate(value: string | number | null | undefined): string {
  if (value === null || value === undefined || value === "") return "Unknown date";
  try {
    const num = Number(value);
    const d = !isNaN(num) && num > 10000000000 ? new Date(num) : new Date(value);
    if (isNaN(d.getTime())) return "Unknown date";
    return d.toLocaleDateString("en-US", {
      month: "short",
      day: "numeric",
      year: "numeric",
    });
  } catch {
    return "Unknown date";
  }
}

export function formatEmailDateTime(value: string | number | null | undefined): string {
  if (value === null || value === undefined || value === "") return "Unknown date";
  try {
    const num = Number(value);
    const d = !isNaN(num) && num > 10000000000 ? new Date(num) : new Date(value);
    if (isNaN(d.getTime())) return "Unknown date";
    return d.toLocaleDateString("en-US", {
      month: "short",
      day: "numeric",
      year: "numeric",
      hour: "numeric",
      minute: "2-digit",
    });
  } catch {
    return "Unknown date";
  }
}


/** Time for today, day and month for this year, and the year only when it is an older one. */
export function formatShortDate(value: string | null | undefined): string {
  const d = new Date(value || "");
  if (isNaN(d.getTime())) return "Unknown date";
  const now = new Date();
  if (d.toDateString() === now.toDateString()) {
    return d.toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit" });
  }
  return d.toLocaleDateString("en-US", {
    month: "short",
    day: "numeric",
    year: d.getFullYear() === now.getFullYear() ? undefined : "numeric",
  });
}

/** The display name from a From header, without the address or surrounding quotes. */
export function senderName(from: string | null | undefined): string {
  const name = (from || "").replace(/<.*?>/, "").trim() || from || "Unknown sender";
  return decodeHtmlEntities(name).replace(/^"(.*)"$/, "$1");
}
