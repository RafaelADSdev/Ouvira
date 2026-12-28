# Ouvira 1.0.0 — Clientes Web, Windows e Connect Local (`clients/`)

Veja a instalação e os limites da [versão candidata 1.0.0](../docs/piloto-1.0.0.md). Consulte o [guia da versão 0.9.0](../docs/piloto-0.9.0.md) para usar a nova navegação, testar a busca e conferir seleções compartilhadas.

Para comparar um trecho com faixas locais, abra **Reconhecimento e busca** na Web ou **Reconhecimento e serviços** no Windows. O [guia de reconhecimento](../docs/piloto-0.8.0.md) explica como selecionar referências, revisar sugestões e controlar consultas externas.

O [guia de conectividade](../docs/piloto-0.7.0.md) explica como parear o PC com o Android e a TV, transmitir pelo celular e compartilhar seleções. O endereço do servidor HTTPS de biblioteca do Windows é independente da ponte do controle remoto.

Veja [Áudio e filas](../docs/piloto-0.6.0.md) para configurar o som e retomar uma fila pelo nome.

Consulte o [guia da biblioteca portátil](../docs/piloto-0.5.0.md) para transferir playlists, favoritas, sessões e correções entre perfis e aparelhos. O JSON não inclui arquivos de música nem imagens.

Abra [Ouvira DJ e playlists por regras](../docs/piloto-0.4.0.md) para gerar sugestões locais e ajustar as escolhas por perfil.

Veja como usar [Downloads e Modo Viagem 2.0](../docs/piloto-0.3.0.md) para manter cópias locais por perfil no navegador e no Windows.

Conheça [Integrações e busca](../docs/piloto-0.2.6.md) para trazer suas playlists por arquivo e recuperar músicas ausentes.

Veja [Família e Replay](../docs/piloto-0.2.5.md) para ativar a medição de escuta local e [Fontes e seleções](../docs/piloto-0.2.4.md) para compartilhar filas com grupos.

O [guia do piloto privado](../docs/piloto-0.2.3.md) explica como diagnosticar a conexão e usar o acesso de convidado. A configuração pública é incluída apenas nos pacotes preparados para o piloto.

O [guia 0.2.2](../docs/piloto-0.2.2.md) descreve o controle voluntário pela conta e os limites de cada cliente. Para os testes de integração, instale as dependências de desenvolvimento em `clients` ou defina `OUVIRA_PGLITE_PATH` com o arquivo ESM do PGlite 0.6.4.

O [guia de contas e sincronização](../docs/piloto-0.2.1.md) cobre ativação em homologação, vínculo por perfil, conflitos e revogação. Os clientes funcionam como visitantes na configuração padrão.

O player Web e o aplicativo Windows funcionam de forma independente. O controle remoto local usa o protocolo Connect. As contas e filas sincronizadas são opcionais.

## Estrutura

- `clients/connect/` — Motor e servidor local **Ouvira Connect v1** (Node.js ESM, zero pacotes externos), estritamente em `127.0.0.1`. Serve a API `/api/v1/*`, streams SSE, o Player Web (`/`) e o Controle Remoto (`/remote`).
- `clients/web/` — **Player Web independente** em português com identidade visual oficial do Ouvira (`Manrope`, temas Escuro `#101016` / lilás `#BCA8FF`, Preto AMOLED `#000000`, Claro `#FAF8FF` / `#5D3AA2`, símbolo `mark.xml`). Reproduz arquivos e pastas locais, preserva repetições `A, B, A`, equalizador real de 5 bandas, letras `.lrc`, retomada automática, QR Code SVG offline e página `/remote` otimizada para navegador e Android.
- `clients/windows/` — **Aplicativo desktop nativo Windows (WPF .NET 10)** compilável e empacotável como `Ouvira.Windows.exe` (zero pacotes NuGet externos). Toca arquivos locais de forma independente (sem aba aberta no navegador), salva retomada em `%LOCALAPPDATA%\Ouvira\windows-state.json` e embute seu próprio servidor **Ouvira Connect v1** em `127.0.0.1` + cliente remoto para controlar outros players.

## Como executar localmente (sem expor na rede)

### 1. Player Web + Ouvira Connect local (porta padrão `47821`)
```powershell
node clients/connect/cli.mjs
```
- Player Web: `http://127.0.0.1:47821/`
- Controle Remoto (navegador/Android): `http://127.0.0.1:47821/remote`
- Para testar imediatamente sem precisar selecionar MP3s pessoais, clique em **"Faixas de teste (local)"** (gera faixas WAV PCM matematicamente em memória com letras `.lrc`).

### 2. Cliente Windows independente (`Ouvira.Windows.exe`)
```powershell
# Executar direto
powershell -ExecutionPolicy Bypass -File clients/windows/scripts/run-windows.ps1

# Empacotar executável único (win-x64) em clients/windows/dist/win-x64/Ouvira.Windows.exe
powershell -ExecutionPolicy Bypass -File clients/windows/scripts/package-windows.ps1
```
- O app Windows inicia seu Connect local em `http://127.0.0.1:47822` (somente loopback).
- Na aba **Ouvira Connect** do app Windows, clique em **"Gerar código e URL segura"** para controlar o Windows por qualquer navegador local ou pelo Android.

