// Moving money for agent purchases. The Utopia payment processor verifies the signed mandate itself;
// this server only asks it, through the Marketplace backend, to reserve, capture or release.

export interface SignedPurchase {
  checkout: string;
  payment: string;
  nonce: string;
  audience: string;
}

/** `ok: false` is the processor's refusal. A call that could not be answered throws. */
export interface Settlement {
  reserve(purchase: SignedPurchase): Promise<{ ok: true; reservationId: string } | { ok: false; detail: string }>;
  capture(reservationId: string): Promise<{ ok: true; transactionId: string } | { ok: false; detail: string }>;
  release(reservationId: string): Promise<void>;
}

/** Off (undefined) unless AGENT_SETTLEMENT_TOKEN is set: then agent orders move no money. */
export function settlementFromEnv(
  env: NodeJS.ProcessEnv = process.env,
  fetchImpl: typeof fetch = fetch,
): Settlement | undefined {
  const token = env.AGENT_SETTLEMENT_TOKEN;
  if (!token) return undefined;
  const base = (env.MARKETPLACE_KOTLIN_BASE ?? "http://localhost:8010").replace(/\/+$/, "");

  async function post(step: string, body: object): Promise<any> {
    const res = await fetchImpl(`${base}/agent-payments/${step}`, {
      method: "POST",
      headers: { "content-type": "application/json", authorization: `Bearer ${token}` },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(20_000),
    });
    // 409 carries a refusal; any other failure says nothing about the payment.
    if (!res.ok && res.status !== 409) throw new Error(`agent-payments/${step}: HTTP ${res.status}`);
    const answer: any = await res.json();
    return res.ok ? { ok: true, ...answer } : { ok: false, detail: String(answer.error) };
  }

  return {
    reserve: (purchase) => post("reserve", purchase),
    capture: (reservationId) => post("capture", { reservationId }),
    async release(reservationId) {
      const answer = await post("release", { reservationId });
      if (!answer.ok) throw new Error(`release refused: ${answer.detail}`);
    },
  };
}
