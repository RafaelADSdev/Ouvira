# AGENTS.md — Contexto do Projeto Ouvira

Este arquivo fornece o contexto técnico e de produto consolidado para agentes e sessões abertas diretamente na pasta `Ouvira`.

## Visão Geral
- **App:** **Ouvira** (`app.ouvira`), player de música Android nativo (`minSdk 26`, `targetSdk 36`, `compileSdk 36`).
- **Proposta:** Unir músicas locais do celular e músicas do Google Drive em uma única experiência fluida (estilo visual inspirado no Samsung Music / One UI), com **Modo Viagem offline**, **retomada de reprodução** e integração completa com **Android Auto** — sem servidor intermediário.
- **Repositório GitHub:** `https://github.com/RafaelADSdev/Ouvira` (branch `main`).
- **Versão atual:** `0.1.9` (piloto com navegação otimizada e novos atalhos no Android Auto).

## Decisões Fechadas de Produto e Arquitetura
1. **Stack oficial:** Kotlin `2.2.10` + Jetpack Compose (BOM `2026.06.01`) + Material 3 + Navigation 3 (`1.0.1`) + Media3/ExoPlayer (`1.9.1`) + Room (`2.8.3`) + DataStore (`1.1.7`) + WorkManager (`2.10.5`) + Coil 3 (`3.3.0`) + AndroidX Palette + Jetpack Glance (`1.1.1`) + Play Services Auth (`21.4.0`).
2. **Identidade visual (Ouvira):**
   - Símbolo: onda atravessando a letra **O** (`app/src/main/res/drawable/mark.xml`).
   - Tipografia: **Manrope** variável (`400–800`, OFL em `OFL-Manrope.txt`).
   - Paleta: Escuro padrão (`#101016` / primária lilás `#BCA8FF`), Preto AMOLED (`#000000` / `#BCA8FF`), Claro (`#FAF9FF` / primária `#6543AE`), além de seguir o sistema e cores dinâmicas extraídas da capa do álbum.
3. **Biblioteca:** Personalizável (unificada com filtros ou separada por origem `Celular`/`Drive`) + escolha da tela inicial. Trocar visualização preserva faixa, posição e fila. Busca ignora acentos (`folded()`).
4. **Funcionalidades do piloto:**
   - Pastas locais via SAF (`OpenDocumentTree`) e seleção de arquivos via `OpenMultipleDocuments`.
   - Google Drive com dois caminhos independentes: seleção manual via seletor do Android (sem OAuth) e navegador/sincronização de pastas via Google Drive API v3 + OAuth Android (escopo opcional `https://www.googleapis.com/auth/drive.readonly`).
   - Downloads automáticos configuráveis (por pasta, ao escutar ou ambos), pasta de destino gravável escolhida pelo usuário, separação entre cache temporário (`SimpleCache` 160 MB) e cópias offline permanentes.
   - Regra de exclusão no Drive configurável: `Manter no celular` (padrão), `Perguntar antes de excluir` ou `Excluir a cópia automaticamente` (perda de acesso nunca conta como exclusão).
   - Playlists mistas + inteligentes (`Mais ouvidas`, `Adicionadas recentemente`), favoritas, histórico, fila editável, modo aleatório e repetição.
   - Modo Viagem (`Baixar restantes`), retomada exata após reinício (`Checkpoint` no Room), crossfade ajustável (`0–12 s`), equalizador, temporizador para dormir, letras sincronizadas (`.lrc`) e widgets Jetpack Glance.
   - Android Auto (`MediaLibraryService` + `MediaCatalog`) com até 4 atalhos personalizáveis pelo celular, comandos de voz (`MEDIA_PLAY_FROM_SEARCH`) e comportamento sem sinal configurável: `Pular automaticamente` (padrão), `Pular e recuperar depois` ou `Aguardar a conexão`.
   - Minha escuta, Replay, capas automáticas e manuais, miniplayer de vidro adaptado ao tema e equalizador com oito estilos, Padrão e Personalizado.
