# Orquestração do Ouvira 0.2.0

O objetivo é desenvolver as quatro frentes em paralelo e testar uma versão integrada. A [visão do ecossistema](melhorias-ouvira.md) reúne as decisões de produto. Este documento propõe como distribuir o trabalho entre cinco agentes e verificar se as partes funcionam juntas.

A implementação local foi aprovada a partir da revisão `91356e2` do piloto Android 0.1.9. As quatro frentes começaram em cópias isoladas, com integração no projeto principal. A dificuldade estima dependências e risco de regressão no Ouvira.

## Responsabilidades

| Responsável solicitado | Dificuldade inicial → total | Responsabilidade e primeira evidência |
|---|---|---|
| `codex/gpt-6.3-astra` | Muito alta → muito alta | Coordenar a integração. Preservar a biblioteca do piloto na migração, isolar perfis, integrar os componentes no Android e validar o conjunto. |
| `claudeAgent/claude-opus-5-6` | Média → muito alta | Contas, perfis, grupos, permissões, sincronização e Modo Festa. Primeiro, dois perfis fictícios com acessos diferentes à mesma playlist. |
| `antigravity/gemini-4-neon` | Alta → muito alta | Windows, Web, Android TV/Google TV e Ouvira Connect. Primeiro, o navegador toca de forma independente e o Android controla a sessão pareada. |
| `codex/gpt-6.2-sol` | Média a alta → alta | Importação, organização, downloads autorizados, backup e Modo Viagem. Primeiro, uma playlist importada preserva a ordem e indica pendências. |
| `antigravity/gemini-helium` | Média → alta | DJ, recomendações, rádio, letras, áudio e reconhecimento musical. Primeiro, sugestões locais reproduzíveis por perfil, inclusive sem rede. |

O catálogo do T3 ofereceu os cinco identificadores. Nesta análise, o Antigravity informou execução de `gemini-4-neon-high` e `gemini-helium-high` para os dois identificadores solicitados. Manter os identificadores pedidos nas próximas delegações e informar divergências. Se um provedor não estiver disponível, preservar as demais frentes e informar qual ficou pendente.

## Esforço por agente

**Configuração escolhida para as próximas execuções do Ouvira.** Usar os valores explícitos abaixo em cada delegação do T3. O esforço do coordenador foi conferido na sessão atual. A análise anterior terminou antes desta escolha.

| Modelo | Campo do T3 | Valor |
|---|---|---|
| `codex/gpt-6.3-astra` | `reasoningEffort` | `high` |
| `claudeAgent/claude-opus-5-6` | `effort` | `medium` |
| `antigravity/gemini-4-neon` | `thought_level` | `high` |
| `antigravity/gemini-helium` | `thought_level` | `high` |
| `codex/gpt-6.2-sol` | `reasoningEffort` | `high` |

O catálogo aceita os cinco ajustes. O Sol tem padrão `low`, portanto precisa receber `high` explicitamente. Conferir os valores informados pelo provedor ao delegar. Esta escolha vale para o Ouvira e não muda os padrões gerais do T3.

## Como trabalhar ao mesmo tempo

**Partida comum.** Astra identifica a revisão de base, verifica o estado dos testes existentes e define com os quatro responsáveis os dados que cada parte fornece e recebe. Em paralelo, os quatro já podem preparar seus cenários de teste com dados fictícios. A primeira rodada serve para encontrar incompatibilidades cedo.

**Espaços de trabalho.** Proposta de uma cópia de trabalho Git isolada por frente, criada pelo T3 a partir da mesma revisão. Os agentes precisam receber as decisões e os exemplos no pedido, pois arquivos locais sem commit não seguem para a cópia. Registrar os testes de cada frente e integrar mudanças pequenas no checkout do coordenador. Preservar alterações prévias. Nenhuma publicação faz parte da orquestração.

**Edição exclusiva.** Hoje o [projeto Gradle](../../settings.gradle) tem apenas o módulo Android. Os diretórios abaixo são propostas para novas partes do código. Os quatro agentes escrevem em áreas distintas, com testes próprios. Uma mudança necessária em um arquivo compartilhado é encaminhada ao responsável.

