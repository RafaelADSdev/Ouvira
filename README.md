<div align="center">

<img src="docs/assets/banner.svg" alt="Ouvira — Player de música nativo para Android" width="100%"/>

<br/>

[![Versão](https://img.shields.io/badge/versão-1.0.11-BCA8FF?style=for-the-badge&labelColor=1B1925)](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11)
[![Android](https://img.shields.io/badge/Android-8.0%2B_(API_26–36)-3DDC84?style=for-the-badge&logo=android&logoColor=white&labelColor=1B1925)](app/build.gradle)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.10-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=1B1925)](app/build.gradle)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack_Compose-BOM_2026.06-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white&labelColor=1B1925)](app/build.gradle)
[![Media3](https://img.shields.io/badge/Media3-1.9.1-FF6F00?style=for-the-badge&labelColor=1B1925)](app/src/main/java/app/ouvira/MusicService.kt)
[![Testes](https://img.shields.io/badge/Testes-JUnit%20%2B%20Robolectric-22C55E?style=for-the-badge&labelColor=1B1925)](#-qualidade-e-status-dos-testes)

<p align="center">
  <strong>Player de música nativo para Android</strong> com design elegante inspirado no Samsung Music / One UI,<br/>
  biblioteca híbrida (armazenamento local + Google Drive), modo viagem offline e integração com <strong>Android Auto</strong>.<br/>
  Seus arquivos de música ficam nas suas fontes. A conta opcional sincroniza metadados.
</p>

[Recursos](#-recursos-principais) • [Arquitetura](#-arquitetura) • [Stack](#-stack-tecnológica) • [Primeiro Uso](#-primeiro-uso) • [Google Drive](#-configuração-do-google-drive-automático) • [Compilação](#-compilação-e-testes) • [Design System](#-design-system)

</div>

**[Baixar para Android e TV](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.11/Ouvira-1.0.11.apk)** · **[Instalador Windows x64](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-1.0.0-win-x64-setup.zip)** · **[Windows portátil](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-Windows-1.0.0.zip)** · **[Web e Connect](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-Web-Connect-1.0.0.zip)** · [Notas da versão, código-fonte e SHA-256](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11)

Na **1.0.11 para Android**, a fila de downloads continua mesmo quando uma faixa falha temporariamente. Você pode selecionar várias músicas de uma vez para adicionar a uma playlist e retomar sessões salvas em **Mais → Minhas filas**.

Na biblioteca, toque em **Categorias** para ver as oito formas de navegar na biblioteca. A barra inferior dá acesso a **Biblioteca**, **DJ**, **Downloads** e **Mais**. No player, use **Letra**, **Fila**, **Equalizador** e **Temporizador**. Os pacotes Windows e Web continuam na versão 1.0.0.

**Guias por versão** · [Conta, backup e escuta 1.0.3](docs/conta-android-1.0.3.md) · [Navegação no celular 1.0.1](docs/navegacao-celular-1.0.1.md) · [Instalação e privacidade 1.0.0](docs/piloto-1.0.0.md) · [Navegação e retomada 0.9.0](docs/piloto-0.9.0.md) · [Reconhecimento e serviços 0.8.0](docs/piloto-0.8.0.md) · [Conectividade 0.7.0](docs/piloto-0.7.0.md) · [Áudio e filas 0.6.0](docs/piloto-0.6.0.md) · [Biblioteca portátil 0.5.0](docs/piloto-0.5.0.md) · [DJ, rádio e playlists por regras 0.4.0](docs/piloto-0.4.0.md) · [Downloads e Modo Viagem 2.0 na versão 0.3.0](docs/piloto-0.3.0.md) · [Integrações e busca 0.2.6](docs/piloto-0.2.6.md) · [Família e Replay 0.2.5](docs/piloto-0.2.5.md) · [Fontes e seleções 0.2.4](docs/piloto-0.2.4.md) · [Piloto privado 0.2.3](docs/piloto-0.2.3.md) · [Organizações, biblioteca, controle e festas 0.2.2](docs/piloto-0.2.2.md) · [Conta e sincronização 0.2.1](docs/piloto-0.2.1.md) · [Piloto local 0.2.0](docs/piloto-0.2.0.md) · [Windows, Web e controle remoto](clients/README.md)

A [**1.0.0**](docs/piloto-1.0.0.md) inclui ajuda no primeiro uso, diagnóstico de privacidade, verificação de downloads e instalador por usuário no Windows. A [homologação do Connect](docs/homologacao-1.0.0.md) descreve a atualização necessária para servidores do piloto.

Os dois pacotes Windows x64 incluem o .NET Desktop 10. O instalador cria atalhos para o usuário atual. Para usar a configuração de conta do piloto, extraia o pacote portátil e execute `Ouvira-Piloto.cmd`.

Na **0.8.0**, escolha músicas da sua biblioteca para reconhecer um trecho pelo microfone ou por um arquivo local. O áudio fica no aparelho. Você também pode conferir sugestões de título, artista e capa e revisar os termos antes de abrir uma pesquisa em serviços musicais. Veja o [guia de reconhecimento](docs/piloto-0.8.0.md).

Na **0.7.0**, abra **Ouvira Connect** para ouvir arquivos do PC no Android e na TV, transmitir a faixa atual pelo Google Cast no celular e trocar seleções com amigos. No Windows, escolha os arquivos em **Conectividade**. Na Web, as seleções funcionam sem conta e a reprodução remota depende do navegador. Veja o [guia de conexão](docs/piloto-0.7.0.md).

Na **0.6.0**, ative o volume uniforme, ajuste o equalizador de acordo com a saída e alterne entre filas com posições independentes. As preferências de som ficam no aparelho, separadas por perfil. O [guia de áudio e filas](docs/piloto-0.6.0.md) detalha o que cada plataforma consegue identificar.

Na **0.5.0**, use **Gerenciar biblioteca** para corrigir os dados de uma música, restaurar uma capa e comparar possíveis duplicatas. O [backup portátil](docs/contrato-0.5.0.md) permite levar favoritas, edições, playlists e sessões entre aparelhos que já tenham acesso às faixas.

Na **0.4.0**, abra o Ouvira DJ para criar uma rádio a partir de uma música, descobrir por que uma faixa foi sugerida e ajustar o que quer ouvir. Monte playlists por regras para acompanhar as mudanças na biblioteca. Os cálculos são locais e o uso do histórico respeita as preferências de escuta.

Na **0.3.0**, escolha uma playlist para manter offline, confira quantas faixas já estão prontas e prepare as restantes dentro do espaço disponível. No Android, abra **Mais opções → Downloads**.

A versão **0.1.9** introduziu [novos atalhos para o Android Auto](#abrir-o-ouvira-no-android-auto). Ao alternar entre Início, Playlists, Biblioteca e Offline, o Ouvira reaproveita as páginas já carregadas enquanto o conteúdo continua igual. O app também mantém a correção que agrupa uma música do Drive e sua cópia offline.

Instale o APK sobre a versão anterior para manter a biblioteca. A sincronização de pastas do Drive está em teste com contas convidadas. Qualquer pessoa pode usar músicas locais e escolher arquivos pelo seletor do Android.

---

## ✨ Por que o Ouvira?

A maioria dos players de música te obriga a escolher entre **ouvir apenas arquivos locais** ou **depender de um serviço de streaming fechado**. O **Ouvira** foi projetado para unir os dois mundos em um app nativo leve, responsivo e pronto para a estrada:

- **Sua biblioteca, do seu jeito:** aponte pastas do celular e/ou pastas do Google Drive. Alterne entre biblioteca unificada ou separada por origem sem perder a música nem a fila atual.
- **Pronto para a estrada:** integração nativa via `MediaLibraryService` (Media3) com **Android Auto**, comandos de voz (`MEDIA_PLAY_FROM_SEARCH`), controles no volante e comportamento inteligente ao perder sinal.
- **Offline de verdade:** **Modo Viagem** baixa apenas as faixas que faltam de uma playlist para uma pasta local gravável escolhida por você — separado do cache temporário de streaming.
- **Estética refinada:** identidade própria em lilás e grafite com tipografia **Manrope**, temas **Claro**, **Escuro** e **Preto AMOLED**, cores dinâmicas extraídas da capa do álbum e miniplayer flutuante com transição compartilhada.

---

## 🎧 Recursos Principais

### Minha escuta e Ouvira Replay

Abra **Mais → Minha escuta**. Com o registro de escuta ativo, o relógio mostra a hora atual durante a reprodução e indica o pico do período separadamente. Escolha semana, mês, ano ou todo o período. As setas percorrem o calendário. A semana começa na segunda-feira. A comparação considera a mesma quantidade de dias do período anterior, até o limite daquele período.

- O relógio mostra o tempo acumulado em cada hora local. O gráfico semanal soma os tempos por dia da semana. A sequência inclui ontem se você ainda não ouviu música hoje. O recorde vale para o intervalo selecionado.
- Os rankings e a playlist automática **Top 100 do ano** usam duração ouvida. A playlist tradicional **Mais ouvidas** continua usando a contagem de reproduções. As memórias aparecem quando há uma faixa disponível ouvida na mesma data do ano anterior.
- Em **Mês** ou **Ano**, abra o **Ouvira Replay**. As nove telas permitem voltar, avançar e pausar. Ativar o som pausa o player e toca trechos de até oito segundos sem alterar a fila ou as estatísticas. Retome a fila pelo miniplayer. Faixas exclusivas do Drive precisam de conexão.
- No fim, **Compartilhar** abre o seletor do Android com um PNG vertical de 1080 × 1920, sem áudio. O histórico fica no banco local. Nenhum cartão é enviado automaticamente.

A atualização preserva a biblioteca e começa a medir o tempo a partir da instalação. O serviço soma o tempo do player principal por música, dia e hora, inclusive com a tela apagada. Pausas, carregamentos e saltos de posição não acrescentam tempo. O crossfade conta uma única vez. O registro é salvo aproximadamente a cada dez segundos e ao trocar ou pausar a faixa.

### 📂 Biblioteca Híbrida & Google Drive
- **Pastas locais via SAF (`OpenDocumentTree`):** indexação com extração de metadados, duração, capas e arquivos `.lrc` de mesmo nome.
- **Dois caminhos independentes para o Google Drive:**
  - **Seleção manual (imediata):** seleciona faixas direto pelo seletor de documentos do Android, sem precisar configurar OAuth.
  - **Sincronização automática de pastas (opcional):** navegue por pastas e subpastas do Drive via API v3 com paginação e leitura direta no aparelho, sem servidor intermediário.
- **Uma entrada por gravação.** Quando dois arquivos da mesma conta do Drive têm o mesmo tamanho e a mesma soma de verificação, a biblioteca mostra uma faixa e prioriza a cópia baixada. Arquivos diferentes com o mesmo nome continuam separados. A atualização mantém os arquivos originais e reconhece os identificadores antigos nas playlists e na fila.
- **Visualização personalizável:** biblioteca unificada ou separada (`Celular` / `Drive`), busca instantânea **sem distinção de acentos** (`folded()`) e escolha da tela inicial ao abrir o app.
- **Organização completa:** Músicas, Artistas, Álbuns, Pastas, Favoritas, Recentes, Offline e Playlists (incluindo playlists inteligentes **Mais ouvidas** e **Adicionadas recentemente**).

### ▶️ Player, Áudio & UI/UX
- **Miniplayer flutuante:** o vidro acompanha o tema claro, escuro, AMOLED ou do sistema. Toque ou arraste para cima para expandir. Deslize para a direita para voltar à faixa anterior ou para a esquerda para avançar.
- **Capas:** o player aproveita a arte, o artista e o álbum presentes no arquivo durante a reprodução. Para escolher outra imagem, abra o menu da música e toque em **Escolher capa** ou **Trocar capa**. A imagem escolhida fica no dispositivo.
- **Cores dinâmicas da capa:** extração assíncrona via `AndroidX Palette` animando o degradê do fundo do player.
- **Crossfade configurável (0–12 s):** transição suave usando segundo `ExoPlayer` dedicado durante a sobreposição.
- **Equalizador integrado:** escolha Padrão (0 dB), Rock, Pop, Jazz, Hip Hop, Dance, Clássica, Heavy Metal, Folk ou Personalizado. As curvas seguem a [referência do Android](https://android.googlesource.com/platform/frameworks/av/+/f9446570e63522cabda2c7f77af0c8b5140e5222/media/libeffects/lvm/wrapper/Aidl/BundleTypes.h) e se adaptam às bandas do aparelho. Mover uma barra salva a curva atual em Personalizado, substituindo o ajuste manual anterior. Restaurar padrão mantém essa curva disponível.
- **Letras sincronizadas (`.lrc`):** detecção automática na biblioteca local e importação manual por faixa.
- **Temporizador para dormir (Sleep Timer)**, fila de reprodução editável e **retomada exata (checkpoint)** da música, segundo, shuffle e repeat mesmo após reiniciar o aparelho.
- **Controles do sistema:** notificação de mídia, tela de bloqueio, pausa automática ao remover fones (`setHandleAudioBecomingNoisy`) e `WakeLock` de rede para streaming contínuo.

### ✈️ Modo Viagem & Downloads Inteligentes
- **Baixar restantes:** com um toque em qualquer playlist, enfileira apenas as faixas da nuvem que ainda não têm cópia local atualizada.
- **Download automático opcional:** baixe **ao escutar** ou sincronize pastas do Drive automaticamente (com opção de aguardar rede sem franquia/Wi-Fi).
- **Destino sob seu controle:** salva na pasta gravável escolhida pelo usuário, verificando integridade antes de marcar como pronto.
- **Proteção contra exclusões acidentais:** política configurável para remoção (`Manter no celular` por padrão, `Perguntar antes de excluir` ou `Excluir a cópia automaticamente`). Perda de acesso ao Drive nunca é tratada como exclusão.
- **Cache de streaming isolado:** `SimpleCache` LRU de **160 MB** separado das cópias offline permanentes.

### 🚗 Android Auto, Voz & Widgets
- [**Abrir o Ouvira no Android Auto**](#abrir-o-ouvira-no-android-auto) para trocar de playlist, escolher uma faixa ou retomar a fila. Configure até quatro abas pelo celular.
- **Comportamento ao perder sinal na estrada:** escolha entre **Pular automaticamente** para a próxima faixa offline (padrão), **Pular e recuperar depois** quando o sinal voltar, ou **Aguardar a conexão**.
- **Comandos de voz:** suporte a `MEDIA_PLAY_FROM_SEARCH` e busca no catálogo automotivo por título, artista e álbum.
- **Widget na tela inicial (Jetpack Glance):** tamanho adaptável com opção de visual escuro ou claro sincronizado com o player.

---

## 🏗 Arquitetura

O Ouvira é um aplicativo **100% local-first** no Android: o catálogo completo vive no **Room**, as preferências no **DataStore** e a reprodução/catálogo automotivo no `MusicService` baseado em **Media3**.

```mermaid
flowchart LR
    subgraph UI["Camada de Interface (Jetpack Compose + Navigation 3)"]
        LS[LibraryScreen]
        PS[PlayerScreen & MiniPlayer]
        OS[OptionsScreen & DriveScreen]
        SH[Sheets: Fila, LRC, EQ, Timer]
        WD[OuviraWidget · Glance]
    end

    subgraph VM["Estado & Regras"]
        LM[LibraryModel · ViewModel + StateFlow]
        LG[Logic · Busca, OfflineRule, DeleteRule]
    end

    subgraph DATA["Persistência & Sincronização"]
        RM[(Room · LibraryDb)]
        DS[(DataStore · Options)]
        LF[LibraryFiles · SAF + Metadados]
        DR[Drive · API v3 + OAuth]
        TR[Transfers · WorkManager]
    end

    subgraph MEDIA["Motor de Áudio & Carro (Media3)"]
        MS[MusicService · MediaLibraryService]
        EX[ExoPlayer Principal + Crossfade + EQ]
        SC[(SimpleCache · 160 MB)]
        MC[MediaCatalog · Android Auto & Voz]
    end

    UI --> LM
    LM <--> RM
    LM <--> DS
    LM --> LG
    LM <--> MS
    LF --> RM
    DR --> RM
    TR --> DR
    TR --> LF
    TR --> RM
    MS --> EX
    EX --> SC
    MS --> MC
    MS --> WD
    MC <--> RM
```

---

## 🛠 Stack Tecnológica

| Camada | Tecnologia | Versão / Detalhe |
| --- | --- | --- |
| **Linguagem** | Kotlin | `2.2.10` (JDK 17) |
| **UI & Animações** | Jetpack Compose + Material 3 | BOM `2026.06.01` · `SharedTransitionLayout` |
| **Navegação** | AndroidX Navigation 3 | `1.0.1` |
| **Reprodução & Carro** | AndroidX Media3 (`ExoPlayer` + `Session`) | `1.9.1` · `MediaLibraryService` |
| **Banco de Dados** | Room + KSP | `2.8.3` · Schema exportado (`1.json`) |
| **Preferências** | DataStore Preferences | `1.1.7` |
| **Downloads & Sync** | WorkManager | `2.10.5` |
| **Imagens & Cores** | Coil 3 + AndroidX Palette | `3.3.0` / `1.0.0` |
| **Widgets** | Jetpack Glance | `1.1.1` |
| **Google Auth / Drive** | Play Services Auth + Drive REST API v3 | `21.4.0` · Sem segredo no APK |
| **Testes** | JUnit 4 + Robolectric + Compose UI Test | `4.13.2` / `4.16.1` |

---

## 📁 Estrutura do Projeto

```text
Ouvira/
├── app/
│   ├── build.gradle                     # Configuração AGP 9.1.1, dependências e validatePilotBundle
│   ├── proguard-rules.pro               # Regras de otimização R8 (minify + shrinkResources)
│   ├── schemas/app.ouvira.LibraryDb/    # Esquemas do Room e migração de 1 para 2
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml      # MediaLibraryService, Android Auto, Voz, Glance, FileProvider
│       │   ├── java/app/ouvira/
│       │   │   ├── MainActivity.kt      # Entrypoint, Navigation 3, SharedTransitionLayout, Voice Intent
│       │   │   ├── Catalog.kt           # Room (Song, Source, Mix, Checkpoint, Transfer) e DataStore
│       │   │   ├── Logic.kt             # Normalização de busca, enums e regras de negócio/offline
│       │   │   ├── LibraryFiles.kt      # Leitura SAF, indexação de pastas, metadados, capas e .lrc
│       │   │   ├── LibraryIndex.kt      # Cópias offline, identidade das faixas e retomada da fila
│       │   │   ├── Drive.kt             # OAuth Android + listagem paginada da API do Google Drive
│       │   │   ├── Transfers.kt         # Fila de downloads, verificação de integridade e WorkManager
│       │   │   ├── MusicService.kt      # ExoPlayer, SimpleCache, crossfade, equalizer, checkpoint
│       │   │   ├── MediaCatalog.kt      # Acesso à sessão, cache das abas, busca e seleção
│       │   │   ├── CarLibrary.kt        # Abas, coleções e filas do Android Auto
│       │   │   ├── LibraryScreen.kt     # Tela principal, categorias, filtros, busca e estado vazio
│       │   │   ├── PlayerScreen.kt      # Miniplayer flutuante e player expandido com cores dinâmicas
│       │   │   ├── PlayerGlass.kt       # Desfoque e refração do miniplayer
│       │   │   ├── EqPreset.kt          # Perfis de equalização adaptados às bandas do aparelho
│       │   │   ├── Listening.kt         # Tempo de escuta e rankings locais
│       │   │   ├── ListeningScreen.kt   # Filtros por período e estatísticas
│       │   │   ├── Replay.kt            # Retrospectiva de escuta
│       │   │   ├── ReplayCard.kt        # Exportação de cartão em PNG
│       │   │   ├── OptionsScreen.kt     # Configurações, Pastas e contas, Downloads, Carro e DriveScreen
│       │   │   ├── Sheets.kt            # Bottom sheets (fila, letras LRC, equalizador, timer, temas)
│       │   │   └── Widget.kt            # Widget Jetpack Glance para tela inicial
│       │   └── res/
│       │       ├── drawable/            # Marca e ícones das abas e atalhos do Android Auto
│       │       ├── font/manrope.ttf     # Fonte variável Manrope (OFL)
│       │       └── xml/                 # automotive_app_desc.xml, widget.xml, paths.xml
│       └── test/java/app/ouvira/
│           ├── CarArtworkTest.kt        # Renderização dos ícones e prévia dos atalhos
│           ├── CatalogTest.kt           # Persistência Room (inclui benchmark com 5.000 faixas)
│           ├── DriveAuthorizationTest.kt # Retorno da autorização do Google
│           ├── DriveSessionTest.kt      # Conta, paginação, importação e desconexão
│           ├── CoverTest.kt             # Capas incorporadas e manuais
│           ├── EqPresetTest.kt          # Equalizador e preservação do perfil personalizado
│           ├── LibraryIndexTest.kt      # Cópias do Drive, fila, playlists e histórico
│           ├── ListeningTest.kt         # Contagem de tempo e períodos
│           ├── LogicTest.kt             # Regras de busca, remoção, modo viagem e downloads
│           ├── MediaCatalogTest.kt      # MediaBrowser do Android, abas, seleção, fila e busca
│           └── UiTest.kt                # Fluxos de interface Compose com Robolectric
├── docs/assets/banner.svg               # Banner oficial do repositório
├── verificar-piloto.ps1                 # Pipeline de validação (testes, lint, release, assinatura, zipalign)
└── OFL-Manrope.txt                      # Licença da fonte Manrope
```

---

## 🚀 Primeiro Uso

1. **Adicionar músicas do celular:** na tela inicial, toque em **Escolher pasta do celular** e conceda acesso à sua pasta de áudio. Para incluir mais pastas depois, vá em **Mais opções → Pastas e contas**.
2. **Abrir faixas do Google Drive (rápido):** toque em **Usar Google Drive → Escolher arquivos** para importar diretamente pelo seletor de documentos do Android.
3. **Configurar pasta de downloads:** abra **Mais opções → Downloads** e selecione uma pasta gravável no celular. Ative **Ao escutar** se quiser salvar automaticamente o que ouvir da nuvem.
4. **Preparar uma viagem:** abra qualquer playlist e toque em **Baixar restantes** para baixar somente as faixas que ainda não estão offline.
5. **Explorar o player:** toque em uma faixa e deslize o miniplayer para cima. No rodapé do player acesse **Letra** (arquivos `.lrc`), **Equalizador** e **Fila**.
6. **Personalizar:** em **Configurações**, ajuste o tema (`Escuro`, `Claro`, `Preto AMOLED`, `Seguir o sistema`), cores dinâmicas, tela inicial, comportamento sem sinal, crossfade (0–12 s) e os **atalhos do Android Auto**.
7. **Widget:** adicione o widget **Ouvira** pela tela inicial do Android e redimensione conforme preferir.

---

## Abrir o Ouvira no Android Auto

A partir do piloto **0.1.7**, use a grade de apps da central para abrir o **Ouvira**. O cartão ao lado do Maps mostra os controles rápidos. O [Android Auto desenha a interface de mídia](https://developer.android.com/media/media3/session/serve-content) e controla o tamanho do cartão, os botões e a apresentação das abas.

No Android Auto, procure a pilha de cartões azuis para abrir **Playlists** e o símbolo de reprodução sobre fundo turquesa para abrir a **Fila**. Sem uma fila salva, **Offline** ocupa esse espaço. As abas usam símbolos monocromáticos que a central pode colorir.

<p align="center">
  <img src="docs/assets/android-auto.png" width="520" alt="Ícones do Ouvira para as abas, o acesso rápido e as oito opções da Biblioteca no Android Auto"/>
  <br/><em>Prévia dos ícones gerada com os recursos do aplicativo. A disposição na central pode variar.</em>
</p>

### Se o ícone não aparecer

1. Com o carro parado, abra o Ouvira no celular e confira se há músicas na biblioteca. Nas configurações do **Android Auto** no celular, procure a opção de personalizar o inicializador e marque **Ouvira**, se estiver na lista.
2. Para o APK instalado fora da Play Store, o [Google documenta uma opção de teste para apps de mídia](https://developer.android.com/training/cars/testing). No próprio Android Auto, toque em **Versão**, depois toque dez vezes em **Informações de versão e permissões**. Confirme o modo de desenvolvedor.
3. Em **⋮ → Configurações do desenvolvedor**, ative **Fontes desconhecidas** apenas se confiar nos apps instalados fora da loja. Essa permissão vale para outros apps compatíveis. Volte à personalização do inicializador, confira a seleção e reconecte o celular ao carro.

### Navegar pela biblioteca

- Em **Início**, retome a última faixa com a fila salva ou escolha uma música recente.
- Em **Playlists**, abra uma lista e toque em **Tocar tudo** ou em uma faixa específica. Avançar e voltar mantêm a ordem da lista escolhida quando o modo aleatório está desligado.
- Em **Biblioteca → Músicas**, procure uma faixa pelo título. Listas longas são divididas em blocos identificados pelos títulos nas extremidades. Também há artistas, álbuns, pastas e favoritas. Para tocar uma faixa avulsa, escolha um resultado da busca.
- Em **Offline**, abra as faixas salvas no aparelho. A conexão de cada usuário com o Drive continua sendo configurada no celular.
- No celular, em **Ouvira → Configurações → Android Auto**, toque numa aba para removê-la, adicione **Músicas** e use a seta para movê-la para cima. A central pode exibir menos de quatro abas.

## ☁️ Configuração do Google Drive Automático

A navegação integrada por pastas e subpastas do Google Drive usa a [Authorization API do Android](https://developer.android.com/identity/authorization) diretamente no dispositivo — **sem servidor de backend e sem `client_secret` embutido no APK**.

### Conectar seu Drive no piloto

1. Use uma conta convidada para o teste do Google. Cada pessoa conecta o próprio Drive. O APK não contém uma conta compartilhada.
2. Em **Pastas e contas → Escolher pasta do Drive → Sincronizar uma pasta**, escolha essa conta e autorize a leitura. Confira o e-mail no navegador de pastas.
3. Abra uma pasta dentro de **Meu Drive** e toque em **Usar esta pasta e suas subpastas**. Em **Pastas e contas**, use **Atualizar agora** para buscar alterações.
4. Para trocar de conta, use **Desconectar o Drive**. O app mantém as cópias baixadas no celular. A seleção manual de arquivos é independente dessa conexão.

O cliente Android do piloto está configurado com público externo em modo de teste. A autorização pode precisar de renovação. Se a conta não estiver na lista de teste, use **Selecionar arquivos** ou solicite ao responsável pelo piloto que cadastre seu e-mail em **Google Auth Platform → Público-alvo → Usuários de teste**. Não publique e-mails ou tokens em issues.

### Compilar com outra assinatura

1. Ative a **Google Drive API** no seu projeto do Google Cloud Console.
2. Configure a tela de consentimento OAuth, o escopo de leitura e as contas de teste.
3. Crie um **ID de cliente OAuth do tipo Android** com os dados da sua assinatura:

| Campo | Valor no piloto (`1.0.11`) |
| --- | --- |
| **Pacote (`applicationId`)** | `app.ouvira` |
| **SHA-1 do certificado piloto** | `A2:AC:B3:26:43:04:4F:B4:F2:E9:F0:F3:D8:D4:DE:91:B1:97:E2:14` |
| **Leitura opcional de pastas** | `https://www.googleapis.com/auth/drive.readonly` |
| **Backup opcional na pasta do aplicativo** | `https://www.googleapis.com/auth/drive.appdata` |

> [!NOTE]
> O escopo `drive.readonly` é solicitado apenas quando o usuário opta pelo navegador de pastas automático; o Ouvira restringe a indexação somente às pastas escolhidas. Ao usar **Desconectar**, a integração é encerrada preservando os downloads locais. Quem preferir privacidade máxima pode usar apenas a seleção manual pelo seletor do Android.

---

## 💻 Compilação e Testes

### Pré-requisitos
- **JDK 17** (`JAVA_HOME`)
- **Android SDK 36** (`ANDROID_HOME`) com Build-Tools `36.0.0`
- Android Studio (Ladybug ou superior) **ou** terminal via Gradle Wrapper incluído

### Comandos (PowerShell / Windows)

```powershell
# 1. Rodar toda a suíte de testes unitários + Robolectric + Android Lint
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug

# 2. Gerar APK de desenvolvimento (Debug)
.\gradlew.bat :app:assembleDebug

# 3. Gerar APK e AAB otimizados (Release com R8) e validar o bundle
.\gradlew.bat :app:assembleRelease :app:validatePilotBundle --max-workers=2
```

### Validação completa do piloto

```powershell
.\verificar-piloto.ps1
```

O script executa testes, Lint, build release, validação do AAB (`bundletool`), checagem de alinhamento de página 16 KB (`zipalign -c -P 16 4`), verificação de assinatura (`apksigner` + `jarsigner`) e garante que APK e AAB compartilham o mesmo certificado SHA-256.

> [!IMPORTANT]
> **Segurança da assinatura:** nenhuma chave privada é versionada neste repositório. O `app/build.gradle` busca automaticamente a keystore local em `%USERPROFILE%\.android\ouvira-pilot` quando presente. Em outros computadores, o build de release compila normalmente sem a assinatura do piloto.

---

## ✅ Qualidade e Status dos Testes

| Verificação | Status | Detalhes |
| --- | :---: | --- |
| **Android 1.0.11** | ✅ **Suíte local** | 699 testes aprovados. Dois testes condicionais ficaram de fora da execução com a configuração do piloto. A atualização em aparelho físico ainda precisa de validação. |
| **Android 1.0.3** | ✅ **Suíte local** | 544 testes aprovados e dois condicionais ignorados. O login completo com Google e a restauração do Drive ainda precisam de validação em aparelho físico. |
| **Android 1.0.1** | ✅ **Suíte local** | 533 testes aprovados, dois condicionais ignorados e nenhum erro de lint. Validação em aparelho pendente. |
| **Integração 1.0.0** | ✅ **Validada** | 516 testes Android na suíte e dois condicionais em execuções separadas, 108 de clientes e cotas, 59 do Windows e 99 do banco e da API. A fila foi verificada por HTTPS na Web, no Windows e no Android em JVM. |
| **Integração 0.8.0** | ✅ **Validada localmente** | Android com 463 testes aprovados e dois condicionais, Web e Connect com 93 aprovados e Windows com 52. Microfone físico e consultas externas reais ainda precisam de validação. |
| **Testes automatizados (JUnit + Robolectric)** | ✅ **Validados no piloto** | Biblioteca, cópias offline, Drive com respostas simuladas, capas, equalizador, migração, estatísticas, Replay, UI Compose, catálogo e ícones automotivos |
| **Persistência em escala** | ✅ **Aprovada** | Inserção e reabertura de **5.000 faixas** no Room preservando fila e playlists |
| **Compilação Release (R8 minify + shrink)** | ✅ **Aprovada** | APK assinado com alinhamento de 16 KB conferido e AAB validado com a mesma assinatura |
| **Android Lint (`lintDebug`)** | ✅ **0 erros** | Provedores privados (`exported=false`) e serviço de mídia restrito a controladores confiáveis |
| **Hardware real (áudio, fones, EQ, bateria)** | ⏳ **Em validação** | Pronto para teste no celular físico |
| **Google Drive OAuth (subpastas reais)** | ⏳ **Em validação** | API ativada, cliente Android configurado e autorização por conta em teste. Falta confirmar a navegação com uma conta real no celular |
| **Navegação automotiva em teste local** | ✅ **Aprovada** | Com 266 faixas e 147 disponíveis offline, 16 trocas entre abas já carregadas dispensaram novas consultas ao banco. Os testes também cobrem mudanças nas playlists, seleção, avanço e retomada da fila. |
| **Android Auto (DHU / veículo real)** | ⏳ **Em validação** | Conferir na central o tempo de troca de abas, a aparência dos atalhos, o áudio e os comandos na versão 1.0.0. |

---

## 🎨 Design System

Identidade visual **Ouvira** — minimalista, confortável para uso com uma mão e desenhada para destacar as capas dos álbuns.

| Token | Escuro (Padrão) | Preto AMOLED | Claro | Uso |
| --- | --- | --- | --- | --- |
| **Primary** | `#BCA8FF` | `#BCA8FF` | `#6543AE` | Ações principais, barra de progresso e ícones ativos |
| **Surface / Background** | `#101016` | `#000000` | `#FAF9FF` | Fundo principal das telas |
| **Surface Container** | `#1B1925` | `#1B1925` | `#F4F0FF` | Cartões e superfícies elevadas |
| **Secondary Container** | `#312D47` | `#312D47` | `#EAE4FC` | Chips selecionados e cartões |
| **On Surface** | `#F7F6FF` | `#F7F6FF` | `#211E30` | Títulos e texto principal |
| **On Surface Variant** | `#B8B5C8` | `#B8B5C8` | `#666078` | Artistas, metadados e rótulos secundários |

- **Tipografia:** família variável **Manrope** (pesos `400` a `800`), incluída sob a [SIL Open Font License 1.1](OFL-Manrope.txt).

---

## 📄 Licença e Avisos

- Este projeto **não inclui arquivos de áudio** nem músicas protegidas por direitos autorais.
- A fonte **Manrope** é distribuída sob a [OFL 1.1](OFL-Manrope.txt).
- O nome **Ouvira** está em uso provisório no piloto. A distribuição pela Play Store ainda está pendente.
