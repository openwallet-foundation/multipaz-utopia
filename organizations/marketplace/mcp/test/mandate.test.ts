import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import type { AddressInfo } from "node:net";
import { devSimulateWalletSignature } from "@openmobilehub/credentagent-gate";
import { buildStore } from "../src/server.js";
import { httpCatalog } from "../src/catalog.js";
import type { Settlement } from "../src/settlement.js";
import { catalogFixture, jsonResponse } from "./helpers.js";

/** A payment processor that records what it is asked and can be told to refuse or drop. */
function fakeProcessor(fail: { reserve?: string; capture?: "refuse" | "drop" } = {}) {
  const log: string[] = [];
  const settlement: Settlement = {
    async reserve(purchase) {
      assert.ok(purchase.checkout && purchase.payment && purchase.nonce && purchase.audience);
      log.push("reserve");
      return fail.reserve ? { ok: false, detail: fail.reserve } : { ok: true, reservationId: "res-1" };
    },
    async capture(id) {
      log.push(`capture ${id}`);
      if (fail.capture === "drop") {
        fail.capture = undefined;
        throw new Error("connection reset");
      }
      return fail.capture ? { ok: false, detail: "expired" } : { ok: true, transactionId: "txn-1" };
    },
    async release(id) {
      log.push(`release ${id}`);
    },
  };
  return { log, settlement, fail };
}

const shoe = (id: number, name: string, price: string, seller: string, shipsInDays: number) => ({
  id, aisle: "footwear", name, price, ageRestricted: false, description: name, glyph: "👟", tint: 2, seller, shipsInDays,
});
const withShoes = {
  ...catalogFixture,
  aisles: [...catalogFixture.aisles, { id: "footwear", name: "Footwear" }],
  products: [
    ...catalogFixture.products,
    shoe(17, "Canvas Sneakers", "64.50", "Harbor Street Shoes", 3),
    shoe(18, "Trail Shoes", "89.00", "Northpeak Outfitters", 2),
    shoe(19, "Leather Boots", "129.00", "Cobbler & Co.", 5),
  ],
};

async function withShop(
  fn: (shop: Awaited<ReturnType<typeof open>>) => Promise<void>,
  settlement?: Settlement,
) {
  const server = http.createServer();
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    await fn(await open(server, settlement));
  } finally {
    server.closeAllConnections();
    server.close();
  }
}

async function open(server: http.Server, settlement?: Settlement) {
  const backend = { up: true, now: 0 };
  const origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const catalog = httpCatalog({
    url: "http://catalog.test/catalog",
    fetchImpl: (async () => jsonResponse(withShoes, backend.up ? 200 : 503)) as unknown as typeof fetch,
    now: () => backend.now,
  });
  const { app } = buildStore({ catalog, baseUrl: origin, settlement });
  server.on("request", app as unknown as http.RequestListener);

  async function rpc(method: string, params: Record<string, unknown>) {
    const res = await fetch(`${origin}/mcp`, {
      method: "POST",
      headers: { "content-type": "application/json", accept: "application/json, text/event-stream" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method, params }),
    });
    const text = await res.text();
    const messages = text.trimStart().startsWith("{")
      ? [JSON.parse(text)]
      : text.split("\n").filter((l) => l.startsWith("data: ")).map((l) => JSON.parse(l.slice(6)));
    const message = messages.find((m) => m.result);
    assert.ok(message, `${method} failed: ${text}`);
    return message.result;
  }
  const call = async (name: string, args: Record<string, unknown>): Promise<any> => {
    const result = await rpc("tools/call", { name, arguments: args });
    assert.ok(result.structuredContent, `${name}: ${result.content?.[0]?.text}`);
    return result.structuredContent;
  };

  /** The person signs on their "phone", through the real signing endpoints. */
  async function sign(mandateId: string) {
    const oid = (await (await fetch(`${origin}/credentagent/grants/${mandateId}/sign/request`)).json()) as any;
    const result = await devSimulateWalletSignature({
      request: { request: oid.requests[0].data.request, dcql_query: oid.dcql_query },
      origin,
    });
    const res = await fetch(`${origin}/credentagent/grants/${mandateId}/sign/verify`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ readerContextToken: oid.readerContextToken, result }),
    });
    assert.equal(res.status, 200, await res.text());
  }

  const offerFor = async (mandateId: string, name: string) => {
    const { offers } = await call("find-offers", { mandateId });
    const offer = offers.find((o: any) => o.product === name);
    assert.ok(offer, `no offer for ${name}`);
    return offer;
  };
  return { origin, backend, rpc, call, sign, offerFor };
}

