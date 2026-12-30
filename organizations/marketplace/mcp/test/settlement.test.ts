import assert from "node:assert/strict";
import { test } from "node:test";
import { settlementFromEnv } from "../src/settlement.js";

const answering = (status: number, body: object, seen: Request[] = []) =>
  (async (input: string, init: RequestInit) => {
    seen.push(new Request(input, init));
    return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
  }) as unknown as typeof fetch;

const env = { AGENT_SETTLEMENT_TOKEN: "s3cret", MARKETPLACE_KOTLIN_BASE: "http://backend/" };

test("settlement is off without a token", () => {
  assert.equal(settlementFromEnv({}), undefined);
});

test("calls carry the token; a 409 is a refusal and any other failure throws", async () => {
  const seen: Request[] = [];
  const ok = settlementFromEnv(env, answering(200, { reservationId: "r1" }, seen))!;
  const purchase = { checkout: "c", payment: "p", nonce: "n", audience: "a" };
  assert.deepEqual(await ok.reserve(purchase), { ok: true, reservationId: "r1" });
  assert.equal(seen[0].url, "http://backend/agent-payments/reserve");
  assert.equal(seen[0].headers.get("authorization"), "Bearer s3cret");

  const no = settlementFromEnv(env, answering(409, { error: "expired" }))!;
  assert.deepEqual(await no.capture("r1"), { ok: false, detail: "expired" });
  await assert.rejects(no.release("r1"));
  await assert.rejects(settlementFromEnv(env, answering(500, {}))!.capture("r1"));
});
