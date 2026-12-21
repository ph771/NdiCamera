# NDI Flash PRO — Guia de integração com o Mercado Pago

## Como funciona

```
App (botão Remover Anúncios)
  │  POST /pix {deviceId, email}
  ▼
Backend (esta pasta)  ── Access Token ──►  Mercado Pago (cria o PIX)
  ▲                                          │
  │  GET /status?deviceId=…  (a cada 4 s)    │  Webhook /webhook (pagamento aprovado)
  └──────────────────────────────────────────┘
```

- O **Access Token fica só no backend**. O APK não tem nenhuma chave.
- Cada PIX leva `external_reference = ndiflash-pro:<ANDROID_ID>`. Para saber se um aparelho é PRO,
  o backend busca no Mercado Pago um pagamento **aprovado** com essa referência. Não precisa de banco de dados.
- Reinstalou o app? Ao abrir, ele pergunta ao backend e a versão PRO volta sozinha. O ANDROID_ID
  continua o mesmo enquanto o APK for assinado com a mesma chave (`release-key.jks`).
  Ele só muda se o celular for formatado.

Solução usada: **Checkout Transparente (API de Pagamentos) com PIX**. O cliente paga sem sair do app.

---

## 1. Criar a aplicação no Mercado Pago

1. Acesse https://www.mercadopago.com.br/developers/panel/app e clique em **Criar aplicação**.
2. Nome: `NDI Flash`. Tipo de pagamento: **Pagamentos online**. Integração: **Checkout Transparente / API**.
3. Na sua conta Mercado Pago, cadastre uma **chave PIX** (Seu perfil > Chaves PIX). Sem isso, a API não gera PIX.
4. Na aplicação, abra **Credenciais de produção** e copie o **Access Token** (`APP_USR-…`).
   - Nunca coloque esse token no app nem em um repositório público.

> **Sobre testar:** com credenciais de teste o PIX é gerado, mas não dá para "pagar" o QR Code,
> então ele nunca é aprovado. O jeito mais simples de testar o fluxo completo é usar a
> credencial de produção com `PRO_PRICE=1` e pagar R$ 1,00 **de outra conta bancária**
> (a mesma conta não pode pagar a si mesma). Depois estorne pelo painel e volte para `PRO_PRICE=30`.

## 2. Publicar o backend (Render, plano gratuito)

1. Envie a pasta `backend/` para o seu repositório no GitHub. Sem Git instalado, use
   **Add file > Upload files** no site do GitHub. **Não** envie o arquivo `.env`.
2. Em https://render.com: **New > Web Service** > escolha o repositório.
   - **Root Directory:** `backend`
   - **Build Command:** deixar vazio (ou `npm install`)
   - **Start Command:** `npm start`
   - **Instance type:** Free
3. Em **Environment**, adicione:
   | Variável | Valor |
   |---|---|
   | `MP_ACCESS_TOKEN` | o Access Token de produção |
   | `PUBLIC_URL` | o endereço que o Render der, ex. `https://ndiflash-payments.onrender.com` |
   | `PRO_PRICE` | `30` (ou `1` para o teste) |
   | `MP_WEBHOOK_SECRET` | ver o passo 3 |
4. Abra o endereço no navegador. Deve aparecer `{"ok":true,"service":"ndiflash-payments"}`.

> No plano gratuito, o servidor "dorme" depois de 15 min sem uso. O primeiro pedido pode levar
> até ~1 min. O app já espera 60 s antes de dar erro.

## 3. Configurar o Webhook (notificações)

1. No painel do Mercado Pago > sua aplicação > **Webhooks** > **Configurar notificações**.
2. URL de produção: `https://SEU-BACKEND.onrender.com/webhook`, evento **Pagamentos**.
3. Copie a **assinatura secreta** gerada e cole em `MP_WEBHOOK_SECRET` no Render.
4. Use **Simular notificação** no painel. Nos logs do Render deve aparecer `Pagamento …`.

O backend confere a assinatura `x-signature` e recusa notificações falsas.

## 4. Apontar o app para o backend

Em `app/src/main/java/com/example/ndicamera/MainActivity.kt`:

```kotlin
private val PAYMENTS_BACKEND_URL = "https://SEU-BACKEND.onrender.com"
```

Gere o APK de release normalmente e instale.

## 5. Teste de ponta a ponta

1. Toque em **Remover Anúncios** > digite um e-mail > **Gerar PIX**.
2. Pague o QR Code (ou o "copia e cola") pelo app do banco.
3. Em poucos segundos aparece "Pagamento Confirmado!" e os anúncios somem.
4. Desinstale e instale de novo o app: ao abrir, deve aparecer "Versão PRO restaurada!".

## Testar o backend no PC (opcional)

```
cd backend
copy .env.example .env   (e preencha o MP_ACCESS_TOKEN)
npm run dev
```

Rotas: `GET /` (saúde), `GET /status?deviceId=…`, `POST /pix`, `POST /webhook`.

## Antes de lançar

- Troque os IDs de teste do AdMob (`ca-app-pub-3940256099942544…`) pelos seus IDs reais.
- Se o repositório no GitHub for público, **não** envie `release-key.jks` nem as senhas do `gradle.properties`.
- Para ir para produção, o Mercado Pago pede que a aplicação esteja com os dados da conta completos (painel > **Ativar credenciais de produção**).
