// Browser side: any 401 from this app's /api/* routes means the session is
// missing, expired or revoked, so the user is sent to the login page (and back
// to the current page after signing in).

export function redirectToLogin(): void {
  if (typeof window === "undefined" || window.location.pathname === "/login") return;
  const next = window.location.pathname + window.location.search;
  window.location.assign(`/login?next=${encodeURIComponent(next)}`);
}

let installed = false;

export function installUnauthorizedRedirect(): void {
  if (installed || typeof window === "undefined") return;
  installed = true;
  const original = window.fetch.bind(window);
  window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
    const res = await original(input, init);
    if (res.status === 401 && isOwnApiCall(input)) redirectToLogin();
    return res;
  };
}

function isOwnApiCall(input: RequestInfo | URL): boolean {
  const raw = typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
  const url = new URL(raw, window.location.origin);
  return (
    url.origin === window.location.origin &&
    url.pathname.startsWith("/api/") &&
    url.pathname !== "/api/login"
  );
}
