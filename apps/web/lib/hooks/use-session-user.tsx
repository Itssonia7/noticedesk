"use client";

import { createContext, useContext, useEffect, useState } from "react";

// The signed-in user as GET /v1/session reports it (through /api/session).
export interface SessionUser {
  user_id: string;
  name: string | null;
  email: string | null;
  role: string | null;
  tenant_id: string;
  firm_name: string | null;
}

const ROLE_LABELS: Record<string, string> = {
  managing_partner: "Managing Partner",
  partner: "Partner",
  manager: "Manager",
  staff: "Staff",
};

export function roleLabel(role: string | null | undefined): string {
  if (!role) return "";
  return ROLE_LABELS[role] ?? role.replace(/_/g, " ");
}

export function initials(name: string | null | undefined): string {
  const parts = (name ?? "").trim().split(/\s+/).filter(Boolean);
  if (parts.length === 0) return "?";
  const first = parts[0]!.charAt(0);
  const last = parts.length > 1 ? parts[parts.length - 1]!.charAt(0) : "";
  return (first + last).toUpperCase();
}

export function firstName(name: string | null | undefined): string {
  return (name ?? "").trim().split(/\s+/)[0] ?? "";
}

const SessionUserContext = createContext<SessionUser | null>(null);

// Loads the session once for the signed-in pages; children read it with useSessionUser().
export function SessionUserProvider({ children }: { children: React.ReactNode }) {
  const [user, setUser] = useState<SessionUser | null>(null);
  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const res = await fetch("/api/session", { cache: "no-store" });
        if (!res.ok) return;
        const data = (await res.json()) as SessionUser;
        if (!cancelled) setUser(data);
      } catch {
        // the shell renders without a name; data calls report their own errors
      }
    })();
    return () => {
      cancelled = true;
    };
  }, []);
  return <SessionUserContext.Provider value={user}>{children}</SessionUserContext.Provider>;
}

// null until the session has loaded (or when it could not be read).
export function useSessionUser(): SessionUser | null {
  return useContext(SessionUserContext);
}
