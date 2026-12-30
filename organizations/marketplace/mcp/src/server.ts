import express from "express";
import { createMcpHandler } from "@modelcontextprotocol/server";
import { toNodeHandler } from "@modelcontextprotocol/node";
import { createStorefront } from "@openmobilehub/credentagent-storefront/server";
import type { CompletedOrderRecord, OrderStore } from "@openmobilehub/credentagent-storefront/server";
import { createOrder, type Order, type Product } from "@openmobilehub/credentagent-storefront";
import { CredentAgent, required, age, payment } from "@openmobilehub/credentagent-gate";
import { DEFAULT_CATALOG_TTL_MS, httpCatalog, type HttpCatalog } from "./catalog.js";
import { createMandateAgent, MANDATE_TOOLS } from "./mandate.js";
import { settlementFromEnv, type Settlement } from "./settlement.js";
import { multipazUpayVerifier, standInVerifier, type StandInMode } from "./verifier.js";

export interface BuildStoreOptions {
  baseUrl?: string;
  /** Created-but-unpaid orders. Default: in-memory, which loses them on restart. */
  createdOrderStore?: OrderStore<Order>;
  /** Completed purchases, behind `get-order-status`. Default: in-memory. */
  completedOrderStore?: OrderStore<CompletedOrderRecord>;
  /** Catalog source. Default: the marketplace backend's GET /catalog (see catalogUrlFromEnv). */
  catalog?: HttpCatalog;
  /** Moves the money of agent purchases. Default: from AGENT_SETTLEMENT_TOKEN, else none. */
  settlement?: Settlement;
}

/**
 * Where the backend serves the catalog: MARKETPLACE_CATALOG_URL, else MARKETPLACE_KOTLIN_BASE +
 * "/catalog", else the local backend on :8010.
 */
export function catalogUrlFromEnv(env: NodeJS.ProcessEnv = process.env): string {
  if (env.MARKETPLACE_CATALOG_URL) return env.MARKETPLACE_CATALOG_URL;
  const base = (env.MARKETPLACE_KOTLIN_BASE ?? "http://localhost:8010").replace(/\/+$/, "");
  return `${base}/catalog`;
}

/**
 * The MCP storefront with CredentAgent's delegated ceremony mounted (S6, issue #16): the real
 * Multipaz + UPay payment runs inside the mounted rail through a host-side DelegatedVerifier.
 * The gate policy is the same one the presence-only path uses — only the backend moved.
 */
