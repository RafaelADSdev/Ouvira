# Ouvira para Android

O Ouvira permitirá escolher pastas do celular ou do Google Drive, ouvir músicas sem internet e continuar a mesma fila no Android Auto. A primeira versão será privada para amigos e familiares. A publicação aberta na Play Store fica para uma etapa posterior.

O [piloto 0.1.6](../../README.md) implementa as telas e os serviços para teste privado. A lista de [testes de aceite](#plano-de-desenvolvimento-e-testes) continua válida. A primeira rodada de testes locais cobriu a interface, o banco de dados e os comandos de catálogo. A reprodução física, a autorização real do Drive e o painel do carro continuam pendentes.

## Escopo

- Cada participante usa as próprias músicas. A conexão com a própria conta do Google Drive é opcional.
- Cada pessoa pode reunir as músicas em uma biblioteca ou separar as listas por origem, além de escolher a tela inicial.
- Escolher uma pasta do celular e ouvir as músicas que ela contém.
- Escolher uma pasta do Google Drive e ouvir as músicas por streaming, com cache temporário e downloads opcionais para ouvir sem internet. Começar com acesso limitado e manter a seleção manual caso a pessoa recuse a permissão adicional de leitura.
- Permitir downloads automáticos por pasta do Drive, por reprodução ou pelas duas regras juntas. A pessoa escolhe a pasta de destino no celular.
- Deixar a pessoa escolher o que acontece com a cópia no celular quando uma música é excluída do Drive.
- Incluir busca, playlists mistas e inteligentes, fila editável, controles em segundo plano, equalizador, temporizador e letras sincronizadas.
- Preparar playlists para viagens sem internet e retomar a reprodução mesmo depois de reiniciar o celular.
- Deixar a pessoa escolher como a fila reage à perda de sinal. Por padrão, pular as faixas indisponíveis sem alterar a playlist.
- Permitir transições ajustáveis entre músicas e oferecer cores dinâmicas e widgets personalizáveis no celular.
- Integrar o player ao Android Auto com atalhos personalizáveis, fila compartilhada e comandos de voz. Spotify e YouTube Music são as referências de uso no carro.
- Usar o Samsung Music como referência visual para a biblioteca e a tela de reprodução no celular.
- Priorizar animações fluidas, navegação simples e bom desempenho.

## Identidade visual do Ouvira

Uma onda atravessa o **O** do símbolo. A identidade combina a tipografia **Manrope**, o lilás `#BCA8FF` e o grafite `#101016`. No tema escuro, o lilás destaca a faixa atual, a aba selecionada e o controle de reprodução. As capas dão cor ao restante da tela.

Na [prévia da biblioteca e do player](./identidade.html), experimente os temas propostos **Escuro**, **Claro** e **AMOLED**. Em telas estreitas, alterne entre **Biblioteca** e **Player**. As faixas e capas são fictícias. A prévia ilustra a aparência e não reproduz áudio.

A escolha do nome e do símbolo está feita. A busca inicial por nomes semelhantes não confirma disponibilidade de marca. Essa verificação fica pendente antes do lançamento público.

## Organização da biblioteca

**Modo unificado.** A pessoa vê as músicas do celular e do Drive juntas e pode filtrar a lista por origem ou disponibilidade offline.

**Modo por origem.** As áreas **Celular** e **Drive** têm listas e pastas separadas. A pessoa pode voltar ao modo unificado pelas configurações.

**Tela inicial.** Cada pessoa escolhe em qual tela o app abre. No [simulador de organização da biblioteca](./biblioteca.html), escolha a organização, selecione uma tela inicial e use **Simular abertura do app**. Esse estudo demonstra a navegação. A identidade visual de referência é a do Ouvira.

**Continuidade da reprodução.** O celular e o Android Auto controlam a mesma fila. A proposta é manter o texto da busca ao alternar a visualização e preservar a música, a posição e a fila ao mudar de tela. O [serviço de reprodução do Android](https://developer.android.com/media/media3/session/background-playback) permite separar a reprodução da tela aberta.

## Recursos da primeira versão

- **Biblioteca e busca inteligente.** Navegar por músicas, artistas, álbuns e pastas. Acessar as favoritas e as faixas ouvidas recentemente. A proposta é encontrar músicas mesmo quando a pessoa digita apenas parte do título ou omite acentos.
- **Playlists personalizadas.** Criar e editar listas que combinem músicas do celular e do Drive.
- **Fila de reprodução.** Mudar a ordem das próximas faixas, adicionar e remover músicas, ativar o modo aleatório e escolher a repetição.
- **Reprodução em segundo plano.** Controlar a música pela notificação e pela tela de bloqueio.
- **Equalizador.** Ajustar as frequências do áudio.
- **Temporizador para dormir.** Parar a reprodução depois do tempo escolhido.
- **Letras sincronizadas.** Acompanhar no celular a letra da música a partir de um arquivo LRC da pessoa.

### Viagens e retomada

- **Modo viagem.** Mostrar quantas faixas da playlist estão prontas para ouvir offline e baixar apenas as que faltam. Por exemplo, se 45 de 60 músicas estão disponíveis, oferecer **Baixar as 15 restantes**.
- **Continuar de onde parou.** [Restaurar a reprodução](https://developer.android.com/media/media3/session/background-playback#playback-resumption) com a última fila, faixa e posição em segundos, mesmo depois de reiniciar o celular. Aguardar o comando de reprodução.

### Personalização e descoberta

- **Transição suave entre músicas (crossfade).** Permitir que a próxima faixa entre aos poucos enquanto a anterior termina. A pessoa escolhe a duração da transição.
- **Cores dinâmicas.** Adaptar o fundo e os controles do player à capa do álbum com animações suaves, preservando a legibilidade.
- **Playlists inteligentes.** Atualizar automaticamente as listas **Mais ouvidas** e **Adicionadas recentemente**.
- **Widgets personalizados.** Oferecer diferentes tamanhos e estilos de widget com capa e controles de reprodução na tela inicial do Android.

## Músicas do Drive e uso offline

**Modo híbrido.** A pessoa pode ouvir uma música sem baixar a pasta inteira. O cache guarda dados temporários para reduzir o consumo de internet. As músicas salvas para ouvir offline ficam separadas do cache e continuam disponíveis após a limpeza dele.

**Downloads automáticos personalizáveis.** A pessoa escolhe uma pasta no celular e pode ativar cada regra de forma independente. Com as duas desligadas, os downloads manuais continuam disponíveis.

- **Por pasta.** Baixar as músicas das pastas escolhidas no Drive e as faixas novas encontradas nas próximas verificações.
- **Ao escutar.** Salvar automaticamente as músicas reproduzidas pelo Drive, inclusive quando estiverem fora das pastas marcadas para download.

**Quando as duas regras se aplicam.** Por exemplo, a pessoa começa a ouvir uma faixa de **Viagem** enquanto o app baixa essa pasta para **Música/Viagem** no celular. A proposta é usar o [identificador do arquivo no Drive](https://developers.google.com/workspace/drive/api/guides/about-files) para aproveitar o download em andamento e manter uma só cópia offline da mesma versão. Assim, duas músicas diferentes com o mesmo nome ficam preservadas.

Antes de baixar uma pasta, o app poderia mostrar o espaço necessário e oferecer a opção de usar apenas Wi-Fi. Uma faixa só apareceria como disponível offline depois de concluído o download. O [Android pode adiar tarefas em segundo plano](https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work), então a proposta inclui um botão **Atualizar agora**.

### Quando uma música é excluída do Drive

A pessoa escolhe uma das três opções nas configurações.

- **Manter no celular.** A música continua disponível offline até a pessoa apagar a cópia. Esta é a opção inicial recomendada.
- **Perguntar antes de excluir.** O app mostra as faixas afetadas e permite escolher quais cópias remover.
- **Excluir automaticamente.** Após confirmar a exclusão no Drive, o app remove apenas a cópia que ele próprio baixou.

Um [aviso de remoção do Drive](https://developers.google.com/workspace/drive/api/reference/rest/v3/changes) também pode significar perda de acesso. Mesmo no modo automático, a proposta é preservar o arquivo se faltar internet, se a música mudar de pasta ou se o motivo do desaparecimento for incerto. O Drive permite conferir se a faixa [foi enviada à lixeira](https://developers.google.com/workspace/drive/api/reference/rest/v3/files).

## O que muda ao usar o app no carro

O [Android Auto monta os menus do painel](https://developer.android.com/training/cars/media/create-media-browser/content-hierarchy) a partir da biblioteca do app e costuma aceitar até quatro abas principais. O número disponível depende do veículo. As cores dinâmicas e as letras sincronizadas ficam no celular.

**Controles e voz.** Reproduzir, pausar, avançar, voltar, repetir e ativar o modo aleatório pelo Android Auto. Usar os botões do volante quando compatíveis e [pedir músicas por voz](https://developer.android.com/training/cars/media/voice-actions) pelo Google Assistente ou Gemini. Os controles disponíveis e sua posição dependem do painel.

**Fila compartilhada.** Uma mudança feita pelo carro aparece no celular e vice-versa. Ao reconectar, a última fila, faixa e posição ficam prontas para retomar quando a pessoa ou o Android Auto solicitar a reprodução.

**Atalhos personalizáveis.** A pessoa pode escolher e ordenar os atalhos pelo celular antes da viagem. Por exemplo, quem navega por arquivos pode colocar **Pastas** no lugar de **Biblioteca**. O app respeita o número de abas informado pelo painel.

| Aba inicial | Acesso pelo painel |
| --- | --- |
| Início | Continuar de onde parou, favoritas e recentes. |
| Playlists | Listas pessoais e inteligentes, incluindo as preparadas para viagem. |
| Biblioteca | Pastas do celular e do Drive, artistas e álbuns. |
| Offline | Músicas locais e downloads completos que podem tocar sem internet. |

### Quando faltar sinal na estrada

Exemplo da biblioteca ilustrativa, na ordem da fila.

| Faixa | Disponibilidade naquele momento |
| --- | --- |
| 1. Dias de sol | Está terminando de tocar pelo celular. |
| 2. Em órbita | Está no Drive e depende da internet. |
| 3. Farol | Veio do Drive e já está baixada. |

**Avanço automático.** A pessoa escolhe uma das três regras no celular. A mesma regra vale para a fila no Android Auto e preserva a playlist original.

| Opção | O que acontece no exemplo |
| --- | --- |
| Pular automaticamente (padrão) | Tocar **Farol** e seguir a fila, sem voltar a **Em órbita** quando a rede retornar. |
| Pular e recuperar depois | Tocar **Farol**. Quando o sinal voltar, recuperar **Em órbita** após a música em andamento. |
| Aguardar a conexão | Pausar antes de **Em órbita** e retomar por ela quando a internet voltar. |

Se não houver outra faixa disponível, a proposta é pausar e [avisar uma vez](https://developer.android.com/training/cars/media/errors). Uma pausa manual ou o fim do temporizador deve impedir que a volta do sinal inicie a reprodução por conta própria.

**Pedido direto.** Se a pessoa pedir **Em órbita** por voz ou pelo painel, a proposta é manter a música atual quando possível e avisar que a faixa pedida precisa de internet.

## Tecnologia da primeira versão

**Android nativo com Kotlin e Jetpack Compose.** Essa foi a escolha para a primeira versão. Ela permite integrar a interface e os controles de mídia diretamente ao Android. A [comparação de Kotlin, Flutter e React Native](./comparacao-de-stacks.md) registra as alternativas consideradas e como avaliar memória e fluidez.

**Reprodução compartilhada.** A proposta é manter a fila, a faixa atual e a posição em um único serviço do Media3. Quando alguém avança uma faixa pelo volante, o serviço atualiza o painel, a notificação, o widget e o player no celular. Fechar a tela da biblioteca não interrompe a música.

**Conexão com o Drive.** A proposta é que o celular se comunique diretamente com o Google Drive de cada pessoa, sem um servidor próprio para armazenar ou retransmitir as músicas.

### Interface e animações no celular

A proposta visual segue a referência do Samsung Music. Ao escolher uma música, a pessoa pode continuar navegando com o miniplayer na parte inferior. Ao arrastá-lo para cima, a capa se expande e as cores do fundo acompanham a arte. Ao recolher o player, a lista mantém a posição de rolagem.

Outras propostas incluem temas claro, escuro e preto para telas AMOLED, controles ao alcance do polegar, gesto lateral para trocar de faixa e resposta tátil ao favoritar uma música. A troca de faixa também terá botões visíveis.

| Parte da interface | Tecnologia proposta | Aplicação no player |
| --- | --- | --- |
| Telas e componentes | Kotlin, Jetpack Compose e [Material 3](https://developer.android.com/develop/ui/compose/designsystems/material3) | Personalizar tipografia, ícones, espaçamento, temas e controles. |
| Navegação | [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) | Voltar de um álbum para a biblioteca sem perder a posição na lista. |
| Animações | [Compose Animation](https://developer.android.com/develop/ui/compose/animation/shared-elements) | Manter a capa visível durante a transição entre miniplayer e player completo. |
| Capas e cores | [Coil 3](https://coil-kt.github.io/coil/compose/) e [AndroidX Palette](https://developer.android.com/develop/ui/views/graphics/palette-colors) | Carregar imagens no tamanho exibido e extrair cores da capa em segundo plano. |
| Estado das telas | [ViewModel e StateFlow](https://developer.android.com/topic/architecture/recommendations) | Atualizar a faixa, o progresso e os downloads sem reconstruir a lista inteira a cada segundo. |
| Áudio e controles | [Media3 e ExoPlayer](https://developer.android.com/media/media3/ui/compose) | Conectar o player e o miniplayer à mesma sessão usada pelo Android Auto. |
| Widgets | [Jetpack Glance](https://developer.android.com/develop/ui/compose/glance) | Adaptar os controles ao espaço disponível na tela inicial do Android. |

Para preservar a fluidez, a proposta é carregar só as linhas visíveis e reaproveitar as cores já extraídas de cada capa. O contador de tempo deve atualizar apenas os controles de progresso. A [etapa de desempenho](#6-fluidez-acessibilidade-e-consumo-de-recursos) mede o efeito dessas escolhas.

### Da pasta de músicas ao painel do carro

1. **Escolher a origem.** A pessoa autoriza uma [pasta do celular](https://developer.android.com/training/data-storage/shared/documents-files) ou conecta o Drive e escolhe a pasta **Viagem**. O acesso ao Drive só é solicitado quando a pessoa escolhe essa origem.
2. **Encontrar as músicas.** Um catálogo no celular, mantido com [Room](https://developer.android.com/training/data-storage/room), associa cada faixa à origem e à cópia baixada, se houver. A busca e as listas continuam acessíveis sem consultar o Drive a cada tela.
3. **Preparar a viagem.** O app verifica quais arquivos já estão disponíveis e baixa os restantes na pasta escolhida. O catálogo registra cada download concluído. Uma verificação em segundo plano procura novas faixas nas pastas marcadas.
4. **Ouvir no carro.** Um [serviço de mídia do Android](https://developer.android.com/media/media3/session/serve-content) mantém a fila e a posição. O painel, os widgets e o celular controlam essa mesma reprodução. O player usa a cópia local quando disponível e aplica a opção escolhida para perda de sinal se a próxima faixa depender da internet.

### Arquitetura proposta

| Componente | Responsabilidade |
| --- | --- |
| Reprodução | Um [MediaLibraryService e uma MediaLibrarySession](https://developer.android.com/media/media3/session/serve-content) recebem os comandos e expõem a biblioteca. O ExoPlayer toca o áudio. Só o serviço avança a fila, inclusive durante uma transição. |
| Catálogo e retomada | O Room registra faixas, origens, playlists, histórico e localização das cópias offline. Salva também a fila com a faixa e a posição para restaurar o serviço depois que o sistema o encerrar. |
| Preferências | O [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) guarda tema, tela inicial, atalhos do carro, regras de download e comportamento sem internet. |
| Pastas do celular | O [seletor do Android](https://developer.android.com/training/data-storage/shared/documents-files) solicita leitura nas pastas de origem e escrita no destino escolhido. O app mantém a autorização entre reinicializações quando o provedor permite. |
| Drive | A [autorização do Google](https://developer.android.com/identity/authorization) é solicitada ao conectar a conta. O app mantém o catálogo de cada conta separado e usa o identificador do arquivo para reconhecer a mesma música depois de uma mudança de nome. |
| Transferências | O WorkManager agenda verificações e downloads que podem esperar. Para downloads longos iniciados pela pessoa, usar a [opção de transferência indicada para a versão do Android](https://developer.android.com/develop/background-work/background-tasks/data-transfer-options), com progresso e cancelamento. |

**Como evitar duplicatas.** A playlist guarda o identificador da faixa. Ao tocar, o serviço procura uma cópia local legível antes de buscar o áudio no Drive. Para cada conta, arquivo e versão, as duas regras automáticas compartilham um download. O app registra o endereço da cópia final e a vincula à mesma faixa se a pasta de destino também fizer parte da biblioteca.

**Como proteger os arquivos.** Um download interrompido fica marcado como incompleto até a conferência do arquivo gravado. O app preserva a versão anterior durante a atualização e evita sobrescrever arquivos do usuário. Se perder uma autorização, interrompe apenas as operações que dependem dela e oferece a reconexão no celular.

### Permissão do Google Drive

O [seletor do Google](https://developers.google.com/workspace/drive/picker/guides/desktop-mobile-picker) permite escolher uma pasta. A [permissão por arquivo](https://developers.google.com/workspace/drive/api/guides/api-specific-auth) não garante acesso automático a todas as músicas dentro dela. Também vale testar o seletor do Android se o [provedor oferecer acesso à árvore de pastas](https://developer.android.com/reference/android/provider/DocumentsProvider#isChildDocument(java.lang.String,%20java.lang.String)). O primeiro teste deve cobrir uma faixa existente, uma em subpasta e outra adicionada depois de reiniciar o aparelho.

**Acesso mínimo por padrão.** O piloto usa o seletor de documentos do Android para obter acesso apenas aos arquivos escolhidos. Essa opção funciona quando o Drive está disponível como provedor no seletor. O Ouvira só consulta e baixa os originais. As remoções configuradas no aplicativo se aplicam exclusivamente às cópias locais que ele criou.

**Leitura ampla opcional.** Se o acesso limitado for insuficiente, oferecer a autorização adicional apenas a quem ativar a sincronização automática. A [permissão de leitura ampla](https://developers.google.com/workspace/drive/api/guides/api-specific-auth) `drive.readonly` permite ler e baixar todos os arquivos acessíveis da conta. O app explica esse alcance antes do consentimento e limita a busca e os downloads às pastas escolhidas. Quem recusar pode continuar selecionando músicas manualmente e ouvindo os arquivos do celular.

**Condição para a integração.** Os [termos da API do Drive](https://developers.google.com/workspace/drive/api/terms) incluem a sincronização local dos arquivos da própria pessoa entre os usos previstos para permissões restritas. Confirmar o enquadramento do Ouvira, inclusive para ouvir por streaming, e os requisitos de verificação antes de depender dessa permissão na distribuição.

## Público e distribuição

**Primeira etapa — amigos e familiares.** A distribuição será privada. A proposta é usar o [teste interno do Google Play](https://support.google.com/googleplay/android-developer/answer/9845334?hl=pt-BR), com convites para até 100 pessoas, instalação e atualizações pela loja. Esse canal permite [testar o Android Auto em veículos compatíveis](https://developer.android.com/training/cars/testing).

**Acesso ao Drive.** A proposta é configurar o acesso para contas externas desde o início. Os convites da Play Store e as permissões do Drive são independentes. No [modo de teste da autorização do Google](https://support.google.com/cloud/answer/15549945?hl=pt-BR), o acesso ao Drive expira em sete dias. Antes de um piloto prolongado, avaliar os requisitos para manter a autorização sem reconexão semanal e a distribuição restrita aos convidados.

**Segunda etapa — publicação na Play Store.** Antes de abrir ao público, verificar as permissões do Drive e cumprir a [revisão do Android Auto](https://developer.android.com/training/cars/distribute). Se a conta de desenvolvedor for pessoal e tiver sido criada após 13 de novembro de 2023, o Google exige um [teste fechado com pelo menos 12 pessoas inscritas por 14 dias consecutivos](https://support.google.com/googleplay/android-developer/answer/14151465?hl=pt-BR) antes da solicitação de acesso à produção. O teste interno não conta para esse requisito. O tipo e a data de criação da conta ainda precisam ser verificados.

## Plano de desenvolvimento e testes

A implementação foi aprovada para o piloto privado. O [projeto Android](../../README.md) registra os resultados e as limitações de cada versão. Os testes em veículo, as permissões do Drive e a publicação pública continuam sujeitos às verificações descritas abaixo.

### 1. Primeiro player no celular

Criar o projeto Android em Kotlin e Compose com a identidade do Ouvira. Entregar a seleção de pasta, a lista de faixas, o miniplayer, a tela de reprodução e os controles da tela bloqueada.

**Teste de aceite.** Instalar a primeira versão de desenvolvimento num celular, escolher uma pasta com duas músicas e tocar a primeira em modo avião, sem conta Google. Sair da tela, bloquear o aparelho e avançar pela notificação. Ao voltar, a segunda faixa deve aparecer na posição correta. Reiniciar o aparelho e conferir o acesso à pasta.

### 2. Testes que definem a integração

Usar o player local como base para três testes pequenos. Registrar o que funcionou, as permissões necessárias e qualquer limite que exija rever a arquitetura antes de concluir os recursos dependentes.

| Teste | Como executar | Resultado que define o próximo passo |
| --- | --- | --- |
| Pastas do Drive | Configurar um cliente OAuth de teste e uma conta convidada. Selecionar uma pasta com uma faixa na raiz e outra em subpasta. Reiniciar o celular, adicionar uma terceira faixa pelo Drive e atualizar. | Registrar quais faixas cada [permissão](#permissão-do-google-drive) permite listar e tocar. Se o acesso limitado não alcançar as três, validar a leitura opcional e a seleção manual. Conferir a compatibilidade com as [regras do Drive](https://developers.google.com/workspace/workspace-api-user-data-developer-policy). |
| Início pelo Android Auto | Com o celular bloqueado e a tela do Ouvira fechada, abrir o catálogo pelo [simulador Desktop Head Unit](https://developer.android.com/training/cars/testing), escolher uma música, avançar e reconectar. | O serviço responde sem exigir que a pessoa abra o app. O painel e o celular mostram a mesma faixa. A simples conexão [não dispara o áudio](https://developer.android.com/training/cars/media/enable-playback). |
| Transição entre faixas | A [solicitação de crossfade no Media3](https://github.com/androidx/media/issues/2) segue aberta. Testar a sobreposição com duas faixas locais e depois com uma faixa do Drive em rede lenta. | Verificar se a solução permite ajustar e desligar a transição. Pausar pelo carro deve silenciar os dois áudios e avançar deve trocar de faixa uma única vez. Se o próximo áudio atrasar, deixar o atual terminar normalmente. |

Se uma limitação impedir um requisito, apresentar o caso reproduzível e o impacto antes de alterar o escopo. O desenvolvimento da biblioteca local pode continuar enquanto a integração afetada estiver pendente.

### 3. Biblioteca, busca e fila persistente

Construir o catálogo local com os dois modos de organização, tela inicial configurável, busca, favoritas, histórico, playlists mistas e inteligentes. Ligar as telas à mesma fila editável e salvar a posição de reprodução.

**Teste de aceite.** Buscar “orbita” e encontrar **Em órbita**, alternar a visualização, mudar a ordem da fila e conferir que a faixa atual continua tocando. Reiniciar o aparelho e recuperar a fila, a posição e a tela inicial. Conferir se as playlists inteligentes refletem as músicas ouvidas e as recém-adicionadas.

### 4. Drive, downloads e modo viagem

Concluir o streaming, o cache temporário, o destino escolhido no celular e as regras de sincronização. Automatizar os testes das combinações de regras, das três opções de exclusão e das três respostas à perda de sinal.

- **Destino e integridade.** Baixar por pasta e por reprodução ao mesmo tempo. Verificar uma só cópia da mesma versão e preservar músicas diferentes com nomes iguais. Interromper a transferência, testar falta de espaço, cancelar e tentar de novo. Reiniciar o aparelho e verificar a escrita na pasta escolhida.
- **Permissões e exclusão.** Revogar o acesso ao destino e verificar que os downloads pausam. Recusar ou deixar expirar a autorização do Drive e testar outra conta. Conferir que as pastas locais ainda autorizadas continuam acessíveis. Simular mudança de pasta, perda de acesso e envio à lixeira. Só uma exclusão confirmada pode acionar a regra de remoção da cópia gerenciada pelo app.
- **Viagem.** Preparar uma playlist com 45 de 60 faixas disponíveis. Baixar somente as 15 restantes, identificar qualquer falha e indicar que a lista está pronta apenas com as 60 verificadas. Limpar o cache, reiniciar e reproduzir a lista em modo avião.
- **Sinal instável.** Repetir o [exemplo da fila](#quando-faltar-sinal-na-estrada) nos três modos. Testar várias faixas indisponíveis seguidas e a fila inteira sem conexão. Conferir que a busca por outra música termina, a playlist original permanece intacta e a volta da internet respeita uma pausa manual.

### 5. Controles de áudio, widgets e carro

Finalizar o crossfade ajustável, equalizador, temporizador, letras LRC, widgets e navegação pelo painel. Repetir os testes da etapa 2 com esses recursos juntos.

- **Áudio.** Testar chamadas, [mudanças de foco de áudio](https://developer.android.com/media/optimize/audio-focus) e desconexão de fones Bluetooth. Conferir as bandas disponíveis no [equalizador do aparelho](https://developer.android.com/reference/android/media/audiofx/Equalizer) e preservar a reprodução se o efeito falhar. Avançar na faixa e verificar se a letra acompanha a posição.
- **Controles.** Trocar de faixa pelo volante e conferir capa e título no celular, na notificação e nos widgets em tamanhos diferentes. Encerrar a reprodução pelo temporizador com a tela bloqueada. Voltar à rede ou reconectar o carro não deve desfazer essa pausa.
- **Android Auto.** Verificar no [simulador e em veículo compatível](https://developer.android.com/training/cars/testing) os atalhos na ordem escolhida, os botões do volante, a repetição e o modo aleatório. Com o celular bloqueado, pedir por voz em português uma faixa, um artista e um álbum. Repetir um pedido sem internet e testar a retomada após desconexão.

### 6. Fluidez, acessibilidade e consumo de recursos

Refinar a expansão da capa, o gesto lateral, a resposta tátil e as cores dinâmicas. Conferir os três temas com capas claras, escuras e ausentes, texto ampliado, leitor de tela e animações reduzidas. Todas as ações por gesto também devem estar disponíveis por toque.

**Medição proposta.** Usar uma versão otimizada no mesmo aparelho e repetir os percursos com um catálogo de referência de 5 mil faixas, primeiro sem downloads e depois com uma transferência ativa. Registrar modelo, versão do Android, taxa de atualização e condições de rede para permitir a comparação.

| Percurso | O que registrar |
| --- | --- |
| Abrir o app e tocar uma faixa local | Tempo até a biblioteca responder e intervalo do toque até o início do som. |
| Rolar a lista e expandir e recolher o player | Atrasos dos quadros nos percentis 95 e 99 com [Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics) em Android 12 ou superior. Conferir que a lista preserva a posição. |
| Percorrer muitas capas e ouvir com a tela apagada | Memória do processo, consumo de bateria em intervalos iguais e eventuais interrupções de áudio. Repetir para identificar crescimento contínuo de memória. |

Usar a primeira rodada reproduzível como referência. Investigar regressões, repetir as medições após os ajustes e guardar os resultados com a versão testada. Os 5 mil itens são uma proposta de carga de teste.

### 7. Piloto privado e preparação para publicação

Gerar um APK de teste e um pacote Android App Bundle assinado para o canal privado proposto. Registrar a versão, os aparelhos testados, os resultados no carro e as limitações conhecidas. Separar o que foi verificado no simulador do que foi confirmado no veículo.

**Teste de aceite do piloto.** Com os convites autorizados, validar a instalação e a atualização por amigos e familiares. Cada participante conecta a própria conta, escolhe uma pasta, prepara uma playlist, ouve sem internet e retoma no carro. Verificar se a atualização preserva downloads, playlists e preferências.

**Publicação posterior.** Antes de abrir a distribuição, conferir disponibilidade da marca, política de privacidade, permissões do Google, requisitos da conta de desenvolvedor e revisão do Android Auto conforme a seção [Público e distribuição](#público-e-distribuição). A abertura ao público depende de uma decisão posterior.
