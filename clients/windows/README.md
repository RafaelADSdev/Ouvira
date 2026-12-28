# Ouvira Windows (0.7.0)

Em **Conectividade**, você compartilha arquivos de áudio locais na rede Wi-Fi por HTTPS e troca seleções portáteis com amigos, seguindo o [contrato 0.7.0](../../docs/contrato-0.7.0.md).

- **Biblioteca do PC v1.** Escolha explicitamente os arquivos de áudio locais (sem atalhos/links simbólicos nem arquivos somente na nuvem, até 500 faixas), selecione o IPv4 privado da LAN (RFC1918), marque o consentimento e ative o servidor HTTPS na porta **47824** com certificado efêmero autoassinado em memória (SAN com o IP escolhido). O aplicativo gera o endereço copiável `https://<ip>:47824/#sha256=<64 hex>` e, separadamente, o código temporário de 8 dígitos (uso único em até 120 s). O servidor começa desligado, dura no máximo 2 horas, não altera o firewall do Windows, não usa rede pública, não envia cookies/CORS/redirecionamentos e não grava dados de conexão em disco. Mudar de perfil, alterar a lista de arquivos, revogar ou fechar o app encerra a sessão e interrompe streams ativos imediatamente.
- **Rotas suportadas.** `POST /v1/pair` (limite por IP e global, token de 32 bytes em RAM por até 3600 s), `GET /v1/tracks` (IDs aleatórios por sessão, sem caminhos), `GET`/`HEAD /v1/audio/<UUID>` (com `Accept-Ranges: bytes`, faixa única `206` + `Content-Range`, inválida `416` e proteção contra substituição de arquivo) e `POST /v1/leave`.
- **Seleção para amigos v1 (`.ouvira.json`).** Exporte a fila atual em UTF-8 após prévia e confirmação (até 256 KiB, 1–500 itens, nome 1–64 caracteres, apenas título, artista, álbum e duração, sem caminhos, URLs, e-mails, UUIDs, tokens, áudio ou capas). Na importação, o app valida estritamente o formato e as regras da 0.2.4, mostra ausências e ambiguidades, revalida o perfil e todas as ocorrências localmente e só substitui a fila com confirmação e correspondência autorizada completa, preservando a fila anterior e a ordem `A–B–A`. Funciona também no modo visitante e sem servidor.

Em **Áudio e filas (0.6.0)**, cada visitante, conta sem perfil e perfil pessoal tem seus próprios ajustes de som e filas locais.

- **Volume uniforme.** Vem desligado. Quando ligado, o Ouvira analisa até os primeiros 45 segundos de áudio decodificado, desconsidera blocos quase silenciosos e aplica ao player a atenuação necessária para aproximar a faixa de −18 dBFS RMS. Na primeira abertura, o início aguarda a análise por até seis segundos. O resultado fica em memória e é reutilizado enquanto o arquivo corresponder à versão analisada. Faixas mais baixas mantêm o volume escolhido no aplicativo. O recurso não altera o volume do Windows nem os arquivos.
- **Equalizador por saída.** Crie um perfil de som e ajuste graves, médios e agudos entre −9 e +9 dB. Use **Vincular à saída atual** para ativar o perfil automaticamente naquela saída padrão de multimídia do Windows. Em **Seleção do perfil**, escolha **Manual** para manter o perfil quando a saída mudar ou quando o Windows não conseguir identificá-la.
- **Reprodução com EQ.** A Media Foundation decodifica o áudio e o Ouvira aplica os filtros ao PCM antes de enviá-lo ao WASAPI em modo compartilhado, com margem de sinal para os reforços. O equalizador trabalha com fontes mono e estéreo. Se o formato, o decodificador ou a saída não aceitar esse caminho, o Ouvira retoma a posição pelo player padrão do WPF, sem EQ, e informa a condição na central. O volume uniforme continua disponível quando a análise do arquivo funciona.
- **Filas salvas.** Salve a fila atual com um nome ou crie uma fila vazia para montar outra. Ao abrir uma fila salva, o Ouvira registra o ponto da fila anterior e abre a escolhida em pausa. Ordem, ocorrências repetidas como `A, B, A`, posição, repetição, ordem aleatória e exigência de cópias offline são preservadas. A restauração confere todas as faixas e o escopo antes da troca. Renomear mantém o conteúdo. Excluir uma fila ativa mantém a reprodução na fila sem nome.
- **Dados locais.** As filas e os ajustes ficam em `%LOCALAPPDATA%\Ouvira\queues-*.json` e `%LOCALAPPDATA%\Ouvira\audio-*.json`. A fila anterior de `windows-state.json` passa para o visitante. As sessões e o backup portátil da Central de biblioteca continuam disponíveis.