5. **Público e distribuição:** Fase 1 privada para amigos e familiares (cada pessoa com sua própria conta do Drive); Fase 2 futura publicação pública na Play Store (verificação de marca, OAuth e revisão Android Auto pendentes).

## Mapa Rápido do Código (`app/src/main/java/app/ouvira/`)
- `MainActivity.kt` — Entrypoint, `LibraryModel` (ViewModel), Navigation 3, `SharedTransitionLayout`, `Actions` (SAF/OAuth/LRC) e intent de voz.
- `Catalog.kt` — Room (`LibraryDb`, `Song`, `Source`, `Mix`, `Checkpoint`, `Transfer`), `LibraryDao`, DataStore `Options` e `Ouvira : Application`.
- `Logic.kt` — Normalização de busca (`folded`), enums (`Section`, `Skin`, `OfflineRule`, `DeleteRule`, `Shortcut`) e regras de negócio.
- `LibraryFiles.kt` — Indexação de pastas SAF, extração de metadados/capas/LRC e sincronização.
- `LibraryIndex.kt` — Agrupa cópias confirmadas na leitura, mantém IDs para fila e playlists e prioriza a cópia offline. A sincronização usa os registros originais de cada fonte.
- `Drive.kt` — Autorização OAuth (`Identity.getAuthorizationClient`) e listagem paginada da Drive API v3.
- `Transfers.kt` — Fila de downloads, verificação de integridade e WorkManager.
- `MusicService.kt` — `MediaLibraryService`, `ExoPlayer`, segundo player para crossfade, `SimpleCache`, equalizador, checkpoint e atualização do widget.
- `MediaCatalog.kt` — Acesso à sessão, busca automotiva e cache das páginas principais com atualização seletiva.
- `CarLibrary.kt` — Abas monocromáticas, atalhos coloridos e seleção de faixas com a fila da coleção escolhida no Android Auto. O teste `CarArtworkTest` gera a prévia em `app/build/reports/android-auto/atalhos.png`.
- `LibraryScreen.kt` / `PlayerScreen.kt` / `OptionsScreen.kt` / `Sheets.kt` — Interface Compose completa.
- `Widget.kt` — Widget Jetpack Glance.

## Build, Testes e Assinatura
- **Requisitos:** JDK 17 (`JAVA_HOME`) e Android SDK 36 (`ANDROID_HOME`).
- **Testes + Lint:** `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug`. Os testes de sessão do Drive usam respostas simuladas e contas fictícias.
- **Release + validação completa do piloto:** `.\verificar-piloto.ps1`
- **Assinatura do piloto (fora do Git):** `%USERPROFILE%\.android\ouvira-pilot` (`upload.p12` + `password`). Nunca commitar chaves, APKs ou AABs (já protegidos pelo `.gitignore`).
- **SHA-1 do certificado piloto:** `A2:AC:B3:26:43:04:4F:B4:F2:E9:F0:F3:D8:D4:DE:91:B1:97:E2:14`
- **Artefatos locais:** `entregas/0.1.9/` contém APK, AAB, fontes e somas SHA-256. Os binários são distribuídos em GitHub Releases.

## Estado Atual / Próximo Ponto de Trabalho
- **Google Drive:** API habilitada e cliente Android do piloto vinculado ao pacote e ao SHA-1 acima. O público externo está em teste. Cada participante precisa estar na lista de teste e escolhe a própria conta no aparelho. Nunca publique a lista de contas ou os tokens.
- **Validação física pendente:** conectar uma conta convidada, importar uma pasta com subpastas, ouvir uma faixa e verificar a reconexão e a preservação de downloads. Android Auto em veículo também depende de teste real.
- **Documentação completa na pasta `docs/`:**
  - `docs/planejamento/plano-desenvolvimento.md` — Plano detalhado e testes de aceite.
  - `docs/planejamento/comparacao-de-stacks.md` — Comparativo Kotlin vs Flutter vs React Native.
  - `docs/planejamento/identidade.html` e `docs/planejamento/biblioteca.html` — Protótipos visuais interativos.
