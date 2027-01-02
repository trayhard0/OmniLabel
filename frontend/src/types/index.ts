export type SmartLabel = {
  id: number;
  slug: string;
  name: string;
  gmailLabelName: string;
  icon: string;
  prompt: string;
  gmailQuery: string;
  emailCount: number;
  modelVersion: number;
  positiveCount: number;
  exampleCount: number;
  confirmedCount: number;
  unlabelCount: number;
  usesTrainedModel: boolean;
  createdAt: string;
};

export type CachedEmail = {
  id: string;
  sender: string;
  subject: string;
  snippet: string;
  emailDate: string;
  isPromotional?: boolean;
};

export type PickerEmailsResponse = {
  emails: CachedEmail[];
  source: "gmail-live" | "cache-fallback";
  query: string;
  count: number;
  warning?: string | null;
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
  isExample: boolean;
  labeledAt: string;
};

export type ReviewQueueItem = {
  id: string;
  sender: string;
  subject: string;
  snippet: string;
  emailDate: string;
  score: number;
};

export type ReviewQueueResponse = {
  items: ReviewQueueItem[];
  threshold: number;
  candidatesScored: number;
};

export type RecheckSuggestion = ReviewQueueItem;

export type RecheckPreview = {
  add: RecheckSuggestion[];
  remove: RecheckSuggestion[];
  checked: number;
};

/** reject: suggested, but the user unticked it. */
export type RecheckChoices = {
  add: string[];
  reject: string[];
  remove: string[];
};

export type RecheckResult = {
  added: number;
  removed: number;
  rejected: number;
  notRemoved: number;
};

export type TrainingStats = {
  labelId: number;
  modelVersion: number;
  lastTrainedAt: string | null;
  exampleCount: number;
  confirmedCount: number;
  totalPositives: number;
  unlabelCount: number;
  usesTrainedModel: boolean;
};

export type SyncResult = {
  fetched: number;
  evaluated: number;
  matched: number;
  alreadyStored: number;
  failed: number;
};

export type ReconcileResult = {
  gmailTotal: number;
  dbTotal: number;
  addedFromGmail: number;
  removedFromDb: number;
  unlabelsDetected: number;
  deletedIgnored: number;
  notChecked: number;
};

export type EmailAuditItem = {
  id: string;
  sender: string;
  subject: string;
  isMatch: boolean;
  score: number;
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
  score: number;
  source?: string;
  message?: string;
  audit?: EmailAuditItem[];
  queryMatchCount?: number;
  fallbackCount?: number;
  queryWarning?: string;
  failedCount?: number;
};

export type CreateLabelRequest = {
  name: string;
  prompt: string;
  icon?: string;
  gmailQuery?: string;
  exampleEmailIds?: string[];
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

export interface AppUpdate {
  /** The version that is running, or null when running from source. */
  current: string | null;
  /** These two are null when there is no newer version. */
  version: string | null;
  url: string | null;
  /** False if the download could not be checked, so it has to be installed by hand. */
  canInstall: boolean;
  state: "idle" | "downloading" | "installing" | "restarting" | "failed";
  message: string;
}

export interface AutoSync {
  enabled: boolean;
  running: boolean;
  status: "off" | "waiting" | "ok" | "retrying" | "sign-in-needed";
  message: string;
  lastSuccessAt: string | null;
  changes: number;
  intervalMinutes: number;
  /** Local time such as "08:50" when checking once a day, otherwise null. */
  dailyAt: string | null;
  nextCheckAt: string | null;
  startsWithWindows: boolean;
}