- **Central de biblioteca → Faixas.** Busque uma música e corrija título, artista e álbum ou volte aos valores originais. Escolha uma capa PNG ou JPEG de até 5 MiB e 4096 × 4096 pixels, ou remova a capa personalizada. As imagens são redimensionadas e copiadas para os dados locais do Ouvira. O editor preserva os arquivos de áudio e imagem selecionados.
- **Central de biblioteca → Backup.** Exporte manualmente um JSON portátil com os metadados, as favoritas, as edições, as playlists materializadas e as sessões salvas. O formato segue o [contrato da biblioteca 0.5.0](../../docs/contrato-0.5.0.md). A prévia mostra ausências, ambiguidades, conflitos e coleções incompletas. Ao confirmar, o app confere novamente o perfil e as correspondências, mantém as edições e favoritas existentes e preserva a fila atual. Se uma coleção for restaurada, abra-a na aba **Coleções**. Sessões guardam a ocorrência e o ponto de retomada. Arquivos de áudio, capas, caminhos e dados de conta ficam fora do JSON. O backup anterior de playlists continua em **Integrações e busca**.
- **Central de biblioteca → Duplicatas.** Compare possíveis cópias pela origem, álbum e duração. A revisão mantém todos os arquivos.
- **Dados por perfil.** Favoritas, edições, capas, sessões salvas e coleções restauradas são independentes para visitante, conta sem perfil e perfil pessoal. As favoritas e sessões do `windows-state.json` das versões anteriores passam para o visitante local. Novos dados ficam em `%LOCALAPPDATA%\Ouvira\library-*.json` e `%LOCALAPPDATA%\Ouvira\library-covers`.

- **Ouvira DJ.** Inicie o **Rádio** com a faixa atual ou busque uma faixa pelo título, artista ou álbum, mesmo sem acentos. Use **Mix do momento** para combinar favoritas, metadados e escuta recente, ou **Redescobertas** para revisitar a biblioteca. Escolha a diversidade, veja o motivo de cada faixa e use **Quero mais** ou **Não sugerir**. **Desfazer feedback** preserva até 20 alterações recentes por escopo, inclusive após fechar o app.
- **Playlists por regras.** Crie, edite e exclua listas por artista, álbum, texto ou nome de pasta, com filtros de favoritas, cópias offline e letras. Combine todos ou qualquer um dos campos textuais e escolha a ordem e o limite de 1 a 500 faixas. A prévia avalia a biblioteca atual. As playlists salvam as regras, cuja aplicação acompanha as mudanças na biblioteca.
- **Replay e privacidade.** Cada visitante, conta sem perfil e perfil tem seus próprios dados em `%LOCALAPPDATA%\Ouvira\dj-state.json` e `%LOCALAPPDATA%\Ouvira\smart-playlists.json`. As sugestões usam escuta registrada somente quando o Replay está habilitado no escopo ativo. O Mix usa os últimos 30 dias. O Rádio, Redescobertas e as ordenações baseadas em Replay consultam até 365 dias. Com o Replay desligado, o DJ usa metadados e as ordenações do Replay passam a usar título.
- **Reprodução.** Confirme antes de trocar de fila. O Ouvira confere novamente o escopo e os arquivos e guarda a fila anterior em **Sessões e retomada**. **Só cópias offline** exige uma cópia gerenciada válida no escopo ativo e mantém essa condição durante a reprodução e a retomada da fila. Arquivos somente na nuvem sem cópia gerenciada ficam fora das novas seleções.

