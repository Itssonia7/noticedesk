// Email + password sign-in: forwarded to the Java backend, whose session
// cookie (HttpOnly, Secure, SameSite=Strict) is passed back to the browser.

import { proxyToApi } from "@/lib/proxy";

export async function POST(req: Request) {
  return proxyToApi(req, "/v1/auth/login", {}, { requireSession: false });
}
