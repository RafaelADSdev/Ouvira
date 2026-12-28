# Piloto privado 0.2.4 e 0.2.5

O Compose usa PostgreSQL 17, Supabase Auth (GoTrue), PostgREST e nginx, com Traefik na borda. Cada serviço tem limite de CPU, memória e logs. O registro público é fechado. A rede privada do projeto só expõe o gateway para a rede externa do Traefik. No host, a porta de diagnóstico 49730 aceita apenas loopback. O Web empacotado roda no PC do convidado na porta 47821.

## Preparar uma instalação vazia

1. Use um diretório exclusivo de acesso restrito, Docker Compose, Python 3 com PyJWT e as quatro imagens locais indicadas em compose.yaml. Mantenha o nome de projeto e o padrão de nomes de contêineres do Compose v2 ou posterior. O gateway resolve os nomes completos do projeto para evitar colisões com outros serviços na rede compartilhada.
2. Copie os arquivos desta pasta e as migrações 001 a 008 de `backend/ouvira` para o diretório. Use finais de linha LF. O arquivo `.env` local, com permissão 0600, contém PILOT_HOST (somente o host), PUBLIC_KEY (identificador público com prefixo sb_publishable_ e sufixo aleatório) e valores exclusivos para DB_PASSWORD, API_PASSWORD, AUTH_PASSWORD e JWT_SECRET (40 bytes aleatórios em hexadecimal por campo). Não distribua o arquivo. O gateway valida o identificador público. O PostgREST exige o token pessoal emitido pelo Auth.
3. Execute `docker compose config -q`, depois `docker compose up -d db auth`. Confirme a existência de auth.users. Execute `sh migrate.sh` uma vez. As migrações usam um papel sem login e sem superusuário. Suba os outros dois serviços com `docker compose up -d rest gateway`.
4. Execute `python3 verify.py` e `sh backup.sh`. O primeiro cria e remove contas de teste no ambiente isolado. O segundo gera um arquivo privado e restaura o banco em uma base temporária para conferir os dados e as permissões. Verifique a cópia protegida fora da máquina. O arquivo contém segredos. Não o envie junto dos clientes.
5. Para ativação, substitua PILOT_HOST no modelo de rota e instale apenas o arquivo novo no diretório dinâmico do Traefik com resolvedor le. Verifique o certificado e execute `python3 verify.py --https`. A API pública aceita apenas as rotas de autenticação selecionadas e RPCs. Não há painel administrativo exposto. Para interromper o acesso externo, retire somente a rota do piloto. Para suspender os serviços use `docker compose stop`. Preserve o volume.
6. Para recuperar em outro host, proteja o arquivo extraído, recrie os papéis com o mesmo init.sh em uma instância vazia e crie o papel sem login ouvira_owner. Restaure pilot.dump com pg_restore em uma base vazia criada a partir de template0 antes de iniciar Auth, REST ou gateway. Verifique o dono dos objetos e as concessões do migrate.sh. Não reaplique migrações iniciais a uma base restaurada.

## Ensaios entre clientes

Crie uma conta descartável usando a função administrativa local make_account em verify.py. Use apenas arquivos privados temporários fora do repositório. A configuração pública dos clientes contém supabaseUrl, supabaseAnonKey e providers. A conta de ensaio contém id, email e password. Execute, na raiz, na ordem abaixo.

1. `node backend/pilot/interop.mjs <configuração> <conta>` cria um perfil vazio e envia uma fila A, B, A.
2. `dotnet run --project backend/pilot/interop -c Release -- <configuração> <conta>` vincula o cliente Windows e valida a fila.
3. Configure as variáveis OUVIRA_SUPABASE_URL e OUVIRA_SUPABASE_KEY do build e OUVIRA_INTEROP_CREDENTIALS com o caminho da mesma conta descartável. Execute `gradlew :app:testDebugUnitTest --tests app.ouvira.PilotInteropTest` no Windows. O teste Android em JVM confere os três vínculos e as ocorrências. Sem a variável do ensaio, ele é ignorado.
4. Revogue a conta temporária pela API administrativa interna, remova as credenciais temporárias e confira a limpeza. Mantenha o cadastro público fechado. Antes de ampliar o piloto, configure uma rotina de cópias externas, verifique a margem de memória e teste carga, falhas de rede e aparelhos físicos.

## Atualizar um piloto existente e proteger os dados

Da 0.2.3 para a 0.2.4, faça uma cópia validada, execute apenas 008_shares.sql com o papel ouvira_owner no banco exclusivo do piloto e notifique o PostgREST com `NOTIFY pgrst, 'reload schema'`. São 42 funções públicas do aplicativo para authenticated. A 007 redefine concessões, portanto reaplique a 008 se a 007 for repetida. A 0.2.5 não exige outra migração.

O agendamento do piloto executa `bash daily-backup.sh --daily` às 03h17 do servidor. O script mantém as sete últimas cópias diárias e preserva as manuais. A operação exige uma margem livre de 20% em disco. Verifique a data do arquivo mais recente após falhas ou alertas de espaço. As cópias CMS ficam na própria VPS. Transfira periodicamente para um local independente e valide a recuperação.

O arquivo backup-public.pem é o certificado público. Guarde a chave privada de recuperação fora do servidor, protegida pelo usuário do Windows. Uma cópia do arquivo DPAPI sozinha não garante recuperação em outro PC. Antes de trocar de conta ou máquina, confirme que consegue abrir os arquivos e transferir a chave por um meio seguro. Recupere o pacote em diretório privado e aplique o procedimento do passo 6. Elimine os arquivos descriptografados depois de conferir a restauração. Nunca distribua os backups junto com os clientes.
