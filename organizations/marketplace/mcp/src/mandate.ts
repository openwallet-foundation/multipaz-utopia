// Shop while the user is away (issue #71): the user signs a spending mandate once on their phone,
// merchant agents confirm what they sell, and the shopping agent buys within the mandate.
//
// The agent and the store share this server, but the boundary between them is kept: the agent holds
// the only private key and reaches the store through CredentAgent's HTTP purchase routes, which
// quote, verify the signed chain, keep the budget and record the order.
import { randomUUID } from "node:crypto";
import type { CredentAgent } from "@openmobilehub/credentagent-gate";
import { AgentKey, DelegatedIntent, type DelegatedPurchaseProof } from "@openmobilehub/credentagent-gate/agent";
import type { Product } from "@openmobilehub/credentagent-storefront";
import type { McpServer } from "@modelcontextprotocol/server";
import { z } from "zod";
import type { HttpCatalog } from "./catalog.js";
import type { Settlement } from "./settlement.js";

export const MANDATE_TOOLS = [
  "create-shopping-mandate",
  "check-mandate",
  "find-offers",
  "buy-offer",
  "revoke-mandate",
] as const;

const MERCHANT = "utopia";
const DEMO_INSTRUMENT = { id: "utopia-demo-card", type: "card" };

type Answer = { ok: boolean; [key: string]: unknown };

interface Order {
  orderId: string;
  amount: number;
  remaining: number;
  trustLevel: string;
  reservationId?: string;
}

interface Offer {
  mandateId: string;
  sku: string;
  product: string;
  seller: string;
  price: number;
  shipsInDays: number;
  /** The purchase this offer made (or is making): a retry gets the same answer. */
  purchase?: Promise<Answer>;
  /** The proof already sent for this offer, kept until the store refuses it. */
  signed?: { nonce: string; audience: string; proof: DelegatedPurchaseProof };
  /** The store's answer to that proof was lost, so the order may or may not exist. */
  unanswered?: boolean;
  /** The order the store recorded; only its payment can still be outstanding. */
  order?: Order;
}

const refusal = (code: string, detail: string): Answer => ({ ok: false, code, detail });
const unknownMandate = () =>
  refusal("unknown-mandate", "No such mandate. Mandates do not survive a server restart: create a new one.");

export interface MandateAgentDeps {
  credentagent: CredentAgent;
  catalog: HttpCatalog;
  /** Absent: orders are recorded and no money moves. */
  settlement?: Settlement;
}