Em **Downloads e Modo Viagem 2.0 (0.3.0)**, você pode copiar arquivos próprios já selecionados localmente (com consentimento explícito por escopo) para a pasta privada do Ouvira em `%LOCALAPPDATA%\Ouvira\offline-copies\<escopo>` (estado em `%LOCALAPPDATA%\Ouvira\offline-state.json`). O motor mede espaço livre com margem de segurança, faz cópia atômica em blocos com verificação **SHA-256**, suporta **pausar/continuar** (retomada parcial), **cancelar** (limpa temporários `.part`) e **repetir falhas**, permite marcar playlists importadas como **Sempre offline** (persistente por escopo, atualizando automaticamente quando a biblioteca muda sem loops), exibe resumo real de disponibilidade, reproduz cópias offline mesmo se o original desaparecer após reinício, preserva pendências/tentativas entre sessões e remove **exclusivamente cópias gerenciadas** (nunca os originais). Arquivos somente na nuvem (`cloud_only`) são tratados como indisponíveis até o usuário disponibilizá-los no provedor; não há importação de áudio pela internet.

Em **Integrações e busca (0.2.6)**, você pode importar playlists por arquivo local (**Spotify JSON**, **YouTube Takeout CSV** com mapeamento de colunas, **M3U/M3U8 local**) e **backup portátil JSON Ouvira v1** (compatível com o Android, com exportação portátil sem `songId`). Toda importação/restauração exibe **prévia e confirmação** antes de salvar, preserva **ordem e repetições (`A, B, A`)**, mantém **ausências e dúvidas**, persiste separadamente por **escopo de Replay** em `%LOCALAPPDATA%\Ouvira\imported-playlists.json` (sem segredos nem caminhos privados), oferece **busca local sem acentos** com **associação manual por ocorrência**, permite **refazer a busca** após mudanças na biblioteca e exige confirmação antes de substituir a fila atual apenas com correspondências locais válidas. Manifestos de streaming (HLS/DASH/Smooth ou M3U somente remoto) e arquivos acima de 8 MB são recusados; não há scraping, APIs externas, áudio remoto nem rede.

Em **Estatísticas / Replay (0.2.5)**, o player local oferece estatísticas reais de tempo efetivamente ouvido (sem inflar por seek ou pausa), rankings de **Top faixas** e **Top artistas**, recortes de **7 dias**, **30 dias** e **anual (365 dias)** e **sugestão local explicável**. O recurso é **opt-in por escopo** (desligado por padrão), isola **visitante**, **conta** e **perfil pessoal** usando chaves opacas, salva separadamente em `%LOCALAPPDATA%\Ouvira\replay-stats.json`, permite **apagar os registros com confirmação** e nunca armazena áudio, caminhos de arquivo, URLs ou tokens.

Em **Conta e sincronização**, você pode sincronizar filas pessoais, controlar outro aparelho vinculado pela internet (Anterior, Tocar, Pausar ou Próxima, expirando em 15 s) e, em **Grupos e seleções compartilhadas (0.2.4)**, listar grupos (`ouvira_org_list`), publicar seleções com revisão explícita (somente metadados permitidos: título, artista, álbum e duração), pré-visualizar correspondências locais, revalidar e confirmar reprodução e remover publicações autorizadas. Metadados de grupos ficam apenas em memória e nunca são gravados em disco.

Em **Fontes e nuvem**, é possível verificar sob demanda a disponibilidade de pastas sincronizadas pelo Windows (**OneDrive**, **Dropbox**, **Google Drive** e unidades **NAS / Rede local**) e selecionar pastas manualmente — distinguindo esses acessos do OAuth direto do Google Drive. Arquivos somente na nuvem são sinalizados sem disparar downloads silenciosos; originais nunca são excluídos.

