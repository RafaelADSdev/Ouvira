# Próximas melhorias do Ouvira

O Ouvira vai começar a expansão por Android, Windows, Web e Android TV, incluindo aparelhos com Google TV. A pessoa poderá escolher onde ouvir e controlar a reprodução a partir de outro aparelho. A evolução será por etapas, preservando a biblioteca local, o Google Drive, a escuta sem sinal e o Android Auto do piloto.

## Situação do piloto privado até a 1.0.1

| Marco | Disponível para validação |
| --- | --- |
| [0.2.0](../piloto-0.2.0.md) | Clientes locais, importação, DJ, perfis e Connect |
| [0.2.1](../piloto-0.2.1.md) | Contrato de conta e filas sincronizadas |
| [0.2.2](../piloto-0.2.2.md) | Organizações, coleção, controle remoto e festas |
| [0.2.3](../piloto-0.2.3.md) | Piloto privado com Supabase Auth e limites por conta |
| [0.2.4](../piloto-0.2.4.md) | Seleções compartilhadas, origens do sistema, reserva de espaço no Android e cópias diárias da VPS |
| [0.2.5](../piloto-0.2.5.md) | Proteção de perfis e sugestões locais de classificação no Android e TV, estatísticas e Replay nos três clientes |
| [0.2.6](../piloto-0.2.6.md) | Integrações por arquivo, busca de pendências e portabilidade de playlists |
| [0.3.0](../piloto-0.3.0.md) | Central de downloads autorizados, playlists sempre offline e Modo Viagem 2.0 |
| [0.4.0](../piloto-0.4.0.md) | DJ local, rádio da faixa, preferências e playlists por regras |
| [0.5.0](../piloto-0.5.0.md) | Biblioteca portátil, restauração com prévia, edições locais, capas e revisão de duplicatas |
| [0.6.0](../piloto-0.6.0.md) | Volume uniforme, ajustes de som por saída e múltiplas filas |
| [0.7.0](../piloto-0.7.0.md) | Google Cast no Android, biblioteca do Windows por HTTPS para Android e TV, seleções para amigos e reprodução remota em navegadores compatíveis |
| [0.8.0](../piloto-0.8.0.md) | Reconhecimento por trecho na biblioteca pessoal, revisão de metadados e capas, busca em serviços oficiais |
| [0.9.0](../piloto-0.9.0.md) | Navegação por grupos e controle remoto, busca em bibliotecas grandes, retomada da fila e validação de seleções entre clientes |
| [1.0.0](../piloto-1.0.0.md) | Primeiro uso, diagnóstico e privacidade, verificação de cópias, instalador do Windows e [concorrência do Connect](../homologacao-1.0.0.md) |
| [1.0.1](../navegacao-celular-1.0.1.md) | Navegação inferior no celular, seletor de categorias, busca de ferramentas e controles do player |

A 0.8.0 fecha a sequência planejada até Integrações. A validação de microfone, permissões e consultas em aparelhos reais continua pendente.

O escopo restante inclui aplicar regras familiares entre dispositivos, ampliar os relatórios coletivos com consentimento, validar aparelhos físicos e medir a capacidade antes de convidar mais pessoas. A classificação atual usa decisões manuais e metadados. Os conectores de pastas dependem do provedor instalado. Os itens de visão de produto abaixo seguem como objetivos de longo prazo.

## Primeira entrega integrada aprovada

**Ouvira 0.2.0.** Para quem já usa o player e para os primeiros grupos convidados, o teste principal começa ao importar uma playlist própria no Android. A pessoa confere as correspondências, baixa as faixas autorizadas para uma viagem, compartilha uma seleção com outro perfil e controla a reprodução em outro aparelho. O DJ respeita o perfil e as músicas disponíveis. A fila anterior do destino pode ser restaurada.