export function createMandateAgent({ credentagent, catalog, settlement }: MandateAgentDeps) {
  // Never leaves this process. Mandates are held in memory, so a per-process key loses nothing more.
  const agentKey = AgentKey.generate();
  const mandates = new Map<string, { category: string }>();
  const offers = new Map<string, Offer>();
  // The open offer for a mandate and product, reused so that asking again adds nothing.
  const openOffers = new Map<string, string>();

  async function grantFor(mandateId: string) {
    return mandates.has(mandateId) ? await credentagent.grants.retrieve(mandateId) : undefined;
  }

  async function describe(mandateId: string): Promise<Answer> {
    const grant = await grantFor(mandateId);
    if (!grant) return unknownMandate();
    const usage = await grant.usage();
    return {
      ok: true,
      mandateId,
      status: grant.status,
      category: mandates.get(mandateId)!.category,
      maxSpend: grant.budget,
      remaining: usage.remaining,
    };
  }

  async function create(maxSpend: number, category: string): Promise<Answer> {
    const products = await catalog.load();
    const categories = [...new Set(products.flatMap((p) => (p.category ? [p.category] : [])))];
    const match = categories.find((c) => c.toLowerCase() === category.toLowerCase());
    if (!match) return refusal("unknown-category", `Choose one of: ${categories.join(", ")}.`);

    const grant = await credentagent.grants.create({
      merchant: MERCHANT,
      budget: maxSpend,
      perSpend: maxSpend,
      allow: { categories: [match] },
      agentKey: agentKey.publicJwk,
      description: `${match} from Utopia Marketplace sellers, up to $${maxSpend} in total.`,
    });
    mandates.set(grant.id, { category: match });
    return {
      ok: true,
      mandateId: grant.id,
      status: "pending",
      signUrl: grant.approveUrl,
      next: "Give the user the signUrl. They sign once on their phone; then call check-mandate.",
    };
  }

  /** Today's products, or nothing if the backend cannot confirm them. */
  async function currentProducts(): Promise<Product[] | undefined> {
    const products = await catalog.load().catch(() => undefined);
    return catalog.stale ? undefined : products;
  }
  const catalogDown = () =>
    refusal("catalog-unavailable", "The sellers cannot confirm products and prices right now. Try again shortly.");

  function offerIdFor(offer: Offer): string {
    const key = `${offer.mandateId} ${offer.sku}`;
    const open = openOffers.get(key);
    const previous = open === undefined ? undefined : offers.get(open);
    if (open !== undefined && previous && !previous.purchase) {
      if (previous.signed || previous.price === offer.price) return open;
      offers.delete(open);
    }
    const offerId = `offer-${randomUUID()}`;
    offers.set(offerId, offer);
    openOffers.set(key, offerId);
    return offerId;
  }

  /** Each seller's merchant agent confirms its own matching products, at today's catalog price. */
  async function findOffers(mandateId: string): Promise<Answer> {
    const state = await describe(mandateId);
    if (!state.ok) return state;
    const remaining = state.remaining as number;
    const products = await currentProducts();
    if (!products) return catalogDown();

    const found = products
      .filter((p) => p.category === state.category)
      .map((p) => {
        const { name: seller, shipsInDays } = catalog.sellers[p.id];
        const offerId = offerIdFor({ mandateId, sku: p.id, product: p.name, seller, price: p.price, shipsInDays });
        return {
          offerId,
          seller,
          product: p.name,
          price: p.price,
          currency: "USD",
          shipsInDays,
          available: true,
          withinMandate: p.price <= remaining,
        };
      })
      .sort((a, b) => a.price - b.price);

    return { ok: true, mandateId, status: state.status, remaining, offers: found };
  }

  /** Sign, reserve the money and have the store record the order. Answers only when it did not. */
  async function order(offer: Offer, storeOrigin: string): Promise<Order | Answer> {
    const base = `${storeOrigin}/credentagent/grants/${offer.mandateId}`;
    const call = async (path: string, body?: unknown): Promise<any> => {
      const res = await fetch(`${base}/${path}`, body === undefined ? {} : {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(body),
      });
      return res.json();
    };

    // Signed once: a retry posts the same proof, and the store answers with the same receipt.
    if (!offer.signed) {
      const quoted = await call("purchases", { sku: offer.sku });
      if (!quoted.ok) return refusal(quoted.code, quoted.detail);
      const { quote } = quoted;
      if (quote.amount !== offer.price) {
        return refusal("price-changed", `${offer.seller} now asks $${quote.amount}. Call find-offers again.`);
      }
      const permission = await call("delegation");
      if (!permission.ok) return refusal(permission.code, permission.detail);

      // The payment mandate: the agent signs this cart, under the permission the user signed.
      const proof = await DelegatedIntent.fromWalletPresentation(permission.intent).spend({
        agentKey,
        checkoutJwt: quote.checkoutJwt,
        instrument: DEMO_INSTRUMENT,
        audience: quote.audience,
        nonce: quote.nonce,
      });
      offer.signed = { nonce: quote.nonce, audience: quote.audience, proof };
    }
    const { nonce, audience, proof } = offer.signed;

    // Reserved before the order and captured after it, so an order is never paid without being
    // recorded, nor reported as paid before it is.
    let reservationId: string | undefined;
    if (settlement) {
      const held = await settlement.reserve({ ...proof, nonce, audience });
      if (!held.ok) {
        if (!offer.unanswered) offer.signed = undefined;
        return refusal("payment-refused", held.detail);
      }
      reservationId = held.reservationId;
    }
    let paid: any;
    try {
      paid = await call(`purchases/${nonce}/proof`, { proof });
    } catch (err) {
      offer.unanswered = true;
      throw err;
    }
    if (!paid.ok) {
      if (reservationId) await settlement!.release(reservationId);
      // The store forgets old quotes. If it may have recorded this one, buying again could buy twice.
      if (offer.unanswered && paid.code === "nonce-used") {
        return refusal(
          "outcome-unknown",
          "The store can no longer say whether this order was recorded. Nothing was paid; check what is left of the mandate.",
        );
      }
      offer.signed = undefined;
      offer.unanswered = false;
      return refusal(paid.code, paid.detail);
    }
    const { receipt } = paid;
    const { orderId, amount, remaining, trustLevel } = receipt;
    return { orderId, amount, remaining, trustLevel, reservationId };
  }

  /** Capture the order's reservation. A reservation that lapsed is made again first. */
  async function capture(offer: Offer, reservationId: string) {
    const first = await settlement!.capture(reservationId);
    if (first.ok) return first;
    const { nonce, audience, proof } = offer.signed!;
    const held = await settlement!.reserve({ ...proof, nonce, audience });
    return held.ok ? settlement!.capture(held.reservationId) : held;
  }

  async function purchase(offer: Offer, storeOrigin: string): Promise<Answer> {
    if (!offer.order) {
      const ordered = await order(offer, storeOrigin);
      if ("ok" in ordered) return ordered;
      offer.order = ordered;
    }
    const receipt = offer.order;
    let transactionId: string | undefined;
    if (receipt.reservationId) {
      const captured = await capture(offer, receipt.reservationId);
      if (!captured.ok) {
        return refusal("payment-failed", `The order was recorded but not paid: ${captured.detail}. Retry this offer.`);
      }
      transactionId = captured.transactionId;
    }
    const money = transactionId ? "Paid from your Utopia account." : "Demo order: no money moved.";

    // The seller's merchant agent confirms shipping. A demo: no address, no real carrier.
    const delivery = new Date(Date.now() + offer.shipsInDays * 86_400_000).toISOString().slice(0, 10);
    const reference = `SHP-${randomUUID().slice(0, 8).toUpperCase()}`;
    return {
      ok: true,
      orderId: receipt.orderId,
      product: offer.product,
      seller: offer.seller,
      amount: receipt.amount,
      currency: "USD",
      remaining: receipt.remaining,
      shipping: { confirmedBy: offer.seller, estimatedDelivery: delivery, reference },
      trustLevel: receipt.trustLevel,
      moneyMoved: Boolean(transactionId),
      ...(transactionId ? { transactionId } : {}),
      summary:
        `${offer.seller} is shipping ${offer.product} ($${receipt.amount}), expected ${delivery}, ` +
        `reference ${reference}. $${receipt.remaining} of the mandate is left. ${money}`,
    };
  }

  async function buy(offerId: string, storeOrigin: string): Promise<Answer> {
    const offer = offers.get(offerId);
    if (!offer) return refusal("unknown-offer", "No such offer. Call find-offers again.");
    // A receipt is replayed even with the backend down; a new purchase needs it up.
    if (!offer.purchase && !offer.signed && !(await currentProducts())) return catalogDown();
    offer.purchase ??= purchase(offer, storeOrigin);
    try {
      const answer = await offer.purchase;
      // Only a purchase that happened is remembered; a refused one may be tried again.
      if (!answer.ok) offer.purchase = undefined;
      return answer;
    } catch (err) {
      offer.purchase = undefined;
      console.error("[mandate] purchase failed", err);
      return refusal("purchase-failed", "The purchase could not be completed. Check the mandate, then retry.");
    }
  }

  async function revoke(mandateId: string): Promise<Answer> {
    const grant = await grantFor(mandateId);
    if (!grant) return unknownMandate();
    await grant.revoke();
    return describe(mandateId);
  }

  /** Add the mandate tools to an MCP server. `storeOrigin` is where the agent reaches the store. */
  function register(server: McpServer, storeOrigin: string): void {
    const reply = (answer: Answer) => ({
      content: [{ type: "text" as const, text: JSON.stringify(answer) }],
      structuredContent: answer,
    });
    const mandateId = z.object({ mandateId: z.string() });

    server.registerTool(
      "create-shopping-mandate",
      {
        title: "Create Shopping Mandate",
        description:
          "Use when the user wants you to shop while they are away. Creates a spending mandate " +
          "(e.g. 'a pair of shoes, max $100': maxSpend 100, category 'Footwear') and returns a link " +
          "the user must sign on their phone. You cannot sign or approve it yourself.",
        inputSchema: z.object({ maxSpend: z.number().positive().multipleOf(0.01), category: z.string() }),
      },
      async ({ maxSpend, category }) => reply(await create(maxSpend, category)),
    );
    server.registerTool(
      "check-mandate",
      {
        title: "Check Mandate",
        description: "Whether the user has signed the mandate, and how much of it is left.",
        inputSchema: mandateId,
        annotations: { readOnlyHint: true },
      },
      async (args) => reply(await describe(args.mandateId)),
    );
    server.registerTool(
      "find-offers",
      {
        title: "Find Offers",
        description:
          "Ask every seller's merchant agent to confirm product, price and availability for the mandate's " +
          "category. Compare them, then buy-offer the one that suits the user's request.",
        inputSchema: mandateId,
        annotations: { readOnlyHint: true },
      },
      async (args) => reply(await findOffers(args.mandateId)),
    );
    server.registerTool(
      "buy-offer",
      {
        title: "Buy Offer",
        description:
          "Buy one offer unattended under a signed mandate. You sign the payment mandate, the store verifies " +
          "it, and the seller confirms shipping. Then tell the user what is shipping and by whom. " +
          "Retrying the same offerId never buys twice.",
        inputSchema: z.object({ offerId: z.string() }),
      },
      async ({ offerId }) => reply(await buy(offerId, storeOrigin)),
    );
    server.registerTool(
      "revoke-mandate",
      {
        title: "Revoke Mandate",
        description: "Stop a mandate: nothing more can be bought under it.",
        inputSchema: mandateId,
      },
      async (args) => reply(await revoke(args.mandateId)),
    );
  }

  return { register };
}
