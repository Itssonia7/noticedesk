// Signs out on the Java backend (which ends the user's sessions) and clears
// the session cookie, also when the backend cannot be reached.

import { NextResponse } from "next/server";

import { proxyToApi } from "@/lib/proxy";
import { SESSION_COOKIE } from "@/lib/session";

export async function POST(req: Request) {
  let res: Response;
  try {
    res = await proxyToApi(req, "/v1/auth/logout", {}, { requireSession: false });
  } catch {
    res = new NextResponse(null, { status: 204 });
  }
  const out = new NextResponse(null, { status: 204, headers: res.headers });
  out.cookies.set({
    name: SESSION_COOKIE,
    value: "",
    httpOnly: true,
    secure: process.env.NODE_ENV === "production",
    sameSite: "strict",
    path: "/",
    maxAge: 0,
  });
  return out;
}
