# Áudio próprio ou autorizado no Ouvira

**O Ouvira usa NewPipe Extractor na busca pública do YouTube e jsoup para ler as páginas.** O [atributo HTML `download`](https://html.spec.whatwg.org/multipage/links.html#attr-hyperlink-download) indica que um link oferece um arquivo. Um rótulo como “Baixar MP3” é uma pista para revisão. Nenhum desses sinais comprova autoria ou permissão para converter. O [Ouvira separa links de catálogo](../../app/src/main/java/app/ouvira/DirectImport.kt) e [ignora players e scripts](../../app/src/main/java/app/ouvira/downloads/AudioPageExtractor.kt).

## O que o APK do Snaptube mostra

Examinei o arquivo `snaptube-youtube-downloader-and-mp3-converter-7-63-0-76330710.apk` enviado para a análise. O pacote é `com.snaptube.premium`, versão 7.63.0.76330710. A soma SHA-256 do arquivo é `EA437607EC5E00F9F246E8FA858F914641DBDA3A19A32D881C7A929ABA593D50`.

Usei o `aapt2` e o `apkanalyzer` do Android SDK para conferir o pacote e as classes. Também li o índice ZIP e os nomes encontrados nos seis arquivos DEX. O aplicativo ficou sem instalação ou execução.

| Evidência local | O que permite concluir |
| --- | --- |
| `com.snaptube.extractor.pluginlib.youtube`, `com.snaptube.premium.extractor` e `META-INF/extractor-plugin-lib_release.kotlin_module` | Há componentes de extração com nomes do próprio produto e um módulo para plugins. |
| `com.snaptube.dataadapter.youtube.music` | Há um adaptador relacionado ao YouTube Music. A origem de um arquivo específico continua desconhecida. |
| `libmp3cvt.so` em `arm64-v8a` e `armeabi-v7a` | Há uma biblioteca nativa de conversão para MP3. |
| Referências a `org/jsoup/` em `classes4.dex` e `classes5.dex` | Há referências ao jsoup. Esse dado isolado não identifica o código que obtém áudio. |

Não encontrei os identificadores de pacote de NewPipe Extractor ou youtubedl-android nos DEX. Dependências podem ser renomeadas ou carregadas depois. A inspeção estática não determina quais operações ocorrem em servidores nem identifica a origem do áudio de cada serviço.

O [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor) é um projeto independente. A [documentação do NewPipe](https://newpipe.net/FAQ/download/) explica sua independência da API de dados. A pesquisa não demonstrou uma relação entre esse projeto e o APK. Nenhuma classe, binário ou chave do Snaptube foi incorporada.

## Integração do NewPipe Extractor

O [Gradle](../../app/build.gradle) fixa o [NewPipe Extractor 0.27.1](https://github.com/TeamNewPipe/NewPipeExtractor/releases/tag/v0.27.1) e a mesma revisão do nanojson usada pela biblioteca. O [repositório JitPack](../../settings.gradle) fica limitado a esses dois módulos. Essa combinação mantém o Kotlin 2.2.10 do aplicativo e o jsoup 1.24.1. A [versão 0.27.2 iniciou a migração para Kotlin](https://github.com/TeamNewPipe/NewPipeExtractor/releases/tag/v0.27.2) e seu [POM](https://jitpack.io/com/github/teamnewpipe/NewPipeExtractor/v0.27.2/NewPipeExtractor-v0.27.2.pom) declara kotlin-stdlib 2.5.0.

O aplicativo usa o leitor de resultados e o leitor de vídeos. Os módulos transitivos `rhino` e `rhino-engine` foram excluídos porque a busca e a leitura do áudio funcionaram sem JavaScript e esses módulos referenciam APIs de desktop ausentes no Android. Ao atualizar a biblioteca, conferir os testes da busca e a tarefa `:app:minifyReleaseWithR8`.

1. **Pesquisar sem login** pede uma única página pública ao YouTube. O [leitor de páginas](../../app/src/main/java/app/ouvira/discovery/YouTubePages.kt) mantém os limites de tamanho, tempo e perfil. O jsoup identifica o texto estático e o nanojson interpreta os dados da lista.
2. O [adaptador do Ouvira](../../app/src/main/java/app/ouvira/discovery/NewPipeSearch.kt) usa o [leitor de itens do NewPipe](https://teamnewpipe.github.io/NewPipeExtractor/javadoc/org/schabi/newpipe/extractor/services/youtube/extractors/YoutubeStreamInfoItemExtractor.html) para identificar título, canal, duração e endereço público. Ele descarta itens privados ou removidos e valida o identificador do vídeo. Uma duração ausente fica em branco.
3. **Procurar links** consulta a descrição após confirmação. A consulta por conta continua opcional e separada.
4. **Baixar áudio** usa o [leitor de vídeos](../../app/src/main/java/app/ouvira/downloads/YouTubeAudio.kt) para escolher a faixa AAC original de maior taxa. A fila guarda somente o endereço público do vídeo e obtém o endereço temporário do áudio a cada tentativa. O arquivo chega em blocos de 2 MiB com `Range`, porque um pedido único é entregue em ritmo de reprodução. A conversão, a pasta e a biblioteca seguem o caminho dos outros downloads. Vídeos privados, pagos, ao vivo ou com restrição de idade são recusados.

Em 30/12/2026, o código do Ouvira baixou os 10.271.496 bytes de áudio do Big Buck Bunny em 0,9 s, em um teste no computador. O YouTube pode mudar o site e interromper esse caminho até uma atualização da biblioteca. Os [termos do YouTube](https://www.youtube.com/t/terms?gl=BR) restringem downloads fora dos recursos oferecidos pelo serviço, o que pesa em uma publicação na Play Store.

Na primeira verificação da integração com a pesquisa pública “android developers android studio”, o Ouvira recebeu 15 resultados. Repeti a leitura com as classes compiladas sem o Rhino e recebi 13. O NewPipe leu título, canal e duração em todos os resultados das duas consultas. A quantidade varia com a resposta do site. Os [testes locais](../../app/src/test/java/app/ouvira/discovery/NewPipeSearchTest.kt) usam registros fictícios.

### Licença e distribuição

O NewPipe Extractor usa [GNU GPL 3.0 ou posterior](https://github.com/TeamNewPipe/NewPipeExtractor/tree/v0.27.1#license). O texto da licença e os avisos das dependências ficam em **Sobre → Busca online**. Antes de distribuir o APK a terceiros, revisar as condições de distribuição do aplicativo combinado e a disponibilização do código-fonte correspondente conforme a [GPL, seções 5 e 6](https://www.gnu.org/licenses/gpl-3.0.html#section6). Esta integração local não publica o aplicativo nem altera a licença geral do repositório.

## Verificação da consulta sem login

Consultei somente o texto da pesquisa por “android developers android studio” e a página pública de [What's new in Android development tools](https://www.youtube.com/watch?v=2wOfYgIMf-A), do Android Developers. A implementação Kotlin retornou 12 ou 13 vídeos com título e canal, conforme a resposta. A leitura da descrição reconheceu o vídeo e descartou os links de instalação do Android Studio. Nenhum arquivo de mídia ou programa foi transferido.

Em duas consultas, a verificação do endereço do vídeo falhou. A causa da divergência ficou indeterminada. As três últimas leituras funcionaram. Se isso ocorrer no aplicativo, ele interrompe a consulta e permite tentar de novo ou abrir o vídeo no serviço. O teste online foi pontual. A suíte automatizada usa conteúdo fictício e verifica também o caso em que o endereço aponta para outro vídeo.

O [YouTube documenta onde os canais podem publicar links](https://support.google.com/youtube/answer/13748639?hl=pt-BR). A existência de um link não garante que a página ofereça uma faixa, que o endereço esteja completo ou que o site de destino entregue um arquivo compatível.

## Leitura do HTML público

| Biblioteca | O que oferece | Quando escolher |
| --- | --- | --- |
| [jsoup](https://jsoup.org/cookbook/extracting-data/selector-syntax) · Java | Consulta elementos, atributos e texto por seletores CSS. | Já atende ao [limite de 1 MiB por página](../../app/src/main/java/app/ouvira/downloads/AudioPageFetch.kt). Se o consumo de memória crescer, avaliar o [StreamParser](https://jsoup.org/cookbook/input/streamparser-dom-sax) da própria biblioteca. |
| [Ksoup da Fleeksoft](https://github.com/fleeksoft/ksoup#readme) · Kotlin | Adapta o jsoup para Kotlin Multiplatform e mantém a árvore do documento e os seletores CSS. | Caso a leitura precise ser compartilhada com outras plataformas. |
| [Ksoup de Mohamed Rejeb](https://mohamedrejeb.github.io/Ksoup/) · Kotlin | Emite eventos de abertura, texto e fechamento à medida que lê o documento. | Para leitura incremental. O app teria de associar o texto de cada link aos atributos e acompanhar elementos ocultos. |

## Do arquivo à biblioteca

1. **Receber.** O [seletor do Android](https://developer.android.com/training/data-storage/shared/documents-files) já permite [adicionar documentos por URI](../../app/src/main/java/app/ouvira/LibraryFiles.kt). O [compartilhamento atual](../../app/src/main/AndroidManifest.xml) aceita texto. Para receber áudio de outro app, proponho aceitar [`ACTION_SEND` com `EXTRA_STREAM`](https://developer.android.com/develop/ui/compose/sharing/receive), ler a URI autorizada com o [ContentResolver](https://developer.android.com/reference/android/content/ContentResolver) e aplicar à cópia temporária as mesmas verificações dos downloads.
2. **Validar.** Para links confirmados, o [WorkManager](https://developer.android.com/develop/background-work/background-tasks/persistent) agenda a [fila](../../app/src/main/java/app/ouvira/downloads/PersonalWorker.kt). O [Ouvira](../../app/src/main/java/app/ouvira/downloads/PersonalFetch.kt) usa [HttpsURLConnection](https://developer.android.com/reference/javax/net/ssl/HttpsURLConnection), limita o arquivo a 200 MiB, confere o tipo MIME e verifica com [MediaMetadataRetriever](https://developer.android.com/reference/android/media/MediaMetadataRetriever) se há áudio sem vídeo. Essa leitura de metadados pode deixar passar trechos corrompidos. O [Ktor Client](https://ktor.io/docs/client-responses.html) também recebe dados em blocos, mas a validação continuaria a cargo do app.
3. **Converter se autorizado.** [Original](../../app/src/main/java/app/ouvira/downloads/PersonalDownloads.kt) preserva os bytes. Para MP3, o [conversor local](../../app/src/main/java/app/ouvira/downloads/PersonalEncoding.kt) decodifica o áudio e usa [Jump3r](https://central.sonatype.com/artifact/de.sciss/jump3r/1.0.5). O [Media3 Transformer](https://developer.android.com/media/media3/transformer/supported-formats) depende dos codificadores do aparelho. A [tabela do Android](https://developer.android.com/media/platform/supported-formats) garante a reprodução de MP3 em celulares, sem garantir um codificador para esse formato.
4. **Publicar no celular.** Na [pasta escolhida](../../app/src/main/java/app/ouvira/downloads/PersonalPublication.kt), o app relê a cópia temporária, confere [tamanho e CRC32](../../app/src/main/java/app/ouvira/transferqueue/TransferCopy.kt), renomeia o arquivo e registra a faixa no Room. Para gravar na coleção de músicas do sistema, [MediaStore.Audio com `IS_PENDING`](https://developer.android.com/training/data-storage/shared/media) seria uma alternativa a partir do Android 10.

**Snaptube.** Na [apresentação oficial do aplicativo](https://origin.snaptube.com/snaptube-original/) não encontrei documentação de uma biblioteca pública Java/Kotlin para integração. A consulta foi limitada pela [indisponibilidade regional de algumas páginas](https://www.snaptube.com/AboutUs/).