export function buildStore(opts: BuildStoreOptions = {}) {
  const baseUrl = opts.baseUrl;
  // Note: the delegated age re-check takes its threshold from the order's catalog `minimumAge`,
  // so raising this alone does not raise the age actually enforced.
  const minAge = Number(process.env.MARKETPLACE_AGE ?? 18);
  const hasAlcohol = (o: { lines?: Array<{ minimumAge?: number }> }): boolean =>
    (o.lines ?? []).some((l) => (l.minimumAge ?? 0) >= 18);
  const ageCred = age.over(minAge).when(hasAlcohol);
  const payCred = payment.in("usd");
  // No loyalty rail here on purpose. `membership.discount()` asks for `org.multipaz.loyalty.1` and
  // accepts it on presence alone — no issuer trust anchor — while Utopia issues no loyalty
  // credential at all. Wiring it would mean any loyalty card, from any issuer, discounts a payment
  // that really settles. Every requirement below is one this stack can actually vouch for.

  // Real Multipaz + UPay when a backend is configured; otherwise a stand-in so the rail stays
  // clickable offline. VERDICT (wrong-amount | underage | declined) drives its refusal modes.
  const kotlinBase = process.env.MARKETPLACE_KOTLIN_BASE;
  const verifier = kotlinBase
    ? multipazUpayVerifier({ kotlinBase, verifierBase: process.env.MARKETPLACE_VERIFIER_BASE ?? kotlinBase })
    : standInVerifier((process.env.VERDICT as StandInMode) ?? "ok");

  // The backend owns the catalog; it is fetched on first use and TTL-cached, so the MCP can start
  // before the backend and every order is re-priced from the backend's prices.
  // A non-numeric or negative TTL falls back to the default rather than silently disabling the cache.
  const ttl = Number(process.env.MARKETPLACE_CATALOG_TTL_MS);
  const source =
    opts.catalog ??
    httpCatalog({
      url: catalogUrlFromEnv(),
      ttlMs: process.env.MARKETPLACE_CATALOG_TTL_MS && Number.isFinite(ttl) && ttl >= 0 ? ttl : DEFAULT_CATALOG_TTL_MS,
    });

  // The gate prices agent purchases from this one object, refreshed in place on every catalog load.
  // It refuses to start empty, so it holds a placeholder no offer or category matches until then.
  const gateCatalog: Record<string, { price: number; name: string; category?: string; minAge?: number }> = {
    "catalog-not-loaded": { price: 0.01, name: "Catalog not loaded" },
  };
  const syncGateCatalog = (products: Product[]): Product[] => {
    for (const key of Object.keys(gateCatalog)) delete gateCatalog[key];
    for (const p of products) {
      gateCatalog[p.id] = {
        price: p.price,
        name: p.name,
        ...(p.category ? { category: p.category } : {}),
        ...(p.minimumAge ? { minAge: p.minimumAge } : {}),
      };
    }
    return products;
  };
  const catalog: HttpCatalog = {
    reviews: source.reviews,
    sellers: source.sellers,
    get stale() {
      return source.stale;
    },
    current: () => source.current(),
    load: async () => syncGateCatalog(await source.load()),
  };

  const publicUrl = baseUrl ?? process.env.MCP_BASE_URL;
  const store = createStorefront({
    catalog,
    reviews: catalog.reviews,
    ...(publicUrl ? { baseUrl: publicUrl } : {}),
    ...(opts.createdOrderStore ? { createdOrderStore: opts.createdOrderStore } : {}),
    ...(opts.completedOrderStore ? { orderStore: opts.completedOrderStore } : {}),
    allowEphemeralKey: true,
    // Stateless transport is required for connector/serverless requests without a session header.
    // Storefront 0.5 carries a signed cart id between calls, so each browser conversation keeps
    // its own cart rather than sharing the global fallback used by the 0.4 demo.
    statelessMcp: true,
    verifier,
  });

  const credentagent = new CredentAgent({
    credentials: [ageCred, payCred],
    // Signing is origin-bound: the grant pages and the purchase audience use the public origin.
    walletOrigin: publicUrl ?? `http://localhost:${process.env.MCP_PORT ?? 3005}`,
    catalog: gateCatalog,
    // Opts in to the agent-signed purchase routes. Nothing yet proves who issued the card (#14).
    agents: { trust: "presence-only-demo" },
  });
  credentagent.mount(store.app);
  credentagent.grants.serve(store.app);
  store.gate((order) => credentagent.requirements(order, [required(ageCred), required(payCred)]));

  // A presentation-only browser surface for the MCP showcase. It deliberately has no
  // price, currency, or age fields in its request: those are always re-derived from
  // the same live catalog used by the MCP `checkout` tool. The response is the normal
  // checkout page, which runs the mounted credential and payment ceremony.
  const demoOrderStore = opts.createdOrderStore;
  if (demoOrderStore) {
    store.app.post("/mcp/demo-checkout", async (req, res) => {
      const rawItems = req.body?.items;
      if (!Array.isArray(rawItems) || rawItems.length === 0) {
        res.status(400).json({ error: "Add at least one item before checkout." });
        return;
      }

      const items = rawItems.map((item: unknown) => {
        const value = item as { productId?: unknown; quantity?: unknown };
        return {
          productId: typeof value.productId === "string" ? value.productId : "",
          quantity: typeof value.quantity === "number" ? value.quantity : NaN,
        };
      });
      if (items.some((item) => !/^p\d+$/.test(item.productId) || !Number.isInteger(item.quantity) || item.quantity < 1)) {
        res.status(400).json({ error: "Cart items must have a valid product and quantity." });
        return;
      }

      try {
        const products = await catalog.load();
        const order = createOrder(items, `ORD-${Math.random().toString(36).slice(2, 8)}`, products);
        await demoOrderStore.write(order.id, order);
        res.status(201).json({ orderId: order.id, checkoutUrl: `/checkout?order=${encodeURIComponent(order.id)}` });
      } catch (err) {
        console.error("Could not create showcase checkout", err);
        res.status(422).json({ error: "Could not create this checkout. Please refresh the catalog and try again." });
      }
    });
  }

  // The storefront has no hook for more tools. This app answers only `tools/list` and calls to the
  // mandate tools, on the storefront's own server with ours added. Everything else goes to the
  // storefront untouched: `mcpServer()` on its own would give stateless clients one shared cart.
  const agent = createMandateAgent({ credentagent, catalog, settlement: opts.settlement ?? settlementFromEnv() });
  const app = express();
  // A batch (older clients) is ours only if all of it is, or its cart calls would skip the storefront.
  const isOurs = (body: any): boolean =>
    Array.isArray(body)
      ? body.length > 0 && body.every(isOurs)
      : body?.method === "tools/list" ||
        (body?.method === "tools/call" && (MANDATE_TOOLS as readonly string[]).includes(body.params?.name));
  app.post("/mcp", express.json(), (req, res, next) => {
    if (!isOurs(req.body)) return next();
    const handler = createMcpHandler(() => {
      const server = store.mcpServer();
      agent.register(server, `http://127.0.0.1:${req.socket.localPort}`);
      return server;
    });
    void toNodeHandler(handler)(req, res, req.body);
  });
  app.use(store.app);

  return { app, store, catalog: source, usingStandIn: !kotlinBase };
}
