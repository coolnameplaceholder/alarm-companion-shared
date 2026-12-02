import assert from "node:assert/strict";
import test from "node:test";
import { publicPageResponse } from "../src/public.ts";

test("public OAuth branding pages are available without application configuration", async () => {
  for (const path of ["/", "/privacy", "/terms"]) {
    const response = publicPageResponse(new Request(`https://alarm-companion.example.test${path}`));
    assert.equal(response?.status, 200);
    assert.match(response?.headers.get("content-type") ?? "", /text\/html/);
    assert.match(await response!.text(), /Alarm Companion/);
  }
});

test("public OAuth branding pages reject mutations and ignore unknown paths", () => {
  const denied = publicPageResponse(new Request("https://alarm-companion.example.test/privacy", { method: "POST" }));
  assert.equal(denied?.status, 405);
  assert.equal(publicPageResponse(new Request("https://alarm-companion.example.test/not-public")), null);
});
