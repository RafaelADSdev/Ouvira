# Contrato Técnico — Ouvira Connect v1 (`ouvira-connect/1`)

Este documento especifica o contrato HTTP + SSE implementado de forma idêntica em:
- `clients/connect/` (broker local Node.js que também serve o Player Web e `/remote`)
- `clients/windows/Ouvira.Windows.Core/` (servidor local embutido no aplicativo nativo Windows)

Ele foi desenhado para que a integração Android e Android TV/Google TV (frente de coordenação/Astra) consuma e exponha exatamente os mesmos envelopes sem acoplamento a caminhos locais, credenciais ou servidor externo.

## 1. Segurança, Escuta e Privacidade

- **Loopback estrito por padrão:** os servidores escutam somente em `127.0.0.1` (`47821` no Connect/Web; `47822` no Windows). Nenhum teste abre portas na rede local ou internet.
- **URL segura para navegador/Android:**
  `http://127.0.0.1:<porta>/remote#pair=<CODIGO>&target=<SESSION_ID>`
  - O código vai no **fragmento (`#...`)** para nunca ser enviado em logs HTTP ou cabeçalhos `Referer`.
  - A página `/remote` lê o fragmento e imediatamente limpa o endereço com `history.replaceState`.
  - O código é de **uso único**, expira por padrão em **5 minutos** (`ttlMs`) e gera um token opaco de controle (`ctrl_...`) com validade explícita (`sessionTtlMs`, padrão 60 min) e revogação instantânea.
- **Controle via Android sem expor servidor na rede (desenvolvimento local):**
  ```powershell
  adb reverse tcp:47821 tcp:47821   # Para Ouvira Web + Connect Node
  adb reverse tcp:47822 tcp:47822   # Para Ouvira Windows embutido
  ```
  Depois, abra a URL segura no navegador do Android (ou integre um cliente HTTP nativo no app Android usando os endpoints abaixo).
- **Privacidade de payload:** `filePath`, e-mails, tokens OAuth do Drive e endereços temporários **nunca** trafegam nos endpoints do Connect. As faixas usam apenas `occurrenceId`, `recordingId`, `sourceRefId`, `title`, `artist`, `album`, `durationMs`, `available` e `hasLyrics`.

## 2. Endpoints REST (`/api/v1`)

| Método e Rota | Autenticação | Finalidade |
|---|---|---|
| `GET /api/v1/health` | Pública (loopback) | Status, `protocolVersion: "ouvira-connect/1"`, `loopbackOnly: true` |
| `POST /api/v1/sessions` | Pública (loopback) | Registra sessão de um player (`web`, `windows`, `android`, `tv`). Retorna `{ session, hostToken }` |
| `GET /api/v1/sessions` | Pública (loopback) | Lista sessões sanitizadas |
| `PUT /api/v1/sessions/:sessionId/state` | `Bearer <hostToken>` | Host publica fila, ocorrência atual, posição, volume, aleatório, repetição e `availableRecordingIds` |
| `POST /api/v1/sessions/:sessionId/heartbeat` | `Bearer <hostToken>` | Keepalive da sessão host |
| `POST /api/v1/sessions/:sessionId/pair-codes` | `Bearer <hostToken>` | Gera código temporário (`XXX-XXX`) + `remoteUrl` segura |
| `GET /api/v1/sessions/:sessionId/pairings` | `Bearer <hostToken>` | Lista controladores pareados e códigos ativos |
| `DELETE /api/v1/sessions/:sessionId/pairings/:pairingId` | `Bearer <hostToken>` | Revoga imediatamente um controlador |
| `DELETE /api/v1/sessions/:sessionId/pairings` | `Bearer <hostToken>` | Revoga todos os controladores e códigos da sessão |
| `POST /api/v1/pairings/claim` | Pública (código válido) | Troca `{ code, controllerName, controllerPlatform }` por `{ pairing, controlToken, targetSession }` |
| `DELETE /api/v1/pairings/current` | `Bearer <controlToken>` | Controlador encerra e revoga o próprio pareamento |
| `GET /api/v1/remote/session` | `Bearer <controlToken>` | Consulta o estado atual da sessão controlada |
| `POST /api/v1/commands` | `Bearer <controlToken>` | Envia comando idempotente com validade |
| `GET /api/v1/sessions/:sessionId/commands/pending` | `Bearer <hostToken>` | Polling de comandos pendentes (fallback do SSE) |
| `POST /api/v1/sessions/:sessionId/commands/:commandId/ack` | `Bearer <hostToken>` | Host confirma execução (`executed`, `awaiting_interaction`, `rejected`, `expired`) + estado atualizado |
| `GET /api/v1/sessions/:sessionId/commands/:commandId` | Host ou Controller | Consulta recibo de um comando pelo `commandId` |
| `POST /api/v1/transfers` | `Bearer <hostToken>` | Transferência segura entre sessões (com `transferId` idempotente, checagem de disponibilidade e backup da fila anterior do destino) |
| `POST /api/v1/sessions/:sessionId/restore-previous` | `Bearer <hostToken>` | Restaura sessão anterior salva do destino |

## 3. Streams SSE (Tempo Real)

- `GET /api/v1/events/host?sessionId=<id>` (`Authorization: Bearer <hostToken>`):
  - Eventos: `connected`, `command`, `pairing_created`, `pairing_revoked`, `transfer`.
- `GET /api/v1/events/remote` (`Authorization: Bearer <controlToken>`):
  - Eventos: `connected`, `session_updated`, `command_ack`, `revoked`.

## 4. Envelope de Comando e Garantias

```json
{
  "commandId": "cmd_0195a9bc-7e20-7c4a-9b31-3b7d1a2c4f10",
  "targetSessionId": "sess_a1b2c3d4e5f6",
  "type": "next",
  "payload": {},
  "issuedAt": 1735400000000,
  "ttlMs": 30000
}
```

- **Tipos aceitos:** `play`, `pause`, `toggle`, `next`, `previous`, `seek` (`{ positionMs }`), `set_volume` (`{ volume }`), `set_shuffle` (`{ enabled }`), `set_repeat` (`{ mode: "off"|"all"|"one" }`), `play_occurrence` (`{ occurrenceId }`), `queue_remove` (`{ occurrenceId }`), `queue_move` (`{ occurrenceId, delta }`), `restore_previous_session` (`{ snapshotId? }`).
- **Idempotência:** reenviar o mesmo `commandId` para o mesmo `targetSessionId` (ex.: troca Wi-Fi → rede móvel) retorna `200 OK` com `deduplicated: true` e o recibo original — a faixa nunca avança duas vezes.
- **Expiração:** comandos com `expiresAt <= now` são rejeitados com `410 Gone` (`COMMAND_EXPIRED`) e nunca executados na reconexão.
- **Autoplay no navegador:** se o player Web receber `play`/`toggle` sem interação prévia na aba, responde ACK com `status: "awaiting_interaction"` e exibe o botão "Liberar áudio nesta aba".
- **Transferência segura:** `POST /api/v1/transfers` exige `transferId`, verifica se `recordingId` está em `target.state.availableRecordingIds`, salva automaticamente a sessão anterior do destino (modo `replace_save_previous`) e preserva ocorrências repetidas (`A, B, A`). Se o destino não puder abrir a gravação, retorna `409 Conflict` (`RECORDING_UNAVAILABLE`), mantém a origem tocando e não altera a fila do destino.
