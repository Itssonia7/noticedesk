/**
 * Session helpers (server side).
 *
 * Sign-in happens on the Java backend (POST /v1/auth/login), which answers with
 * a short-lived signed session token in an HttpOnly, Secure, SameSite=Strict
 * cookie. The browser only ever talks to this Next.js app; the route handlers
 * under app/api/* forward that cookie to the backend (see lib/proxy.ts), which
 * verifies it on every request. Nothing here decides who the user is.
 */

import { cookies } from "next/headers";

export const SESSION_COOKIE = "nd_session";

export const API_BASE = process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:9090";

export function readSessionToken(): string | null {
  const value = cookies().get(SESSION_COOKIE)?.value;
  return value ? value : null;
}

/**
 * "signed-out" when there is no session cookie or the backend rejects it (401).
 * Any other failure (backend unreachable) is not treated as signed out: the page
 * renders and its data calls report the error; the backend still refuses them.
 */
export async function checkSession(): Promise<"signed-in" | "signed-out"> {
  const token = readSessionToken();
  if (!token) return "signed-out";
  try {
    const res = await fetch(`${API_BASE}/v1/session`, {
      headers: { cookie: `${SESSION_COOKIE}=${token}` },
      cache: "no-store",
    });
    return res.status === 401 ? "signed-out" : "signed-in";
  } catch {
    return "signed-in";
  }
}
