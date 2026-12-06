import { proxyToApi } from "@/lib/proxy";

interface Ctx {
  params: { id: string; fid: string };
}

// One finding, one written reason; firm admins only (the backend checks).
export async function POST(req: Request, { params }: Ctx) {
  return proxyToApi(req, `/v1/drafts/${params.id}/findings/${params.fid}/override`);
}
