import { proxyToApi } from "@/lib/proxy";

// The signed-in user (name, email, role) and firm name, for the app shell.
export async function GET(req: Request) {
  return proxyToApi(req, "/v1/session");
}
