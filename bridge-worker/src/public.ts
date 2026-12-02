const HEADERS = {
  "Cache-Control": "public, max-age=3600",
  "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'",
  "Content-Type": "text/html; charset=utf-8",
  "Referrer-Policy": "no-referrer",
  "X-Content-Type-Options": "nosniff",
} as const;

function page(title: string, body: string): string {
  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>${title} · Alarm Companion</title>
  <style>
    :root{color-scheme:light dark;font-family:system-ui,-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif}
    body{max-width:46rem;margin:0 auto;padding:3rem 1.25rem;line-height:1.6}
    h1{line-height:1.15}a{color:inherit}nav{display:flex;gap:1rem;margin-top:2rem}
  </style>
</head>
<body>
  <main><h1>${title}</h1>${body}</main>
  <nav><a href="/">Home</a><a href="/privacy">Privacy</a><a href="/terms">Terms</a></nav>
</body>
</html>`;
}

const PAGES = new Map<string, string>([
  ["/", page("Alarm Companion", `<p>Alarm Companion is a private alarm and reminder service. It keeps desired alarm state in its production service and lets the paired Android device execute already-armed alarms locally.</p><p>Google access is used only to maintain the account owner's pinned Alarm Companion spreadsheet mirror. The spreadsheet is a derived view and is never required for an alarm to fire.</p>`)],
  ["/privacy", page("Privacy Policy", `<p>Alarm Companion is operated for its account owner. It accesses Google identity information only to verify the authorized account and accesses Google Sheets and Drive metadata only for the single spreadsheet configured by immutable resource ID.</p><p>Alarm and reminder data is used to provide scheduling, device reconciliation, lifecycle status, and the derived spreadsheet mirror. It is not sold, used for advertising, or shared with unrelated third parties.</p><p>OAuth credentials are stored as encrypted production secrets and are not embedded in the Android app or source repository. Revoking Google authorization stops spreadsheet synchronization without affecting already-armed alarms.</p>`)],
  ["/terms", page("Terms of Service", `<p>Alarm Companion is provided for the account owner's personal alarm and reminder use. The service should be used only with accounts, devices, and spreadsheets the owner is authorized to control.</p><p>Alarm delivery can be affected by device power, operating-system policy, permissions, hardware failure, or user configuration. The service is not intended for medical, emergency, or other safety-critical use where a missed alarm could cause serious harm.</p><p>Google Sheets is a derived reporting mirror. Alarm scheduling remains authoritative in Alarm Companion and does not depend on the spreadsheet.</p>`)],
]);

export function publicPageResponse(request: Request): Response | null {
  const body = PAGES.get(new URL(request.url).pathname);
  if (!body) return null;
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method not allowed", { status: 405, headers: { Allow: "GET, HEAD" } });
  }
  return new Response(request.method === "HEAD" ? null : body, { status: 200, headers: HEADERS });
}
