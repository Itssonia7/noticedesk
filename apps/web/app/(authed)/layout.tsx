import { redirect } from "next/navigation";

import { AppShell } from "@/components/shell/app-shell";
import { ToastProvider } from "@/components/ui/toast";
import { checkSession } from "@/lib/session";

export default async function AuthedLayout({
  children,
}: {
  children: React.ReactNode;
}) {
  if ((await checkSession()) === "signed-out") {
    redirect("/login");
  }
  return (
    <ToastProvider>
      <AppShell>{children}</AppShell>
    </ToastProvider>
  );
}
