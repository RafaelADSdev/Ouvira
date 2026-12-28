# Ouvira 0.8.0 • Reconhecimento e integrações

## Escopo do piloto

Processar somente áudio local autorizado pelo usuário. Nada de capturar em segundo plano, iniciar o microfone ao abrir a tela ou enviar áudio ou impressões acústicas à rede. Sem telemetria, chave comercial, raspagem de serviços ou extração de mídia de terceiros. Respeitar perfis e alterações de acesso. O usuário sempre escolhe aplicar uma sugestão. Não mexer nas tags dos arquivos originais.

## Android e TV

Todos os novos arquivos Kotlin têm pacote app.ouvira e visibilidade internal. O diretório `recognition/` reúne o fluxo de reconhecimento e o armazenamento local por perfil. Os testes usam sinais sintéticos e transporte simulado. A entrada PCM é mono FloatArray normalizado (-1 a +1), 11025 Hz. Cada arquivo de referência usa no máximo os primeiros 120 segundos e a amostra do microfone tem 10 segundos.

- `acoustic/` contém o motor Kotlin puro `internal object AcousticMatcher` com `fun fingerprint(pcm: FloatArray): ByteArray` (binário versionado e compacto, vazio se insuficiente), `fun identify(sample: FloatArray, references: Map<String, ByteArray>): List<AcousticMatch>` e `internal data class AcousticMatch(val id: String, val offsetMs: Long, val score: Int)`. Score de evidência de 0 a 100, devolver apenas candidatos confiáveis ordenados, offset da amostra na referência. Tolerar truncamento sem crash. Não guardar PCM.
- `capture/` oferece `internal object RecognitionAudio` com `suspend fun decode(context: Context, uri: android.net.Uri): FloatArray` e `suspend fun listen(context: Context, onSeconds: (Int) -> Unit): FloatArray`. Ambas seguras para chamar da main, cancellable, liberam recursos, erros por exceção e progresso 0..10 em qualquer thread. A tela pede a permissão e cancela a coroutine ao sair. Não abrir rede, não salvar PCM.
- `metadata/` contém `@Composable internal fun MetadataScreen(vm: LibraryModel, songId: String?, onBack: () -> Unit)` com busca de faixa da biblioteca se songId nulo e sugestão editável de título/artista/álbum por nome do arquivo. Busca opcional de dados MusicBrainz e capas, sempre autorizada, correções locais revisadas e reversíveis. Funciona offline sem consulta automática.
- `services/` contém `@Composable internal fun MusicServicesScreen(vm: LibraryModel, initialQuery: String, onBack: () -> Unit)` em pt-BR, para busca externa com termos revisáveis e links oficiais dos serviços. Caminhos existentes vm.go("imports") e vm.go("discover").

## Serviços em todos os clientes

Consultas externas só sob ação consciente. Spotify, YouTube Music e demais plataformas por links de pesquisa oficiais no app ou navegador, com revisão dos termos. Usar as importações locais existentes, sem OAuth novo nem prometer sincronização de streaming. Nada de URLs arbitrárias, IDs internos, tokens, nomes de arquivo privados, caminhos ou e-mails em buscas. Identificar em tela o que será enviado e a quem. Perfis protegidos não podem usar as consultas externas ou reconhecimento. Preservar tudo da 0.7.0.

MusicBrainz em uso privado, gratuito e não comercial. Somente HTTPS, identificação Ouvira/0.8.0 (https://github.com/RafaelADSdev/Ouvira) como User-Agent, uma consulta por segundo por cliente, sem repetir erros automaticamente. [Serviço](https://musicbrainz.org/doc/MusicBrainz_API) e [limites](https://musicbrainz.org/doc/MusicBrainz_API/Rate_Limiting). Capas apenas a pedido por release MBID válido no [Cover Art Archive](https://musicbrainz.org/doc/Cover_Art_Archive/API), com redirects HTTPS restritos ao acervo, validação de conteúdo e limites de bytes e dimensões. Não distribuir imagens de exemplo. Sem consultas reais em testes.

Na Web e no Windows, oferecer comparações locais de trechos do próprio usuário com músicas escolhidas do escopo ativo, preservando privacidade e suportando abstenção por ambiguidade. Oferecer busca oficial, revisão de metadados e acesso a capas. Na Web, onde o navegador controla o User-Agent, usar links HTTPS para as páginas oficiais de pesquisa e o editor local existente, sem depender de proxy externo.