### 3. Como controlar pelo celular Android via URL segura (sem expor na rede)
1. Conecte o celular Android via USB com Depuração USB ativa.
2. Encaminhe apenas a porta local via ADB:
   ```powershell
   adb reverse tcp:47821 tcp:47821   # Player Web + Connect
   adb reverse tcp:47822 tcp:47822   # Cliente Windows
   ```
3. No Player Web ou no Ouvira Windows, gere um **código temporário** e abra a URL segura (`http://127.0.0.1:<porta>/remote#pair=<CODIGO>&target=<SESSION_ID>`) no Chrome do Android.
4. Para revogar o acesso a qualquer momento, clique em **"Revogar"** ou **"Revogar todos"** no destino — comandos posteriores passam a retornar `403 PAIR_REVOKED`.

### 4. Controle nativo por Wi-Fi no Android e no Android TV

O servidor do player permanece no computador. Para disponibilizar o controle apenas na rede privada, escolha uma interface IPv4 específica e use um certificado TLS válido para o nome ou IP informado no Android. A chave fica fora do repositório e apenas no computador. Inicie o player e, em outro terminal, execute um dos comandos abaixo, substituindo os caminhos e o IP pelos locais.

```powershell
node clients/connect/bridge.mjs 192.168.1.15 web C:\certificados\cadeia.pem C:\certificados\chave.pem
node clients/connect/bridge.mjs 192.168.1.15 windows C:\certificados\cadeia.pem C:\certificados\chave.pem
```

No computador, gere um código no player correspondente. No celular, abra **Mais opções → Ouvira Connect**. Na TV, use **Connect**. Digite o endereço, por exemplo `https://player.exemplo.com:47823`, e o código. O endereço deve resolver para a interface escolhida e o certificado precisa ser confiável no aparelho. A ponte aceita apenas pareamento, consulta da sessão pareada e comandos. Ela não envia arquivos de áudio. Restrinja a porta 47823 à rede privada no firewall e não encaminhe portas no roteador.

O Android consulta o estado a cada cinco segundos enquanto a tela está aberta. Ao sair, descarta a credencial em memória. Revogue o controle no destino e encerre a ponte com Ctrl+C. A porta 47823 comporta uma ponte por endereço. A conexão pela internet ainda depende da infraestrutura remota.

## Testes automatizados

O teste da ponte requer OpenSSL no PATH ou na variável de ambiente `OPENSSL`. Ele gera um certificado temporário restrito ao endereço de loopback.

```powershell
# Testes do Connect v1 + servidor HTTP/SSE + lógica do Player Web (Node.js)
node --test clients/connect/test/*.test.mjs

# Build + testes do Windows Core + servidor HTTP local (.NET 10)
dotnet build clients/windows/Ouvira.Windows.sln -c Release
dotnet run --project clients/windows/Ouvira.Windows.Tests/Ouvira.Windows.Tests.csproj -c Release
```

## Contrato de integração

1. Leia o contrato completo em [`clients/connect/CONTRACT.md`](connect/CONTRACT.md).
2. **Controle pelo navegador no Android (imediato):** o app Android pode abrir a URL segura `/remote#pair=...` em Custom Tabs / navegador ou parear diretamente chamando `POST /api/v1/pairings/claim` e enviando `POST /api/v1/commands` com `commandId` (UUID), `targetSessionId` e `ttlMs`.
3. O Android pode controlar o computador pela ponte HTTPS. Receber comandos como destino no serviço de reprodução Android ainda é uma etapa futura.
4. **Identificadores preservados:** use `recordingId` estável por gravação e `occurrenceId` único por entrada da fila para preservar sequências repetidas (`A, B, A`) em transferências e restaurações.

## Limites conhecidos desta etapa (0.2.2)

- **Rede / VPS:** escuta restrita a `127.0.0.1` por padrão; conexão entre redes diferentes via Supabase/VPS não está ativada nesta entrega (conforme decisão de custo R$ 0 e teste local).
- **Retomada de arquivos no navegador:** por limitação de segurança dos navegadores, ao recarregar a página um arquivo escolhido via `<input type="file">` exige reabrir a pasta/arquivos para reobter permissão de leitura (pastas abertas via File System Access API ficam lembradas em IndexedDB para reabertura em 1 clique). O cliente Windows retoma arquivos do disco automaticamente via `%LOCALAPPDATA%\Ouvira\windows-state.json`.
- **Formatos no Windows:** usa `MediaPlayer` nativo do Windows Media Foundation (`MP3`, `WAV`, `M4A`, `WMA`, `AAC`, `FLAC` conforme codecs do Windows); `.ogg`/`.opus` dependem de extensões de mídia do sistema.
- Os perfis pessoais da Conta Ouvira vinculam os aparelhos para sincronizar filas. Permissões de grupos e acesso ao Drive ainda dependem da integração com os clientes Web e Windows.
- **Execução gráfica de janela WPF / navegador real / aparelho físico:** os testes automatizados validam motor de fila, protocolo Connect, HTTP/SSE local, build e empacotamento `.exe`; o teste visual interativo com áudio físico e Android real via `adb reverse` fica pronto para conferência manual.