| Responsável | Área de edição proposta |
|---|---|
| Astra | Contratos comuns, Gradle, manifesto, banco Room e esquemas, navegação, telas compartilhadas, serviço de reprodução, Android Auto, widget e integração final. Inclui `Catalog.kt`, `MainActivity.kt`, `MusicService.kt`, `LibraryIndex.kt`, `Transfers.kt` e a integração OAuth existente. |
| Opus | Pacotes próprios de contas, grupos, regras de acesso, colaboração, convites e regras da festa. Fornece a decisão de acesso consumida pelas outras frentes. |
| Neon | Clientes Windows e Web, interface dedicada para Android TV/Google TV, transporte e mensagens do Connect, pareamento e controle de sessões. Usa a identidade e as permissões fornecidas pelo Opus. Astra integra Gradle, manifesto e serviço Android compartilhado. |
| Sol | Importadores, correspondência e revisão de faixas, organização, backup, central de downloads e preparação de viagem. Integra a fila existente via Astra. |
| Helium | Seleção de músicas, rádio, preferências de áudio, sincronização de letras e adaptador de reconhecimento. Fornece sugestões e ajustes ao player via Astra. |

## Acordos antes de unir as partes

| Dados | Regra de integração |
|---|---|
| Conta e perfil | Opus coordena Google, Microsoft, e-mail, perfis familiares e visitante sem cadastro. Prepara o suporte à Apple com ativação posterior. Neon mantém essa opção oculta e integra o QR Code de entrada no computador e na TV. Astra valida o piloto sem credenciais da Apple, preserva o acesso local e mantém separada a autorização do Drive. Sol e Helium recebem o perfil ativo sem depender do método de login. |
| Música e playlist | Diferenciar a gravação, a cópia de uma fonte e a ocorrência na lista. A sequência A, B, A precisa sobreviver à importação, ao backup e à transferência. Os clientes não recebem caminhos privados, e-mails embutidos em identificadores ou credenciais do Drive. |
| Armazenamento | Identificar a conexão, o arquivo, a revisão e as operações permitidas por fonte. Usar referências estáveis. Não sincronizar senhas, tokens, caminhos locais ou endereços temporários em playlists, no histórico ou nos comandos do Connect. |
| Perfil e grupo | O pedido identifica perfil, organização, grupo ou equipe, origem, playlist, faixa e ação quando aplicáveis. O servidor verifica o vínculo, a hierarquia e os cargos vigentes. A resposta indica se a ação foi liberada, bloqueada ou depende de aprovação, com motivo e validade. Avaliar a origem antes de agrupar cópias. Revalidar ações pendentes antes de executar. |
| Planos e benefícios | Para cada recurso, registrar o plano, o grupo de origem, o alcance na conta pessoal, a regra de acúmulo, o valor e a validade. Retornar o limite efetivo e suas parcelas para o contexto consultado. Separar essa resposta da permissão sobre a música. Um plano não concede acesso a uma faixa bloqueada. Preservar o modo visitante sem conexão. |
| Sessão e comando | Distinguir aparelho, perfil e fila. Cada comando tem destino, identificador e validade. Um comando reenviado pela rede móvel não avança duas faixas. A transferência mantém a origem tocando se o destino não puder abrir a gravação. |
| Histórico e sugestões | Distinguir sessão, sala, reprodução e participação de perfil. Deduplicar intervalos reenviados e saídas sincronizadas. Aplicar separadamente as escolhas de histórico, rankings e recomendações. Filtrar sugestões por acesso e disponibilidade. |

## Entregas paralelas e integração

As colunas são pontos de verificação da mesma atualização. A primeira demonstração de cada frente não esgota o escopo escolhido.

| Frente | Primeira demonstração | Integração e validação completa |
|---|---|---|
| Biblioteca | Importar uma lista própria por arquivo compatível. Exibir correspondências, repetições, ambiguidades e ausências. | Validar amostras Spotify e YouTube Music, tratar itens sem metadados, organizar a coleção, centralizar downloads autorizados, restaurar backup e conferir disponibilidade até a volta da viagem. |
| Contas e grupos | Testar regras com perfis fictícios, uma faixa bloqueada e uma exceção individual. | Autenticação real, sincronização e isolamento, grupos configuráveis, aprovação, permissões e cinco prazos. Integrar a festa ao Connect e validar revogação. |
| Multiplataforma | Player Web e controle pelo Android com duas filas independentes. Iniciar clientes Windows e Android TV sobre os mesmos contratos. | Validar Windows instalado, navegador e Android TV/Google TV com controle remoto, rede local sem internet, troca de rede e transferência. |
| Experiência musical | Redescobertas, aleatório com memória, mix por horário, rádio por artista ou álbum e ajuste de letras. | Testar personalização, equalização por saída, ajustes de volume e crossfade. Validar reconhecimento com microfone e provedor autorizado. Relatar separadamente o que depender de credenciais ou aparelho. |
| Coordenação | Provar que a atualização a partir do [esquema 2](../../app/schemas/app.ouvira.LibraryDb/2.json) conserva os dados no perfil inicial. | Reunir os quatro fluxos, verificar migrações, permissões, consumo de rede e regressões. Não declarar integrações reais com base apenas em simulações. |

