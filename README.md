<div align="center">

[![Ouvira 1.0.11 — músicas do celular e do Google Drive na mesma fila](docs/assets/banner.svg)](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11)

**[Baixar APK 1.0.11 para Android e TV](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.11/Ouvira-1.0.11.apk)** · [Notas da versão](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11) · [SHA-256](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.11/Ouvira-1.0.11.apk.sha256) · [Windows e Web](#windows-e-web)

[![Android 8.0 ou superior](https://img.shields.io/badge/Android-8.0%2B-95DFBD?style=flat-square&labelColor=252233)](#primeiros-passos)
[![Kotlin 2.2.10](https://img.shields.io/badge/Kotlin-2.2.10-BCA8FF?style=flat-square&labelColor=252233)](#stack-tecnológica)
[![699 testes aprovados](https://img.shields.io/badge/Testes-699%20aprovados-95DFBD?style=flat-square&labelColor=252233)](#qualidade-e-testes)

</div>

O **Ouvira** reúne arquivos locais e músicas do Google Drive em uma biblioteca para Android. Você pode misturar as duas fontes em uma playlist, baixar as faixas que faltam antes de viajar e retomar a fila no Android Auto. Para ouvir arquivos do aparelho, basta entrar como visitante.

<p align="center">
  <a href="docs/assets/biblioteca.png"><img src="docs/assets/biblioteca.png" width="28%" alt="Biblioteca com o miniplayer e as abas Biblioteca, DJ, Downloads e Mais"/></a>
  &nbsp;
  <a href="docs/assets/player.png"><img src="docs/assets/player.png" width="28%" alt="Player expandido com capa e controles de letra, fila, equalizador e temporizador"/></a>
  &nbsp;
  <a href="docs/assets/offline.png"><img src="docs/assets/offline.png" width="28%" alt="Armazenamento com o progresso das cópias offline, pasta de destino e reserva de espaço"/></a>
  <br/>
  <sub>Biblioteca, player e cópias offline. Capturas da interface da versão 1.0.11 com dados de demonstração.</sub>
</p>

[Primeiros passos](#primeiros-passos) · [Recursos](#recursos) · [Android Auto](#android-auto) · [Testes](#qualidade-e-testes) · [Arquitetura](#arquitetura) · [Compilação](#compilação) · [Guias](#guias-por-versão)

## Primeiros passos

1. **Instale o APK** em um dispositivo com Android 8.0 ou superior. Se você já usa a 1.0.10 deste repositório, abra o APK e escolha **Atualizar**. As duas versões usam a mesma assinatura.
2. **Adicione músicas.** Na primeira abertura, toque em **Escolher pasta do celular** ou **Selecionar arquivos**. Para incluir outras fontes depois, abra **Mais → Configurações → Pastas e contas**.
3. **Monte uma playlist.** Abra a lista e toque em **Adicionar músicas**. Pesquise e marque várias faixas antes de confirmar a seleção.
4. **Prepare uma viagem.** Em **Mais → Ajustes de downloads**, escolha a **Pasta das cópias do Drive**. Abra **Mais → Modo Viagem 2.0**, selecione a playlist e confira o espaço estimado para baixar as faixas que faltam.

### Google Drive

| O que você quer fazer | Onde encontrar |
| --- | --- |
| Escolher faixas avulsas | Em **Pastas e contas → Selecionar arquivos**, abra o Drive no seletor do Android. |
| Sincronizar uma pasta | Em **Pastas e contas → Conectar conta Google → Sincronizar uma pasta**, autorize a leitura, abra a pasta e toque em **Usar esta pasta e suas subpastas**. |
| Salvar músicas ao ouvir | Em **Ajustes de downloads**, ative **Ao escutar**. Para limitar o uso de dados, marque **Só em rede sem franquia**. |
| Fazer backup ou restaurar a biblioteca | Abra **Mais → Conta Ouvira**. A autorização de backup é independente da leitura de músicas do Drive. |

A sincronização de pastas usa contas convidadas no piloto. A seleção manual funciona pelo seletor do Android. Se a conexão cair ou a autorização expirar, o Ouvira preserva as cópias locais. Em **Se for excluída do Drive**, a opção padrão é **Manter no celular**.

## Recursos

| Na versão 1.0.11 | Como usar |
| --- | --- |
| **Downloads** | Cole o endereço de uma faixa ou playlist em **Por link**. Acompanhe os arquivos em **Baixados**. Se uma faixa falhar temporariamente, a fila avança e tenta baixá-la de novo mais tarde. |
| **Modo Viagem** | Toque em uma faixa pronta para ouvir a partir dela. Ative **Manter playlist sempre offline** para baixar novas faixas quando houver espaço. |
| **Minhas filas** | Retome uma sessão salva pelo menu **Mais** no celular ou por **Minhas filas** na TV. Cada fila guarda a própria posição. |
| **Áudio e filas** | Escolha a saída e ajuste o volume uniforme. No player, abra **Letra**, **Fila**, **Equalizador** ou **Temporizador**. |
| **Biblioteca** | Em **Categorias**, explore álbuns, artistas, pastas e favoritas. Em **Mais → Gerenciar biblioteca**, corrija metadados, troque capas e compare duplicatas. |
| **DJ e Replay** | Use uma faixa para começar uma rádio no **Ouvira DJ**. Em **Mais → Minha escuta**, selecione um mês ou ano para ver o **Ouvira Replay**. |
| **Festas** | Na **Festa local**, os convidados pedem músicas e votam. Na **Festa online**, a sala organiza os participantes e a fila compartilhada. |
| **Outras telas** | Em **Mais**, abra **Biblioteca do PC** para acessar o acervo do computador ou **Google Cast** para transmitir a faixa atual. |

Quem usava o menu de sessões encontra as cópias salvas em **Minhas filas**. A versão 1.0.11 retirou a criação de playlists por regras e a tela de revisão de importações. O Modo Viagem continua lendo playlists já importadas.

<details>
<summary><strong>Personalizar o player e o miniplayer</strong></summary>

- Em **Mais → Configurações → Tema**, escolha Escuro, Preto AMOLED, Claro ou Seguir o sistema. A 1.0.11 acrescenta **Oceano**, **Floresta**, **Vinho**, **Areia**, **Lavanda** e **Menta**.
- Toque no miniplayer ou arraste para cima para abrir o player. Deslize para a esquerda para avançar ou para a direita para voltar. O fundo desfocado acompanha o tema.
- Ajuste a transição entre faixas de 0 a 12 segundos. Para letras sincronizadas, guarde o arquivo `.lrc` com o mesmo nome da faixa na pasta local ou importe a letra pelo player.
- Adicione o widget **Ouvira** à tela inicial do Android para controlar a reprodução.

As [paletas de cores](app/src/main/java/app/ouvira/Theme.kt) usam lilás sobre grafite no tema padrão. A fonte variável Manrope acompanha o projeto sob a [SIL Open Font License 1.1](OFL-Manrope.txt).

</details>

<details>
<summary><strong>Entender as estatísticas de escuta</strong></summary>

Com o registro ativo, o Ouvira soma o tempo de reprodução por hora local. Pausas, carregamentos e saltos de posição ficam fora da conta. A sobreposição entre faixas conta uma única vez.

O **Top 100** usa o tempo ouvido. **Mais ouvidas** usa a quantidade de reproduções. O **Replay** permite ouvir prévias sem alterar a fila nem as estatísticas. Ao compartilhar, você escolhe o destino de uma imagem vertical sem áudio.

</details>

## Android Auto

No celular, abra **Mais → Configurações → Android Auto** e escolha até quatro abas. Na central, abra o **Ouvira** pela grade de aplicativos. Toque em uma faixa de uma playlist para continuar na ordem da lista ou use a busca por voz.

Em **Configurações → Quando faltar sinal**, escolha **Pular automaticamente**, **Pular e recuperar depois** ou **Aguardar a conexão**.

<details>
<summary><strong>Ver os atalhos e localizar o app na central</strong></summary>

<p align="center">
  <img src="docs/assets/android-auto.png" width="520" alt="Abas, atalhos e categorias da biblioteca no Android Auto"/>
  <br/><sub>Prévia gerada com os ícones do app. A central controla a disposição dos elementos.</sub>
</p>

Com o carro parado, confira **Android Auto → Personalizar inicializador** no celular, marque **Ouvira** e reconecte o aparelho. Para o APK instalado fora da loja, consulte **Como abrir no carro** dentro do Ouvira e o [guia de testes do Android Auto](https://developer.android.com/training/cars/testing). A permissão para fontes desconhecidas também se aplica a outros apps compatíveis.

</details>

## Qualidade e testes

**[Android 1.0.11](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11)** · Pacote `app.ouvira` · `versionCode` **36**

### Verificações automatizadas

| Verificação | Resultado |
| --- | --- |
| [JUnit e Robolectric](app/src/test/java/app/ouvira) | **699 testes aprovados**, 0 falhas e 2 testes condicionais ignorados. |
| Android Lint | **0 erros**, 75 avisos e 5 sugestões. |
| [Persistência no Room](app/src/test/java/app/ouvira/CatalogTest.kt) | **5.000 faixas** após reabrir o banco, com playlist, fila e posição preservadas. |
| [Catálogo automotivo](app/src/test/java/app/ouvira/MediaCatalogTest.kt) | **16 trocas** entre abas já carregadas sem novas consultas ao banco, com 266 faixas e 147 disponíveis offline. |
| [APK e AAB](verificar-piloto.ps1) | Mesmo certificado nos dois pacotes, APK alinhado a 16 KB e bundle validado. |
| Download público | O SHA-256 do APK baixado do GitHub coincide com o do arquivo assinado localmente. |

Dos 701 testes, dois exigem condições diferentes das usadas nesta execução. Um verifica o modo visitante sem configuração de nuvem e o outro precisa de um terceiro dispositivo para receber uma fila enviada pela Web.

### Validação em uso

O responsável pelo piloto confirmou os seguintes resultados para a 1.0.11.

| Ambiente | Fluxos validados |
| --- | --- |
| ✅ **Celular** | Atualização sobre a versão anterior, reprodução, fones, equalizador e uso de bateria. |
| ✅ **Conta e Google Drive** | Login com Google, autorização de leitura, pastas e subpastas reais, backup e restauração. |
| ✅ **Android Auto** | Navegação pelas abas, atalhos, áudio e comandos na central do veículo. |

## Arquitetura

O catálogo e a fila ficam no dispositivo. O `LibraryModel` mantém o estado das telas e envia comandos ao `MusicService` pelo `MediaController`. O Android Auto acessa a mesma sessão de reprodução pelo catálogo automotivo. Assim, trocar de tela ou abrir a biblioteca no carro preserva a faixa em andamento.

```mermaid
flowchart TB
    files["Arquivos e Drive"] --> scan["LibraryFiles"]
    ui["Celular e TV"] <--> model["LibraryModel"]
    car["Android Auto"] <--> catalog["MediaCatalog"]
    scan --> db[("Room · LibraryDb")]
    model <--> db
    model <--> service["MusicService"]
    catalog <--> service
    service --> player["ExoPlayer"]
    classDef surface fill:#F0EBFF,stroke:#A58CD8,color:#392467
    classDef core fill:#312D47,stroke:#BCA8FF,color:#FAF9FF
    class files,ui,car surface
    class model,service core
```

| Parte do projeto | Responsabilidade |
| --- | --- |
| [Celular](app/src/main/java/app/ouvira/MainActivity.kt) e [TV](app/src/main/java/app/ouvira/tvui) | Telas em Compose, navegação e controle da sessão de mídia. |
| [Leitura](app/src/main/java/app/ouvira/LibraryFiles.kt) e [índice](app/src/main/java/app/ouvira/LibraryIndex.kt) | Leem metadados e agrupam cópias confirmadas. A cópia offline tem prioridade sem mudar as referências das playlists. |
| [Persistência](app/src/main/java/app/ouvira/Catalog.kt) | O Room guarda faixas, playlists, histórico, filas e transferências. O DataStore guarda preferências. |
| [Downloads por link](app/src/main/java/app/ouvira/downloads) e [cópias do Drive](app/src/main/java/app/ouvira/Transfers.kt) | O WorkManager processa as filas. Os arquivos salvos ficam separados do cache de reprodução de 160 MiB. |
| [Reprodução](app/src/main/java/app/ouvira/MusicService.kt) e [Android Auto](app/src/main/java/app/ouvira/MediaCatalog.kt) | O serviço mantém o áudio em segundo plano e a posição de retomada. O catálogo atende à navegação e à busca por voz. |
| [Conta](app/src/main/java/app/ouvira/account) e [sincronização](app/src/main/java/app/ouvira/sync) | A conta opcional sincroniza metadados. Cada aparelho localiza as faixas nas fontes às quais tem acesso. |

### Stack tecnológica

Versões conferidas no [módulo Android](app/build.gradle), no [Gradle Wrapper](gradle/wrapper/gradle-wrapper.properties) e nos [esquemas do Room](app/schemas/app.ouvira.LibraryDb).

| Camada | Tecnologias e versões |
| --- | --- |
| Android | Android 8.0 ou superior · `minSdk 26` · `compileSdk 36` · `targetSdk 36` |
| Compilação | Kotlin `2.2.10` · JVM `17` · Gradle `9.3.1` · Android Gradle Plugin `9.1.1` · KSP `2.3.6` |
| Interface | Compose BOM `2026.06.01` · Material 3 · Navigation 3 `1.0.1` · Glance `1.1.1` |
| Reprodução | Media3 `1.9.1` com ExoPlayer e Session · Google Cast `22.3.1` |
| Dados | Room `2.8.3` · [esquema 7](app/schemas/app.ouvira.LibraryDb/7.json) · DataStore `1.1.7` |
| Trabalho em segundo plano | WorkManager `2.10.5` |
| Capas e cores | Coil `3.3.0` · AndroidX Palette `1.0.0` |
| Integrações | Play Services Auth `21.4.0` · Google Drive API v3 · AppAuth `0.11.1` |
| Testes | JUnit `4.13.2` · Robolectric `4.16.1` · Compose UI Test |

## Compilação

O código Android tem Java 17 como alvo. Para reproduzir o ambiente de validação da 1.0.11, aponte `JAVA_HOME` para o JetBrains Runtime 25 do Android Studio e `ANDROID_HOME` para o Android SDK com a plataforma 36 e Build-Tools `36.0.0`.

No PowerShell, execute os comandos na raiz do repositório.

```powershell
# Gerar o APK de desenvolvimento
.\gradlew.bat :app:assembleDebug

# Executar os testes locais e a análise estática
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug --max-workers=2

# Gerar o APK de distribuição e validar o Android App Bundle
.\gradlew.bat :app:assembleRelease :app:validatePilotBundle --max-workers=2
```

O APK de desenvolvimento fica em `app/build/outputs/apk/debug/app-debug.apk`. Para verificar também as assinaturas do piloto, execute [`.\verificar-piloto.ps1`](verificar-piloto.ps1) com a chave local configurada. O repositório não inclui a chave privada. Um APK assinado com outra chave não atualiza a instalação do piloto.

<details>
<summary><strong>Configurar conta, Drive e assinatura em uma compilação própria</strong></summary>

Sem configuração de nuvem, o app abre em modo visitante. Para habilitar a conta, forneça `OUVIRA_SUPABASE_URL` e `OUVIRA_SUPABASE_KEY` ao Gradle usando apenas a chave pública do cliente. Consulte o [contrato de sincronização](docs/sync-v1.md) e a [documentação do servidor do piloto](backend/pilot/README.md).

Para a sincronização de pastas, ative a Google Drive API e registre um cliente OAuth Android com o pacote `app.ouvira` e o SHA-1 do certificado que assina o seu APK. O certificado público do piloto tem a impressão digital `A2:AC:B3:26:43:04:4F:B4:F2:E9:F0:F3:D8:D4:DE:91:B1:97:E2:14`.

- A [leitura do Drive](app/src/main/java/app/ouvira/Drive.kt) solicita `drive.readonly`. A autorização é de leitura do Drive e o app indexa as pastas selecionadas.
- O [backup da biblioteca](app/src/main/java/app/ouvira/account/GoogleBackupDrive.kt) solicita `drive.appdata` para a pasta de dados do aplicativo.
- A assinatura do piloto fica em `%USERPROFILE%\.android\ouvira-pilot`, fora do Git. Mantenha senhas, tokens e listas de convidados fora do repositório.

</details>

## Windows e Web

Os clientes complementares continuam na [versão 1.0.0](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.0).

| Plataforma | Download | Uso |
| --- | --- | --- |
| Windows x64 | [Instalador](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-1.0.0-win-x64-setup.zip) · [Portátil](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-Windows-1.0.0.zip) | Ambos incluem o .NET Desktop 10. No pacote portátil, extraia o ZIP e abra `Ouvira-Piloto.cmd` para usar a configuração do piloto. |
| Web e Connect | [Pacote ZIP](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.0/Ouvira-Web-Connect-1.0.0.zip) | Consulte o [guia dos clientes](clients/README.md) e a [configuração do Connect](docs/homologacao-1.0.0.md). |

## Guias por versão

Os guias registram as telas e os recursos de cada lançamento. Para a versão atual, consulte as [notas da 1.0.11](https://github.com/RafaelADSdev/Ouvira/releases/tag/v1.0.11) ou o [histórico de releases](https://github.com/RafaelADSdev/Ouvira/releases).

<details>
<summary><strong>Consultar versões anteriores</strong></summary>

| Versão | Documentação |
| --- | --- |
| 1.0 | [Downloads integrados](docs/planejamento/downloads-integrados.md) · [Conta, backup e escuta](docs/conta-android-1.0.3.md) · [Navegação no celular](docs/navegacao-celular-1.0.1.md) · [Instalação e privacidade](docs/piloto-1.0.0.md) |
| 0.9 a 0.7 | [Navegação e retomada](docs/piloto-0.9.0.md) · [Reconhecimento e serviços](docs/piloto-0.8.0.md) · [Conectividade](docs/piloto-0.7.0.md) |
| 0.6 a 0.3 | [Áudio e filas](docs/piloto-0.6.0.md) · [Biblioteca portátil](docs/piloto-0.5.0.md) · [DJ e rádio](docs/piloto-0.4.0.md) · [Modo Viagem](docs/piloto-0.3.0.md) |
| 0.2 | [Integrações e busca](docs/piloto-0.2.6.md) · [Família e Replay](docs/piloto-0.2.5.md) · [Fontes e seleções](docs/piloto-0.2.4.md) · [Piloto privado](docs/piloto-0.2.3.md) · [Grupos e festas](docs/piloto-0.2.2.md) · [Sincronização](docs/piloto-0.2.1.md) · [Piloto local](docs/piloto-0.2.0.md) |

</details>

---

O Ouvira é distribuído como piloto pelo GitHub Releases. O aplicativo não inclui músicas. Use arquivos e fontes que você tenha autorização para acessar e baixar.