**Execução.** Desenvolver as [quatro frentes em paralelo](#ouvira-020-em-quatro-frentes-paralelas), com integração e testes por etapas. O primeiro marco demonstra um fluxo de cada frente. As demais seções descrevem a evolução completa do produto. O [plano de orquestração](orquestracao-0.2.0.md) detalha as entregas e os testes por agente.

**Condições para começar.** O limite inicial é [R$ 0 de custo adicional](#controle-de-custos). Desenvolver localmente sem alterar os serviços existentes. Para ativar o piloto online, validar isolamento, espaço, carga e restauração. Serviços externos, aparelhos e integrações que dependam de aprovação devem aparecer no relatório com seu estado real de validação.

## Direção escolhida

- Criar uma central de integração musical para importar, comparar, acompanhar e migrar playlists por arquivos, links e conexões autorizadas. Manter os downloads de áudio restritos às fontes autorizadas.
- Oferecer busca em todas as fontes autorizadas, recuperação automática de playlists incompletas, downloads em lote, monitoramento de pastas, conversão de arquivos pessoais e organização por artista e álbum.
- Organizar e preservar a biblioteca, melhorar a experiência de áudio e ajudar a redescobrir músicas.
- Manter a experiência no carro pelo Android Auto e preparar viagens sem sinal.
- Permitir que os aplicativos para Windows e TV reproduzam a coleção acessível a cada um com o celular desligado.
- Oferecer um player pelo navegador para ouvir sem instalar o aplicativo.
- Permitir que um aparelho autorizado controle outro pela rede local, mesmo sem internet, e também pela internet quando estiverem em redes diferentes.
- Oferecer uma central de sessões com filas independentes, globais por perfil ou compartilhadas, histórico, restauração, transferência entre aparelhos, retomada por ambiente e conciliação de edições offline.
- Oferecer uma conta Ouvira com Google, Microsoft e e-mail no piloto, entrada por QR Code em computadores e TVs e modo visitante sem cadastro. Preparar a integração com a Apple para ativação posterior.
- Oferecer perfis individuais para a família, com favoritos, playlists, histórico, recomendações e Replay próprios.
- Ampliar Minha escuta e Ouvira Replay com relatórios pessoais, familiares, por grupo e por evento, rankings opcionais, comparações, tendências e recomendações assistidas por IA.
- Permitir várias contas no mesmo aparelho, perfis protegidos, controle parental e ajustes automáticos para carro, casa, trabalho, academia e outros ambientes.
- Oferecer classificação opcional por IA a partir das letras e dos metadados disponíveis, com regras por faixa etária, listas de permissão e bloqueio, relatórios e revisão dos responsáveis.
- Manter a biblioteca pessoal privada e permitir criar grupos personalizados, cada um com músicas, playlists colaborativas e permissões próprias.
- Oferecer organizações com departamentos, equipes e subgrupos, bibliotecas independentes, cargos configuráveis, administração delegada, aprovação de ações e histórico de auditoria.
- Permitir que cada grupo combine arquivos locais, Google Drive, OneDrive, Dropbox, armazenamento do Ouvira, NAS, WebDAV, servidor doméstico e computador pessoal. Também será possível compartilhar apenas referências.
- Oferecer alternância de fontes, cópias preventivas, espelhamento, backup manual ou agendado e distribuição inteligente entre contas e servidores, com verificação de integridade e recuperação de versões anteriores.
- Dar ao proprietário de cada grupo o controle sobre o compartilhamento de arquivos, os envios de integrantes, a aprovação de novos envios e os downloads offline.
- Permitir regras de escuta e download por grupo, perfil de participante, playlist e faixa, incluindo validade das cópias internas e autorização para exportar arquivos.
- Oferecer cinco modalidades de validade para as cópias internas dos grupos e antecipar a renovação antes de viagens quando permitido.
- Aplicar a regra mais restritiva em caso de conflito. O proprietário pode autorizar uma exceção explícita para uma pessoa, uma faixa e uma ação específicas dentro do grupo.
- Criar festas e eventos agendados com salas independentes, reprodução sincronizada, múltiplos DJs, pedidos pelo navegador, votação, reações, telão, karaokê e assistência opcional de IA.
- Preparar eventos para funcionar sem internet, com anfitrião reserva, troca automática de administração, validade offline configurável, recuperação das filas e sincronização posterior dos votos.
- Desenvolver as quatro frentes da versão 0.2.0 em paralelo, com um agente por frente e um coordenador de integração.
- Começar na VPS atual e preparar o Ouvira para milhares de usuários simultâneos. Aumentar a capacidade em etapas, conforme as medições do piloto.
- Manter todos os recursos disponíveis gratuitamente durante o desenvolvimento. Preparar planos, assinaturas, licenças e benefícios configuráveis por usuário ou grupo, com ativação posterior de cobranças.
- Controlar o consumo por serviço, projetar despesas e pedir autorização ao proprietário antes de qualquer contratação ou gasto adicional.

O [levantamento de 30 possibilidades](possibilidades-ouvira.md) descreve benefícios, esforço estimado, dependências e fontes. Também é possível [explorar as ideias por área](explorar-ouvira.html). A análise foi documental e de código, sem testes em contas reais.

## Plataformas e etapas de expansão

**Prioridade confirmada.** O primeiro teste integrado reúne o aplicativo Android existente, um cliente Windows instalado, o player Web e um aplicativo independente para Android TV e Google TV. As quatro frentes de produto trabalham em paralelo. A ordem das etapas seguintes é uma proposta técnica, sujeita a testes de compatibilidade, acesso aos aparelhos e condições de distribuição.

| Etapa | Destinos | Resultado a validar |
|---|---|---|
| 1. Primeira integração | Android em celulares e tablets, Windows, Web, Android TV e Google TV | Cada cliente abre uma fonte autorizada e toca com fila própria. Validar controle pela rede local e pela internet, transferência de reprodução e continuidade na TV sem o celular. Preservar Android Auto. |
| 2. Biblioteca em casa | Linux, Ouvira Server para Docker e NAS, Chromecast e Fire TV | Servir pastas selecionadas com autenticação e revogação. Testar o cliente Linux separado do servidor, o envio por Google Cast e o aplicativo Fire TV conforme o sistema do aparelho. |
| 3. Ecossistema Apple | iPhone, iPad, macOS, Apple TV, AirPlay e CarPlay | Verificar reprodução independente, integração com a saída de áudio e controles no carro. Preparar builds e testes por plataforma com [Xcode](https://developer.apple.com/xcode/). A distribuição via [CarPlay](https://developer.apple.com/carplay/) depende de autorização específica. |
| 4. Demais TVs e relógios | Samsung Tizen, LG webOS, Roku, Wear OS e Apple Watch | Validar navegação com o controle de cada TV. Nos relógios, testar primeiro o controle remoto e depois a reprodução independente e offline onde houver suporte. |

**Aplicativo de TV.** A primeira versão deve permitir entrar por QR Code ou usar uma sessão já vinculada, escolher perfil, navegar, pesquisar, reproduzir, pausar, avançar e voltar usando apenas o controle remoto. Mostrar o foco de forma clara. O [manifesto atual](../../app/src/main/AndroidManifest.xml) ainda não declara a entrada específica de TV. A [documentação do Android TV](https://developer.android.com/training/tv/get-started/create) orienta declarar o lançador de TV e dispensar a tela sensível ao toque.

**Transmissão e servidor.** [Google Cast](https://developers.google.com/cast/docs/overview) e [AirPlay](https://developer.apple.com/airplay/) são opções de transmissão. Testar separadamente o aplicativo instalado na TV e a reprodução iniciada em outro aparelho. O servidor pessoal disponibiliza arquivos autorizados. Se a única cópia estiver em um celular desligado, o destino deve explicar a indisponibilidade e preservar a fila. Para NAS, distinguir acesso a arquivos por WebDAV da instalação do servidor em modelos compatíveis com contêineres.

**Compatibilidade.** Avaliar separadamente Fire TV com [Fire OS](https://developer.amazon.com/docs/fire-tv/fire-os-overview.html) e com [Vega OS](https://developer.amazon.com/apps-and-games/blogs/2026/10/port-your-tv-app-to-react-native-with-adbt). Preparar pacotes e testes próprios para [Samsung Tizen](https://developer.samsung.com/smarttv/develop/getting-started/quick-start-guide.html), [LG webOS](https://webostv.developer.lge.com/develop/getting-started/build-your-first-web-app) e [Roku](https://developer.roku.com/dev/docs/getting-started). Verificar controles, saídas de áudio e consumo de bateria em [Wear OS](https://developer.android.com/training/wearables/apps/audio) e Apple Watch. Registrar capacidades por aparelho e versão do sistema antes de prometer equivalência entre clientes.

## Como ouvir em casa

**Reprodução independente.** A pessoa abre o Ouvira na TV pelo controle da própria TV, escolhe uma faixa disponível e começa a ouvir. Se usar o celular para avançar a faixa e depois desligá-lo, a TV continua tocando. Uma transmissão iniciada pelo celular, como a ideia 27 do levantamento, seria um recurso adicional.

**Versão web.** A pessoa abre o Ouvira no navegador de um computador, acessa músicas autorizadas e inicia a escuta. Se o navegador bloquear o início por comando remoto, mostrar uma ação para [liberar a reprodução na aba](https://developer.mozilla.org/en-US/docs/Web/Media/Guides/Autoplay).

### Central de sessões e filas inteligentes

**Escolha confirmada.** Permitir nomear e salvar várias filas, consultar sessões ativas e anteriores, restaurar uma sessão, compartilhar a edição e retomar por ambiente. Oferecer uma preferência por perfil e aparelho e a opção de perguntar a cada transferência.

| Modo | Comportamento |
|---|---|
| Independente por aparelho | TV, celular e PC podem tocar faixas diferentes. Iniciar uma fila em um deles preserva as demais. |
| Global por perfil | Os aparelhos vinculados à mesma sessão acompanham a fila e a posição do perfil. O usuário escolhe onde o áudio toca. |
| Compartilhado | Os participantes autorizados editam a mesma fila. Ouvir, reordenar e controlar a saída são permissões distintas. A reprodução sincronizada em várias saídas é opcional. |

**Transferência.** Oferecer quatro ações. Continuar apenas a faixa atual na mesma posição e manter as próximas do destino, substituir a fila, acrescentar a sequência recebida à fila existente ou salvar a anterior com nome antes de trocar. Mostrar uma prévia da ordem na mesclagem. Transferir a fila completa inclui o modo aleatório, a ordem já sorteada e a repetição. Controlar remotamente um aparelho não transfere a sessão.

**Padrão proposto.** Começar com filas independentes e guardar automaticamente a sessão anterior do destino antes de alterá-la. Restringir a restauração ao perfil autorizado. Se o destino estiver em uso por outra pessoa, pedir autorização local sem revelar a fila dela. Restaurar uma versão anterior de uma fila compartilhada como cópia pessoal por padrão, sem desfazer o trabalho dos demais participantes.

**Exemplo.** O celular está na segunda ocorrência de A em uma fila A, B, A, aos 2min15s. O PC está no meio de um álbum. Ao transferir a fila completa, o PC preserva o álbum e confirma que consegue reproduzir a ocorrência correta a partir de 2min15s. Só então o celular pausa. Se o destino não tiver acesso ou exigir um toque no navegador, manter a origem tocando e não substituir a fila do PC. Se faltar confirmação, consultar o estado da mesma transferência antes de tentar outra vez. Depois, o PC pode restaurar o álbum na posição anterior.

**Conciliação offline proposta.** Registrar cada edição uma vez, com a versão de partida e um identificador próprio para cada ocorrência. Ao reconectar, combinar alterações compatíveis, manter adições simultâneas em ordem estável e preservar repetições intencionais. Se um aparelho remover a mesma ocorrência que outro moveu, ou se duas reordenações forem incompatíveis, preservar as duas versões e mostrar as diferenças. Permitir escolher uma versão, mesclar manualmente ou salvar ambas. Revalidar permissões antes de aplicar mudanças. Não executar comandos antigos de pausa ou avanço durante a sincronização.

**Retomada por ambiente.** Associar uma sessão a carro, casa, trabalho ou outro ambiente. Propor restaurar a fila pausada ao reconhecer a saída. Tocar automaticamente somente quando a pessoa tiver ativado essa opção para o ambiente e a plataforma permitir. Respeitar uma pausa manual, a escolha de outra sessão, o perfil ativo e os controles parentais.

## Conta Ouvira e modo visitante

**Formas de entrada no piloto.** A conta Ouvira deve aceitar Google, Microsoft e e-mail. O visitante pode ouvir músicas locais sem cadastro. O acesso aos arquivos do Drive continua dependendo de autorização separada. O cadastro de um perfil familiar e a entrada temporária em uma festa são fluxos distintos.

**Computador e TV.** Permitir a entrada por QR Code. A proposta é mostrar o aparelho de destino no celular, pedir confirmação do perfil e permitir revogar o vínculo. Um código de autenticação não deve servir como convite para uma festa.

**Apple com ativação posterior.** Preparar a integração na versão 0.2.0 e manter a opção oculta e desativada no piloto. O piloto deve funcionar sem credenciais da Apple. A ativação será retomada quando houver um app elegível na App Store, identificador de serviço e chave privada conforme os [requisitos da Apple](https://developer.apple.com/documentation/signinwithapple/configuring-your-environment-for-sign-in-with-apple). Exibir o botão somente após validar a entrada real.

**Verificação proposta.** Confirmar que o visitante pode abrir a biblioteca local sem internet. Testar Google, Microsoft e e-mail separadamente, sem configuração da Apple. Conferir que vincular outro método de entrada à mesma conta, com confirmação do titular, preserva o perfil e o histórico. Testar QR Code aprovado, recusado, vencido e já utilizado.

### Perfis pessoais, controle parental e ambientes

**Escolha confirmada.** Um aparelho pode manter várias contas, cada uma com vários perfis. Oferecer perfis individuais, infantis, administrativos e de convidado, com avatar, biblioteca, preferências, favoritos, fila, retomada, histórico e recomendações próprios. Permitir selecionar o perfil ao abrir, trocar rapidamente, vincular pelo QR Code e proteger a entrada por PIN ou biometria quando disponível. O perfil administrativo familiar não recebe automaticamente poderes sobre uma organização.

**Aparelhos compartilhados.** Proposta de mostrar o seletor de perfis ao abrir a TV e permitir retomar o último perfil em aparelhos pessoais. Solicitar desbloqueio ao entrar em um perfil protegido ou alterar o controle parental. Em uma sessão infantil, exigir autorização do responsável para mudar para um perfil menos restrito, entrar como visitante ou adicionar outra conta. Preservar o acesso local sem cadastro nos aparelhos sem essa restrição.

**Controle parental.** Permitir ao responsável definir horários de uso, restringir conteúdo explícito, aprovar exceções e limitar o volume de reprodução do Ouvira. O limite do aplicativo não garante o volume físico de amplificadores e caixas externas. Uma aprovação deve identificar perfil, faixa ou ação e validade. Manter as regras vigentes no aparelho sem internet. Se uma aprovação depender de conexão, deixar o pedido pendente até receber a resposta.

**Classificação de conteúdo.** O responsável escolhe [como tratar músicas sem classificação](#classificação-assistida-por-ia) em cada perfil infantil. Aplicar o filtro na busca, nas sugestões, na fila, na reprodução offline, no Android Auto e nos comandos remotos. O destino revalida a faixa antes de tocar, inclusive durante uma festa.

**Perfis por ambiente.** O ambiente ajusta a reprodução da pessoa ativa. Vincular um aparelho conhecido pode mudar preferências, sem trocar a identidade, desbloquear outro perfil ou ampliar permissões. Permitir seleção manual e associação automática por dispositivo conectado. A tabela apresenta sugestões para os modelos iniciais.

| Ambiente | Gatilho opcional | Ajustes possíveis |
|---|---|---|
| Carro | Android Auto ou Bluetooth do veículo | Atalhos, prioridade para músicas offline e retomada da fila do carro |
| Casa | TV ou caixa de som da sala | Equalização da saída e escolha de uma playlist familiar |
| Trabalho | Fones de uso profissional | Volume inicial reduzido e seleção para concentração |
| Academia | Fones de treino | Mix de treino e reprodução aleatória |

**Prioridade proposta.** Aplicar primeiro as restrições da pessoa, da fonte e do grupo. Entre os ajustes permitidos, respeitar a seleção manual antes da automática. Se um ambiente pedir volume acima do teto parental, usar o teto. Se o mesmo fone servir para dois ambientes, manter a escolha atual até a pessoa selecionar outro. Ao trocar a saída, seguir a [preferência de retomada](#central-de-sessões-e-filas-inteligentes).

**Teste de aceite.** Um adulto pausa uma faixa na TV. Uma criança entra no próprio perfil, conecta fones e recebe um comando remoto para tocar a faixa restrita. Conferir que o comando é recusado e que o histórico e a fila do adulto não aparecem. Testar um limite de horário sem internet, o volume durante a transição entre músicas e a tentativa de entrar como visitante. Após desbloqueio, o adulto encontra a própria fila na posição anterior.

### Classificação assistida por IA

**Decisão confirmada.** Disponibilizar as quatro políticas abaixo, com assistência opcional de IA em qualquer uma delas. O responsável configura regras por faixa etária, personaliza cada perfil e mantém listas de permissão e bloqueio por música, artista, álbum ou playlist. Uma regra de conteúdo continua sujeita às permissões de acesso à gravação.

| Política do perfil | O que acontece com uma faixa sem classificação |
|---|---|
| Revisão assistida | Consultar os dados disponíveis e solicitar avaliação do responsável quando faltarem informações ou houver conflito. Manter a faixa pendente até a decisão nesses casos. |
| Bloqueio por padrão | Bloquear até que o responsável autorize a faixa. |
| Permissão por padrão | Permitir, salvo bloqueio aplicável. Avisar ao responsável que músicas sem classificação podem conter material explícito. |
| Biblioteca infantil independente | Mostrar apenas a seleção do responsável. A análise automática não acrescenta músicas à seleção. |

**Dados disponíveis.** A [biblioteca atual](../../app/src/main/java/app/ouvira/Catalog.kt) não guarda classificação de conteúdo. O Android já [associa arquivos de letra locais](../../app/src/main/java/app/ouvira/LibraryFiles.kt) e permite [selecionar uma letra manualmente](../../app/src/main/java/app/ouvira/MainActivity.kt). Uma letra pode faltar, estar incompleta ou pertencer a outra versão. A ausência de marcação explícita não comprova adequação.

**Fluxo proposto.** Separar a indicação da fonte, a sugestão da IA e a decisão do responsável. Exibir a versão da música, o motivo resumido, os dados usados e eventuais dúvidas. Sem evidência suficiente, manter a classificação desconhecida e aplicar a política escolhida. Uma sugestão automática não substitui uma decisão manual. Em conflito entre listas, aplicar a regra mais restritiva, salvo exceção explícita do responsável para aquela versão e perfil.

**Revisão e relatórios.** Reunir músicas pendentes, alertas, decisões e correções em uma área exclusiva dos responsáveis autorizados. Permitir aprovar, bloquear ou corrigir a classificação e consultar o motivo da decisão efetiva. Uma nova análise não apaga a revisão anterior. Se o arquivo de áudio for substituído por outra versão, reavaliar sem transferir automaticamente a aprovação. Se mudar apenas a letra, atualizar a sugestão e sinalizar divergências.

**Privacidade proposta.** Priorizar análise no aparelho. Manter todas as políticas manuais operacionais com a IA desligada ou indisponível. Qualquer processamento externo de letras e metadados dependerá de opção explícita do responsável e de autorização de uso do material. Não incluir áudio, identidade da criança ou histórico de escuta na solicitação. Ainda não há modelo escolhido nem avaliação de precisão.

**Teste de aceite.** Usar dados fictícios com duas versões de uma gravação, uma faixa sem letra e outra com metadados contraditórios. Simular uma sugestão incorreta, corrigir como responsável e repetir a análise. Conferir que a correção persiste, que a outra versão não herda a aprovação e que cada política produz o resultado esperado sem internet.

## Planos, licenças e benefícios

**Modelo híbrido escolhido.** O Ouvira poderá funcionar de forma totalmente gratuita, oferecer recursos Premium ou combinar assinaturas e licenças. O administrador poderá criar planos gratuitos, individuais, familiares, empresariais e personalizados. As opções incluem mensalidade, anuidade, licença vitalícia, cupom, período de teste e acesso concedido manualmente. Cobranças, recursos, limites e benefícios poderão ser configurados por usuário e por grupo.

**Piloto gratuito.** Durante o desenvolvimento, manter as cobranças desligadas e liberar todos os recursos implementados sem cartão ou assinatura. Os limites técnicos da infraestrutura e as permissões das músicas continuam valendo. Simular prazos e mudanças de plano em ambiente de teste. A ativação comercial fica para uma decisão posterior, sem preços, provedor ou data definidos.

**Painel administrativo proposto.** Permitir escolher o público, os recursos, os limites e o período de validade de uma oferta. Exemplos de limites configuráveis incluem aparelhos simultâneos, perfis por conta e convidados por festa. Antes de publicar uma mudança, mostrar as contas e os grupos afetados. Registrar quem alterou a configuração, a versão anterior e a data de vigência. Separar a gestão dos planos da administração das playlists e permissões de cada grupo.

**Benefícios e permissões.** Para usar um recurso com uma gravação de grupo, conferir tanto a disponibilidade do recurso quanto a autorização para aquela faixa, origem e ação. Um plano que oferece downloads não libera uma gravação bloqueada pelo proprietário. A exceção de escuta offline continua específica para a pessoa e a faixa autorizadas. Uma mudança de plano preserva os arquivos pessoais e não amplia o acesso ao Drive.

**Benefícios coletivos configuráveis por plano e grupo.** Para cada recurso, definir se o grupo o compartilha, se ele também vale na conta pessoal enquanto houver vínculo e se o limite pode se somar ao de outras ofertas. Um grupo pode compartilhar o DJ com a conta pessoal e reservar o aumento de convidados para as próprias festas. Outro grupo do mesmo plano pode escolher uma combinação diferente. A saída de um grupo ou o vencimento de uma oferta retira apenas o benefício daquela origem.

**Padrões propostos para o painel.** O administrador do Ouvira define as opções disponíveis no plano. O responsável pelo grupo escolhe entre elas ou mantém o padrão do plano. Começar com os benefícios restritos ao grupo e sem acúmulo. Para calcular um limite, usar o maior limite base aplicável e somar uma única vez cada adicional cumulativo autorizado naquele contexto. Mostrar ao participante o valor final, a origem de cada parcela e a validade. Uma configuração comercial nunca altera a autorização de uma música.

**Exemplo de aceite.** Simular uma conta com dois aparelhos. Família estende à conta pessoal um limite de cinco, sem acúmulo. Amigos acrescenta dois aparelhos cumulativos à conta pessoal. Verificar sete aparelhos com os dois grupos, quatro após sair apenas de Família e dois após vencer o adicional de Amigos. Repetir com o adicional restrito a Amigos e confirmar que ele não muda o limite pessoal. Conferir que a exportação de uma gravação bloqueada continua proibida. Desligar a simulação e verificar que o piloto permanece gratuito, inclusive para o visitante que ouve arquivos locais sem internet.

## Infraestrutura e expansão

### Controle de custos

**Política escolhida.** Começar com R$ 0 de despesa adicional. Reaproveitar recursos já disponíveis dentro das cotas contratadas, priorizar processamento local e alternativas gratuitas e manter cobranças aos usuários desligadas. O valor atual da VPS e de outras assinaturas existentes não foi apurado. O limite de R$ 0 se aplica ao aumento da despesa, inclusive taxas únicas, excedentes e renovações de novos serviços.

**Painel proposto.** Para cada serviço, mostrar unidade de consumo, cota incluída, uso acumulado, última medição, previsão para o fim do ciclo, limite autorizado em reais e ação ao atingir a cota. Identificar dados medidos, estimativas e custos desconhecidos. Quando houver tarifa confirmada, calcular a projeção com o consumo médio diário, os dias restantes, as franquias e os preços por faixa. Destacar gastos únicos e recorrentes separadamente. Sem dados confiáveis, sinalizar a incerteza e impedir operações com risco de cobrança adicional.

| Serviço | O que acompanhar | Alternativa quando faltar capacidade ou autorização |
|---|---|---|
| VPS, banco e Connect | Disco, memória, conexões, tráfego e margem livre | Manter testes locais, limitar novas sessões e preservar a reprodução local. Validar capacidade antes de ampliar convites. |
| Armazenamento e backup | Espaço por destino, versões, transferência de saída e restauração | Pausar novos envios e manter os originais e as cópias existentes. Oferecer destinos já autorizados. |
| E-mail e autenticação | Mensagens enviadas, franquia e custo por excedente | Simular o envio no desenvolvimento e informar indisponibilidade quando faltar cota. Preservar as verificações de identidade. |
| IA, reconhecimento e catálogos | Consultas, minutos processados, licenças e créditos disponíveis | Usar recursos locais, revisão manual e importação por arquivo. Manter serviços pagos inativos. |
| Distribuição e ferramentas | Taxas de lojas, contas de desenvolvedor, compilações e uso adicional de ferramentas | Validar localmente e preparar pacotes apenas com os recursos disponíveis. |

**Limites e alertas propostos.** Avisar ao atingir 80% da franquia ou antes, se a projeção indicar que ela vai acabar. Reservar margem para operações em andamento. Antes de iniciar um lote, verificar se ele cabe na cota de cada serviço e no limite total aprovado. Impedir o excedente antes da cobrança. Quando o provedor não permitir limitar o gasto com segurança, usar simulação ou deixar a integração paga desativada. Não contratar planos, cadastrar meios de pagamento ou iniciar testes com renovação paga automática.

**Se a VPS não comportar o piloto.** Continuar a implementação e os testes em ambiente isolado. Apresentar o gargalo medido, a alternativa sem gasto, o benefício da expansão, o valor inicial, o valor por ciclo, eventuais excedentes e como cancelar. Pedir autorização específica antes de contratar, ampliar recursos ou gerar despesas. Aprovar o desenvolvimento não libera orçamento, publicação ou mudanças na VPS.

### Supabase na VPS existente

**Decisão de arquitetura para o piloto.** Usar a VPS existente com um projeto Supabase enxuto e exclusivo do Ouvira, após validar espaço, memória e recuperação. Reutilizar o Traefik para HTTPS e WebSockets. Servir o player Web como arquivos estáticos compilados fora da VPS. Os aplicativos continuam tocando arquivos disponíveis localmente sem depender do servidor.

**Inspeção de 28/12/2026.** A VPS tinha 2 vCPUs, 3,82 GiB de RAM, cerca de 1,2 GiB disponíveis, 1,5 GiB de swap em uso e 47 contêineres ativos. A raiz tinha 91% de ocupação e cerca de 3,4 GiB livres. Entre 22 e 28/12, a menor memória disponível nas amostras foi de 1,08 GiB. O histórico amostrado não indicou saturação sustentada de CPU. Picos curtos podem escapar à coleta. O Docker apontou cerca de 5 GB em imagens potencialmente recuperáveis. Parte pode ser necessária para reverter versões. A inspeção foi somente de leitura.

**Isolamento.** O Supabase atual já contém contas e tabelas de outro aplicativo. Uma instalação [auto-hospedada](https://supabase.com/docs/guides/self-hosting) representa um projeto. Criar tabelas em outro esquema manteria o mesmo [cadastro de usuários](https://supabase.com/docs/guides/auth/users). O Ouvira terá um projeto Docker Compose próprio, rede interna, PostgreSQL, volume, chaves de autenticação e configuração de provedores exclusivos. Compartilhar apenas o encaminhamento público pelo Traefik e imagens compatíveis do Docker. Não expor o banco nem chaves administrativas aos clientes.

| Componente | Responsabilidade |
|---|---|
| Supabase Auth | Google, Microsoft e e-mail. Configurar [retornos OAuth](https://supabase.com/docs/guides/self-hosting/self-hosted-oauth) e SMTP específicos. Apple fica desativada. O Auth existente respondeu à consulta de saúde, mas isso não comprova o envio de e-mail nem o login do Ouvira. |
| PostgreSQL e PostgREST | Perfis, grupos, referências de faixas, playlists, regras, sessões, filas e votos. Aplicar políticas de acesso por linha e conferir perfil, vínculo, origem e ação em cada operação. |
| Supabase Realtime | Presença e avisos em [canais privados](https://supabase.com/docs/guides/realtime/authorization). Conferir autorização e validade antes de executar comandos. Recuperar a fila persistida após reconexão. |
| Gateway do projeto | Encaminhar Auth, API e Realtime por uma entrada própria atrás do Traefik. Restringir rotas administrativas e validar a passagem de WebSockets. |
| Aparelhos, nuvens e servidores pessoais | Ler o áudio diretamente da fonte autorizada. Manter o armazenamento próprio do Ouvira separado do disco e dos serviços de controle da VPS atual. O dispositivo de destino precisa ter acesso à faixa. |

A [instalação completa do Supabase](https://supabase.com/docs/guides/self-hosting/docker) pede no mínimo 4 GB de RAM, 2 núcleos e SSD de 40 GB. Essa é aproximadamente a capacidade total da máquina. O novo projeto dispensa Studio, Storage, transformação de imagens, funções e análise de logs no piloto. O consumo real da configuração reduzida depende de teste.

**Condições propostas para ativar o piloto.**

1. Revisar imagens antigas e cópias de recuperação antes de qualquer limpeza. Buscar pelo menos 20% de espaço livre após instalar o piloto. Se faltar espaço, manter o piloto em ambiente isolado e aplicar a política de custos antes de ativar a hospedagem.
2. Ensaiar em ambiente isolado com limites de memória e CPU. Simular reproduções independentes, festa, troca de rede e reconexão simultânea. Medir latência, erros, memória disponível e atividade de swap. Verificar que os demais sistemas mantêm o desempenho. Desativar somente o projeto Ouvira se houver regressão.
3. Confirmar cópia de segurança fora da VPS e ensaiar restauração em banco vazio. A inspeção não confirmou uma rotina de recuperação. Testar rejeição de credenciais de outro projeto, remoção de participante com canal aberto, envio de e-mail e entrada real com cada provedor ativo.
4. Validar a reprodução local e o controle na rede doméstica com a internet desligada. A falha da VPS pode interromper sincronização e controle remoto pela internet. Preservar as filas locais e descartar comandos vencidos na volta.

### Crescimento para milhares de usuários simultâneos

**Meta escolhida.** O primeiro grupo de convidados deve caber na capacidade medida para o piloto. A meta de milhares de pessoas conectadas vale para o ecossistema após a expansão. Ainda não há teste de carga que comprove a capacidade da VPS atual.

**Como reduzir o trabalho do servidor.** Cada player calcula o progresso da faixa a partir da última posição e do instante de reprodução. Enviar mudanças de faixa, pausa, busca e correções de posição quando necessário. Uma pessoa que só ouve música local pode continuar sem conexão permanente. No Connect e no Modo Festa, limitar cada canal aos aparelhos autorizados daquela sessão. Ao reconectar, aguardar intervalos crescentes com variação aleatória e recuperar as alterações desde a última versão conhecida.

**Como expandir.** Manter endereços públicos estáveis para poder mudar os serviços de máquina sem atualizar os aplicativos. Se a entrega do player Web disputar banda, servir os arquivos estáticos por uma rede de distribuição. Se as consultas e gravações ficarem lentas, revisar consultas, índices e limites de conexões e, se necessário, mover o PostgreSQL para uma máquina dedicada. Se o atraso vier das conexões simultâneas, separar o Realtime e testar a entrega entre instâncias antes de distribuir as conexões. Validar permissões, sessões e restauração após cada mudança.

**Ensaio proposto.** Começar com 30 usuários simulados e avançar para 100, 500, 1.000 e 3.000 em ambiente isolado, ampliando os recursos de teste conforme necessário. Contar separadamente pessoas, aparelhos, conexões abertas e mensagens entregues por segundo. Comparar uso pessoal em vários aparelhos, muitas festas pequenas e uma festa grande com votação simultânea. Repetir após queda de rede para verificar a recuperação das filas.

**Critérios iniciais propostos.** Em cada etapa, manter a carga por 30 minutos. Buscar confirmação pelo aparelho de destino em até 500 ms para 95% dos comandos pela internet em rede estável e menos de 1% de falhas técnicas. Não aceitar comandos duplicados, votos perdidos após confirmação ou acesso indevido. Interromper o avanço se a memória se esgotar, o uso de swap crescer de forma contínua ou houver degradação dos demais serviços. Corrigir o gargalo e repetir a etapa antes de ampliar os convites. Os números são metas de teste e poderão ser ajustados com medições reais.

## Biblioteca pessoal e grupos personalizados

**Preferências individuais.** Se duas pessoas ouvirem a mesma gravação em perfis diferentes, cada uma terá suas próprias estatísticas. Marcar uma faixa como favorita em um perfil não muda os favoritos do outro. O piloto já prevê que cada participante conecte a própria conta do Drive.

**Biblioteca privada.** Cada perfil mantém sua coleção pessoal. Participar de um grupo não abre a biblioteca privada aos demais integrantes.

**Grupos personalizados.** Uma pessoa pode participar de Família, Amigos e Igreja, por exemplo. Cada grupo tem sua coleção de músicas, suas playlists colaborativas e suas permissões. A mesma pessoa pode editar a playlist de um grupo e apenas ouvir em outro.

### Organizações, equipes e subgrupos

**Estrutura escolhida.** Uma organização pode reunir departamentos, equipes e subgrupos com bibliotecas independentes. Oferecer modelos para família, igreja, empresa e comunidade. Um grupo simples continua funcionando sem departamentos. Em uma igreja, por exemplo, o departamento de Música pode ter as equipes Coral e Banda. Cada equipe administra seu repertório e pode receber uma playlist comum do departamento.

**Cargos e delegação.** Oferecer cargos iniciais de proprietário, administrador, moderador, colaborador, membro e convidado. Permitir criar cargos com nome, cor, posição na hierarquia, permissões e validade. Cada participante pode acumular cargos, receber permissões individuais e exercer uma função temporária. Quem delega escolhe a equipe, as ações e o prazo. O administrador delegado só pode conceder os poderes que recebeu autorização para repassar.

| Ações configuráveis separadamente | Exemplo de delegação |
|---|---|
| Convidar, remover participantes e atribuir cargos | A coordenadora gerencia os integrantes do Coral, sem administrar a Banda. |
| Ver, ouvir, incluir faixas e editar playlists | Um músico edita o repertório de ensaio e só ouve a seleção oficial. |
| Aprovar envios, publicar, exportar, replicar, restaurar e excluir arquivos | Um moderador aprova gravações, mas não apaga originais nem muda o destino do backup. |
| Administrar fontes, cotas e benefícios | O responsável distribui a cota disponível dentro dos limites do plano. |
| Abrir festas, moderar a fila e controlar aparelhos | Um convidado pode conduzir a festa até o fim do evento. |
| Consultar a auditoria e aprovar ações administrativas | Um revisor acompanha apenas as ações das equipes sob sua responsabilidade. |

**Herança proposta.** Identificar a organização, a equipe e a origem usadas em cada pedido. Aplicar somente as regras marcadas para herança ao longo desse caminho. Uma equipe irmã permanece independente. Administrar participantes não dá acesso automático ao áudio. Compartilhar uma playlist com outra equipe não concede acesso à biblioteca inteira nem às credenciais da fonte.

**Conflitos e exceções.** Exigir uma autorização válida para a ação. Entre as regras aplicáveis, prevalece a mais restritiva. A posição do cargo não anula um bloqueio. Uma exceção explícita vale apenas para a restrição, pessoa, ação, recurso e contexto indicados. Para flexibilizar uma regra herdada, exigir autorização de quem controla essa regra ou de alguém com delegação específica. A exceção não remove outros bloqueios nem substitui a autorização da fonte.

**Aprovação e auditoria propostas.** Permitir que cada organização escolha quais ações exigem aprovação, quem pode decidir e se o solicitante precisa de um segundo responsável. Registrar pedido, decisão e execução separadamente, com responsável, equipe, ação, recurso, horário, resultado e mudança realizada. Revalidar os poderes antes de executar uma ação pendente. Uma aprovação anterior não mantém um cargo vencido. Limitar a consulta do histórico ao escopo autorizado e omitir credenciais e endereços privados.

**Exemplo de aceite.** Ana administra o Coral e é ouvinte na Banda. O departamento bloqueia exportações nas duas equipes. Ana edita a playlist do Coral, mas não a da Banda. Uma exceção explícita do departamento para exportar uma gravação do Coral não libera a cópia da Banda. O cargo temporário de Ana vence enquanto um convite aguarda aprovação. Conferir que o convite não é enviado, que o motivo fica registrado e que a biblioteca pessoal permanece intacta.

### Armazenamento pessoal e dos grupos

**Escolha confirmada.** Cada grupo poderá combinar fontes do proprietário, contribuições hospedadas pelos participantes, uma conta dedicada, espaço administrado pelo Ouvira e referências sem envio do áudio. A biblioteca pessoal continua privada. Conectar uma fonte não publica todas as suas pastas no grupo.

| Fonte | Como usar | O que conferir |
|---|---|---|
| Celular e computador | Reproduzir arquivos locais e escolher quais enviar ou manter offline. | Um caminho local não abre o arquivo em outro aparelho. |
| Google Drive | Usar a conta do participante, do responsável ou uma conta dedicada. | O piloto só pede leitura. Pedir permissão adicional para gravar. Em [pastas comuns do Drive](https://support.google.com/drive/answer/2424368?hl=pt-BR), o envio consome espaço de quem faz o upload, mesmo na pasta de outra pessoa. Nos [drives compartilhados da organização](https://developers.google.com/workspace/drive/api/guides/about-shareddrives), a propriedade é da organização. |
| OneDrive | Conectar pelo Microsoft Graph, independentemente do método de login no Ouvira. | Separar [leitura](https://learn.microsoft.com/en-us/graph/api/driveitem-get-content?view=graph-rest-1.0) e [envio](https://learn.microsoft.com/en-us/graph/api/driveitem-put-content?view=graph-rest-1.0). Obter o endereço temporário no momento da reprodução e nunca salvá-lo na playlist. |
| Dropbox | Oferecer uma pasta do aplicativo ou acesso autorizado à coleção existente. | A [permissão da pasta do aplicativo](https://developers.dropbox.com/oauth-guide) não permite ler a biblioteca fora dela. Explicar o alcance antes da conexão. |
| NAS e servidor doméstico | Conectar um armazenamento de rede compatível com [WebDAV](https://www.rfc-editor.org/rfc/rfc4918) por HTTPS ou um aplicativo servidor do Ouvira. | Testar leitura, envio, busca dentro da faixa e acesso a pastas separadamente. Mostrar apenas as operações compatíveis. |
| Computador como servidor | Parear o computador e disponibilizar somente as pastas escolhidas. Prever acesso doméstico e remoto com autorização revogável. | Testar suspensão, desligamento, mudança de rede e retomada. O acesso pela internet depende de um caminho de rede disponível. |
| Nuvem do Ouvira | Usar armazenamento de objetos separado da VPS atual, com espaço por plano e por grupo. | Medir armazenamento e tráfego antes de ativar. Validar acesso por arquivo e impedir leitura pública por padrão. Nenhum fornecedor contratado. |
| Somente referências | Compartilhar a sequência de faixas sem criar cópias. | Cada ouvinte precisa de uma fonte autorizada. Preservar na playlist as ocorrências sem correspondência. |

**Fluxo proposto.** Antes do envio, mostrar a conta de destino, quem terá acesso, a estimativa de espaço e qual cota será consumida quando conhecida. Se o responsável assumir o armazenamento, a gravação precisa ocorrer com autorização do destino. Não compartilhar as credenciais da conta. Se faltar espaço, manter o pedido pendente e oferecer outro destino permitido, sem transferir automaticamente o custo a outro integrante.

**Quando uma fonte fica indisponível.** Preservar a playlist e distinguir computador desligado, acesso revogado, autorização vencida e arquivo excluído. Procurar uma cópia já autorizada da mesma gravação, respeitando o contexto e a validade. Quando não houver cópia, indicar a indisponibilidade. A criação de cópias adicionais para manter a música acessível depende da política escolhida para o grupo.

**Validação proposta.** Montar uma playlist com uma faixa no computador, uma em nuvem e uma disponível nas duas fontes. Desligar o computador, testar a cópia autorizada, revogar o acesso à nuvem e reconectar. Conferir ordem, repetições e ausência de envios sem autorização. Repetir por provedor com duas contas, incluindo pasta somente para leitura e cota esgotada.

### Distribuição, redundância e recuperação

**Escolha confirmada.** As cinco modalidades podem coexistir. Cada pessoa ou grupo poderá definir regras por pasta, playlist e música. Configurar destinos autorizados, prioridade, reserva de espaço, número de cópias, horários e retenção de versões. O piloto gratuito continua sujeito às permissões dos arquivos e às cotas reais de cada destino.

| Modalidade | Comportamento esperado |
|---|---|
| Alternância entre fontes | Usar uma cópia existente e autorizada quando outra estiver inacessível. Não gravar novos arquivos. |
| Cópias preventivas | Preparar cópias antes de uma viagem, festa ou indisponibilidade prevista. Informar o que ainda depende de conexão. |
| Espelhamento automático | Manter destinos selecionados atualizados quando a origem mudar. Aplicar separadamente a regra de exclusão. |
| Backup manual ou agendado | Guardar versões recuperáveis por prazo ou quantidade configurável. Permitir restaurar uma faixa, uma coleção ou o catálogo. |
| Distribuição inteligente | Escolher onde gravar cada arquivo conforme espaço disponível, prioridades, permissões e redundância desejada. Reavaliar a escolha quando um destino atingir seu limite. |

**Exemplo.** Uma coleção de 60 GB pode ocupar 40 GB no Drive e 20 GB no OneDrive. Se o grupo quiser duas cópias de cada faixa, uma segunda cópia completa no NAS exige mais 60 GB, fora o histórico de versões. Se o NAS só tiver 30 GB disponíveis, mostrar quais faixas ainda precisam de outra cópia. Distribuir arquivos entre destinos não garante que cada faixa tenha uma reserva.

**Padrões propostos.** Manter a alternância entre cópias autorizadas disponível desde o início. Ativar gravações automáticas apenas nos destinos escolhidos. Distribuir arquivos inteiros e preferir destinos independentes para a segunda cópia. Exibir uma prévia com espaço, contas e alterações previstas. Uma autorização para ouvir ou baixar no aparelho não concede permissão para replicar o áudio em outra conta. Cópias internas de grupo continuam sujeitas ao prazo e à revogação da origem.

**Transferência e recuperação.** Um aparelho autorizado com acesso às duas pontas executa a cópia. Se estiver desligado, a tarefa aguarda. A VPS atual coordena o estado das tarefas sem receber o áudio. Revalidar permissão, revisão e espaço antes da gravação. Conferir o conteúdo no destino antes de contabilizar a cópia. Em caso de interrupção, retomar sem duplicar arquivos. Se faltar espaço ou permissão, manter o original e indicar a pendência. Uma redistribuição não deve apagar automaticamente a origem.

**Exclusões e versões.** Preservar o comportamento atual de [manter a cópia por padrão](../../app/src/main/java/app/ouvira/Catalog.kt) e [exigir confirmação de exclusão na origem](../../app/src/main/java/app/ouvira/LibraryFiles.kt). Falha de rede, pasta ausente ou perda de acesso não comprovam exclusão. Propor para o espelho manter, perguntar ou enviar a cópia gerenciada à lixeira após confirmação. Manter o histórico de backup independente do espelho. Se duas versões mudarem sem conexão, preservar ambas até a escolha do responsável. Restaurar como nova cópia por padrão e revalidar o acesso antes de restaurar material de grupo.

**Catálogo e áudio.** Informar separadamente se o backup contém os arquivos de áudio ou apenas playlists, favoritos e referências. Não incluir credenciais. Uma restauração do catálogo mantém a ordem e as repetições mesmo quando o áudio não está disponível.

### Compartilhamento configurável por grupo

**Configuração escolhida.** Cada proprietário pode usar uma coleção compartilhada, permitir contribuições dos participantes ou compartilhar apenas playlists. Pode autorizar ou bloquear downloads offline e exigir aprovação de novos envios. Essas regras valem para o respectivo grupo, sem mudar as preferências pessoais de quem participa.

| Exemplo de configuração | Ao adicionar uma gravação do celular | Escuta offline |
|---|---|---|
| Família usa uma pasta comum e aceita envios diretos. | O integrante autorizado envia a faixa selecionada para a pasta. | O proprietário permite downloads pelo Ouvira. |
| Igreja aceita contribuições com aprovação. | A gravação fica pendente até que uma pessoa autorizada aprove o envio. | O proprietário desativa downloads pelo Ouvira. |
| Amigos compartilha só playlists. | O grupo recebe a referência. Cada perfil procura uma cópia acessível entre as próprias fontes. | Uma cópia pessoal continua disponível. A playlist não distribui o áudio. |

**Proposta para aprovação.** Mostrar a faixa, o destino e os destinatários antes de enviar. Manter o áudio pendente fora da pasta acessível ao grupo até a aprovação. Esconder a faixa só na interface deixaria o arquivo visível pelo Drive. A recusa deve preservar o original de quem enviou.

**Dependências do Drive.** A [pasta privada do aplicativo](https://developers.google.com/workspace/drive/api/guides/appdata) não permite compartilhar arquivos entre usuários. A proposta de envio exigiria um destino separado, com [permissões de acesso aos arquivos](https://developers.google.com/workspace/drive/api/guides/manage-sharing) e [autorização de gravação](https://developers.google.com/workspace/drive/api/guides/api-specific-auth). O [navegador atual](../../app/src/main/java/app/ouvira/MainActivity.kt) começa em “Meu Drive”. Validar com duas contas o acesso às pastas de outras pessoas.

### Escuta, cópias internas e exportação

**Configuração escolhida.** O proprietário define as permissões do grupo e pode definir regras para um participante, uma playlist ou uma faixa. São três modalidades de acesso pelo Ouvira.

| Modalidade | O que o participante pode fazer |
|---|---|
| Somente online | Ouvir a faixa pela conexão com a fonte, sem salvá-la para escuta offline pelo grupo. |
| Offline no Ouvira | Guardar uma cópia interna com validade configurável e ouvir sem sinal durante o prazo. |
| Exportação autorizada | Salvar um arquivo permanente fora do Ouvira. A validade da cópia interna não se aplica ao arquivo exportado. |

**Regra mais restritiva com exceções explícitas.** Para cada ação, prevalece a restrição mais forte entre as regras herdadas aplicáveis e as do grupo, dos cargos, do perfil, da playlist e da faixa. Uma autorização geral para baixar não supera um bloqueio específico. O proprietário pode abrir uma exceção a uma regra sob seu controle apenas para a pessoa, a faixa e a ação selecionadas no grupo. As demais restrições continuam valendo.

| Exemplo na playlist Ensaio | Resultado esperado |
|---|---|
| João pode baixar a playlist, mas uma gravação está marcada como “Somente online”. | João só consegue ouvir essa gravação pela internet usando a fonte do grupo. |
| O proprietário autoriza João a guardar uma cópia interna dessa gravação. | João pode ouvi-la offline pelo prazo permitido. A exceção não libera a exportação do arquivo. |
| Outra pessoa tenta baixar a mesma gravação ou João tenta baixar outra faixa bloqueada. | O bloqueio continua valendo. |
| João já tem uma cópia independente na biblioteca pessoal. | A restrição do grupo não afeta o arquivo pessoal. |

**Proposta para downloads agendados.** Se o pedido aguardar Wi-Fi, conferir novamente as permissões antes de iniciar a transferência e antes de disponibilizar a cópia. Testar uma exceção revogada durante a espera. A [fila atual](../../app/src/main/java/app/ouvira/Transfers.kt) identifica o pedido pela música. Para aplicar a regra, será preciso conservar também o perfil, a origem, o grupo, a playlist quando aplicável e a ação solicitada.

**Proposta de interface.** Antes de salvar uma regra, mostrar o resultado para a pessoa selecionada e indicar qual regra prevaleceu. Ao baixar uma playlist, informar quantas faixas serão salvas, quais dependem de conexão e quando as cópias vencem.

**Limite do controle.** Hoje o [download pessoal](../../app/src/main/java/app/ouvira/Transfers.kt) grava um arquivo em uma pasta escolhida pelo usuário. A [sincronização](../../app/src/main/java/app/ouvira/LibraryFiles.kt) preserva cópias quando perde acesso à origem. Bloquear downloads no Ouvira não revoga [permissões externas do Drive](https://support.google.com/drive/answer/7166529?hl=pt-br) nem recolhe arquivos já exportados.

### Validade das cópias internas e Modo Viagem

**Cinco modalidades configuráveis.** O proprietário pode escolher a validade por grupo, participante, playlist ou faixa. A regra mais restritiva continua valendo, salvo exceção explícita. Esses prazos se aplicam às cópias internas dos grupos. As músicas pessoais e os arquivos já exportados permanecem independentes.

| Modalidade | Quando a cópia interna pode tocar |
|---|---|
| Sem vencimento programado | Enquanto o acesso estiver autorizado. O aparelho pode demorar a receber uma revogação quando estiver sem conexão. |
| Renovação automática | Até o fim do período vigente. Ao confirmar a autorização pela internet, o Ouvira renova o prazo e permite antecipar a renovação antes de viajar. |
| Data fixa | Até a data definida pelo proprietário. Uma renovação geral não estende essa data. |
| Prazo após o download | Durante o intervalo configurado a partir da conclusão do download. Reconectar, por si só, não reinicia a contagem. |
| Durante o evento | Aplicar a [política de contingência](#contingência-e-recuperação-de-eventos) definida pelo evento, grupo e faixa. Encerrar o acesso temporário ao confirmar o fim da sessão ou atingir o prazo autorizado, o que ocorrer primeiro. |

**Preparação da viagem.** Avisar sobre cópias próximas do vencimento e renovar antecipadamente as elegíveis enquanto houver conexão. A proposta é separar as músicas válidas até a volta das que podem vencer no caminho. Uma tentativa de renovação sem resposta não confirma uma extensão.

**Exemplo de validação.** Em uma viagem de cinco dias, duas faixas vencem amanhã. A primeira tem prazo renovável de sete dias e recebe a renovação antes da partida. A segunda tem data fixa. Só a primeira cobre a viagem inteira. Conferir a indicação no celular e testar a reprodução pelo Android Auto sem sinal antes e depois do vencimento.

**Proposta para saída e vencimento.** Usar [armazenamento privado do aplicativo](https://developer.android.com/training/data-storage/app-specific) para cópias internas. Encerrar o acesso por aquele grupo quando o aparelho confirmar a saída ou quando vencer o prazo, o que ocorrer primeiro. Uma falha de rede não equivale a uma revogação.

**Origem de cada cópia.** O [índice atual](../../app/src/main/java/app/ouvira/LibraryIndex.kt) agrupa cópias confirmadas na apresentação e conserva as referências originais. A proposta é verificar permissões por perfil e origem mesmo quando a interface mostrar uma única música. Uma licença de escuta em outro grupo não deve autorizar a exportação de uma cópia restrita.

**Verificação proposta.** Usar um perfil que pertence a dois grupos e um integrante exclusivo de cada um. Conferir o acesso ao áudio antes e depois da aprovação, inclusive pelo Drive. Remover um membro enquanto ele está offline e testar a reconexão. Preservar o acesso independente à mesma gravação pela biblioteca pessoal ou por outro grupo. Uma falha de rede não comprova que alguém saiu.

## Modo Festa e eventos

**Sistema completo escolhido.** Iniciar uma festa na hora ou agendar um evento com horário, salas, repertório, aparelhos, DJs e regras próprias. O anfitrião pode combinar as modalidades por sala. A fila de uma festa permanece separada das filas pessoais.

| Modalidade | Participação |
|---|---|
| Colaborativa | Convidados sugerem ou adicionam faixas do repertório permitido. O anfitrião pode exigir aprovação e moderar pedidos e reações. |
| Jukebox | Definir pedidos por participante e por rodada. Alternar os participantes para evitar que uma pessoa domine a fila. |
| DJ central | Um ou mais DJs autorizados avaliam sugestões e escolhem a ordem. Delegar separadamente o direito de aprovar, reordenar, pausar ou pular. |
| Democrática | Os votos ordenam os pedidos elegíveis. Permitir votação para pular a faixa atual e escolher o próximo gênero, com limites de repetição e critérios por sala. |

**Entrada pelo navegador.** Permitir participação sem cadastro por QR Code ou link temporário. Mostrar apenas o repertório e os controles autorizados para a sala. O anfitrião pode fechar a entrada, remover convidados e revogar convites. O código da festa não vincula uma conta, não autoriza acesso a pastas e não dá controle permanente do aparelho.

**Regras propostas para pedidos e votos.** Começar com um voto por participante por proposta, alterável até o fechamento. Reenviar um voto após reconexão não aumenta a contagem. Desempatar pelo pedido mais antigo. O anfitrião configura o mínimo de votos para pular, o intervalo antes de repetir músicas e os limites de pedidos e reações. Um pedido aprovado ainda precisa passar pelas regras do perfil e pelo acesso à música no aparelho de destino.

**Salas e reprodução sincronizada.** Uma sala pode usar vários aparelhos para a mesma fila, enquanto outra toca uma seleção diferente. Por exemplo, sala e varanda acompanham a pista e a TV do salão conduz o karaokê. Antes de iniciar em conjunto, verificar se cada aparelho consegue abrir a mesma versão da gravação. Coordenar a posição e o instante de início pelo Connect, medir o desvio ao longo da faixa e corrigir a diferença. Se um aparelho não tiver acesso ou perder a sincronia, sinalizar o problema e permitir que volte sem reiniciar a sala. A precisão depende de testes com aparelhos e saídas de áudio reais.

**Telão e karaokê.** Exibir a faixa atual, os próximos pedidos, reações moderadas e o QR Code da sala. Para o karaokê, propor uma fila de cantores, destaque do trecho em andamento e ajuste de tempo com [letras sincronizadas já associadas no Android](../../app/src/main/java/app/ouvira/Sheets.kt). Usar a versão instrumental quando disponível e autorizada. Avisar antes da escolha se faltar letra sincronizada ou acompanhamento. Não mostrar notificações pessoais, caminhos de arquivos ou dados de contas no telão.

**DJ assistido por IA.** Sugerir próximas faixas a partir do repertório autorizado, dos votos, do gênero escolhido e das últimas músicas tocadas. Indicar o motivo da sugestão. O DJ humano pode recusar ou trocar a faixa. Manter os pedidos e a votação funcionando com a assistência desligada ou indisponível.

### Contingência e recuperação de eventos

**Escolha confirmada.** Cada evento pode preparar conteúdo offline, nomear um anfitrião reserva, transferir a administração automaticamente, operar na rede local e recuperar a sessão após uma queda. Configurar a validade das cópias temporárias por evento, grupo e música. Preservar as regras de perfil e playlist, com a restrição mais forte e as exceções explícitas já definidas.

**Antes da festa.** Conferir pelo aparelho principal e pelo reserva quais músicas, letras e filas estarão disponíveis até o fim previsto. Baixar somente cópias autorizadas. Mostrar o que está pronto, o que vence antes da hora e o que depende da internet. Confirmar os poderes do substituto e testar o controle na rede local antes de receber convidados.

| Falha | Comportamento previsto |
|---|---|
| Cai a internet, mas a rede local continua | A sala mantém a fila e o controle pelos aparelhos autorizados que ainda se comunicam. Registrar votos localmente. Indicar as faixas que dependem de uma fonte inacessível. |
| Desliga o celular do anfitrião | Se o aparelho que mantém a sessão segue ativo, continuar a reprodução e transferir os controles permitidos ao reserva conforme a regra do evento. |
| Falha o aparelho que mantém a sessão | O reserva assume automaticamente quando puder confirmar que é o único autorizado a conduzir a sala. Recuperar a última fila e posição confirmadas, respeitando o acesso às fontes do substituto. |
| A rede se divide e duas partes não conseguem se comunicar | Evitar duas administrações simultâneas. Sem confirmação de autoridade, preservar a última fila válida, limitar a reprodução aos prazos autorizados e manter novas solicitações pendentes. |

**Prazos sem contato com a sessão.** Oferecer interrupção imediata das cópias temporárias, tolerância configurável ou reprodução até o encerramento programado. A continuidade automática usa apenas faixas disponíveis e ainda autorizadas. A perda da internet, por si só, não inicia a tolerância quando a sessão local continua acessível. Como padrão proposto, contar o prazo desde a última confirmação válida da sessão, sem reiniciar a contagem ao reabrir o aplicativo. Uma troca de anfitrião não amplia o prazo da música.

**Exemplo.** A festa acaba às 23h. A última confirmação ocorre às 21h40 e o grupo permite 30 minutos sem contato. Uma faixa autorizada até 21h50 perde a autorização às 21h50. Outra, sem prazo adicional, pode tocar até 22h10. Uma cópia pessoal independente continua disponível ao titular.

**Retorno e encerramento.** Ao reconectar, recuperar primeiro o estado vigente da sala. Sincronizar votos e pedidos autorizados ainda válidos uma única vez. Avisar quando uma votação já tiver terminado. Descartar comandos antigos de pausa, avanço ou troca de DJ. Ao encerrar o evento, invalidar convites e comandos e interromper o acesso às cópias exclusivas da festa. Um aparelho isolado pode só receber a informação ao se reconectar, por isso o prazo offline precisa valer também sem rede. Preservar as bibliotecas e filas pessoais.

## Central de estatísticas, Replay e análises inteligentes

**Ponto de partida.** O Android já mede [tempo efetivo de reprodução](../../app/src/main/java/app/ouvira/Listening.kt), compara períodos e mostra horários, dias ativos, sequências, músicas, artistas e álbuns. [Minha escuta](../../app/src/main/java/app/ouvira/ListeningScreen.kt) oferece o Top 100 anual por tempo e o [Replay](../../app/src/main/java/app/ouvira/Replay.kt) já tem retrospectiva compartilhável. Preservar esses recursos e atribuir os registros antigos ao perfil inicial, sem deduzir quais pessoas estavam presentes.

**Escopo escolhido.** Oferecer retrospectivas semanais, mensais e anuais, comparação entre períodos equivalentes, horários mais frequentes, gêneros favoritos, rankings opcionais e descoberta de tendências. Mostrar quando faltar identificação de gênero ou histórico suficiente. Distinguir quantidade de reproduções, tempo tocado e votos recebidos.

| Visão | Perguntas que o relatório responde |
|---|---|
| Pessoal | Quais músicas, artistas e gêneros eu mais ouvi? O que descobri neste período? |
| Família | Quais artistas aparecem entre os perfis que autorizaram a comparação? Como variou a escuta compartilhada? |
| Grupo ou equipe | Qual repertório ganhou espaço? Quais músicas voltaram a ser ouvidas? |
| Evento e sala | O que tocou, por quanto tempo e em qual sala? Quais pedidos receberam mais votos? |

**Destino da escuta coletiva.** Cada evento poderá manter o histórico só no evento, incluir apenas o anfitrião, oferecer a inclusão aos participantes identificados ou separar os registros por contexto. A proposta inicial é manter a festa fora do Replay pessoal. Cada perfil elegível escolhe separadamente se deseja incluir sua participação no histórico, usá-la para recomendações e aparecer em rankings. Permitir contribuições apenas durante o período de participação confirmado. Convidados anônimos não recebem histórico pessoal.

**Privacidade proposta.** Relatórios pessoais ficam privados por padrão. Administrar um grupo não abre os históricos individuais. Mostrar totais coletivos conforme as permissões e ocultar recortes que revelem a escuta privada de uma única pessoa. Perfis infantis ficam fora dos rankings compartilhados por padrão. Antes de compartilhar o Replay, mostrar uma prévia que respeite as restrições da biblioteca e permita omitir dados pessoais.

**Contagem proposta.** Uma faixa de quatro minutos sincronizada em três aparelhos da mesma sala soma quatro minutos à sala. Uma segunda sala independente pode tocar ao mesmo tempo. Exibir duração do evento separada da soma dos minutos de cada sala. Um perfil que entrou na metade e optou por registrar a participação recebe no máximo os dois minutos restantes, sem duplicar o tempo se também for anfitrião. Registrar participação não comprova que a pessoa ouviu cada segundo. Pausas, trechos pulados, troca de aparelho e reenvio após queda não geram tempo extra.

**Análises com IA.** Calcular totais e comparações a partir dos registros. Usar a IA opcional para explicar tendências e sugerir músicas com base nos contextos autorizados pelo perfil. Mostrar o período e o motivo de cada sugestão. Se o histórico for insuficiente, sinalizar a limitação. Manter a consulta local e as retrospectivas disponíveis sem IA.

## Ouvira Connect na rede local e pela internet

**Na rede local.** Com o celular e a TV já vinculados e com comunicação direta pela rede doméstica, será possível pausar e avançar faixas mesmo com a internet fora do ar. Para testar, manter o roteador ligado, cortar a conexão externa e usar músicas disponíveis na TV.

**Entre redes.** Com o celular no 5G e a TV conectada à internet em casa, será possível controlar a reprodução da TV. O projeto exclusivo do Ouvira usará o Realtime para avisar o destino de novos comandos. Usar o mesmo identificador nas duas redes para aplicar cada comando uma única vez. Descartar comandos vencidos ao reconectar.

**Proposta para a troca de rede.** Preferir a conexão local quando disponível. Ao sair do Wi-Fi e entrar no 5G, manter a TV como destino. Verificar que um toque em “Próxima” avança uma única faixa. Se as duas conexões falharem, manter a reprodução local e descartar comandos vencidos ao reconectar.

**Proposta para preservar a privacidade.** Vincular os aparelhos com confirmação e permitir revogar o acesso. O Connect transporta a identificação dos aparelhos, os comandos e o estado da sessão. A TV acessa o áudio diretamente de uma fonte autorizada. Parear um controle não compartilha a biblioteca.

**Dependências.** O piloto Android funciona sem servidor intermediário. A infraestrutura adicional prevista atende ao controle entre redes. Mesmo [conexões diretas via WebRTC](https://webrtc.org/getting-started/peer-connections) podem precisar de serviços para localizar e conectar as pontas. No navegador, conferir as [permissões de acesso à rede local](https://developer.chrome.com/release-notes/147).

Para um backup pessoal opcional, avaliar a [pasta privada do aplicativo no Drive](https://developers.google.com/workspace/drive/api/guides/appdata), que exigiria autorização adicional. O histórico sincronizado e os comandos imediatos teriam funções separadas no Supabase.

## Central universal de integração musical

**Escolha confirmada.** Reunir Spotify, YouTube Music, Apple Music, Deezer, Amazon Music, SoundCloud e Last.fm em uma área de integrações. Incluir M3U, M3U8, CSV, JSON e XML. Permitir importação única, abertura de links compartilhados, acompanhamento de alterações na origem, sincronização nos dois sentidos e migração entre serviços quando houver suporte e autorização para cada operação. Mostrar separadamente o que está disponível, o que exige conexão e o que ainda depende do provedor.

**Primeira entrega proposta.** Processar no aparelho os arquivos escolhidos pelo usuário. Identificar o formato e a estrutura antes de importar. Começar por listas M3U/M3U8 de arquivos, JSON de playlists do Spotify, CSV de playlists do Takeout e XML exportado pelo app Música. Permitir mapear colunas em CSV e explicar estruturas incompatíveis. Não tratar manifestos de streaming como arquivos de músicas. Validar amostras reais antes de anunciar cada formato.

### Possibilidades por serviço

Levantamento documental de 28/12/2026. Nenhuma conta foi conectada. A disponibilidade técnica de uma operação não confirma que a integração do Ouvira esteja aprovada.

| Serviço | Caminho previsto e limites |
|---|---|
| Spotify | Priorizar os [dados exportados](https://support.spotify.com/us/article/understanding-your-data/) das playlists próprias. A [política da plataforma](https://developer.spotify.com/personal/documentation/policy) restringe integrações com outros serviços e limita a exceção de transferência a dados pessoais e metadados das próprias playlists. Manter a conexão direta desativada até validar o caso de uso, os perfis elegíveis e a distribuição. |
| YouTube Music | Ler o [arquivo de portabilidade](https://developers.google.com/data-portability/schema-reference/youtube), que pode trazer apenas o ID do vídeo e a data de inclusão. A [API de playlists do YouTube](https://developers.google.com/youtube/data/reference/rest/v3/playlistItems) permite consultar e alterar itens elegíveis. Conferir o resultado no YouTube Music, que [filtra itens não musicais](https://support.google.com/youtubemusic/answer/7205933?hl=pt-BR). |
| Apple Music | Começar com [XML do app Música no Mac](https://support.apple.com/pt-br/guide/music/mus27cd5060f/1.7/mac/27). Avaliar [leitura](https://developer.apple.com/documentation/applemusicapi/get-a-library-playlist) e [criação de playlists](https://developer.apple.com/documentation/applemusicapi/create-a-new-library-playlist) com autorização do MusicKit. Separar essa conexão da opção de login com a Apple. |
| Deezer | Aceitar arquivos compatíveis fornecidos pelo usuário. Confirmar acesso para novos aplicativos antes do conector direto, pois a [comunidade oficial relata restrições de cadastro](https://en.deezercommunity.com/features-feedback-44/request-for-permission-to-use-the-deezer-api-for-a-commercial-web-application-83619?postid=269448). |
| Amazon Music | Prever arquivos compatíveis. A [API oficial](https://developer.amazon.com/docs/music/API_web_overview.html) está em beta fechado para desenvolvedores aprovados. |
| SoundCloud | Avaliar [consulta, criação e alteração de playlists](https://developers.soundcloud.com/docs/api/guide) do usuário. Validar o uso com os [termos do provedor](https://developers.soundcloud.com/docs/api/terms-of-use) antes de ativar o conector. |
| Last.fm | Priorizar o [registro opcional de escutas](https://www.last.fm/zh/api/intro) com consentimento por perfil e prevenção de duplicatas. Validar acesso ao histórico e condições comerciais. Não pressupor edição de playlists. |

### Correspondência, atualização e migração

1. **Receber e conferir.** Identificar conta, origem e destino. Para um link, usar apenas conexões oficiais disponíveis e autorizadas. Se a consulta não for possível, oferecer abrir no serviço original ou escolher um arquivo. Importar uma playlist não transfere o áudio do streaming.
2. **Encontrar as músicas.** Comparar identificadores compatíveis, artista, título, duração, álbum e versão. Distinguir gravação, arquivo e posição na lista. Duas cópias da mesma gravação podem aparecer como uma opção na biblioteca enquanto a sequência A, B, A continua com três itens. Não trocar automaticamente uma versão de estúdio por uma ao vivo, editada ou explícita.
3. **Revisar e recuperar.** Apresentar itens encontrados, duvidosos, ausentes e indisponíveis. Preservar a posição de cada pendência, permitir associação manual e repetir a busca quando novas fontes forem conectadas. Se houver apenas um ID externo, não inventar título ou artista. Revalidar a permissão antes de reproduzir ou baixar.
4. **Comparar e atualizar.** Escolher por lista entre cópia independente, acompanhamento da origem ou sincronização bidirecional. Mostrar adições, remoções, mudanças de ordem e conflitos em relação à última versão confirmada. Para arquivos, comparar por nova importação. Para APIs, habilitar apenas as operações permitidas. Perda de acesso não equivale a exclusão.
5. **Migrar com prévia.** Conferir permissões de saída e de entrada. Propor criar uma nova playlist no destino sem alterar a original. Mostrar o que ficará de fora, pedir confirmação antes de gravar externamente e conferir o resultado após a gravação. Retomar falhas parciais sem repetir itens já confirmados. Desvincular a conta interrompe novas sincronizações e aplica as exigências do provedor para os dados vinculados.

### Exemplo de importação

Em uma lista fictícia de 150 músicas, 82 já estão no celular, 38 existem apenas no Drive e 30 não foram encontradas. Se as cópias estiverem válidas, 82 tocam sem internet agora. Com os 38 downloads concluídos, 120 tocam offline. As outras 30 continuam visíveis para procurar ou associar mais tarde.

Uma correspondência duvidosa, como uma versão ao vivo no lugar da gravação de estúdio, iria para revisão. Importar a lista não daria acesso aos arquivos de streaming. Para o YouTube Music, confirmar se o arquivo exportado contém dados suficientes antes de oferecer a mesma experiência.

## Central universal de busca, recuperação e downloads

**Escolha confirmada.** Reunir pesquisa, músicas pendentes, transferências e organização da biblioteca. Uma pessoa poderá procurar uma música diretamente ou abrir as pendências de uma playlist importada. Mostrar a diferença entre localizar uma gravação, associá-la à playlist e obter uma cópia offline.

**Busca e recuperação.** Procurar primeiro nas fontes que o perfil pode consultar, incluindo celular, computador, pastas monitoradas, nuvens, NAS, servidores pessoais e coleções de grupos. Permitir busca externa em catálogos autorizados e abertura no serviço original. Preservar na lista a posição de cada ocorrência ausente e indicar o motivo quando conhecido. Uma fonte desconectada, uma autorização vencida e uma música ainda não identificada exigem ações diferentes.

| Resultado | Ação proposta |
|---|---|
| Gravação já confirmada e disponível em outra fonte autorizada | Recuperar o vínculo automaticamente e avisar a pessoa, sem criar outra cópia física. |
| Só há semelhança de título, artista ou duração | Mostrar opções para ouvir a versão disponível e confirmar a associação. Preservar decisões manuais. |
| O arquivo ainda não apareceu | Manter em Pendentes. Repetir a busca ao atualizar uma pasta ou conectar uma fonte e avisar quando houver correspondência. |
| O resultado é uma página de streaming | Abrir a página oficial ou importar referências quando permitido. Não extrair o áudio. |
| O resultado é um arquivo pessoal ou uma faixa com download autorizado | Mostrar fonte, tamanho quando conhecido, formato, destino e permissões. Oferecer download individual ou em lote. |

**Catálogos e links.** Receber links HTTPS diretos de arquivos autorizados pelo compartilhamento do Android ou pela central. Validar a origem e o conteúdo antes de incorporar o arquivo. Como candidato para teste, a [API do Jamendo](https://developer.jamendo.com/v3.0/tracks) informa por faixa se o artista permite download. Verificar também a licença da obra e os [termos de uso do catálogo](https://devportal.jamendo.com/api_terms_of_use) antes de integrar ou ativar planos pagos. Permissão de escuta não implica autorização para baixar, redistribuir ou converter.

**Gerenciador de downloads.** Ampliar a [fila existente](../../app/src/main/java/app/ouvira/Transfers.kt), que já recebe lotes, limita o uso de rede e confere a cópia. Adicionar seleção de itens, progresso individual e total, pausa, cancelamento e nova tentativa apenas dos itens com falha. Retomar do último trecho quando a fonte aceitar e a revisão continuar igual. Mostrar quando for necessário reiniciar o arquivo. Respeitar espaço disponível, preferências de rede e regras de cada grupo. Manter os downloads automáticos configurados para as origens escolhidas. Descobrir uma faixa em uma fonte nova não autoriza gravá-la automaticamente.

**Conversão e organização.** Para arquivos pessoais, permitir selecionar formato, qualidade e destino de saída. Preservar o original por padrão. Não prometer ganho de qualidade ao converter uma origem com perdas. Aproveitar a [leitura de metadados e capas](../../app/src/main/java/app/ouvira/LibraryFiles.kt) e oferecer correção automática de título, artista, álbum e capa com fontes permitidas. Mostrar uma prévia da organização por artista e álbum, sinalizar nomes repetidos e diferenciar ajustes no catálogo de alterações nos arquivos. Reorganizar sem quebrar playlists, favoritos ou histórico.

**Primeira entrega proposta.** No Android, ligar as pendências da importação ao índice local e ao Drive, reencontrar arquivos após a sincronização e baixar os itens autorizados com a fila atual. Depois ampliar para links diretos, outras fontes e conversão. Validar cada operação por plataforma. O [leitor atual](../../app/src/main/java/app/ouvira/Drive.kt) atende ao Drive e a arquivos disponibilizados pelo Android.

## Ouvira 0.2.0 em quatro frentes paralelas

**Prioridade escolhida.** A próxima atualização reúne as quatro frentes. O [plano de orquestração](orquestracao-0.2.0.md) distribui as responsabilidades por dificuldade, define os pontos de integração e descreve como conferir a entrega conjunta. O coordenador Astra cuida da base compartilhada e da integração Android enquanto os quatro responsáveis trabalham em paralelo. Usar esforço `medium` no Opus e `high` no Astra, Sol, Neon e Helium.

| Frente | Responsável proposto | Resultado esperado |
|---|---|---|
| Biblioteca e músicas | GPT-6.2 Sol | Coordenar a central de integração, importar e comparar playlists, conciliar alterações permitidas, organizar músicas, centralizar downloads autorizados, restaurar backup e preparar a viagem. |
| Contas, perfis e grupos | Claude Opus 5.6 | Separar dados pessoais, sincronizar dispositivos, compartilhar playlists e aplicar permissões por grupo, incluindo a participação em festas. |
| Multiplataforma | Gemini 4 Neon | Reproduzir no Windows, na Web e no Android TV/Google TV, controlar pelo Android e transferir a reprodução com o Ouvira Connect. |
| Inteligência e experiência musical | Gemini Helium | Oferecer DJ, rádio da faixa, recomendações, reconhecimento musical, melhorias de áudio e personalização. |

O planejamento parte do piloto Android 0.1.9. O primeiro teste integrado inclui Android TV e Google TV. As demais plataformas entram nas [etapas de expansão](#plataformas-e-etapas-de-expansão).

## O que já existe no código

- O [catálogo](../../app/src/main/java/app/ouvira/Catalog.kt) armazena playlists com nome e IDs. O [índice](../../app/src/main/java/app/ouvira/LibraryIndex.kt) remove IDs repetidos em operações de edição. Para conservar duas ocorrências intencionais da mesma música, será preciso distingui-las de cópias físicas do mesmo arquivo.
- O [Modo Viagem](../../app/src/main/java/app/ouvira/LibraryScreen.kt) e a aba Offline do [Android Auto](../../app/src/main/java/app/ouvira/CarLibrary.kt) consideram a presença de uma cópia local. O [player](../../app/src/main/java/app/ouvira/MusicService.kt) também verifica se o arquivo abre. Para grupos, os três precisarão considerar a validade da autorização. A [fila de transferências](../../app/src/main/java/app/ouvira/Transfers.kt) já respeita a preferência de rede.
- A [integração com o Drive](../../app/src/main/java/app/ouvira/Drive.kt) pede leitura. O [manifesto](../../app/src/main/AndroidManifest.xml) desativa backup padrão e não declara recebimento de links compartilhados. Exportação manual e envio automático ao Drive têm requisitos diferentes.
- O [serviço de música](../../app/src/main/java/app/ouvira/MusicService.kt) grava uma fila e uma posição no banco do celular. O [Android Auto](../../app/src/main/java/app/ouvira/CarLibrary.kt) consulta essa mesma posição. O favorito fica na faixa e o [histórico de escuta](../../app/src/main/java/app/ouvira/Listening.kt) registra música, dia, hora e duração. Esses dados ainda não distinguem perfis.

## Verificação antes de liberar o piloto

Executar o [cenário de aceite conjunto](orquestracao-0.2.0.md#cenário-de-aceite-conjunto) e registrar o resultado por cliente. Confirmar a preservação da instalação anterior, o isolamento dos perfis, a reprodução offline e o limite financeiro. Separar testes com dados simulados, integrações reais e testes físicos que ainda faltam. Uma eventual publicação exige uma decisão própria.
