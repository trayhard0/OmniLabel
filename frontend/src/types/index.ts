export type SmartLabel = {
  id: number;
  slug: string;
  name: string;
  gmailLabelName: string;
  icon: string;
  prompt: string;
  gmailQuery: string;
  emailCount: number;
  createdAt: string;
};

export type LabeledEmail = {
  id: string;
  smartLabelId: number;
  sender: string;
  subject: string;
  snippet: string;
  emailDate: string;
  confidence: number;
  classificationSource: string;
  isUserCorrected: boolean;
  labeledAt: string;
};

export type SyncResult = {
  fetched: number;
  evaluated: number;
  matched: number;
  alreadyStored: number;
};

export type EmailAuditItem = {
  id: string;
  sender: string;
  subject: string;
  isMatch: boolean;
  latencyMs: number;
  confidence?: number;
  source: string;
  details?: string;
};

export type SyncProgressEvent = {
  type: "init" | "progress" | "complete" | "error";
  evaluated: number;
  matched: number;
  targetMatches: number;
  currentSubject?: string;
  currentSender?: string;
  isMatch: boolean;
  latencyMs: number;
  confidence?: number;
  source?: string;
  message?: string;
  audit?: EmailAuditItem[];
  queryMatchCount?: number;
  fallbackCount?: number;
  queryWarning?: string;
};

export type CreateLabelRequest = {
  name: string;
  prompt: string;
  icon?: string;
  gmailQuery?: string;
};

export type UpdateLabelRequest = {
  name: string;
  prompt: string;
  icon?: string;
  gmailQuery?: string;
  resetModel?: boolean;
  isResetModel?: boolean;
  clearExistingEmails?: boolean;
  isClearExistingEmails?: boolean;
};
