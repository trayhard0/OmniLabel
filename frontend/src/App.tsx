import React, { useState, useEffect, useCallback, useRef } from "react";
import type { SmartLabel, LabeledEmail, SyncProgressEvent, EmailAuditItem, RecheckChoices, UpdateLabelRequest } from "./types";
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
import { RecheckModal } from "./components/RecheckModal";
import { QuickReviewPanel } from "./components/QuickReviewPanel";
import { LabelNav } from "./components/LabelNav";
import { LabelCard } from "./components/LabelCard";

export default function App() {
  const [labels, setLabels] = useState<SmartLabel[]>([]);
  const [activeLabelId, setActiveLabelId] = useState<number | null>(null);
  const [emails, setEmails] = useState<LabeledEmail[]>([]);
  const [isLoading, setIsLoading] = useState(true);
  const [isBackendDown, setIsBackendDown] = useState(false);
  const [emailsLabelId, setEmailsLabelId] = useState<number | null>(null);
  const [isSyncing, setIsSyncing] = useState(false);
  const [isReconciling, setIsReconciling] = useState(false);
  const [syncProgress, setSyncProgress] = useState<SyncProgressEvent | null>(null);
  const [syncingLabelId, setSyncingLabelId] = useState<number | null>(null);
  const [syncingLabelName, setSyncingLabelName] = useState<string>("");
  const [isCreateModalOpen, setIsCreateModalOpen] = useState(false);
  const [isEditModalOpen, setIsEditModalOpen] = useState(false);
  const [isHardResetModalOpen, setIsHardResetModalOpen] = useState(false);
  const [pickExamplesLabel, setPickExamplesLabel] = useState<SmartLabel | null>(null);
  const [recheckLabel, setRecheckLabel] = useState<SmartLabel | null>(null);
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

  const addToast = (
    text: string,
    type: "success" | "info" | "error" = "success",
    onUndo?: () => void,
    duration = onUndo ? 8000 : 4500
  ) => {
    const id = `${Date.now()}-${Math.random()}`;
    setToasts((prev) => [...prev, { id, text, type, onUndo }]);
    setTimeout(() => {
      setToasts((prev) => prev.filter((t) => t.id !== id));
    }, duration);
  };

  const dismissToast = (id: string) => {
    setToasts((prev) => prev.filter((t) => t.id !== id));
  };

  // Load smart labels on mount
  const loadLabels = useCallback(async () => {
    try {
      const data = await api.fetchLabels();
      setLabels(data);
      setIsBackendDown(false);
      if (data.length > 0 && activeLabelId === null) {
        setActiveLabelId(data[0].id);
      }
    } catch (err: any) {
      console.error("Failed to load labels:", err);
      setIsBackendDown(true);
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
      if (activeLabelIdRef.current !== labelId) return; // the user moved on to another label
      setEmails(data);
      setEmailsLabelId(labelId);
    } catch (err: any) {
      console.error("Failed to load emails for label:", err);
      addToast("Could not load this label's emails.", "error");
    }
  }, []);

  useEffect(() => {
    if (activeLabelId !== null) {
      setEmails([]);
      setEmailsLabelId(null);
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

        if (event.type === "progress" && event.currentSubject && event.source !== "network") {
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
          } else if (currentAuditRef.current.length > 0) {
            setAuditReport([...currentAuditRef.current]);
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
          addToast(`${failedCount} email${failedCount === 1 ? "" : "s"} could not be checked for "${currentSyncLabelName}". Check that OmniLabel is fully started, then try again.`, "error");
        }
        if (!serverAuditReceived && currentAuditRef.current.length > 0) {
          setAuditLabelName(currentSyncLabelName);
          setAuditReport([...currentAuditRef.current]);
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
      addToast("Confirmed. OmniLabel learned from it.", "success");
    } catch (err: any) {
      console.error("Confirm error:", err);
      addToast("Failed to confirm email", "error");
      if (activeLabelId) loadEmails(activeLabelId);
    }
  };

  // Untag an email
  const handleUntag = async (messageId: string) => {
    if (!activeLabelId) return;
    const labelId = activeLabelId;
    setEmails((prev) => prev.filter((e) => e.id !== messageId));
    try {
      await api.untagEmail(activeLabelId, messageId);
      await loadLabels();
      addToast("Removed here and in Gmail. OmniLabel learned from it.", "info", () => handleUndoUntag(labelId, messageId));
    } catch (err: any) {
      console.error("Untag error:", err);
      addToast("Failed to untag email", "error");
      if (activeLabelId) loadEmails(activeLabelId);
    }
  };

  // Undo a removal: answering "yes" puts the label back and forgets the rejection
  const handleUndoUntag = async (labelId: number, messageId: string) => {
    try {
      await api.answerReviewItem(labelId, messageId, "yes");
      await loadLabels();
      if (activeLabelIdRef.current === labelId) await loadEmails(labelId);
    } catch (err: any) {
      console.error("Undo error:", err);
      addToast("Could not put the email back.", "error");
    }
  };

  const refreshAfterRecheck = async (labelId: number) => {
    await loadLabels();
    if (activeLabelIdRef.current === labelId) await loadEmails(labelId);
    setReviewRefreshKey((k) => k + 1);
  };

  const handleApplyRecheck = async (labelId: number, choices: RecheckChoices) => {
    const res = await api.applyRecheck(labelId, choices);
    await refreshAfterRecheck(labelId);
    const did = [res.added > 0 && `${res.added} added`, res.removed > 0 && `${res.removed} removed`].filter(Boolean);
    const learned = res.rejected + res.removed > 0 ? " OmniLabel learned from your choices." : "";
    const text = did.length > 0 ? `${did.join(", ")}.${learned}` : res.rejected > 0 ? `None added.${learned}` : "";
    if (text) addToast(text, "success", () => handleUndoRecheck(labelId), 20000);
    if (res.notRemoved > 0) {
      addToast(`Gmail did not accept ${res.notRemoved} removal${res.notRemoved === 1 ? "" : "s"}. Try again later.`, "error");
    }
  };

  const handleUndoRecheck = async (labelId: number) => {
    try {
      await api.undoRecheck(labelId);
      await refreshAfterRecheck(labelId);
      addToast("Undone. Everything is back as it was.", "info");
    } catch (err: any) {
      console.error("Undo re-check error:", err);
      addToast(err.message, "error");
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
      const unread = res.notChecked > 0 ? ` ${res.notChecked} could not be checked.` : "";
      addToast(
        res.addedFromGmail === 0 && res.removedFromDb === 0
          ? `Nothing new to import from Gmail.${unread}`
          : `Imported from Gmail: ${res.addedFromGmail} added, ${res.removedFromDb} removed.${unread}`,
        "info"
      );
    } catch (err: any) {
      console.error("Sync Gmail error:", err);
      addToast("Could not import from Gmail: " + err.message, "error");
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
      `Remove all ${count} emails from "${activeLabel.name}"?\n\nThe label is also taken off them in Gmail, and the examples it learned from are lost. The emails themselves are not deleted.`
    );
    if (!confirmed) return;

    try {
      await api.clearLabel(activeLabelId);
      setEmails([]);
      await loadLabels();
      addToast(`Removed all emails from "${activeLabel.name}".`, "info");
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
      addToast(`Created "${created.name}". Now pick 5–10 examples.`, "info");
    } else {
      addToast(`Created "${created.name}" with ${created.exampleCount} examples. Next, add emails.`, "success");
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
    addToast(`"${updated.name}" now has ${updated.exampleCount} example${updated.exampleCount === 1 ? "" : "s"}.`, "success");
  };

  const handleReviewAnswered = async (updated: SmartLabel) => {
    setLabels((prev) => prev.map((l) => (l.id === updated.id ? updated : l)));
    if (activeLabelIdRef.current === updated.id) {
      await loadEmails(updated.id);
    }
  };

  // Update existing label definition, prompt, or search query
  const handleUpdateLabel = async (req: UpdateLabelRequest, syncMax?: number) => {
    if (!activeLabelId) return;
    try {
      const updated = await api.updateLabel(activeLabelId, req);
      setLabels((prev) => prev.map((l) => (l.id === updated.id ? updated : l)));
      addToast(`Saved "${updated.name}".`, "success");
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
      `Delete "${label.name}"?\n\nThis deletes the label here and in Gmail, along with everything it learned. The emails themselves are not deleted.`
    );
    if (!confirmed) return;

    try {
      await api.deleteLabel(label.id);
      addToast(`Deleted "${label.name}".`, "info");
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
  const handleHardReset = async () => {
    try {
      const restored = await api.hardReset(true);
      setLabels(restored);
      if (restored.length > 0) {
        setActiveLabelId(restored[0].id);
        await loadEmails(restored[0].id);
      }
      addToast(
        "OmniLabel was reset to its 4 starting labels.",
        "success"
      );
    } catch (err: any) {
      console.error("Hard reset failed:", err);
      addToast("Reset failed: " + err.message, "error");
    }
  };

  if (isLoading) {
    return (
      <div className="min-h-screen bg-[#f3f4f6] flex items-center justify-center text-gray-600 text-sm">
        Loading OmniLabel...
      </div>
    );
  }

  if (isBackendDown && labels.length === 0) {
    return (
      <div className="min-h-screen flex items-center justify-center p-4">
        <div className="bg-white border border-gray-300 rounded-md p-6 max-w-sm text-center">
          <h1 className="text-base font-bold text-gray-900">Can't reach OmniLabel</h1>
          <p className="text-sm text-gray-600 mt-1">
            Its background service is not responding. If you just started it, give it a few seconds.
          </p>
          <button
            onClick={loadLabels}
            className="mt-4 px-4 py-2 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded"
          >
            Try again
          </button>
        </div>
      </div>
    );
  }

  const defaultSlugs = new Set(["jobs", "orders", "appointments", "school"]);
  const customLabelsCount = labels.filter((l) => !defaultSlugs.has(l.slug)).length;

  return (
    <div className="min-h-screen bg-[#f3f4f6] text-gray-900">
      <Header
        onOpenHardResetModal={() => setIsHardResetModalOpen(true)}
        onAutoSyncChange={handleAutoSyncChange}
        isSyncing={isSyncing}
      />

      <div className="max-w-6xl mx-auto px-4 sm:px-6 py-4 md:py-6 flex flex-col md:flex-row gap-4 md:gap-6">
        <LabelNav
          labels={labels}
          activeLabelId={activeLabelId}
          onSelect={setActiveLabelId}
          onCreate={() => setIsCreateModalOpen(true)}
        />

        <main className="flex-1 min-w-0">
          {activeLabel ? (
            <div className="space-y-4">
              <LabelCard
                label={activeLabel}
                isSyncing={isSyncing}
                isReconciling={isReconciling}
                onAddEmails={handleAddEmails}
                onPickExamples={() => setPickExamplesLabel(activeLabel)}
                onEdit={() => setIsEditModalOpen(true)}
                onImportFromGmail={handleSyncGmail}
                onClearAll={handleClearAll}
                onDelete={() => handleDeleteLabel(activeLabel)}
              />

              {activeLabel.usesTrainedModel && (
                <QuickReviewPanel
                  key={activeLabel.id}
                  label={activeLabel}
                  refreshKey={reviewRefreshKey}
                  isHidden={hiddenReviewIds.has(activeLabel.id)}
                  onToggleHidden={() =>
                    setHiddenReviewIds((prev) => {
                      const next = new Set(prev);
                      if (!next.delete(activeLabel.id)) next.add(activeLabel.id);
                      return next;
                    })
                  }
                  onAnswered={handleReviewAnswered}
                />
              )}

              {(activeLabel.usesTrainedModel || emails.length > 0) && (
                <EmailList
                  emails={emails}
                  isLoading={emailsLabelId !== activeLabel.id}
                  onUntag={handleUntag}
                  onConfirm={handleConfirm}
                  onViewAudit={() => setIsAuditModalOpen(true)}
                  onRecheck={
                    activeLabel.usesTrainedModel && !isSyncing ? () => setRecheckLabel(activeLabel) : undefined
                  }
                  hasAudit={!!(auditReport && auditReport.length > 0)}
                  labelName={activeLabel.name}
                />
              )}
            </div>
          ) : (
            <div className="bg-white border border-gray-300 rounded-md text-center py-16 px-4">
              <h1 className="text-base font-bold text-gray-900">Create your first label</h1>
              <p className="text-sm text-gray-600 mt-1">
                Show OmniLabel a few example emails and it finds the rest.
              </p>
              <button
                onClick={() => setIsCreateModalOpen(true)}
                className="mt-4 px-4 py-2 text-sm font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded"
              >
                New label
              </button>
            </div>
          )}
        </main>
      </div>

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

      {recheckLabel && (
        <RecheckModal label={recheckLabel} onClose={() => setRecheckLabel(null)} onApply={handleApplyRecheck} />
      )}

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
      <div className="fixed bottom-4 right-4 left-4 sm:left-auto z-50 flex flex-col items-end gap-2.5 pointer-events-none">
        <ToastContainer toasts={toasts} onDismiss={dismissToast} />
        <SyncProgressDrawer
          progress={syncProgress}
          onStop={handleStopSync}
          onClose={() => setSyncProgress(null)}
          onViewReport={() => {
            setSyncProgress(null);
            setIsAuditModalOpen(true);
          }}
          labelName={syncingLabelName || activeLabel?.name || "Gmail"}
        />
      </div>
    </div>
  );
}
