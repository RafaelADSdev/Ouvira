# O que ainda pode melhorar no Ouvira

Levantamento de 28 de dezembro de 2026 para o [planejamento do Ouvira](melhorias-ouvira.md). As 30 ideias são alternativas para discussão. A ordem dentro de cada grupo não indica prioridade.

## Como ler a comparação

Conferi o código do piloto 0.1.9, revisão `91356e2`, e as referências oficiais abaixo. As propostas ampliam recursos existentes ou cobrem funções que não encontrei no aplicativo. Não houve teste com contas, exportações pessoais, aparelho ou veículo.

O esforço é uma estimativa relativa. **Baixo** aproveita diretamente os dados e controles atuais. **Médio** envolve um novo fluxo, regra ou estado persistente. **Alto** envolve mudanças em várias partes do app, novos serviços, permissões ou análise de áudio. São hipóteses de planejamento, sem estimativa de prazo.

## 1. Trazer músicas e playlists

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 01. Playlists do Spotify | Escolher o arquivo JSON exportado e reconstruir as listas próprias no celular. | Funciona offline com o arquivo em mãos. Validar a estrutura com amostras. | Médio |
| 02. Playlists do YouTube Music | Ler a exportação e indicar o que foi identificado. | Se houver apenas IDs, a identificação exige outra fonte ou revisão. | Alto |
| 03. M3U, M3U8 e CSV | Trocar listas com o PC e outros players, incluindo exportação. | Caminhos mudam entre aparelhos. Começar com arquivos locais e colunas definidas. | Médio |
| 04. Faixas pendentes | Guardar a posição de cada música ausente e tentar encontrá-la ao atualizar a biblioteca. | Separar versões ao vivo, remixes e homônimos. Permitir corrigir um vínculo. | Médio |
| 05. Receber links de áudio | Usar Compartilhar no Android, conferir o arquivo e baixar para uma pasta escolhida. | Exige internet e uma fonte que ofereça download autorizado. A qualidade depende do arquivo oferecido. | Médio |

## 2. Viagem e Android Auto

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 06. Sempre offline | Marcar uma playlist uma vez e baixar as novas faixas disponíveis no Drive. | Aplicar a preferência de rede. Desmarcar não apaga arquivos. | Médio |
| 07. Conferir antes de sair | Ver horas reproduzíveis sem sinal, espaço necessário, arquivos ausentes e cópias desatualizadas. | Verificar se cada cópia ainda abre. Sinalizar tamanho ou duração desconhecidos. | Médio |
| 08. Mix por duração | Pedir quatro horas de estrada com favoritos e músicas pouco ouvidas, só entre arquivos locais. | Mostrar a duração realmente disponível quando a biblioteca for pequena. | Médio |
| 09. Preparar as próximas faixas | Guardar temporariamente as próximas músicas da fila antes de entrar em área sem sinal. | Impor limites de dados, espaço e bateria. Manter o cache separado das cópias permanentes. | Alto |
| 10. Atalhos de viagem | Abrir uma coleção só com viagens prontas e outra com faixas puladas por falta de rede. | Configurar no telefone e validar os comandos no Android Auto. | Médio |

## 3. Descobrir músicas na própria coleção

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 11. Redescobertas | Mostrar antigas favoritas sem reprodução há 90 dias. | Usa o histórico local. Separar as que nunca tocaram. | Baixo |
| 12. Aleatório com memória | Evitar músicas recentes e o mesmo artista em sequência. | Relaxar as regras quando faltarem opções. | Médio |
| 13. Playlists por regras | Combinar filtros como pasta, artista, favorita, offline e última reprodução. | Atualizar o resultado conforme a biblioteca muda. | Médio |
| 14. Rádio da faixa | Escolher uma música e continuar com artistas e álbuns relacionados da coleção. | Começar pelos dados locais. Sem análise de áudio, não prometer semelhança sonora. | Médio |
| 15. Mix do momento | Montar uma seleção para manhã, tarde ou noite com base no que a pessoa costuma ouvir. | Com pouco histórico, oferecer uma seleção geral. Processamento local. | Médio |

