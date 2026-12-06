import { proxyToApi } from "@/lib/proxy";

interface Ctx {
  params: { id: string };
}

// Marks the draft final. The backend answers 409 with the open blocking
// findings while any is open.
export async function POST(req: Request, { params }: Ctx) {
  return proxyToApi(req, `/v1/drafts/${params.id}/approve`);
}