test("the mandate tools are listed beside the storefront's, and none can approve a mandate", async () => {
  await withShop(async ({ rpc }) => {
    const { tools } = await rpc("tools/list", {});
    const names = tools.map((t: any) => t.name);
    for (const name of ["create-shopping-mandate", "check-mandate", "find-offers", "buy-offer", "revoke-mandate", "checkout", "add-to-cart"]) {
      assert.ok(names.includes(name), `${name} missing from ${names.join(", ")}`);
    }
    assert.ok(!names.includes("create-spending-grant"));
    const create = tools.find((t: any) => t.name === "create-shopping-mandate");
    assert.deepEqual(Object.keys(create.inputSchema.properties).sort(), ["category", "maxSpend"]);
  });
});

test("sign once, then the agent compares sellers and buys without the user", async () => {
  await withShop(async ({ origin, call, sign, offerFor }) => {
    const mandate = await call("create-shopping-mandate", { maxSpend: 100, category: "Footwear" });
    assert.equal(mandate.signUrl.startsWith(`${origin}/credentagent/grants/`), true);
    await sign(mandate.mandateId);
    assert.equal((await call("check-mandate", { mandateId: mandate.mandateId })).status, "authorized");

    const { offers } = await call("find-offers", { mandateId: mandate.mandateId });
    assert.deepEqual(new Set(offers.map((o: any) => o.seller)), new Set(["Harbor Street Shoes", "Northpeak Outfitters", "Cobbler & Co."]));
    assert.equal(offers.find((o: any) => o.product === "Leather Boots").withinMandate, false);

    const offer = offers.find((o: any) => o.product === "Trail Shoes");
    const bought = await call("buy-offer", { offerId: offer.offerId });
    assert.equal(bought.ok, true, JSON.stringify(bought));
    assert.equal(bought.seller, "Northpeak Outfitters");
    assert.equal(bought.amount, 89);
    assert.equal(bought.remaining, 11);
    assert.equal(bought.moneyMoved, false);
    assert.equal(bought.trustLevel, "presence-only-demo");
    assert.match(bought.shipping.reference, /^SHP-/);
    assert.match(bought.shipping.estimatedDelivery, /^\d{4}-\d{2}-\d{2}$/);

    // Retrying the same offer returns the same receipt and spends nothing more.
    const again = await call("buy-offer", { offerId: offer.offerId });
    assert.equal(again.orderId, bought.orderId);
    assert.equal((await call("check-mandate", { mandateId: mandate.mandateId })).remaining, 11);

    // The budget is used up: a new offer for a $64.50 pair is refused.
    const next = await offerFor(mandate.mandateId, "Canvas Sneakers");
    assert.equal((await call("buy-offer", { offerId: next.offerId })).ok, false);
  });
});

test("an unsigned, over-limit or revoked mandate buys nothing", async () => {
  await withShop(async ({ call, sign, offerFor }) => {
    const { mandateId } = await call("create-shopping-mandate", { maxSpend: 100, category: "Footwear" });
    const early = await offerFor(mandateId, "Trail Shoes");
    assert.equal((await call("buy-offer", { offerId: early.offerId })).code, "not-authorized");

    await sign(mandateId);
    const boots = await offerFor(mandateId, "Leather Boots");
    assert.equal((await call("buy-offer", { offerId: boots.offerId })).ok, false);
    assert.equal((await call("check-mandate", { mandateId })).remaining, 100);

    await call("revoke-mandate", { mandateId });
    const late = await offerFor(mandateId, "Trail Shoes");
    assert.equal((await call("buy-offer", { offerId: late.offerId })).code, "revoked");
  });
});