## 4. Organizar e preservar a biblioteca

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 16. Backup portátil | Exportar playlists, favoritas, histórico, preferências e referências de capas. Restaurar com prévia. | Excluir credenciais. Religar pastas e arquivos no novo aparelho. As músicas ficam separadas. | Alto |
| 17. Corrigir informações em lote | Corrigir artista, álbum ou título para várias faixas só no catálogo do Ouvira. | Manter correções após nova leitura dos arquivos e permitir desfazer. | Médio |
| 18. Revisar duplicatas | Ouvir duas versões e escolher a preferida sem excluir os originais. | A conferência deve complementar o agrupamento atual de cópias confirmadas. | Médio |
| 19. Saúde da biblioteca | Localizar faixas sem capa, sem artista ou com pasta inacessível e orientar a correção. | Sem conexão ou permissão, indicar estado desconhecido em vez de arquivo perdido. | Médio |
| 20. Pastas de playlists | Agrupar listas em Trabalho, Viagens e Família e fixar as favoritas no topo. | Preservar os atalhos e a ordem das faixas. | Médio |

## 5. Ouvir e controlar o som

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 21. Filas independentes | Alternar entre as filas do carro, de casa e da academia, cada uma com sua posição. | Hoje há uma retomada principal. Definir a fila ativa para widget e carro. | Médio |
| 22. Volume uniforme | Usar as informações ReplayGain disponíveis para reduzir saltos de volume entre faixas. | Algumas músicas não têm esses dados. Analisar o áudio seria outra etapa. | Médio |
| 23. Som por saída | Lembrar uma curva de equalização para o alto-falante, outra para fones e outra para Bluetooth. | Testar troca de saída e disponibilidade de efeitos em aparelhos diferentes. | Médio |
| 24. Ajuste de letras | Adiantar ou atrasar o arquivo de letra em milissegundos e guardar a correção por faixa. | Aproveitar o leitor de letras atual sem editar o original. | Baixo |
| 25. Repetir trecho | Marcar início e fim de um trecho para estudar uma música ou ensaiar. | Testar a interação com crossfade, busca e troca de faixa. | Médio |

## 6. Outros aparelhos, serviços e pessoas

| Ideia | Experiência proposta | Limite ou dependência | Esforço |
|---|---|---|---|
| 26. Biblioteca do PC | Acessar uma coleção compartilhada na rede doméstica, por exemplo via SMB ou WebDAV. | Começar por um protocolo, com acesso somente para leitura e credenciais protegidas. | Alto |
| 27. Ouvir na TV | Transmitir para caixas e TVs compatíveis com Google Cast. | O receptor precisa acessar o áudio. Validar arquivos locais e Drive privado separadamente. | Alto |
| 28. Identificar o que está tocando | Reconhecer uma música ambiente e verificar se já existe no Ouvira. | Microfone, catálogo externo e gestão de credenciais. Avaliar a compatibilidade com o app sem servidor. | Alto |
| 29. Playlist entre amigos | Compartilhar um arquivo com nomes e artistas. Cada amigo encontra as músicas na própria coleção. | Reaproveita o importador. Evitar caminhos privados, contas e envio dos áudios. | Médio |
| 30. Sincronizar playlists externas | Comparar mudanças da lista original e aprovar inclusões ou remoções em uma prévia. | Exige autorização, políticas compatíveis, identificação estável e regras para edições locais. | Alto |

## O que outros players ensinam

