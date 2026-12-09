import { proxyToApi } from "@/lib/proxy";

interface Ctx {
  params: { id: string };
}

// The state of a draft run (generating / draft / failed + reason), polled by the draft tab.
export async function GET(req: Request, { params }: Ctx) {
  return proxyToApi(req, `/v1/drafts/${params.id}/status`);
}