test("unknown mandates, offers and categories are refused", async () => {
  await withShop(async ({ call }) => {
    assert.equal((await call("check-mandate", { mandateId: "nope" })).code, "unknown-mandate");
    assert.equal((await call("buy-offer", { offerId: "nope" })).code, "unknown-offer");
    assert.equal((await call("create-shopping-mandate", { maxSpend: 50, category: "Spaceships" })).code, "unknown-category");
  });
});

test("asking again reuses an unbought offer, so offers do not pile up", async () => {
  await withShop(async ({ call, sign, offerFor }) => {
    const { mandateId } = await call("create-shopping-mandate", { maxSpend: 300, category: "Footwear" });
    await sign(mandateId);
    const first = await offerFor(mandateId, "Trail Shoes");
    assert.equal((await offerFor(mandateId, "Trail Shoes")).offerId, first.offerId);

    // Once bought, the next offer is new (a second pair), and the old one still replays its receipt.
    const bought = await call("buy-offer", { offerId: first.offerId });
    const second = await offerFor(mandateId, "Trail Shoes");
    assert.notEqual(second.offerId, first.offerId);
    assert.equal((await call("buy-offer", { offerId: first.offerId })).orderId, bought.orderId);
  });
});

test("with the catalog backend down there are no offers and no purchase", async () => {
  await withShop(async ({ backend, call, sign, offerFor }) => {
    const { mandateId } = await call("create-shopping-mandate", { maxSpend: 100, category: "Footwear" });
    await sign(mandateId);
    const offer = await offerFor(mandateId, "Trail Shoes");

    backend.up = false;
    backend.now += 10 * 60_000;
    assert.equal((await call("find-offers", { mandateId })).code, "catalog-unavailable");
    assert.equal((await call("buy-offer", { offerId: offer.offerId })).code, "catalog-unavailable");
    assert.equal((await call("check-mandate", { mandateId })).remaining, 100);
  });
});

test("a lost reply after the store recorded the order does not buy twice", async () => {
  await withShop(async ({ call, sign, offerFor }) => {
    const { mandateId } = await call("create-shopping-mandate", { maxSpend: 300, category: "Footwear" });
    await sign(mandateId);
    const { offerId } = await offerFor(mandateId, "Trail Shoes");

    const realFetch = globalThis.fetch;
    let dropped = false;
    globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) => {
      const res = await realFetch(input, init);
      if (!dropped && String(input).endsWith("/proof")) {
        dropped = true;
        throw new Error("connection reset");
      }
      return res;
    }) as typeof fetch;
    try {
      assert.equal((await call("buy-offer", { offerId })).code, "purchase-failed");
      assert.equal((await call("buy-offer", { offerId })).ok, true);
    } finally {
      globalThis.fetch = realFetch;
    }
    assert.equal((await call("check-mandate", { mandateId })).remaining, 211);
  });
});

async function mandateAndOffer({ call, sign, offerFor }: Awaited<ReturnType<typeof open>>) {
  const { mandateId } = await call("create-shopping-mandate", { maxSpend: 300, category: "Footwear" });
  await sign(mandateId);
  return { mandateId, offerId: (await offerFor(mandateId, "Trail Shoes")).offerId };
}

test("with settlement on, money is reserved before the order and captured after it", async () => {
  const processor = fakeProcessor();
  await withShop(async (shop) => {
    const { offerId } = await mandateAndOffer(shop);
    const bought = await shop.call("buy-offer", { offerId });
    assert.equal(bought.moneyMoved, true);
    assert.equal(bought.transactionId, "txn-1");
    assert.doesNotMatch(bought.summary, /no money moved/);
    assert.deepEqual(processor.log, ["reserve", "capture res-1"]);
  }, processor.settlement);
});

test("a refused reservation records no order and uses no budget", async () => {
  const processor = fakeProcessor({ reserve: "Not enough money in the account" });
  await withShop(async (shop) => {
    const { mandateId, offerId } = await mandateAndOffer(shop);
    const refused = await shop.call("buy-offer", { offerId });
    assert.equal(refused.code, "payment-refused");
    assert.match(refused.detail, /Not enough money/);
    assert.equal((await shop.call("check-mandate", { mandateId })).remaining, 300);
  }, processor.settlement);
});