Aplicativo desktop nativo para Windows (WPF / `.NET 10`, zero dependências NuGet externas) com reprodução local independente, identidade visual oficial do Ouvira (`Manrope`, `mark.xml`, temas Escuro, AMOLED e Claro), retomada automática em `%LOCALAPPDATA%\Ouvira\windows-state.json`, servidor **Ouvira Connect v1** embutido em `127.0.0.1` e integração opcional do piloto de sincronização de filas via Supabase (`docs/sync-v1.md`).

## Sincronização Supabase (opcional, desativada por padrão)

- Sem configuração, o app abre em **Modo visitante offline** sem fazer chamadas de rede.
- Para ativar o piloto localmente com servidor de testes, defina as variáveis de ambiente:
  - `OUVIRA_SUPABASE_URL` — base HTTPS do projeto Supabase de testes (ex.: `https://<projeto>.supabase.co`).
  - `OUVIRA_SUPABASE_KEY` — chave pública (`anon` ou `sb_publishable_*`), nunca `service_role` nem `sb_secret_*`.
- A sessão fica apenas em memória (não é gravada em `windows-state.json`).
- Login por e-mail e senha funciona diretamente na tela **Conta e sincronização** em modo privado por convite (contas preexistentes); não há cadastro público.
- O diagnóstico manual **Diagnosticar servidor (`/auth/v1/settings`)** consulta o servidor sob demanda com `apikey` sobre HTTPS, sem seguir redirecionamentos, com timeout explícito e mensagens sanitizadas. Nenhuma chamada de rede é feita automaticamente ao abrir o app.
- Os botões **Google** e **Microsoft** (`azure`) ficam ocultos por padrão e aparecem somente quando confirmados pelo servidor em `external.google` e `external.azure`; Apple permanece oculta. O fluxo PKCE (`S256`) usa retorno automático em `http://127.0.0.1:47822/auth/callback` (validade de cinco minutos, uso único).
- Compatível com respostas reais do GoTrue v2 (`token_type`, `expires_in` / `expires_at`, códigos de erro, renovação por `refresh_token`) e chave pública `anon` JWT ou `sb_publishable_*`.
- O envio de fila e a publicação de seleções compartilhadas em grupos (`docs/contrato-0.2.4.md`) são explícitos, preservam reenvio idempotente (`p_op` / `p_id`), validam privacidade e limites (1–500 itens, até 256 KiB em `share_publish`), exigem confirmação e correspondência local completa antes de substituir a fila e nunca gravam metadados de grupos em `windows-state.json`.

## Comandos

```powershell
# Compilar solução completa (Core + App WPF + Testes)
dotnet build clients/windows/Ouvira.Windows.sln -c Release --no-restore -m:1

# Rodar suíte de testes automatizados (Core + HTTP local)
dotnet run --project clients/windows/Ouvira.Windows.Tests -c Release --no-build

# Abrir o aplicativo Windows
powershell -ExecutionPolicy Bypass -File clients/windows/scripts/run-windows.ps1

# Empacotar executável único (framework-dependent, leve) em clients/windows/dist/win-x64/Ouvira.Windows.exe
powershell -ExecutionPolicy Bypass -File clients/windows/scripts/package-windows.ps1

# Opcional: empacotar self-contained (inclui runtime .NET 10, sem precisar .NET instalado)
powershell -ExecutionPolicy Bypass -File clients/windows/scripts/package-windows.ps1 -SelfContained
```

## Notas

- A pasta `clients/windows/dist/` é gerada sob demanda pelo script de empacotamento e não deve ser commitada no Git.
- O servidor Connect embutido inicia automaticamente em `http://127.0.0.1:47822` (ou outra porta loopback livre caso `47822` esteja ocupada) e nunca escuta na rede externa.
