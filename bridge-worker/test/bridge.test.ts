import assert from "node:assert/strict";
import test from "node:test";
import { validateAlarm } from "../src/ledger.ts";
import { isAllowedChatGptClientId, secureCookie } from "../src/security.ts";

test("alarm schema accepts a bounded future one-time alarm", () => {
  assert.equal(validateAlarm({
    fire_at: new Date(Date.now() + 60_000).toISOString(),
    display_timezone: "America/New_York",
    label: "Wake up",
    mode: "loud",
  }), null);
});

test("alarm schema rejects past, blank, oversized, and unknown mode", () => {
  assert.equal(validateAlarm({fire_at:new Date(0).toISOString(),display_timezone:"UTC",label:"x",mode:"loud"}), "fire_at_not_future");
  assert.equal(validateAlarm({fire_at:new Date(Date.now()+60_000).toISOString(),display_timezone:"UTC",label:"",mode:"silent"}), "invalid_label");
  assert.equal(validateAlarm({fire_at:new Date(Date.now()+60_000).toISOString(),display_timezone:"x".repeat(65),label:"x",mode:"silent"}), "invalid_display_timezone");
  assert.equal(validateAlarm({fire_at:new Date(Date.now()+60_000).toISOString(),display_timezone:"UTC",label:"x",mode:"ring" as never}), "invalid_mode");
});

test("OAuth ingress remains restricted to ChatGPT clients", () => {
  assert.equal(isAllowedChatGptClientId("https://chatgpt.com/oauth/client.json"), true);
  assert.equal(isAllowedChatGptClientId("https://evil.example/client.json"), false);
});

test("state cookies require host-only secure names", () => {
  assert.match(secureCookie("__Host-state", "opaque", 60), /Secure; HttpOnly; SameSite=Lax/);
  assert.throws(() => secureCookie("state", "opaque", 60));
});
