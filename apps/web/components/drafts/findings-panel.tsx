"use client";

import { useState } from "react";

import { Button } from "@/components/ui/button";
import { overrideDraftFinding, type DraftFinding } from "@/lib/api";
import { cn } from "@/lib/cn";

interface Props {
  draftId: string;
  findings: DraftFinding[];
  blockedReason: string | null;
  canOverride: boolean;
  onChanged: () => void;
}

// The draft's check findings, blocking first (the backend sorts them). Open
// blocking findings stop export, approval and marking final; they close when
// the text is fixed, or a firm admin overrides one with a written reason.
export function FindingsPanel({ draftId, findings, blockedReason, canOverride, onChanged }: Props) {
  if (findings.length === 0) return null;
  const open = findings.filter((f) => f.status === "open");
  return (
    <section className="mx-6 mt-4 rounded-md border border-slate-line bg-white">
      <header className="border-b border-slate-line px-4 py-2.5">
        <h3 className="text-[13px] font-semibold text-ink">
          Draft checks · {open.length} open of {findings.length}
        </h3>
        {blockedReason ? (
          <p className="mt-1 rounded border border-alarm/30 bg-alarm-bg px-3 py-2 text-[12.5px] text-alarm">
            {blockedReason}
          </p>
        ) : null}
      </header>
      <ul className="divide-y divide-slate-line">
        {findings.map((f) => (
          <FindingRow
            key={f.finding_id ?? f.key}
            draftId={draftId}
            finding={f}
            canOverride={canOverride}
            onChanged={onChanged}
          />
        ))}
      </ul>
    </section>
  );
}

function FindingRow({
  draftId,
  finding,
  canOverride,
  onChanged,
}: {
  draftId: string;
  finding: DraftFinding;
  canOverride: boolean;
  onChanged: () => void;
}) {
  const [editing, setEditing] = useState(false);
  const [reason, setReason] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const blocking = finding.severity === "blocking";
  const isOpen = finding.status === "open";

  async function submit() {
    setBusy(true);
    setError(null);
    try {
      await overrideDraftFinding(draftId, finding.finding_id as string, reason.trim());
      setEditing(false);
      setReason("");
      onChanged();
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : "override failed");
    } finally {
      setBusy(false);
    }
  }

  return (
    <li className={cn("px-4 py-2.5 text-[12.5px]", !isOpen && "opacity-70")}>
      <div className="flex flex-wrap items-center gap-2">
        <span
          className={cn(
            "rounded-full px-2 py-0.5 text-[10px] font-bold uppercase tracking-wide",
            blocking ? "bg-alarm-bg text-alarm" : "bg-warn-bg text-[#8B5C1F]",
          )}
        >
          {blocking ? "Blocking" : "Warning"}
        </span>
        <span className="text-[10.5px] font-semibold uppercase tracking-wide text-slate">{finding.status}</span>
        {finding.location ? <span className="text-[11px] text-slate">{finding.location}</span> : null}
      </div>
      <p className="mt-1 text-ink">{finding.message}</p>
      {finding.status === "overridden" && finding.override ? (
        <p className="mt-1 text-[11.5px] text-slate">
          Overridden by {finding.override.by_name ?? finding.override.by_user_id ?? "an admin"}
          {finding.override.at ? ` on ${new Date(finding.override.at).toLocaleString("en-IN")}` : ""}: “
          {finding.override.reason}”
        </p>
      ) : null}
      {finding.status === "closed" && finding.closed_reason ? (
        <p className="mt-1 text-[11.5px] text-slate">Closed: {finding.closed_reason}</p>
      ) : null}
      {canOverride && isOpen && finding.finding_id ? (
        editing ? (
          <div className="mt-2 space-y-2">
            <textarea
              value={reason}
              onChange={(e) => setReason(e.target.value)}
              rows={2}
              placeholder="Why this finding is acceptable (required, stored with your name)"
              className="w-full rounded-sm border border-slate-line px-2 py-1.5 text-[12.5px]"
            />
            <div className="flex items-center gap-2">
              <Button size="sm" onClick={() => void submit()} disabled={busy || reason.trim().length < 10}>
                Override this finding
              </Button>
              <Button size="sm" variant="ghost" onClick={() => setEditing(false)} disabled={busy}>
                Cancel
              </Button>
              {error ? <span className="text-alarm">{error}</span> : null}
            </div>
          </div>
        ) : (
          <Button size="sm" variant="ghost" className="mt-1" onClick={() => setEditing(true)}>
            Override…
          </Button>
        )
      ) : null}
    </li>
  );
}
