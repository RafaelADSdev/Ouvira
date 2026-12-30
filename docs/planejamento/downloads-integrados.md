# Biblioteca do Ouvira com Drive e downloads

A pessoa pesquisa uma música no Ouvira, escolhe a gravação e a qualidade, confirma o download e bloqueia a tela. Quando termina, o arquivo está na pasta escolhida e a faixa aparece uma única vez na biblioteca, pronta para ouvir sem internet.

**Etapa 6 em andamento.** É possível pesquisar no site público do YouTube pelo Ouvira, sem login ou chave de API, e baixar o áudio no formato original ou em MP3, ou o vídeo em MP4 de 360p a 1080p. A busca e o download também funcionam com o YouTube Music. Também é possível conferir os links de download publicados pelo canal. O extrator também lê páginas, feeds e links diretos de arquivos próprios ou autorizados. A consulta integrada do Spotify depende de configuração e login. O download do Spotify não está disponível. A montagem do MP4 e a conversão para MP3 ainda precisam de validação em aparelho físico.

[Percorrer a simulação das telas](./fluxo-downloads.html) · [Arquitetura proposta](#arquitetura-proposta) · [Etapas de desenvolvimento](#etapas-de-desenvolvimento) · [Testes de aceite](#testes-de-aceite) · [Integração dos serviços](#integração-dos-serviços)

## Como testar a implementação

### Tela Baixar na versão 1.0.10

**Por link** aceita um endereço de música ou playlist. Um link válido da área de transferência pode preencher o campo automaticamente. Toque em **Continuar** para revisar a origem e o formato. Em uma playlist, marque todas as faixas ou escolha quais baixar antes de confirmar. O Ouvira também aceita listas M3U estáticas com links diretos de áudio.

**Baixados** reúne a fila dos novos áudios e as músicas já salvas. É possível pesquisar por música ou artista e tocar um arquivo da lista. As playlists do YouTube aparecem na biblioteca conforme as faixas ficam prontas. O **Modo Viagem 2.0** fica no menu **Mais**. Pastas, regras de rede e filas de cópias do Drive e de vídeos ficam em **Mais → Ajustes de downloads**.

### Capa da música na biblioteca a partir da versão 1.0.7

Quando uma faixa nova do YouTube ou YouTube Music chega sem imagem embutida, o Ouvira tenta usar a miniatura do vídeo. A capa fica armazenada na biblioteca do perfil, com recorte central quadrado. Se a miniatura estiver indisponível, a faixa continua disponível. O arquivo de áudio original permanece intacto, então outros players podem mostrar uma capa diferente ou nenhuma.

Para recuperar uma capa ausente na versão 1.0.6, abra **Baixar → Por link**, cole o endereço do mesmo vídeo e toque em **Recuperar capa** no modal. A opção aparece quando o histórico do perfil identifica a faixa na biblioteca e ela está sem capa. Não é preciso selecionar novamente o formato ou a pasta. As capas escolhidas manualmente são preservadas.

### Buscar ou compartilhar um vídeo do YouTube

1. Em **Integrações e busca → Online**, selecione **YouTube**, digite um título ou artista e toque em **Pesquisar sem login**. Você também pode colar o link de um vídeo ou usar **Compartilhar → Ouvira**.
2. Toque no ícone de download do resultado ou abra o vídeo e escolha **Baixar áudio ou vídeo**. Confira a pasta e o formato e toque em **Baixar**. Como alternativa, toque em **Procurar links**. O Ouvira lê a descrição pública e procura indicações como “Baixe a música” acompanhadas de um endereço HTTPS. Quando não há link compatível, é possível abrir o vídeo no YouTube ou fechar a consulta.
3. Escolha o site exibido na lista. Se for uma página, confirme **Procurar áudios** e selecione um dos arquivos oferecidos. Se for um arquivo, a Central de Downloads já mostra a origem, a pasta e os formatos. Confirme o download só depois de conferir os dados.

O [leitor do YouTube](../../app/src/main/java/app/ouvira/discovery/YouTubePages.kt) só consulta páginas públicas de pesquisa e de vídeo, de até 4 MiB, sem executar scripts ou seguir redirecionamentos. Na busca sem login, o [NewPipe Extractor](../../app/src/main/java/app/ouvira/discovery/NewPipeSearch.kt) lê o título, o canal, a duração disponível e o endereço de cada vídeo nos dados da página. O Ouvira mostra até 20 vídeos distintos e até 10 links de download por descrição. Descarta a mensagem pessoal e os parâmetros de compartilhamento. Nenhum site do canal recebe uma requisição durante a leitura da descrição.

O formato da página pode mudar e alguns links aparecem abreviados. Uma descrição pode anunciar um arquivo que já saiu do ar ou exigir autenticação no site de origem. O download do vídeo é um [caminho separado](../../app/src/main/java/app/ouvira/downloads/YouTubeFetch.kt) da leitura da descrição. A [análise do APK e das bibliotecas](./bibliotecas-audio-autorizado.md) registra os limites dessa abordagem.

### Baixar por um link externo

1. Em **Baixar → Por link**, informe um endereço HTTPS e toque em **Continuar**. Você também pode usar **Busca → Colar link** ou **Compartilhar → Ouvira** no Android. Para uma página, feed ou lista M3U, selecione as faixas oferecidas. Confira o domínio de cada arquivo antes de confirmar.
2. Toque em **Escolher pasta**. Selecione uma pasta local gravável, por exemplo uma subpasta de Músicas. O destino das cópias do Drive é independente. Cada pedido conserva a pasta e a qualidade escolhidas no momento da confirmação.
3. Escolha **Original** para manter os bytes recebidos ou **MP3** a 128, 192, 256 ou 320 kbps. O Ouvira verifica as taxas disponíveis e permite salvar a preferência. A conversão aceita áudio mono ou estéreo e até quatro horas de duração. Os créditos e a capa disponíveis no arquivo original são reaproveitados na biblioteca do Ouvira.
4. Confirme em **Baixar**. Selecione várias faixas na mesma consulta para baixá-las em lote. Acompanhe em **Baixados** ou pela notificação. Depois da verificação, procure a faixa em **Baixados** ou na biblioteca em **Celular**. Arquivos de outros aplicativos são descobertos nas pastas locais acompanhadas.

### Extrator de páginas e feeds

O [extrator](../../app/src/main/java/app/ouvira/downloads/AudioPageExtractor.kt) usa [jsoup](https://jsoup.org/download) para ler HTML e XML no aparelho. Procura links de download identificados na página, anexos de feeds RSS ou Atom e respostas de áudio marcadas como anexo. A página pode indicar o formato no nome do arquivo, no tipo de mídia ou em um botão como “Baixar MP3”. Players, scripts e listas de streaming ficam fora da análise. Os links dos serviços musicais continuam no fluxo de catálogo.

A [consulta](../../app/src/main/java/app/ouvira/downloads/AudioPageFetch.kt) começa ao tocar em **Continuar** ou, para páginas recebidas por compartilhamento, após **Procurar áudios**. Aceita páginas públicas HTTPS de até 1 MiB e até três redirecionamentos no mesmo domínio. Mostra até 50 opções distintas. Editar o link descarta a consulta. As regras do perfil e a preferência de rede também valem para a análise.

O servidor deve entregar o arquivo de áudio diretamente, sem redirecionamento, com um tipo de áudio compatível e até 200 MiB. O Ouvira verifica o conteúdo antes de publicar o arquivo. Endereços com parâmetros de consulta ou sem extensão reconhecida ficam apenas na memória. Depois que o processo é encerrado, pode ser preciso abrir a página e escolher a faixa outra vez. Uma parte já recebida só é aproveitada se o servidor confirmar a mesma versão do arquivo.

A [fila de downloads](../../app/src/main/java/app/ouvira/downloads/PersonalDownloads.kt) usa uma tabela própria. O [esquema 7](../../app/schemas/app.ouvira.LibraryDb/7.json) também registra as posições das faixas que ainda estão na fila de uma playlist. O [trabalho em segundo plano](../../app/src/main/java/app/ouvira/downloads/PersonalWorker.kt) usa WorkManager. A [gravação na pasta](../../app/src/main/java/app/ouvira/downloads/PersonalPublication.kt) verifica tamanho e conteúdo antes de registrar a faixa. A [busca online](../../app/src/main/java/app/ouvira/discovery/OnlineCatalog.kt) mantém os provedores simulados restritos aos testes.

## Experiência definida

### Da pesquisa à biblioteca

1. **Encontrar a gravação.** Pesquisar pelo título ou artista dentro do Ouvira, colar um link ou usar **Compartilhar → Ouvira** no Android. Os três caminhos levam à mesma confirmação. A faixa pode ser nova, sem cópia prévia no celular ou no Drive.
2. **Conferir a origem.** Mostrar de qual serviço vem o resultado. O áudio deve vir do serviço escolhido ou identificado pelo link. Um link do Spotify, por exemplo, só pode gerar um download do Spotify. Se o serviço não fornecer aquela gravação, explicar a indisponibilidade sem buscar outra versão em outro catálogo.
3. **Escolher o arquivo.** Oferecer **Original** e **MP3** nas taxas disponíveis entre 128, 192, 256 e 320 kbps, respeitando o que a origem permite entregar ou converter. A pessoa pode salvar uma preferência padrão e alterá-la para uma música específica. Original conserva o áudio recebido, sem recodificação.
4. **Salvar na pasta escolhida.** A pessoa escolhe uma pasta própria para os downloads do Ouvira e pode alterá-la nas configurações. A escolha fica salva e é independente do destino das cópias offline do Drive.
5. **Acompanhar a fila.** O download continua ao trocar de aplicativo ou bloquear a tela. A Central de Downloads e a notificação, quando permitida, mostram o andamento e permitem pausar, continuar ou cancelar. Falhas permitem nova tentativa. Cada pedido mantém o formato e a qualidade confirmados.
6. **Ouvir offline.** A faixa entra na biblioteca depois que o arquivo estiver completo e verificado. Não é preciso mover o arquivo, abrir o gerenciador de arquivos, importar a música ou atualizar a biblioteca manualmente.

### Pastas e origens

A pessoa escolhe várias pastas do celular e do Google Drive. O Ouvira lê as músicas que já existem e inclui as novas, inclusive as que outros aplicativos salvam nas pastas locais escolhidas. Os arquivos selecionados individualmente e as configurações existentes são preservados.

| Exemplo | Resultado esperado |
| --- | --- |
| O navegador salva uma faixa em `Músicas/Rock`, pasta acompanhada. | O Ouvira inclui o arquivo após detectar que terminou de ser gravado. |
| O navegador salva outra em `Músicas/Podcasts`, fora da seleção. | O arquivo fica fora da descoberta automática. |
| O Ouvira baixa em `Músicas/Ouvira`, que também é acompanhada. | O mesmo arquivo aparece uma vez em **Todas**, com origem **Celular**. |
| Uma faixa do Drive recebe uma cópia offline em `Músicas/Drive`. | A faixa continua em **Drive** e passa a aparecer em **Offline**. |

Os nomes das pastas são exemplos. As músicas do celular e do Drive continuam juntas na busca e nas playlists, com os filtros de origem já existentes. A escolha de uma pasta para leitura não autoriza enviar seus arquivos à nuvem.

### Limites do escopo

- O fluxo deve substituir o Snaptube na obtenção de músicas. Ele não pode depender da instalação de outro baixador. A leitura das pastas escolhidas funciona também para arquivos que a pessoa obteve por outros meios.
- O escopo é o Ouvira para celular Android. A fila, o miniplayer, as playlists, o histórico e o catálogo do Android Auto precisam continuar funcionando. As telas de busca e download ficam no celular.
- O resultado esperado é um arquivo de áudio utilizável na pasta escolhida. Um link, uma prévia, o cache de reprodução ou a marcação de uma música como offline em outro aplicativo não atendem ao requisito.

## Interface proposta

A [simulação navegável](./fluxo-downloads.html) usa faixas fictícias e tamanhos estimados. Escolha **Mar de vidro**, mude a qualidade e o destino, inicie o download e simule uma queda de rede. Os atalhos numerados permitem ir direto a uma tela, inclusive ao exemplo de biblioteca após a conclusão. A simulação não acessa contas, toca áudio ou grava arquivos.

| Tela | O que a pessoa vê e faz |
| --- | --- |
| **Buscar → Biblioteca** | Busca local nas faixas catalogadas do celular e do Drive, inclusive sem internet. Nenhum termo é enviado a um catálogo externo. |
| **Buscar → Online** | Escolhe um serviço habilitado, pesquisa por título ou artista e vê capa, título, artista, duração e origem quando disponíveis. A busca informa se estiver sem conexão, sem resultados ou sem acesso. |
| **Baixar música** | Confere a faixa, o formato, a taxa, o tamanho estimado quando conhecido e o destino. Pode selecionar **Usar como padrão**. Se a preferência estiver indisponível, escolhe outra antes de confirmar. |
| **Compartilhar ou colar** | A mesma confirmação abre de forma compacta. Cancelar volta à origem. Ao confirmar, a fila assume o pedido sem interromper a reprodução nem substituir a fila musical. |
| **Downloads e notificação** | Mostram o estado de cada pedido e os controles válidos. Sem permissão para notificações, o acompanhamento continua disponível no aplicativo. |
| **Configurações** | Separar as pastas acompanhadas, a pasta de novos downloads e o destino offline do Drive. Se faltar permissão de gravação, pedir nova autorização ou outro destino. |

Usar os componentes atuais do Ouvira, Manrope e os temas claro, escuro e AMOLED. A proposta é oferecer a escolha de pasta no primeiro download e aplicar mudanças de destino aos pedidos futuros. Arquivos anteriores ficam onde estão e continuam na biblioteca enquanto houver acesso.

## Arquitetura proposta

Base conferida no [Ouvira 1.0.3 para Android](../../app/build.gradle#L27), revisão `64c66e6`. Preservar Kotlin, Compose, Media3, Room e DataStore. A implementação proposta ocorre no aparelho, sem depender de um servidor intermediário para o áudio.

### Entrada e autorização

A [busca local](../../app/src/main/java/app/ouvira/discovery/DiscoveryScreen.kt#L51) já consulta a biblioteca. Hoje a tela [Serviços musicais](../../app/src/main/java/app/ouvira/services/MusicServicesScreen.kt#L120) abre o serviço externo, e o [leitor de links](../../app/src/main/java/app/ouvira/discovery/Discovery.kt#L19) reconhece o domínio. São pontos de partida diferentes para chegar à mesma gravação.

A proposta é criar um adaptador por serviço. Separar as capacidades de pesquisar, identificar uma gravação, listar formatos permitidos e obter o arquivo. A autorização para uma delas não habilita as demais. Confirmar o tipo do item e o identificador no próprio serviço, inclusive para links curtos. Uma playlist ou um álbum não deve ser interpretado automaticamente como uma única música.

Apenas o serviço escolhido recebe o termo revisado da busca online. Respeitar as regras dos perfis protegidos também ao receber links e ao confirmar o download. Descartar respostas de um perfil que deixou de estar ativo. Na ausência de integração validada, preservar as ações atuais de abrir o serviço e importar arquivos. Restringir resultados simulados ao ambiente de teste.

### Dados e compatibilidade

| Responsabilidade | Base atual | Mudança proposta |
| --- | --- | --- |
| Preferências do perfil | [DataStore e opções](../../app/src/main/java/app/ouvira/Catalog.kt#L184) | Preservar o destino atual do Drive. Guardar separadamente a nova pasta e o formato padrão de cada perfil. Não copiar permissões locais para outro aparelho. |
| Fila de novas músicas | [Room e transferências](../../app/src/main/java/app/ouvira/Catalog.kt#L40) | Persistir o pedido antes de existir uma faixa. Registrar perfil, origem, identificador, variante, destino, progresso e estado. Isolar o pedido das cópias gerenciadas do Drive. |
| Arquivos e catálogo | [Importação direta](../../app/src/main/java/app/ouvira/DirectImport.kt#L91) e [índice da biblioteca](../../app/src/main/java/app/ouvira/LibraryIndex.kt#L53) | Reutilizar validação, leitura de metadados e registro local. Preservar os identificadores usados por playlists, histórico, favoritos e posição de reprodução. |

A [base de dados](../../app/src/main/java/app/ouvira/Catalog.kt) passou do esquema 5 ao 6 com migração aditiva. Uma música pode existir em mais de uma qualidade. Distinguir pedidos por origem, gravação e variante. Impedir que toques repetidos criem o mesmo pedido ativo duas vezes.

Não gravar credenciais ou endereços de acesso temporários na fila, nas notificações, nos registros ou no backup. Se o serviço exigir renovação, solicitar um novo acesso a partir da identificação do pedido. Se isso não for possível, pedir nova confirmação. Uma mudança de perfil nunca deve gravar a música na pasta de outra pessoa.

### Transferência e publicação

A [importação por link](../../app/src/main/java/app/ouvira/DirectImport.kt) pede confirmação antes de enviar o arquivo à [fila em segundo plano](../../app/src/main/java/app/ouvira/downloads/PersonalWorker.kt) e limita cada áudio a 200 MiB. A [fila do Drive](../../app/src/main/java/app/ouvira/Transfers.kt) também usa WorkManager e tem [controles de interrupção](../../app/src/main/java/app/ouvira/transferqueue/TransferControl.kt). As cópias do Drive mantêm sua identidade e a regra de exclusão escolhida.

**Caminho normal**

Na fila → Baixando → Convertendo, se necessário → Verificando → Disponível na biblioteca

| Evento | Comportamento proposto |
| --- | --- |
| Tela bloqueada ou outro aplicativo aberto | Continuar a transferência. Avaliar as [tarefas de transferência iniciadas pelo usuário](https://developer.android.com/develop/background-work/background-tasks/uidt?hl=pt-br) no Android 14 ou posterior e WorkManager em primeiro plano nas versões anteriores. |
| A conexão cai | Aguardar uma rede permitida pela preferência do perfil. Tentar novamente com intervalos crescentes. [Reaproveitar a parte recebida](https://www.rfc-editor.org/rfc/rfc9110.html#section-14.2) só se a origem confirmar a mesma versão e aceitar a retomada. Avisar se for necessário recomeçar. |
| A pessoa pausa ou cancela | Uma pausa exige **Continuar**. Cancelar interrompe o pedido e remove apenas seus temporários. Reconectar ou reabrir o aplicativo não reativa pedidos pausados ou cancelados. |
| Faltam espaço, permissão ou acesso à origem | Explicar a causa e oferecer a ação correspondente. Evitar tentativas infinitas ou troca silenciosa de pasta, formato ou serviço. |
| O Android interrompe o processo | Ao recuperar a fila, conferir perfil, permissão, arquivo e estado do pedido. Se a gravação já terminou, reconciliar o arquivo com a biblioteca sem criar outra cópia. |

Antes de baixar, conferir espaço para o arquivo, os temporários e eventual conversão. Preferir o formato já entregue pela origem. O [Android suporta reprodução de MP3](https://developer.android.com/media/platform/supported-formats), mas não garante um codificador. Para converter no aparelho, avaliar um codificador compatível, licença, tamanho do aplicativo e [custo da recodificação](https://developer.android.com/media/media3/transformer/transformations?hl=pt-br). Uma taxa maior não recupera detalhes perdidos na origem.

Gravar primeiro em área temporária, preservar os metadados e a capa disponíveis quando permitido e [verificar o conteúdo](../../app/src/main/java/app/ouvira/transferqueue/TransferCopy.kt#L61). Conferir novamente cancelamento e permissões antes de concluir. Não sobrescrever um arquivo diferente com o mesmo nome. Só registrar a faixa após verificar o arquivo final. Se houver falha entre gravação e registro, recuperar a operação sem apagar arquivos do usuário.

### Atualização das pastas

O Ouvira já percorre subpastas locais e do Drive nas [funções `local` e `cloud`](../../app/src/main/java/app/ouvira/LibraryFiles.kt). A [sincronização periódica atual](../../app/src/main/java/app/ouvira/Transfers.kt#L35) está programada a cada seis horas e depende de rede e bateria. Para incluir um download próprio, registrar a faixa assim que a gravação terminar, sem esperar essa sincronização.

Para arquivos de outros aplicativos, aproveitar avisos de alteração quando disponíveis e revalidar as pastas locais ao abrir ou retomar o Ouvira, inclusive sem rede. Manter uma conferência periódica como alternativa. Ignorar gravações temporárias ou ainda em andamento. Não prometer detecção instantânea com o aplicativo fechado.

Usar o [seletor de pastas do Android](https://developer.android.com/training/data-storage/shared/documents-files?hl=pt-br) e manter as permissões concedidas. No Android 11 ou posterior, o seletor bloqueia a raiz de Downloads. Orientar a escolha de uma subpasta acessível, como `Download/Músicas`.

A [importação direta](../../app/src/main/java/app/ouvira/DirectImport.kt#L166) e a [leitura da pasta](../../app/src/main/java/app/ouvira/LibraryFiles.kt) podem atribuir identificadores diferentes ao mesmo documento. Se a pessoa também ativar a leitura da pasta `Music` pelo MediaStore do Android, conciliar as três formas de acesso. Só agrupar cópias confirmadas e preservar os vínculos com playlists e histórico. Título e artista iguais, por si só, não identificam a mesma gravação.

Retirar uma pasta do acompanhamento mantém as músicas ainda acessíveis por outras pastas autorizadas. Perder uma permissão não comprova que os arquivos foram apagados.

## Etapas de desenvolvimento

A ordem proposta permite verificar o fluxo completo com material de teste antes de ligar qualquer serviço externo.

| Etapa | Entrega | Evidência para avançar |
| --- | --- | --- |
| 1. Confirmar a gravação local | Separar os destinos por perfil e usar um áudio de teste autorizado na importação existente. | A faixa aparece uma vez, continua após reabrir o Ouvira e toca em modo avião. O destino do Drive permanece igual. |
| 2. Acompanhar pastas | Atualizar as pastas escolhidas, lidar com sobreposição e preservar arquivos e vínculos existentes. | Um arquivo externo completo entra na biblioteca. Um arquivo fora da seleção e um incompleto ficam de fora. |
| 3. Executar a fila em segundo plano | Migrar os dados da fila, guardar as escolhas por pedido e ligar controles e notificações. | Duas faixas terminam com o aparelho bloqueado. Pausa, cancelamento e reconexão respeitam o último comando. |
| 4. Oferecer formatos | Preservar o original, validar as opções de MP3 e calcular o espaço necessário. | O arquivo real tem a qualidade solicitada e continua reproduzível. Alterar o padrão não afeta a fila anterior. |
| 5. Unificar as entradas | Conectar pesquisa, link colado e compartilhamento à mesma confirmação com um provedor simulado apenas em testes. | Os três caminhos preservam a origem e chegam ao mesmo arquivo de teste. Sem autorização, nenhum pedido real é criado. |
| 6. Validar cada serviço | Conferir a [integração dos serviços](#integração-dos-serviços) por capacidade. | Cada serviço tem sua própria evidência de pesquisa, exportação autorizada, salvamento e reprodução offline. |

As etapas 1 a 5 permitem testar o núcleo do produto. Concluí-las não comprova que o Ouvira já substitui o Snaptube nos três serviços.

## Testes de aceite

**Automação.** Os [testes do extrator](../../app/src/test/java/app/ouvira/downloads/AudioPageExtractorTest.kt) usam páginas, feeds e respostas HTTP simulados. Os [testes de downloads](../../app/src/test/java/app/ouvira/downloads/) cobrem fila, falhas, pastas, notificações e a gravação de um MP3 gerado a partir de áudio sintético em uma pasta de teste. [OnlineCatalogTest](../../app/src/test/java/app/ouvira/discovery/OnlineCatalogTest.kt) utiliza um catálogo simulado. [LibraryUpgradeTest](../../app/src/test/java/app/ouvira/LibraryUpgradeTest.kt) exercita a migração do banco de dados.

Os [testes de páginas do YouTube](../../app/src/test/java/app/ouvira/discovery/YouTubePagesTest.kt) validam consulta sem credenciais, identificação do vídeo, links oferecidos, limites e mudanças de perfil. Os [testes da confirmação](../../app/src/test/java/app/ouvira/discovery/YouTubeLinksDialogTest.kt) cobrem a escolha do domínio, falha, nova tentativa e descrição sem download. As páginas e os endereços desses testes são fictícios.

Execute a verificação no PowerShell, na raiz do projeto.

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

| Cenário | Resultado que comprova o requisito |
| --- | --- |
| Atualizar uma instalação com dados | Todas as músicas, playlists, favoritos, histórico, fila, posição e pastas anteriores sobrevivem à migração. |
| Selecionar a pasta principal e uma subpasta de destino | Cada arquivo aparece uma vez, inclusive se o MediaStore também o identificar. Retirar a subpasta do acompanhamento mantém a faixa acessível pela pasta principal. |
| Trocar o destino dos downloads | Só os pedidos futuros usam o destino novo. Os arquivos antigos tocam e as cópias do Drive não mudam. |
| Salvar um arquivo pelo navegador | Retornar ao Ouvira sem rede inclui o arquivo completo de uma pasta acompanhada. Um arquivo fora da seleção não aparece. Reconectar atualiza o Drive. |
| Alterar qualidade e preferência | Confirmar dois pedidos com opções diferentes e alterar o padrão. Conferir a codificação e taxa reais de cada saída. Em **Original**, comparar o conteúdo com o arquivo de teste. |
| Bloquear o aparelho | Começar duas músicas e bloquear antes de a primeira terminar. A segunda também precisa concluir. Reabrir em modo avião e tocar ambas até o fim. Repetir com notificações desabilitadas. |
| Perder a conexão | Com três pedidos, pausar um, cancelar outro e manter o terceiro ativo. Ao reconectar, só o ativo volta automaticamente. Continuar o pausado pela notificação. |
| Perder espaço ou permissão durante a gravação | Nenhum arquivo parcial aparece na biblioteca e nenhum arquivo anterior é sobrescrito. Corrigir a causa e tentar novamente gera uma única faixa. |
| Perfil protegido ou troca de perfil | A busca local não envia termos para fora. Trocar de perfil enquanto uma consulta está em andamento não revela resultados nem libera um download no perfil protegido. |
| Pesquisa, link colado e compartilhamento | Os três caminhos identificam a mesma gravação de teste. Quando ela estiver indisponível no serviço solicitado, explicar o motivo sem criar um pedido nem buscar a gravação em outro serviço. |
| Reprodução e Android Auto | Adicionar uma faixa preserva a música em execução, a fila e a posição. A nova faixa entra no catálogo e toca offline quando selecionada. |

**Conferência física pendente.** Usar um aparelho anterior ao Android 14 e outro com Android 14 ou posterior, quando disponíveis. Conferir seletor de pastas, permissões após reinício, tela bloqueada, notificações, economia de bateria e reprodução offline. Validar o catálogo do Android Auto em ambiente compatível e registrar separadamente o que foi conferido em veículo.

## Integração dos serviços

O responsável confirmou a autorização para iniciar a integração do YouTube Music, YouTube e Spotify. Ainda falta a especificação técnica de entrega do áudio de cada parceiro. A autorização de conta usada para pesquisa libera no Ouvira apenas a consulta de dados. Nenhuma prévia, página ou resposta de pesquisa é tratada como arquivo de áudio.

### Testar a busca

Abra **Integrações e busca → Online** em um perfil sem restrições. Escolha o serviço. Para testar a busca pública no YouTube, use **Pesquisar sem login**. Se optar por conectar uma conta, a sessão de consulta fica em memória, separada do Drive. Para descartá-la no Ouvira, toque em **Encerrar consulta**. Isso não revoga a autorização no painel do provedor.

- **YouTube sem login.** Esta é a opção inicial. A pesquisa consulta o site público e usa o NewPipe Extractor para ler os resultados no aparelho. A leitura dos links da descrição depende da confirmação da pessoa.
- **YouTube com conta, opcional.** Para **Usar uma conta do YouTube**, confira a ativação da [YouTube Data API v3](https://developers.google.com/youtube/data/getting-started) e o cadastro do cliente Android com o pacote `app.ouvira` e a assinatura da instalação testada. O [login do Android](https://developer.android.com/identity/authorization) pede acesso de leitura do YouTube somente depois da confirmação. Um link de vídeo permite consultar título, canal e duração. A assinatura de depuração pode exigir um cadastro diferente do piloto.
- **Spotify.** Para buscar por nome, registre o retorno `app.ouvira.spotify://oauth/callback` no aplicativo Spotify e forneça o identificador público pela variável de ambiente `OUVIRA_SPOTIFY_CLIENT_ID` ao compilar. O [fluxo PKCE](https://developer.spotify.com/personal/documentation/web-api/concepts/authorization-code-pkce-flow) usa o navegador e não pede escopos privados. Não use o segredo do cliente. Sem o identificador, o login fica desativado. Para uma faixa com link completo em `open.spotify.com`, **Consultar título no Spotify** usa o [oEmbed oficial](https://developer.spotify.com/personal/documentation/embeds/reference/oembed) sem login e ignora o HTML da resposta.
- **YouTube Music.** A pesquisa sem login lista músicas com artista e duração. O Ouvira também reconhece links de faixas e de playlists públicas.
- **Playlist do YouTube ou do YouTube Music.** Cole ou compartilhe o link, escolha as faixas, o formato e a pasta e toque em **Baixar**. A playlist aparece na hora em **Playlists** e cada música entra na posição original quando termina. Baixar a mesma lista de novo repete só o que falta. Vídeos privados ou removidos ficam de fora.

Os [testes de catálogo](../../app/src/test/java/app/ouvira/discovery/CatalogMetadataTest.kt) usam respostas fictícias. Para validar as contas reais, confira o login e o cancelamento, a consulta e a abertura na origem, a expiração da sessão e a mudança de perfil. Uma consulta de dados não deve criar pedido na fila de downloads.

### Receber o arquivo de áudio

| Serviço | O que as referências públicas estabelecem | Evidência pendente |
| --- | --- | --- |
| YouTube Music | A [escuta offline no serviço](https://support.google.com/youtubemusic/answer/6313535?hl=pt-BR) não documenta a entrega de um arquivo para o Ouvira. | Acesso ao catálogo próprio do YouTube Music, identificação da gravação e forma autorizada de receber o áudio completo. |
| YouTube | A [pesquisa](https://developers.google.com/youtube/data/reference/rest/v3/search?hl=pt-br) identifica conteúdo. As [políticas da API](https://developers.google.com/youtube/terms/developer-policies?hl=pt-br) restringem baixar cópias e separar o áudio do vídeo. | Autorização específica para o uso pretendido e interface que entregue o áudio exportável. |
| Spotify | A [pesquisa](https://developer.spotify.com/personal/documentation/web-api/reference/search) fornece dados do catálogo. Os [termos](https://developer.spotify.com/terms) restringem cópias permanentes e a [política](https://developer.spotify.com/policy) limita integrações com outros serviços. | Condições que permitam integrar o catálogo ao Ouvira, exportar a faixa e mantê-la em uma pasta local. |

**Próximo passo.** Para cada serviço, identificar a documentação do programa de parceiro, o método de autenticação e a operação que entrega o arquivo. Conferir os direitos de armazenamento e conversão, os formatos, as limitações por conta ou faixa e a renovação do acesso. Confirmar se a integração é compatível com o aplicativo Android sem expor segredos.

Homologar com uma faixa de teste própria ou expressamente liberada, sem Snaptube instalado e sem cópia anterior no celular ou no Drive. Provar pesquisa, identificação, entrega do arquivo completo, conclusão com a tela bloqueada e reprodução offline. Se uma capacidade não puder ser demonstrada, mantê-la indisponível naquele serviço e registrar o motivo.

## Referências do fluxo

A gravação enviada mostra o menu de compartilhamento aos 16 segundos, a opção **MP3 clássico** aos 18 e a oferta de notificações aos 22. O salvamento em pasta foi descrito pelo usuário. A gravação termina antes de mostrar o arquivo final.

A inspeção do manifesto do Snaptube 7.63.0.76330710 confirmou o recebimento de texto compartilhado. As referências visuais ao Spotify no APK não comprovam a origem do áudio. O plano usa a interação como referência e mantém os componentes e a identidade do Ouvira.
