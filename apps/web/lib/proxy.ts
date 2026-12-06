// Server-side helper that forwards a browser request to the Java backend with
// the browser's session cookie. The backend verifies the cookie on every call
// and takes the user and firm from it; nothing else identifies the caller.
//
// State-changing requests carry X-Requested-With: NoticeDesk and the browser's
// Origin, which the backend's CSRF guard checks. Set-Cookie headers from the
// backend (sign-in, sign-out, session refresh) are passed back to the browser.
//
// We forward Content-Type / Content-Length from the inbound request so
// multipart uploads keep their boundary header, and we buffer the body
// instead of streaming it because streaming a Web ReadableStream through
// undici has been flaky across Node versions for `duplex: "half"`.

import { NextResponse } from "next/server";

import { API_BASE, SESSION_COOKIE, readSessionToken } from "@/lib/session";

const HEADERS_TO_FORWARD: ReadonlySet<string> = new Set([
  "content-type",
  "accept",
  "origin",
  "x-forwarded-for",
]);

export interface ProxyOptions {
  // false for the sign-in / sign-out routes, which work without a session
  requireSession?: boolean;
}

export async function proxyToApi(
  request: Request,
  path: string,
  init: RequestInit = {},
  options: ProxyOptions = {},
): Promise<Response> {
  const token = readSessionToken();
  if (!token && options.requireSession !== false) {
    return NextResponse.json(
      { error: { code: "unauthorized", message: "sign-in required" } },
      { status: 401 },
    );
  }
  const url = new URL(request.url);
  const target = new URL(`${API_BASE}${path}`);
  url.searchParams.forEach((v, k) => target.searchParams.set(k, v));

  const headers = new Headers(init.headers);
  request.headers.forEach((v, k) => {
    if (HEADERS_TO_FORWARD.has(k.toLowerCase())) headers.set(k, v);
  });
  if (token) headers.set("cookie", `${SESSION_COOKIE}=${token}`);
  headers.set("X-Requested-With", "NoticeDesk");

  const method = init.method ?? request.method;
  let body: BodyInit | undefined = init.body as BodyInit | undefined;
  if (body === undefined && method !== "GET" && method !== "HEAD") {
    // Read the inbound body once. For 50 MB uploads this buffers fully.
    body = await request.arrayBuffer();
  }

  const fetchInit: RequestInit = { method, headers, cache: "no-store" };
  if (body !== undefined) fetchInit.body = body;
  const upstream = await fetch(target.toString(), fetchInit);
  const contentType = upstream.headers.get("content-type") ?? "application/json";
  const responseBody = upstream.status === 204 ? null : await upstream.arrayBuffer();
  const responseHeaders = new Headers({ "content-type": contentType });
  // Pass through Content-Disposition so .docx exports trigger a native
  // file download in the browser instead of rendering as bytes.
  const cd = upstream.headers.get("content-disposition");
  if (cd) responseHeaders.set("content-disposition", cd);
  // Rate-limited AI calls (HTTP 429) advertise how long to wait; the UI
  // uses it for its retry countdown.
  const retryAfter = upstream.headers.get("retry-after");
  if (retryAfter) responseHeaders.set("retry-after", retryAfter);
  // Session cookie set / refreshed / cleared by the backend.
  for (const c of getSetCookies(upstream.headers)) responseHeaders.append("set-cookie", c);
  return new NextResponse(responseBody, {
    status: upstream.status,
    headers: responseHeaders,
  });
}

function getSetCookies(headers: Headers): string[] {
  const h = headers as Headers & { getSetCookie?: () => string[] };
  if (typeof h.getSetCookie === "function") return h.getSetCookie();
  const single = headers.get("set-cookie");
  return single ? [single] : [];
}
