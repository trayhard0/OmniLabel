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

