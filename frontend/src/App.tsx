import React, { useState, useEffect, useCallback, useRef } from "react";
import type { SmartLabel, LabeledEmail, SyncProgressEvent, EmailAuditItem, UpdateLabelRequest } from "./types";
import * as api from "./api/client";
import { Header } from "./components/Header";
import { EmailList } from "./components/EmailList";
import { CreateLabelModal } from "./components/CreateLabelModal";
import { EditLabelModal } from "./components/EditLabelModal";
import { ToastContainer, type ToastMessage } from "./components/Toast";
import { SyncProgressDrawer } from "./components/SyncProgressDrawer";
import { SyncAuditModal } from "./components/SyncAuditModal";
import { HardResetModal } from "./components/HardResetModal";
import { PickExamplesModal } from "./components/PickExamplesModal";
import { QuickReviewPanel } from "./components/QuickReviewPanel";
import { TrashIcon, PencilIcon } from "./components/Icons";

export default function App() {
  const [labels, setLabels] = useState<SmartLabel[]>([]);
  const [activeLabelId, setActiveLabelId] = useState<number | null>(null);
  const [emails, setEmails] = useState<LabeledEmail[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [isSyncing, setIsSyncing] = useState(false);
  const [isReconciling, setIsReconciling] = useState(false);
  const [syncProgress, setSyncProgress] = useState<SyncProgressEvent | null>(null);
  const [syncingLabelId, setSyncingLabelId] = useState<number | null>(null);
  const [syncingLabelName, setSyncingLabelName] = useState<string>("");
  const [isCreateModalOpen, setIsCreateModalOpen] = useState(false);
  const [isEditModalOpen, setIsEditModalOpen] = useState(false);
  const [isHardResetModalOpen, setIsHardResetModalOpen] = useState(false);
  const [pickExamplesLabel, setPickExamplesLabel] = useState<SmartLabel | null>(null);
  const [hiddenReviewIds, setHiddenReviewIds] = useState<Set<number>>(new Set());
  const [reviewRefreshKey, setReviewRefreshKey] = useState(0);
  const [toasts, setToasts] = useState<ToastMessage[]>([]);
  const [auditReport, setAuditReport] = useState<EmailAuditItem[] | null>(null);
  const [auditLabelName, setAuditLabelName] = useState<string>("");
  const [lastQueryStats, setLastQueryStats] = useState<{ queryMatchCount?: number; fallbackCount?: number; queryWarning?: string } | null>(null);
  const [isAuditModalOpen, setIsAuditModalOpen] = useState(false);

  const stopSyncRef = useRef<(() => void) | null>(null);
  const currentAuditRef = useRef<EmailAuditItem[]>([]);
  const refreshTimeoutRef = useRef<any>(null);
  const activeLabelIdRef = useRef<number | null>(activeLabelId);

  useEffect(() => {
    activeLabelIdRef.current = activeLabelId;
  }, [activeLabelId]);

  const addToast = (text: string, type: "success" | "info" | "error" = "success") => {
    const id = `${Date.now()}-${Math.random()}`;
    setToasts((prev) => [...prev, { id, text, type }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, 4500);
  };

  const dismissToast = (id: string) => {
    setToasts((prev) => prev.filter((t) => t.id !== id));
  };

  // Load smart labels on mount
  const loadLabels = useCallback(async () => {
    try {
      const data = await api.fetchLabels();
      setLabels(data);
      if (data.length > 0 && activeLabelId === null) {
        setActiveLabelId(data[0].id);
      }
    } catch (err: any) {
      console.error("Failed to load labels:", err);
      addToast("Failed to connect to backend", "error");
    } finally {
      setIsLoading(false);
    }
  }, [activeLabelId]);

  useEffect(() => {
    loadLabels();
  }, [loadLabels]);

  // Load emails whenever active label changes
  const loadEmails = useCallback(async (labelId: number) => {
    try {
      const data = await api.fetchLabelEmails(labelId);
      setEmails(data);
    } catch (err: any) {
      console.error("Failed to load emails for label:", err);
    }
  }, []);

  useEffect(() => {
    if (activeLabelId !== null) {
      setEmails([]);
      loadEmails(activeLabelId);
    }
  }, [activeLabelId, loadEmails]);

  // Automatic sync labeled something in the background
  const handleAutoSyncChange = useCallback(() => {
    loadLabels();
    if (activeLabelIdRef.current !== null) loadEmails(activeLabelIdRef.current);
  }, [loadLabels, loadEmails]);

  const activeLabel = labels.find((l) => l.id === activeLabelId);

  // Add emails: scan Gmail and classify matching emails into the active label
  const handleAddEmails = (candidates: any = 100) => {
    if (!activeLabelId || !activeLabel || isSyncing) return;
    if (!activeLabel.usesTrainedModel) {
      setPickExamplesLabel(activeLabel);
      addToast(`Pick 5–10 example emails to train "${activeLabel.name}" before adding emails.`, "info");
      return;
    }
    const currentSyncId = activeLabelId;
    const currentSyncLabelName = activeLabel.name;
    const maxCandidates = typeof candidates === "number" && !isNaN(candidates) && candidates > 0 ? candidates : 100;
    setIsSyncing(true);
    setSyncingLabelId(currentSyncId);
    setSyncingLabelName(currentSyncLabelName);
    currentAuditRef.current = [];
    let serverAuditReceived = false;
    let failedCount = 0;

    setSyncProgress({
      type: "progress",
      evaluated: 0,
      matched: 0,
      targetMatches: maxCandidates,
      currentSubject: `Connecting to Gmail (scanning up to ${maxCandidates} emails)...`,
      isMatch: false,
      score: 0,
    });

    const closeStream = api.syncLabelStream(
      currentSyncId,
      (event) => {
        setSyncProgress(event);

        if (event.type === "progress" && event.currentSubject) {
          currentAuditRef.current.push({
            id: `audit-${event.evaluated}-${Date.now()}`,
            sender: event.currentSender || "Unknown",
            subject: event.currentSubject,
            isMatch: event.isMatch,
            score: event.score,
            source: event.source || "label-lr",
            details: event.message,
          });
        }

        if (event.type === "complete") {
          failedCount = event.failedCount ?? 0;
          if (event.fallbackCount && event.fallbackCount > 0) {
            setLastQueryStats({
              queryMatchCount: event.queryMatchCount,
              fallbackCount: event.fallbackCount,
              queryWarning: event.queryWarning,
            });
          } else {
            setLastQueryStats(null);
          }

          setAuditLabelName(currentSyncLabelName);
          if (event.audit && event.audit.length > 0) {
            serverAuditReceived = true;
            setAuditReport(event.audit);
            setIsAuditModalOpen(true);
          } else if (currentAuditRef.current.length > 0) {
            setAuditReport([...currentAuditRef.current]);
            setIsAuditModalOpen(true);
          }
        }

        setLabels((prev) =>
          prev.map((l) =>
            l.id === currentSyncId
              ? {
                  ...l,
                  emailCount: event.matched,
                }
              : l
          )
        );

        if (event.isMatch && event.source !== "already-labeled") {
          if (!refreshTimeoutRef.current) {
            refreshTimeoutRef.current = setTimeout(() => {
              if (activeLabelIdRef.current === currentSyncId) {
                loadEmails(currentSyncId);
              }
              refreshTimeoutRef.current = null;
            }, 300);
          }
        }
      },
      (err) => {
        console.error("Add emails stream error:", err);
        setIsSyncing(false);
        setSyncingLabelId(null);
        setSyncProgress(null);
        addToast("Connection lost while adding emails", "error");
      },
      () => {
        if (refreshTimeoutRef.current) {
          clearTimeout(refreshTimeoutRef.current);
          refreshTimeoutRef.current = null;
        }
        setIsSyncing(false);
        setSyncingLabelId(null);
        setTimeout(() => setSyncProgress(null), 3000);
        if (activeLabelIdRef.current === currentSyncId) {
          loadEmails(currentSyncId);
        }
        loadLabels();
        setHiddenReviewIds((prev) => {
          const next = new Set(prev);
          next.delete(currentSyncId);
          return next;
        });
        setReviewRefreshKey((k) => k + 1);
        if (failedCount > 0) {
          addToast(`${failedCount} email${failedCount === 1 ? "" : "s"} could not be checked for "${currentSyncLabelName}". Make sure the ML service is running, then try again.`, "error");
        } else {
          addToast(`Finished adding emails for "${currentSyncLabelName}".`, "success");
        }
        if (!serverAuditReceived && currentAuditRef.current.length > 0) {
          setAuditLabelName(currentSyncLabelName);
          setAuditReport([...currentAuditRef.current]);
          setIsAuditModalOpen(true);
        }
      },
      maxCandidates
    );

    stopSyncRef.current = closeStream;
  };

  const handleStopSync = () => {
    if (stopSyncRef.current) {
      stopSyncRef.current();
      stopSyncRef.current = null;
    }
    const stoppedLabelId = syncingLabelId;
    setIsSyncing(false);
    setSyncingLabelId(null);
    setSyncProgress(null);
    addToast("Stopped scanning", "info");
    if (stoppedLabelId && activeLabelIdRef.current === stoppedLabelId) {
      loadEmails(stoppedLabelId);
    }
    loadLabels();
  };

  // Confirm an email match (positive feedback + retrain)
  const handleConfirm = async (messageId: string) => {
    if (!activeLabelId) return;
    setEmails((prev) =>
      prev.map((e) => (e.id === messageId ? { ...e, isUserCorrected: true } : e))
    );
    try {
      await api.confirmEmail(activeLabelId, messageId);
      await loadLabels();
      addToast("Confirmed match and updated label model", "success");
    } catch (err: any) {
      console.error("Confirm error:", err);
      addToast("Failed to confirm email", "error");
      if (activeLabelId) loadEmails(activeLabelId);
    }
  };

  // Untag an email
  const handleUntag = async (messageId: string) => {
    if (!activeLabelId) return;
    setEmails((prev) => prev.filter((e) => e.id !== messageId));
    try {
      await api.untagEmail(activeLabelId, messageId);
      await loadLabels();
      addToast("Label removed from Gmail & negative feedback logged", "info");
    } catch (err: any) {
      console.error("Untag error:", err);
      addToast("Failed to untag email", "error");
      if (activeLabelId) loadEmails(activeLabelId);
    }
  };

  // Sync DB with Gmail as source of truth
  const handleSyncGmail = async () => {
    if (!activeLabelId || !activeLabel || isReconciling || isSyncing) return;
    setIsReconciling(true);
    try {
      const res = await api.reconcileLabel(activeLabelId);
      await loadLabels();
      await loadEmails(activeLabelId);
      addToast(
        `Synced with Gmail: ${res.gmailTotal} in Gmail, ${res.dbTotal} in app (+${res.addedFromGmail} added, -${res.removedFromDb} removed, ${res.unlabelsDetected} unlabels, ${res.deletedIgnored} deleted ignored${res.notChecked > 0 ? `, ${res.notChecked} could not be checked` : ""}).`,
        "info"
      );
    } catch (err: any) {
      console.error("Sync Gmail error:", err);
      addToast("Failed to sync with Gmail: " + err.message, "error");
    } finally {
      setIsReconciling(false);
    }
  };

  // Clear all emails for the active label
  const handleClearAll = async () => {
    if (!activeLabelId || !activeLabel) return;
    const count = emails.length;
    if (count === 0) return;
    const confirmed = window.confirm(
      `Clear all ${count} emails labeled as "${activeLabel.name}"?\n\nThis will remove the "${activeLabel.gmailLabelName}" label from them in Gmail and reset testing data & ML model.`
    );
    if (!confirmed) return;

    try {
      await api.clearLabel(activeLabelId);
      setEmails([]);
      await loadLabels();
      addToast(`Cleared all ${count} emails & removed "${activeLabel.gmailLabelName}" in Gmail`, "info");
    } catch (err: any) {
      console.error("Clear error:", err);
      addToast("Failed to clear emails: " + err.message, "error");
    }
  };

  // Create new label (always force example picker if no seed examples were picked in modal)
  const handleCreateLabel = async (req: any) => {
    const created = await api.createLabel(req);
    await loadLabels();
    setActiveLabelId(created.id);
    if (!created.usesTrainedModel) {
      setPickExamplesLabel(created);
      addToast(`Label "${created.name}" created — pick 5–10 examples to train it.`, "info");
    } else {
      addToast(`Label "${created.name}" created and trained with ${created.exampleCount} examples.`, "success");
    }
  };

  // Save picked examples and train label model
  const handleSaveExamples = async (labelId: number, exampleEmailIds: string[]) => {
    const updated = await api.addLabelExamples(labelId, exampleEmailIds);
    setLabels((prev) => prev.map((l) => (l.id === updated.id ? updated : l)));
    if (activeLabelIdRef.current === labelId) {
      await loadEmails(labelId);
    }
    setHiddenReviewIds((prev) => {
      const next = new Set(prev);
      next.delete(labelId);
      return next;
    });
    setReviewRefreshKey((k) => k + 1);
    addToast(`Trained "${updated.name}" (v${updated.modelVersion}) with ${updated.positiveCount} examples.`, "success");
  };

  const handleReviewAnswered = async (updated: SmartLabel, decision: "yes" | "no") => {
    setLabels((prev) => prev.map((l) => (l.id === updated.id ? updated : l)));
    if (activeLabelIdRef.current === updated.id) {
      await loadEmails(updated.id);
    }
    addToast(
      decision === "yes"
        ? `Added to "${updated.name}" and updated model.`
        : `Excluded from "${updated.name}" and updated model.`,
      decision === "yes" ? "success" : "info"
    );
  };

  // Update existing label definition, prompt, or search query
  const handleUpdateLabel = async (req: UpdateLabelRequest, syncMax?: number) => {
    if (!activeLabelId) return;
    try {
      const updated = await api.updateLabel(activeLabelId, req);
      setLabels((prev) => prev.map((l) => (l.id === updated.id ? updated : l)));
      addToast(`Category "${updated.name}" updated`, "success");
      if (syncMax) {
        setTimeout(() => {
          handleAddEmails(syncMax);
        }, 200);
      } else {
        await loadLabels();
      }
    } catch (err: any) {
      console.error("Update label error:", err);
      addToast("Failed to update label: " + err.message, "error");
    }
  };

  // Remove tracking for a smart label
  const handleDeleteLabel = async (label: SmartLabel) => {
    const confirmed = window.confirm(
      `Stop tracking "${label.name}"?\n\nThis will permanently delete this category and remove the "${label.gmailLabelName}" label from Gmail.`
    );
    if (!confirmed) return;

    try {
      await api.deleteLabel(label.id);
      addToast(`Stopped tracking "${label.name}" and removed Gmail label`, "info");
      const remaining = labels.filter((l) => l.id !== label.id);
      setLabels(remaining);
      if (activeLabelId === label.id) {
        setActiveLabelId(remaining.length > 0 ? remaining[0].id : null);
      }
      await loadLabels();
    } catch (err: any) {
      console.error("Failed to delete label:", err);
      addToast("Failed to remove label: " + err.message, "error");
    }
  };

  // Hard reset tracking back to the original 4 presets
  const handleHardReset = async (clearEmails: boolean) => {
    try {
      const restored = await api.hardReset(clearEmails);
      setLabels(restored);
      if (restored.length > 0) {
        setActiveLabelId(restored[0].id);
        await loadEmails(restored[0].id);
      }
      addToast(
        "Hard reset complete: wiped cache, databases, and ML models. Restored 4 presets.",
        "success"
      );
    } catch (err: any) {
      console.error("Hard reset failed:", err);
      addToast("Hard reset failed: " + err.message, "error");
    }
  };

  if (isLoading) {
    return (
      <div className="min-h-screen bg-[#f3f4f6] flex items-center justify-center text-gray-600 text-sm">
        Loading OmniLabel...
      </div>
    );
  }

  const defaultSlugs = new Set(["jobs", "orders", "appointments", "school"]);
  const customLabelsCount = labels.filter((l) => !defaultSlugs.has(l.slug)).length;

  return (
    <div className="min-h-screen bg-[#f3f4f6] text-gray-900">
      <Header
        labels={labels}
        activeLabelId={activeLabelId}
        onSelectLabel={setActiveLabelId}
        onOpenCreateModal={() => setIsCreateModalOpen(true)}
        onOpenHardResetModal={() => setIsHardResetModalOpen(true)}
        onDeleteLabel={handleDeleteLabel}
        onAddEmails={handleAddEmails}
        onAutoSyncChange={handleAutoSyncChange}
        isSyncing={isSyncing}
      />

      <main className="max-w-5xl mx-auto px-4 sm:px-6 py-6">
        {activeLabel ? (
          <div className="space-y-4">
            {/* Label Summary Card */}
            <div className="bg-white border border-gray-300 rounded-md p-5">
              <div className="flex flex-col sm:flex-row sm:items-start justify-between gap-4">
                <div className="min-w-0">
                  <div className="flex items-center gap-2 mb-1">
                    <h1 className="text-lg font-bold text-gray-900">
                      {activeLabel.name}
                    </h1>
                    <button
                      onClick={() => setIsEditModalOpen(true)}
                      title={`Edit "${activeLabel.name}"`}
                      className="p-1 text-gray-500 hover:text-gray-900 hover:bg-gray-100 rounded"
                    >
                      <PencilIcon className="w-3.5 h-3.5" />
                    </button>
                  </div>

                  <p className="text-xs text-gray-600 max-w-2xl leading-relaxed">
                    {activeLabel.prompt}
                  </p>

                  {/* Training Progress */}
                  <div className="mt-3 flex flex-wrap items-center gap-3 text-xs text-gray-600">
                    <span className="font-mono text-gray-800">
                      {activeLabel.positiveCount} / {activeLabel.cliffTarget} confirmed examples
                    </span>
                    <div className="w-32 h-2 bg-gray-200 border border-gray-300 rounded-sm overflow-hidden">
                      <div
                        className="h-full bg-[#1b2a4a]"
                        style={{
                          width: `${Math.min(100, Math.round((activeLabel.positiveCount / Math.max(1, activeLabel.cliffTarget)) * 100))}%`,
                        }}
                      />
                    </div>
                    <span className="text-gray-500">
                      {activeLabel.usesTrainedModel
                        ? `model v${activeLabel.modelVersion} · ${activeLabel.unlabelCount} unlabels`
                        : "untrained — pick examples first"}
                    </span>
                  </div>

                  {activeLabel.gmailQuery && (
                    <div className="mt-2.5">
                      <span
                        className="inline-block truncate max-w-full font-mono text-[11px] text-gray-700 bg-gray-100 px-2 py-0.5 rounded border border-gray-300"
                        title={activeLabel.gmailQuery}
                      >
                        {activeLabel.gmailQuery}
                      </span>
                    </div>
                  )}
                </div>

                {/* Action Buttons */}
                <div className="shrink-0 flex flex-wrap items-center gap-2">
                  {activeLabel.usesTrainedModel && hiddenReviewIds.has(activeLabel.id) && (
                    <button
                      onClick={() => {
                        setHiddenReviewIds((prev) => {
                          const next = new Set(prev);
                          next.delete(activeLabel.id);
                          return next;
                        });
                        setReviewRefreshKey((k) => k + 1);
                      }}
                      disabled={isSyncing}
                      className="px-3 py-1.5 text-xs font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
                    >
                      Quick Check
                    </button>
                  )}
                  <button
                    onClick={() => setPickExamplesLabel(activeLabel)}
                    disabled={isSyncing}
                    className="px-3 py-1.5 text-xs font-medium text-gray-800 bg-white hover:bg-gray-50 border border-gray-300 rounded disabled:opacity-50"
                  >
                    Pick Examples
                  </button>
                  <button
                    onClick={handleSyncGmail}
                    disabled={isSyncing || isReconciling}
                    title={`Sync "${activeLabel.name}" with Gmail as source of truth`}
                    className="px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded disabled:opacity-50"
                  >
                    {isReconciling ? "Syncing..." : "Sync Gmail"}
                  </button>
                  <button
                    onClick={() => handleDeleteLabel(activeLabel)}
                    disabled={isSyncing}
                    title={`Stop tracking "${activeLabel.name}" and remove this label`}
                    className="flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-red-700 bg-red-50 hover:bg-red-100 border border-red-200 rounded disabled:opacity-50"
                  >
                    <TrashIcon className="w-3.5 h-3.5" />
                    <span>Stop Tracking</span>
                  </button>
                </div>
              </div>

              {!activeLabel.usesTrainedModel && (
                <div className="mt-4 p-3 rounded bg-amber-50 border border-amber-300 flex flex-wrap items-center justify-between gap-3">
                  <div className="text-xs text-amber-900">
                    <span className="font-semibold">Not trained yet.</span>{" "}
                    <span>
                      Pick 5–10 example emails so OmniLabel does not fall back to noisy zero-shot tagging.
                    </span>
                  </div>
                  <button
                    onClick={() => setPickExamplesLabel(activeLabel)}
                    className="px-3 py-1.5 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded shrink-0"
                  >
                    Pick Examples
                  </button>
                </div>
              )}
            </div>

            {/* Optional, dismissible Yes/No quick review panel */}
            {activeLabel.usesTrainedModel && !hiddenReviewIds.has(activeLabel.id) && (
              <QuickReviewPanel
                label={activeLabel}
                refreshKey={reviewRefreshKey}
                onHide={() =>
                  setHiddenReviewIds((prev) => {
                    const next = new Set(prev);
                    next.add(activeLabel.id);
                    return next;
                  })
                }
                onAnswered={handleReviewAnswered}
              />
            )}

            {/* Email Stream */}
            <EmailList
              emails={emails}
              onUntag={handleUntag}
              onConfirm={handleConfirm}
              onClearAll={handleClearAll}
              onViewAudit={() => setIsAuditModalOpen(true)}
              hasAudit={!!(auditReport && auditReport.length > 0)}
              isSyncing={isSyncing}
              isUntrained={!activeLabel.usesTrainedModel}
              onAddEmails={handleAddEmails}
              onPickExamples={() => setPickExamplesLabel(activeLabel)}
              labelName={activeLabel.name}
            />
          </div>
        ) : (
          <div className="bg-white border border-gray-300 rounded-md text-center py-16 text-gray-600 text-sm">
            No labels configured. Click &ldquo;New&rdquo; in the top bar to create one.
          </div>
        )}
      </main>

      <CreateLabelModal
        isOpen={isCreateModalOpen}
        onClose={() => setIsCreateModalOpen(false)}
        onCreate={handleCreateLabel}
        existingNames={labels.map((l) => l.name)}
      />

      <PickExamplesModal
        isOpen={pickExamplesLabel !== null}
        label={pickExamplesLabel}
        onClose={() => setPickExamplesLabel(null)}
        onSave={handleSaveExamples}
      />

      <HardResetModal
        isOpen={isHardResetModalOpen}
        onClose={() => setIsHardResetModalOpen(false)}
        onConfirm={handleHardReset}
        customLabelsCount={customLabelsCount}
      />

      {isAuditModalOpen && (
        <SyncAuditModal
          isOpen={true}
          onClose={() => setIsAuditModalOpen(false)}
          labelName={auditLabelName || activeLabel?.name || "Emails"}
          auditItems={auditReport || []}
          queryWarning={lastQueryStats?.queryWarning}
          queryMatchCount={lastQueryStats?.queryMatchCount}
          fallbackCount={lastQueryStats?.fallbackCount}
          onEditQuery={() => {
            setIsAuditModalOpen(false);
            setIsEditModalOpen(true);
          }}
        />
      )}

      {activeLabel && (
        <EditLabelModal
          isOpen={isEditModalOpen}
          onClose={() => setIsEditModalOpen(false)}
          label={activeLabel}
          onSave={handleUpdateLabel}
          existingNames={labels.filter((l) => l.id !== activeLabel.id).map((l) => l.name)}
        />
      )}

      {/* Floating Bottom-Right Notifications & Progress Drawer */}
      <div className="fixed bottom-5 right-5 z-50 flex flex-col items-end gap-2.5 pointer-events-none">
        <ToastContainer toasts={toasts} onDismiss={dismissToast} />
        <SyncProgressDrawer
          progress={syncProgress}
          onStop={handleStopSync}
          labelName={syncingLabelName || activeLabel?.name || "Gmail"}
        />
      </div>
    </div>
  );
}