### Central de integração musical nas quatro frentes

Seguir a [matriz por serviço](melhorias-ouvira.md#possibilidades-por-serviço). Preparar os sete conectores com capacidades independentes para importar arquivos, reconhecer links, ler listas, criar, adicionar, remover, reordenar e registrar escutas. Habilitar somente as ações verificadas para o serviço e a conta. Registrar separadamente o que foi simulado, testado com arquivos e confirmado por API autorizada.

- Astra coordena os identificadores de gravação, origem e ocorrência, a última versão confirmada, a recuperação de falhas parciais e a entrada por seletor ou compartilhamento Android.
- Sol prepara os leitores de M3U, M3U8, CSV, JSON e XML, a comparação de bibliotecas e as migrações permitidas. Testa codificação, campos ausentes, versões ambíguas, duplicatas e reimportação.
- Opus separa o login Ouvira das autorizações por serviço e perfil. Verifica leitura e escrita, revogação, retenção permitida e restrições de uso por público e finalidade.
- Neon prepara a área de integrações Web e Windows, a comparação antes/depois e a revisão de conflitos. Exibe o serviço original e a opção de arquivo quando um link não puder ser consultado.
- Helium auxilia a correspondência com metadados permitidos e indica por que um resultado é incerto. Testa o registro opcional de escutas no Last.fm sem duplicar reproduções sincronizadas. Não enviar dados de provedores à IA sem autorização para essa finalidade.

**Aceite proposto.** Importar uma lista com repetição intencional, faixa sem título, gravação ao vivo e item ausente. Associar manualmente uma faixa e importar o mesmo arquivo de novo. Confirmar ordem, repetições e associações sem criar duplicatas extras. Simular duas edições concorrentes, revogação durante a leitura e falha parcial de escrita. Verificar que nenhuma remoção é inferida da falha, que a retomada não duplica itens e que o arquivo de áudio original fica intacto.

### Busca, recuperação e downloads nas quatro frentes

Seguir a [central de busca, recuperação e downloads](melhorias-ouvira.md#central-universal-de-busca-recuperação-e-downloads). Diferenciar o estado da correspondência, a disponibilidade da fonte e o progresso da transferência. Uma associação confirmada não significa que a faixa já funciona offline.

- Astra integra o compartilhamento de links no Android, a fila persistente e a atualização das referências após reorganizar uma pasta. Preserva os downloads automáticos existentes e separa permissões de leitura e escrita.
- Sol cuida de pendências, monitoramento de pastas, recuperação por gravação, downloads em lote, conversão de arquivos pessoais e organização por artista e álbum. Evita baixar duas vezes a mesma cópia solicitada pelo mesmo perfil e contexto.
- Opus confere permissões por arquivo e ação antes de mostrar resultados privados e antes de iniciar ou concluir uma transferência. Cobre origem revogada, conteúdo bloqueado e destino sem autorização.
- Neon entrega a busca e a fila no Windows e na Web. Informa quais funções de monitoramento, conversão e retomada estão disponíveis em cada cliente. Permite abrir a origem quando só existir a referência.
- Helium auxilia o reconhecimento de versões, as sugestões de metadados e as capas. Mantém a revisão humana em casos incertos e não substitui correções confirmadas.

**Aceite proposto.** Importar A, B, A e C com arquivos próprios de teste. Encontrar só a versão ao vivo de B e manter a pendência. Adicionar a versão confirmada a uma pasta monitorada, atualizar a lista e conferir a ordem original. Simular interrupção no download de C e repetir apenas a tarefa incompleta. Conferir duas ocorrências de A e uma única cópia física no mesmo contexto. Testar um link que devolve uma página em vez de áudio. Converter uma cópia pessoal, revisar metadados, organizar em pastas e verificar que o original e as referências foram preservados.

### Fontes de áudio nas quatro frentes

Seguir a [escolha de armazenamento pessoal e dos grupos](melhorias-ouvira.md#armazenamento-pessoal-e-dos-grupos). Proposta de execução paralela com um contrato comum de leitura, envio e disponibilidade. Validar cada integração real antes de anunciá-la como disponível.

- Astra integra o contrato comum ao Android e coordena o armazenamento de objetos do Ouvira fora da VPS de controle. Simular o serviço até definir infraestrutura e custos.
- Sol implementa o acesso às fontes locais, Google Drive, OneDrive, Dropbox e WebDAV para NAS ou servidor doméstico. Registra capacidades por conexão, trata autorização vencida e testa cota insuficiente sem duplicar envios.
- Neon cuida do computador como servidor, do pareamento e do acesso por Windows e Web. Testa rede local sem internet, rede externa, suspensão e retomada. Confirma que o destino consegue tocar antes de transferir a sessão.
- Opus valida cada operação por conta, grupo, origem e arquivo. Diferencia a pessoa que envia, a conta que consome espaço e os destinatários. Testa revogação e aprovações sem divulgar credenciais.
- Helium respeita as fontes disponíveis em cada aparelho e evita sugerir faixas inacessíveis no modo offline.

Para cada fonte, registrar o que foi simulado, o que foi testado com contas ou equipamentos reais e o que depende de autorização externa. Verificar reprodução, avanço para outra posição, download permitido, recusa de escrita, desconexão e recuperação. Nenhum desses testes autoriza copiar bibliotecas reais para outro serviço.

### Distribuição e recuperação nas quatro frentes

Seguir as [cinco modalidades de armazenamento](melhorias-ouvira.md#distribuição-redundância-e-recuperação). Primeiro simular o plano de distribuição com arquivos fictícios, inclusive quando a meta de cópias for impossível. Mostrar a cobertura por arquivo e por destino antes de gravar.

- Astra coordena o registro de tarefas e versões. Identificar cada operação por origem, revisão, destino e finalidade. Impedir que duas tentativas reservem o mesmo espaço ou contem a mesma cópia duas vezes. Distinguir espelho, backup e cópia offline.
- Sol calcula a distribuição e executa as transferências, o espelhamento e a restauração. Ampliar a [verificação de downloads](../../app/src/main/java/app/ouvira/Transfers.kt) para cada destino. Contar como íntegra apenas a cópia verificada. Se não for possível conferir, mostrar a pendência.
- Opus verifica a permissão específica para replicar, restaurar ou excluir, além da leitura e da escrita no destino. Testar revogação durante uma tarefa e impedir que o histórico recupere acesso vencido.
- Neon coordena o executor no computador e apresenta progresso, cobertura, conflitos e retomada no Windows e na Web. Testar desligamento no meio da cópia e reconexão sem duplicidade.
- Helium seleciona apenas versões acessíveis para reprodução e recomendações. Uma cópia de segurança adicional não duplica sugestões nem estatísticas.

**Aceite conjunto.** Distribuir seis arquivos fictícios de mesmo tamanho entre duas contas e pedir uma segunda cópia de cada um em um NAS com espaço para três. Verificar que apenas três dos seis estão protegidos. Simular interrupção, corrupção de uma cópia e perda de acesso sem apagar originais. Ampliar o espaço simulado, completar e verificar as seis cópias. Restaurar uma versão anterior e a playlist com repetições. Conferir que apagar uma faixa no espelho não elimina o histórico de backup.

### Perfis, controle parental e ambientes nas quatro frentes

Seguir a [decisão sobre perfis e ambientes](melhorias-ouvira.md#perfis-pessoais-controle-parental-e-ambientes). Identificar conta, perfil, sessão, aparelho e ambiente separadamente. Um ambiente não autoriza ações em nome de outro perfil.

- Astra separa a [retomada hoje compartilhada](../../app/src/main/java/app/ouvira/Catalog.kt) por perfil e sessão, preservando o piloto no perfil inicial. No [serviço de reprodução](../../app/src/main/java/app/ouvira/MusicService.kt), validar volume nos dois players do crossfade, inclusive ao cancelar a transição e trocar a saída. Conferir também widget e Android Auto.
- Opus define os vínculos entre responsáveis e dependentes, o desbloqueio do perfil, regras de horário e aprovações com validade. Testa a troca para visitante e as restrições vigentes sem rede.
- Neon integra seleção de contas e perfis, QR Code e ambientes no Windows e na Web. Testa o controle remoto contra as regras do destino e verifica que mudar de perfil não deixa a sessão anterior acessível.
- Sol registra classificação e procedência quando disponíveis. Preserva o estado sem classificação em importações, downloads e restaurações. Uma versão editada e uma explícita da mesma música não herdam a classificação uma da outra.
- Helium aplica os filtros antes de sugerir músicas. Integra os ajustes de ambiente e confirma que mudar de fone não mistura estatísticas nem aumenta o volume além do limite configurado.

### Classificação de conteúdo nas quatro frentes

Aplicar as [quatro políticas com IA opcional](melhorias-ouvira.md#classificação-assistida-por-ia). Testar primeiro com sugestões simuladas e registrar separadamente a futura avaliação do modelo real.

- Astra mantém separados o sinal da fonte, a sugestão automática e a decisão do responsável. Verifica o mesmo resultado no player, no Android Auto, no widget e na retomada offline.
- Opus resolve a regra por perfil, faixa etária e versão da gravação. Valida permissões para consultar relatórios e aprovar exceções. Testa listas conflitantes e tentativas de alteração por um perfil infantil.
- Neon apresenta a fila de revisão, a origem da classificação, as incertezas e o efeito de cada decisão. Testa uma solicitação remota bloqueada pelo perfil do destino.
- Sol diferencia áudio, revisão do arquivo, letra associada e procedência dos metadados. Testa importação sem letra, letra trocada e versões editada e explícita da mesma gravação.
- Helium prepara a análise opcional das letras e metadados. Permite resultado inconclusivo e aplica a decisão do perfil no DJ e nas recomendações. Medir separadamente liberações indevidas, bloqueios indevidos e casos inconclusivos com material autorizado e revisado.

### Organizações nas quatro frentes

Usar o [cenário do Coral e da Banda](melhorias-ouvira.md#organizações-equipes-e-subgrupos) como teste comum. Manter os grupos simples e os perfis pessoais utilizáveis sem criar uma organização.

- Astra coordena os identificadores de organização e equipe, a migração e a integração no Android. Confere se mudar de equipe invalida dados de acesso anteriores sem alterar a fila pessoal.
- Opus implementa cargos múltiplos, delegação limitada, validade, herança, exceções, aprovações e auditoria. Impede ciclos na hierarquia. Testa uma regra herdada mais restritiva, um pedido pendente após vencimento de cargo e uma tentativa de conceder poderes fora da equipe.
- Neon apresenta a árvore de equipes, os modelos de cargos e a prévia de permissões efetivas no painel Web. Verifica se a revogação vale também para controles e festas em andamento.
- Sol valida acesso por origem nas buscas, downloads, backups e restaurações. Uma gravação presente nas duas equipes não estende a exceção de uma equipe à outra.
- Helium filtra sugestões e histórico por perfil e biblioteca autorizada. Testa que títulos e capas de uma equipe privada não aparecem para participantes de outra.

### Modelo híbrido nas quatro frentes

Aplicar o [modelo de planos, licenças e benefícios](melhorias-ouvira.md#planos-licenças-e-benefícios) com cobranças desligadas durante o desenvolvimento. Os testes comerciais usam ofertas fictícias. Não solicitar cartão nem depender de credenciais de pagamento.

- Astra coordena o contrato de benefícios, as versões de configuração e o desligamento global de cobranças. Verifica que o piloto gratuito não exibe telas de compra e permite reverter alterações.
- Opus calcula os benefícios por recurso, plano e grupo. Valida no servidor a permissão para editar ofertas e registra as alterações. Testa dois grupos com alcances diferentes, a soma de adicionais sem duplicação após reconexão e a saída de um grupo sem afetar benefícios independentes.
- Neon integra ao painel Web a configuração de compartilhamento, alcance e acúmulo por recurso. Mostra uma prévia do limite dentro do grupo e na conta pessoal antes de salvar. Diferencia os limites de aparelhos e convidados das permissões de cada música.
- Sol testa a revalidação de um download agendado após uma mudança de plano e preserva os arquivos pessoais. Helium confere que o DJ e os recursos locais do piloto funcionam sem consultar serviços de cobrança.

Antes da ativação comercial, definir ofertas, preços, canais de venda e integração de pagamento. Ensaiar em ambiente de teste renovação, cancelamento, vencimento, restauração de compra e recebimento repetido da mesma confirmação.

### Festas e eventos nas quatro frentes

Seguir o [Modo Festa e eventos](melhorias-ouvira.md#modo-festa-e-eventos). Distinguir evento, sala, fila, aparelho de reprodução, controlador e participante. Validar primeiro uma sala com pedidos pelo navegador. Testar em seguida duas salas simultâneas e vários aparelhos na mesma sala.

- Astra integra as sessões ao [player Android](../../app/src/main/java/app/ouvira/MusicService.kt). Preserva as filas pessoais e coordena a medição da diferença entre as saídas de áudio no início, após dez minutos, depois de uma pausa e na reconexão. Separar esse resultado da latência dos comandos.
- Opus cuida de agendamento, convites temporários, múltiplos DJs, moderação, regras de cada sala e votos. Testa dois DJs alterando a mesma fila, reenvio do mesmo voto e expiração de convites. Mantém as quatro modalidades configuráveis.
- Neon implementa a participação pelo navegador, o telão, as reações e o transporte do Connect. Testa o QR Code no celular, a sala errada, a perda de conexão de um controlador e a entrada tardia de um aparelho na reprodução sincronizada.
- Sol confere o repertório por destino, a versão da gravação e a validade das cópias antes do evento. Testa uma faixa indisponível em um dos aparelhos sem liberar acesso à fonte privada.
- Helium implementa sugestões opcionais, regras de repetição e a fila de cantores com letras sincronizadas. Testa ausência de letra e de versão instrumental, filtros de conteúdo e funcionamento da festa sem IA.

### Contingência nas quatro frentes

Seguir a [política de contingência dos eventos](melhorias-ouvira.md#contingência-e-recuperação-de-eventos). Tratar separadamente a queda da internet, a saída do controlador e a falha do aparelho que mantém a sessão.

- Astra preserva a fila por sala, a versão confirmada, a faixa, a posição e o responsável vigente. Propõe uma autorização de controle com validade e versão por sala. Rejeitar comandos de uma administração anterior. Testar reinício e retomada sem estender prazos.
- Opus verifica delegação, encerramento e validade por origem. Ao sincronizar, validar a votação aberta e impedir contagem repetida por participante e proposta. Testar revogação durante a desconexão.
- Neon implementa a troca de controle e a recuperação pela rede local. Se não for possível confirmar um único responsável, indicar a situação e não promover dois anfitriões. Mostrar votos pendentes, aceitos e recusados após o retorno.
- Sol confere e prepara cópias autorizadas no principal e no reserva. Simular espaço insuficiente, arquivo exclusivo de um aparelho e validade menor que a duração da festa.
- Helium recalcula as sugestões com o repertório disponível e mantém o karaokê local quando houver letra e áudio. Retirar da seleção as faixas que vencerem durante o evento.

**Ensaio.** Cortar apenas a internet, registrar um voto e desligar o celular do anfitrião. Depois, simular falha do aparelho principal e confirmar a retomada pelo reserva. Em teste separado, dividir a rede, tentar transferir o controle dos dois lados e reunir a sala. Verificar uma única administração, nenhuma duplicação de votos, descarte de comandos atrasados e cumprimento dos prazos mesmo com reinício. Repetir com o evento encerrado durante a queda.

### Estatísticas e Replay nas quatro frentes

Seguir a [central de estatísticas](melhorias-ouvira.md#central-de-estatísticas-replay-e-análises-inteligentes). Preservar o funcionamento local de Minha escuta. Usar intervalos fictícios e horários conhecidos para validar os resultados sem coletar dados pessoais reais.

- Astra preserva os totais anteriores no perfil inicial e amplia os [testes de escuta](../../app/src/test/java/app/ouvira/ListeningTest.kt) para troca de perfil, meia-noite, pausa, avanço, crossfade, transferência e reconexão. Separar a linha do tempo da sala das contribuições individuais.
- Opus aplica as quatro modalidades de atribuição da escuta coletiva. Verifica se administradores sem autorização, perfis infantis e convidados anônimos permanecem fora das consultas individuais e rankings indevidos.
- Neon exibe as visões pessoal, familiar, de grupo e de evento nos clientes Web e Windows. Diferencia tempo da festa, tempo por sala, participação e votos. Confere a prévia antes do compartilhamento.
- Sol conserva a identidade da gravação entre fontes e registra gênero quando disponível. Testa mudança de origem, ausência de gênero e repetições intencionais de uma música.
- Helium amplia as retrospectivas e comparações. Testa que excluir uma festa das recomendações mantém o resultado pessoal inalterado mesmo quando o perfil a inclui no Replay. As análises opcionais devem usar apenas os números calculados e os dados autorizados.

**Aceite proposto.** Reproduzir quatro minutos em três saídas sincronizadas. Um participante identificado entra no segundo minuto, aceita incluir a sessão no Replay e recusa recomendações e ranking. Outro permanece anônimo. Reenviar os registros após queda. Esperar quatro minutos na sala, dois no perfil identificado, nenhum histórico pessoal para o anônimo e nenhum efeito no DJ pessoal. Repetir com dois registros simultâneos de salas independentes.

### Sessões e filas nas quatro frentes

Seguir a [central de sessões e filas](melhorias-ouvira.md#central-de-sessões-e-filas-inteligentes). Separar a versão da fila, a ocorrência em reprodução, a posição e o destino do áudio. Distinguir edições persistentes de comandos temporários. Cada transferência tem um identificador para consultar o resultado e evitar que uma tentativa repetida faça duas trocas.

- Astra migra o [registro único de retomada](../../app/src/main/java/app/ouvira/Catalog.kt) para a sessão inicial, preservando ordem, posição, repetição e aleatório. Atualiza a gravação no serviço e a [restauração no Android Auto](../../app/src/main/java/app/ouvira/MediaCatalog.kt) para consultar a sessão do perfil e aparelho corretos.
- Opus valida acesso a filas pessoais e compartilhadas, confirmações em aparelhos ocupados e permissões após reconexão. Uma restauração não recupera acesso revogado.
- Neon apresenta sessões ativas, salvas e anteriores, prévia de transferência, diferenças e conflitos. Distingue destino aguardando interação, pronto, tocando e indisponível. Testa perda da confirmação e reenvio da mesma operação.
- Sol preserva ocorrências repetidas, mescla edições compatíveis e mantém versões divergentes recuperáveis. Verifica que as filas convergem independentemente da ordem de chegada das mesmas operações.
- Helium preserva a ordem aleatória já definida e respeita a pausa manual ao mudar de ambiente. Verifica que a mesma reprodução transferida não duplica o tempo de escuta.

**Aceite proposto.** Ampliar os testes de [persistência](../../app/src/test/java/app/ouvira/CatalogTest.kt) e [retomada](../../app/src/test/java/app/ouvira/LibraryIndexTest.kt). Transferir a segunda ocorrência de A em A, B, A para um PC ocupado, restaurar o álbum anterior e repetir sem acesso à faixa no destino. Editar a fila compartilhada offline em dois aparelhos, primeiro com inclusões distintas e depois com remoção e movimento da mesma ocorrência. Reconectar nas duas ordens e conferir as mesmas adições, o mesmo conflito e a recuperação de ambas as versões.

### Primeiro teste integrado de plataformas

Seguir as [etapas de expansão](melhorias-ouvira.md#plataformas-e-etapas-de-expansão). Propor uma interface de TV separada que reutilize a biblioteca e o serviço de reprodução Android. Manter um aplicativo Windows que consiga iniciar e tocar sem depender de uma aba aberta. Registrar por cliente o que foi verificado em teste automatizado, emulador, navegador e aparelho físico.

- Astra integra a entrada da TV e valida a atualização no Android, a navegação em tablet e as regressões no Android Auto.
- Neon implementa navegação pelo controle direcional, foco, retorno, acesso ao player e controle remoto entre Android, Windows, Web e TV.
- Opus valida pareamento por QR Code, expiração, revogação e troca de perfil em tela compartilhada.
- Sol disponibiliza uma faixa própria de teste acessível a todos os clientes e outra restrita a um único aparelho para validar a transferência.
- Helium verifica sugestões, letras e preferências por saída. Uma troca de dispositivo não deve repetir o tempo de escuta.

## Cenário de aceite conjunto

1. Atualizar uma instalação do piloto com dados de teste. Conferir playlists, cópias pessoais, preferências, fila, posição e histórico antes e depois. Trocar de perfil e confirmar o isolamento.
2. Importar uma lista com repetição, versão ao vivo, faixa ausente e uma disponível apenas no Drive. Corrigir uma associação e restaurar o backup sem perder essas escolhas.
3. Compartilhar a lista com dois perfis. Liberar uma cópia interna apenas para um deles. Bloquear exportação para ambos e confirmar que uma cópia pessoal da mesma música permanece utilizável.
4. Gerar uma seleção offline. Conferir que o DJ respeita o perfil, a validade da cópia e a conexão. Testar o Modo Viagem sem rede e a disponibilidade no Android Auto.
5. Iniciar filas independentes em Windows, Web e TV. Selecionar uma música na TV apenas com o controle direcional. Controlar pelo Android e desligar o celular enquanto a TV toca uma faixa que ela mesma consegue abrir. Validar rede local sem internet. Ao voltar, trocar Wi-Fi por rede móvel durante um avanço e conferir que ele ocorre uma vez. Testar uma transferência que dá certo e outra em que falta o arquivo no destino.
6. Agendar uma festa com duas salas. Sincronizar dois aparelhos na pista e manter o karaokê independente. Entrar por QR Code, votar, reconectar e confirmar que o voto conta uma vez. Remover um DJ e verificar que seus comandos são recusados. Encerrar e conferir que convites venceram e filas pessoais permaneceram intactas.

Cada agente relata o que alterou, testes com resultado e dependências reais pendentes. Astra confere o conjunto com `.\gradlew.bat :app:testDebugUnitTest :app:lintDebug`, testes dos novos clientes e [verificação do piloto](../../verificar-piloto.ps1). Distinguir teste automatizado, teste em aparelho, conta real e veículo. A publicação depende de pedido separado.

## Infraestrutura comum às quatro frentes

O [projeto exclusivo do Ouvira na VPS](melhorias-ouvira.md#supabase-na-vps-existente) terá PostgreSQL, Auth, PostgREST, Realtime e gateway próprios. O Traefik existente encaminhará as conexões. Compilar fora da VPS e usar dados fictícios em ambiente isolado. As quatro frentes podem avançar antes de ativar qualquer serviço remoto.

- Astra integra as migrações, define limites de recursos e verifica espaço, restauração e reversão independente do projeto.
- Opus valida os provedores, a separação dos perfis e a rejeição de credenciais de outro projeto. Testa permissões no banco e no aplicativo.
- Neon entrega o player Web estático e testa canais privados, revogação, controle local sem internet e troca de rede sem repetir comandos.
- Sol mantém o áudio nas fontes autorizadas e sincroniza referências portáveis. Helium verifica o isolamento das sugestões por perfil e a escuta sem conexão.

### Teste de capacidade por etapa

Seguir o [plano de expansão](melhorias-ouvira.md#crescimento-para-milhares-de-usuários-simultâneos). Usar geradores de carga fora da VPS e executar os ensaios em ambiente isolado. O limite de convites do piloto depende dos resultados em recursos equivalentes aos reservados para ele.

| Responsável | Verificação |
|---|---|
| Astra | Registrar versão, recursos, duração, usuários, conexões, entregas por segundo, latência, erros e memória. Repetir a etapa depois de cada ajuste. |
| Opus | Simular entradas, renovação de sessão e revogação durante votação. Conferir votos confirmados e isolamento entre grupos. |
| Neon | Medir do envio do comando até a confirmação pelo destino. Comparar uma festa grande com várias pequenas e simular reconexões em massa. |
| Sol | Sincronizar apenas alterações da biblioteca. Simular importações e abertura de listas sem encaminhar áudio ou capas pelo servidor. Verificar separadamente o [carregamento de capas do Drive](../../app/src/main/java/app/ouvira/LibraryFiles.kt). |
| Helium | Verificar sugestões locais com o servidor indisponível. Medir a sincronização de eventos de escuta após a reconexão e evitar contagem duplicada. |

## Controle de custos nas quatro frentes

Aplicar o [limite inicial de R$ 0 adicional](melhorias-ouvira.md#controle-de-custos) desde o primeiro teste. Usar apenas recursos incluídos e já disponíveis. Nenhuma frente pode autorizar gastos, contratação, mudança de plano ou publicação.

- Astra consolida as medições, os limites globais e por serviço e a previsão por ciclo. Se não houver margem na VPS, mantém os testes fora dela e registra o recurso limitante.
- Opus restringe alterações de orçamento ao responsável autorizado e registra decisões. Simula franquias de autenticação e e-mail sem enviar mensagens reais.
- Neon mostra consumo, cota, projeção, data de atualização e alertas no painel administrativo. Diferencia valor estimado, medido e desconhecido.
- Sol calcula espaço e tráfego antes dos lotes, respeita reservas concorrentes e deixa tarefas sem cota pendentes, preservando as cópias existentes.
- Helium mantém sugestões locais e revisão manual disponíveis quando faltar acesso a reconhecimento ou IA externa. Mede consultas com respostas simuladas.

**Teste de aceite financeiro.** Com uma franquia fictícia de 100 operações e 79 já consumidas, executar uma operação e conferir o aviso de 80%. Pedir dois lotes simultâneos de 15. Verificar que o total reservado fica dentro da franquia e que o restante aguarda sem cobrança. Repetir com preço desconhecido e integração indisponível. Confirmar que não houve chamada paga, que o histórico foi preservado e que arquivos locais continuam tocando.

## Decisões que afetam as quatro frentes

- A ativação da Apple ficou para depois do piloto. Conferir os [requisitos de conta e testes](melhorias-ouvira.md#conta-ouvira-e-modo-visitante) sem bloquear os demais provedores.
- Começar na VPS atual após validar recursos, isolamento e recuperação. A meta de milhares de usuários simultâneos orienta a expansão. Qualquer ampliação paga exige decisão separada.
- Usar contas de teste, arquivos próprios e amostras sem dados pessoais para validar exportações, acesso às pastas e reconhecimento. Separar os testes simulados das verificações reais. Não incluir credenciais ou bibliotecas privadas nos pedidos aos agentes.
