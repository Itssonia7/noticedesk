"use client";

import { useEffect, useState } from "react";

import { cn } from "@/lib/cn";

// Named stages shown while the server runs the draft in the background. The
// server does not report its progress, so this is visual pacing only; the card
// is replaced as soon as the run is complete or stopped (the draft tab polls).
const STEPS = [
  { at: 0, label: "Reading the notice…" },
  { at: 20, label: "Matching the notice's issues to the firm's issue cards…" },
  { at: 90, label: "Drafting the reply, issue by issue…" },
  { at: 240, label: "Checking citations and the draft…" },
];
// Bar scale: a run can take several minutes.
const EXPECTED_SECONDS = 600;

interface Props {
  // When true the card mounts and starts counting; when false it unmounts.
  // Owning component (DraftEmptyState / DraftTab) controls the lifecycle.
  busy: boolean;
  // Optional title — defaults to "Generating draft". Regenerate flow can
  // pass "Regenerating draft" so the partner knows the existing version is
  // being replaced rather than created from scratch.
  title?: string;
  eyebrow?: string;
}

export function DraftProgressCard({
  busy,
  title = "Reading the notice, drafting the reply, verifying citations",
  eyebrow = "Generating draft",
}: Props) {
  const [elapsed, setElapsed] = useState(0);

  useEffect(() => {
    if (!busy) {
      setElapsed(0);
      return;
    }
    const start = Date.now();
    const id = setInterval(
      () => setElapsed(Math.round((Date.now() - start) / 1000)),
      250,
    );
    return () => clearInterval(id);
  }, [busy]);

  if (!busy) return null;

  const currentStep =
    STEPS.slice().reverse().find((s) => elapsed >= s.at) ?? STEPS[0];
  const pct = Math.min(95, Math.round((elapsed / EXPECTED_SECONDS) * 100));

  return (
    <div className="rounded-md border border-slate-line bg-white px-8 py-10">
      <p className="mb-1 text-[10px] font-bold uppercase tracking-[0.14em] text-gold-dark">
        {eyebrow}
      </p>
      <h2 className="mb-2 font-serif text-[24px] font-semibold text-navy-deep">
        {title}
      </h2>
      <p className="mb-6 max-w-[640px] font-serif text-[14px] italic text-slate">
        This can take several minutes. You can leave this page: the draft
        keeps running on the server and appears here when it is ready. Do not
        start it again while it runs.
      </p>

      <div className="mb-5 h-2 w-full overflow-hidden rounded-full bg-paper-tint">
        <div
          className="h-full bg-gold transition-all duration-300"
          style={{ width: `${pct}%` }}
        />
      </div>

      <ul className="space-y-2">
        {STEPS.map((s) => {
          const done = elapsed > (STEPS[STEPS.indexOf(s) + 1]?.at ?? Infinity);
          const active = !done && s === currentStep;
          return (
            <li
              key={s.at}
              className={cn(
                "flex items-center gap-2.5 text-[13px]",
                done && "text-slate",
                active && "font-semibold text-ink",
                !done && !active && "text-slate-pale",
              )}
            >
              <span
                className={cn(
                  "flex h-4 w-4 items-center justify-center rounded-full border text-[10px]",
                  done && "border-success bg-success text-white",
                  active && "border-gold bg-gold/15 text-gold-dark",
                  !done && !active && "border-slate-line",
                )}
              >
                {done ? "✓" : active ? "…" : ""}
              </span>
              {s.label}
            </li>
          );
        })}
      </ul>

      <p className="mt-6 text-[11px] text-slate">
        Elapsed on this page:{" "}
        <strong className="font-mono text-ink">
          {Math.floor(elapsed / 60)}m {String(elapsed % 60).padStart(2, "0")}s
        </strong>
      </p>
    </div>
  );
}