test("an order the store refuses releases the reserved money", async () => {
  const processor = fakeProcessor();
  await withShop(async (shop) => {
    const { mandateId, offerId } = await mandateAndOffer(shop);
    const realReserve = processor.settlement.reserve;
    processor.settlement.reserve = async (purchase) => {
      await shop.call("revoke-mandate", { mandateId });
      return realReserve(purchase);
    };
    assert.equal((await shop.call("buy-offer", { offerId })).ok, false);
    assert.deepEqual(processor.log, ["reserve", "release res-1"]);
  }, processor.settlement);
});

test("an order is not reported as paid or shipping until capture is confirmed", async () => {
  const processor = fakeProcessor({ capture: "drop" });
  await withShop(async (shop) => {
    const { mandateId, offerId } = await mandateAndOffer(shop);
    const first = await shop.call("buy-offer", { offerId });
    assert.equal(first.ok, false);
    assert.equal(first.shipping, undefined);

    processor.fail.capture = "refuse";
    const second = await shop.call("buy-offer", { offerId });
    assert.equal(second.code, "payment-failed");
    assert.equal(second.shipping, undefined);

    // A refusal on retry must not start a second order: the first one is still the one to pay.
    processor.fail.reserve = "Not enough money in the account";
    assert.equal((await shop.call("buy-offer", { offerId })).code, "payment-failed");
    processor.fail.reserve = undefined;
    processor.fail.capture = undefined;
    assert.equal((await shop.call("buy-offer", { offerId })).moneyMoved, true);
    assert.equal((await shop.call("check-mandate", { mandateId })).remaining, 211);
  }, processor.settlement);
});

/** Run `buy` with the store's proof route replaced by `answer`, counting the calls to it. */
async function withProofRoute(answer: (send: () => Promise<Response>) => Promise<Response>, buy: () => Promise<void>) {
  const realFetch = globalThis.fetch;
  globalThis.fetch = (async (input: string | URL | Request, init?: RequestInit) =>
    String(input).endsWith("/proof") ? answer(() => realFetch(input, init)) : realFetch(input, init)) as typeof fetch;
  try {
    await buy();
  } finally {
    globalThis.fetch = realFetch;
  }
}
const forgotten = async () => new Response(JSON.stringify({ ok: false, code: "nonce-used", detail: "gone" }));

test("once the order is recorded, a late retry only pays it", async () => {
  const processor = fakeProcessor({ capture: "drop" });
  await withShop(async (shop) => {
    const { mandateId, offerId } = await mandateAndOffer(shop);
    assert.equal((await shop.call("buy-offer", { offerId })).ok, false);
    // By now the store has forgotten the quote: asking it again would be refused.
    await withProofRoute(forgotten, async () => {
      assert.equal((await shop.call("buy-offer", { offerId })).moneyMoved, true);
    });
    assert.deepEqual(processor.log, ["reserve", "capture res-1", "capture res-1"]);
    assert.equal((await shop.call("check-mandate", { mandateId })).remaining, 211);
  }, processor.settlement);
});

test("when the store's answer was lost and it can no longer say, nothing is bought again", async () => {
  const processor = fakeProcessor();
  await withShop(async (shop) => {
    const { mandateId, offerId } = await mandateAndOffer(shop);
    await withProofRoute(async (send) => {
      await send();
      throw new Error("connection reset");
    }, async () => {
      assert.equal((await shop.call("buy-offer", { offerId })).ok, false);
    });
    await withProofRoute(forgotten, async () => {
      assert.equal((await shop.call("buy-offer", { offerId })).code, "outcome-unknown");
      assert.equal((await shop.call("buy-offer", { offerId })).code, "outcome-unknown");
    });
    assert.equal((await shop.offerFor(mandateId, "Trail Shoes")).offerId, offerId);
    assert.equal((await shop.call("check-mandate", { mandateId })).remaining, 211);
  }, processor.settlement);
});
