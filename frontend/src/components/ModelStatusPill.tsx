import React from "react";
import { SparklesIcon } from "./Icons";

interface ModelStatusPillProps {
  isTrained: boolean;
  sampleCount: number;
  modelVersion: number;
}

export function ModelStatusPill({ isTrained, sampleCount, modelVersion }: ModelStatusPillProps) {
  if (isTrained && sampleCount >= 25) {
    return (
      <div
        title="Balanced linear classifier model trained on local embeddings."
        className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-medium bg-emerald-500/10 text-emerald-400 border border-emerald-500/20 cursor-help transition-all shadow-xs"
      >
        <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse" />
        <span className="font-semibold">Model Active</span>
        <span className="text-emerald-500/70 font-mono">v{modelVersion}</span>
      </div>
    );
  }

  const cappedCount = Math.min(25, sampleCount);
  const progress = Math.min(100, Math.round((cappedCount / 25) * 100));

  return (
    <div
      title="Zero-shot semantic matching via Sentence-Transformer. Collecting 25 positive samples to train dedicated classifier."
      className="inline-flex items-center gap-2.5 px-3 py-1 rounded-full text-xs font-medium bg-indigo-500/10 text-indigo-300 border border-indigo-500/20 cursor-help shadow-xs"
    >
      <SparklesIcon className="w-3.5 h-3.5 text-indigo-400" />
      <span>Collecting Samples</span>
      <span className="font-mono text-indigo-400 font-semibold">{cappedCount}/25</span>
      <div className="w-16 h-1.5 bg-indigo-950/60 rounded-full overflow-hidden">
        <div
          className="h-full bg-indigo-400 rounded-full transition-all duration-300"
          style={{ width: `${progress}%` }}
        />
      </div>
    </div>
  );
}