| Referência | Recurso documentado | Adaptação para o Ouvira |
|---|---|---|
| [Musicolet](https://krosbits.in/musicolet/) | Filas independentes e edição de informações em lote. | Preservar a posição de cada fila e manter as correções mesmo depois de sincronizar o Drive. |
| [Symfonium](https://docs.symfonium.app/wiki/other/smart-playlists/) | Playlists atualizadas por regras e [gestão do cache offline](https://docs.symfonium.app/wiki/other/offline-media-cache-downloads-rolling-cache-playback-cache-automatic-cache-and-more/). | Criar uma lista como “favoritas que não ouço há 90 dias” e preparar cópias para a viagem. |
| [Plexamp](https://www.plex.tv/plexamp/) | Rádio por faixa ou álbum e Guest DJ. | Começar com sugestões explicáveis da própria coleção. Análise de semelhança sonora exigiria trabalho adicional. |
| [Poweramp](https://forum.powerampapp.com/topic/28176-replay-gain/) | Uso de ReplayGain para ajustar o volume conforme a faixa ou o álbum. | Testar o volume no carro, inclusive nas transições entre gravações de épocas diferentes. |
| [YouTube Music](https://support.google.com/youtubemusic/answer/6313535?hl=pt-BR) | Seleção automatizada para escuta sem conexão. | Oferecer uma seleção pessoal limitada pelo espaço escolhido e composta pelos arquivos da pessoa. |

## O que pode vir de cada serviço

**Spotify.** O [arquivo de dados da conta](https://support.spotify.com/us/article/understanding-your-data/) descreve playlists, músicas, artistas e álbuns. A primeira prova seria escolher só o arquivo de playlists e comparar os dados localmente. Uma atualização automática exigiria outra solução.

A [atualização de dezembro de 2026](https://developer.spotify.com/personal/documentation/web-api/references/changes/december-2026) esclarece que a API pode ler playlists de outros usuários conforme a visibilidade. A [política de transferência](https://developer.spotify.com/personal/documentation/policy) restringe o que pode ser transferido e integrado. A exceção para dados pessoais e metadados de playlists próprias não garante autorização para sincronizar qualquer link em um player híbrido. O [nível Personal](https://developer.spotify.com/personal/documentation/web-api/concepts/access-tiers) exige Premium do dono do app e permite até cinco outros usuários adicionados. O nível Business exige empresa registrada, verificação e aprovação.

**YouTube Music.** O Google explica como [copiar playlists](https://support.google.com/accounts/answer/14792019?hl=pt-BR). O [esquema de portabilidade](https://developers.google.com/data-portability/schema-reference/youtube) documenta itens com ID de vídeo e data. Conferir uma exportação real antes de assumir que há título, artista e ordem suficientes. A [API do YouTube](https://developers.google.com/youtube/data/reference/rest/v3/playlistItems/list) permite ler itens de listas acessíveis, com autorização para privadas. Ainda seria necessário validar quais listas do YouTube Music aparecem, além das regras de armazenamento e atualização.

**Downloads.** O [Spotify](https://developer.spotify.com/business/documentation/web-api/reference/get-playlists-items) restringe a extração de arquivos. As [políticas do YouTube](https://developers.google.com/youtube/terms/developer-policies/) restringem separar o áudio e guardar cópias sem autorização. A [Google Play](https://support.google.com/googleplay/android-developer/answer/9888072?hl=pt-BR) também restringe apps que incentivam cópias sem permissão. O fluxo viável para avaliar é receber um link HTTPS direto de uma fonte autorizada, verificar o tipo e o tamanho, pedir confirmação e só mostrar o arquivo depois de concluir o download.

**Drive e outros aparelhos.** O acesso atual ao Drive é de leitura. Para enviar backup automaticamente pela API, avaliar uma [permissão de gravação limitada](https://developers.google.com/workspace/drive/api/guides/api-specific-auth). Uma alternativa manual é criar um documento pelo [seletor do Android](https://developer.android.com/guide/topics/providers/document-provider) em um destino gravável. [Media3 Cast](https://developer.android.com/media/media3/cast) e [ShazamKit para Android](https://developer.apple.com/shazamkit/) são caminhos de pesquisa para TV e identificação musical.
