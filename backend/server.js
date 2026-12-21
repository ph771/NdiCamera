// Backend de pagamentos do NDI Flash (Versão PRO via PIX - Mercado Pago)
// O Access Token fica SOMENTE aqui, nunca no APK.
// Não usa banco de dados: o próprio Mercado Pago é a fonte da verdade.
// Cada pagamento leva external_reference = "ndiflash-pro:<ANDROID_ID>", e para saber
// se um aparelho é PRO basta buscar um pagamento aprovado com essa referência.

const http = require("node:http");
const crypto = require("node:crypto");

const MP_API = "https://api.mercadopago.com";
const ACCESS_TOKEN = process.env.MP_ACCESS_TOKEN;
const WEBHOOK_SECRET = process.env.MP_WEBHOOK_SECRET || "";
const PUBLIC_URL = (process.env.PUBLIC_URL || "").replace(/\/+$/, "");
const PRICE = Number(process.env.PRO_PRICE || "30");
const PORT = Number(process.env.PORT || "3000");

if (!ACCESS_TOKEN) {
  console.error("Defina a variável de ambiente MP_ACCESS_TOKEN.");
  process.exit(1);
}

const DEVICE_ID_RE = /^[a-f0-9]{8,64}$/i;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

// Limite simples: no máximo 10 PIX gerados por IP a cada 10 minutos
const pixRequests = new Map();
function rateLimited(ip) {
  const now = Date.now();
  const recent = (pixRequests.get(ip) || []).filter((t) => now - t < 10 * 60 * 1000);
  recent.push(now);
  pixRequests.set(ip, recent);
  return recent.length > 10;
}

async function mp(method, path, body) {
  const res = await fetch(MP_API + path, {
    method,
    headers: {
      Authorization: `Bearer ${ACCESS_TOKEN}`,
      "Content-Type": "application/json",
      ...(method === "POST" ? { "X-Idempotency-Key": crypto.randomUUID() } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    const err = new Error(`Mercado Pago ${res.status}: ${data.message || "erro"}`);
    err.mpStatus = res.status;
    throw err;
  }
  return data;
}

function reference(deviceId) {
  return `ndiflash-pro:${deviceId.toLowerCase()}`;
}

async function isPro(deviceId) {
  const query = new URLSearchParams({
    external_reference: reference(deviceId),
    status: "approved",
    limit: "1",
  });
  const data = await mp("GET", `/v1/payments/search?${query}`);
  return (data.results || []).some((p) => p.transaction_amount >= PRICE);
}

async function createPix(deviceId, email) {
  const expiration = new Date(Date.now() + 30 * 60 * 1000).toISOString().replace("Z", "+00:00");
  const payment = await mp("POST", "/v1/payments", {
    transaction_amount: PRICE,
    description: "NDI Flash PRO - Remover Anuncios",
    payment_method_id: "pix",
    payer: { email },
    external_reference: reference(deviceId),
    date_of_expiration: expiration,
    ...(PUBLIC_URL ? { notification_url: `${PUBLIC_URL}/webhook` } : {}),
  });
  const tx = payment.point_of_interaction.transaction_data;
  return { paymentId: payment.id, qrCode: tx.qr_code, qrCodeBase64: tx.qr_code_base64 };
}

// Valida a assinatura x-signature enviada pelo Mercado Pago nas notificações
function validWebhookSignature(req, url) {
  if (!WEBHOOK_SECRET) return true;
  const signature = req.headers["x-signature"] || "";
  const requestId = req.headers["x-request-id"] || "";
  const parts = Object.fromEntries(
    signature.split(",").map((kv) => kv.trim().split("=").map((s) => s.trim()))
  );
  if (!parts.ts || !parts.v1) return false;
  let dataId = url.searchParams.get("data.id") || "";
  if (/^[a-z0-9]+$/i.test(dataId)) dataId = dataId.toLowerCase();
  const manifest = `id:${dataId};request-id:${requestId};ts:${parts.ts};`;
  const expected = crypto.createHmac("sha256", WEBHOOK_SECRET).update(manifest).digest("hex");
  const a = Buffer.from(expected);
  const b = Buffer.from(parts.v1);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
}

function readJson(req) {
  return new Promise((resolve) => {
    let raw = "";
    req.on("data", (chunk) => {
      raw += chunk;
      if (raw.length > 10_000) req.destroy();
    });
    req.on("end", () => {
      try {
        resolve(JSON.parse(raw || "{}"));
      } catch {
        resolve({});
      }
    });
  });
}

function send(res, status, body) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, "http://localhost");
  const ip = (req.headers["x-forwarded-for"] || req.socket.remoteAddress || "").split(",")[0].trim();

  try {
    if (req.method === "GET" && url.pathname === "/") {
      return send(res, 200, { ok: true, service: "ndiflash-payments" });
    }

    // App consulta se o aparelho já é PRO (também usado para restaurar após reinstalar)
    if (req.method === "GET" && url.pathname === "/status") {
      const deviceId = url.searchParams.get("deviceId") || "";
      if (!DEVICE_ID_RE.test(deviceId)) return send(res, 400, { error: "deviceId inválido" });
      return send(res, 200, { pro: await isPro(deviceId) });
    }

    // App pede um novo PIX
    if (req.method === "POST" && url.pathname === "/pix") {
      const { deviceId = "", email = "" } = await readJson(req);
      if (!DEVICE_ID_RE.test(deviceId)) return send(res, 400, { error: "deviceId inválido" });
      if (!EMAIL_RE.test(email)) return send(res, 400, { error: "E-mail inválido" });
      if (rateLimited(ip)) return send(res, 429, { error: "Muitas tentativas, aguarde alguns minutos" });
      if (await isPro(deviceId)) return send(res, 200, { pro: true });
      return send(res, 201, { pro: false, ...(await createPix(deviceId, email.trim())) });
    }

    // Notificações do Mercado Pago (Webhooks)
    if (req.method === "POST" && url.pathname === "/webhook") {
      if (!validWebhookSignature(req, url)) return send(res, 401, { error: "assinatura inválida" });
      const body = await readJson(req);
      const paymentId = body?.data?.id || url.searchParams.get("data.id");
      if (paymentId && (body.type === "payment" || url.searchParams.get("type") === "payment")) {
        const p = await mp("GET", `/v1/payments/${encodeURIComponent(paymentId)}`);
        console.log(`Pagamento ${p.id}: ${p.status} (${p.external_reference})`);
      }
      return send(res, 200, { received: true });
    }

    send(res, 404, { error: "não encontrado" });
  } catch (err) {
    console.error(err);
    send(res, 502, { error: "Falha ao falar com o Mercado Pago" });
  }
});

server.listen(PORT, () => console.log(`NDI Flash payments rodando na porta ${PORT}`));
