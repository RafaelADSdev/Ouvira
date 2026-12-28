# Ouvira 0.2.2 • Biblioteca, organizações, controle e festas

O pacote abre em **modo visitante**. A reprodução local, as filas e o Connect local continuam disponíveis. As funções pela conta exigem um projeto Supabase exclusivo e um aparelho vinculado. Esta entrega não contém credenciais nem ativa um serviço na internet.

## Testar entre aparelhos

Em um ambiente configurado, abra **Conta Ouvira → Abrir sincronização** no Android. Vincule os aparelhos pessoais à mesma conta e ao mesmo perfil remoto. Para convidar outra pessoa, use o perfil dela e um convite. Cada aparelho toca o próprio arquivo autorizado. Nenhuma das quatro funções envia áudio.

- **Sincronizar biblioteca** no Android envia ou recupera separadamente favoritos, playlists, histórico e referências. O histórico só sai do aparelho por iniciativa do usuário. Revise as pendências antes de aplicar. Os limites são 2.500 referências por publicação, até 100 playlists com até 500 faixas cada e até 950.000 bytes no Android. A remoção da publicação mantém os arquivos locais.
- **Organizações e grupos** no Android permite criar até oito níveis, convidar, definir papéis e prazos e remover participantes. Os bloqueios superiores continuam valendo. Há limites de 100 grupos próprios e 50 convites abertos por grupo. O código de convite aparece uma vez. A gestão online de grupos é separada das regras de acesso locais. A tela ainda não edita regras por música.
- **Controle pela internet** exige autorização no destino. No Android, mantenha a tela aberta em primeiro plano. No Web, use a aba Ouvira Connect e mantenha a página visível. A presença expira se o destino parar de responder. No Windows, em **Conta e sincronização**, atualize os dispositivos, selecione um Android ou Web habilitado e use os botões de reprodução. Nesta versão o Windows só envia comandos pela conta, com expiração de 15 segundos. O controle local do Windows continua independente.
- **Festa online** no Android permite abrir sala, limitar convidados e pedidos, moderar a fila e votar. Cada participante escolhe se quer acompanhar a reprodução. A posição é aproximada, com consulta a cada cinco segundos e correção acima de 2,5 segundos de diferença. Ao trocar a fila, o aplicativo tenta guardar a anterior em **Sessões salvas → Antes da festa online**. Faixas ausentes ou ambíguas precisam ser resolvidas no próprio aparelho.

## Instalação e recuperação

No Android, use o APK do piloto. O AAB é destinado à distribuição. No Windows x64, instale o .NET Desktop Runtime 10 e abra `Ouvira.Windows.exe`. Para o Web, extraia o ZIP, abra um terminal na pasta extraída e execute `node clients/connect/cli.mjs` com Node 24. Abra `http://127.0.0.1:47821/` no próprio computador. A configuração padrão não escuta na rede externa.

A revogação bloqueia o vínculo nas operações seguintes. Ela não apaga arquivos já copiados nem encerra todas as sessões da conta. Quem ainda puder entrar na conta poderá vincular um novo aparelho. Os perfis locais continuam sem PIN. Em caso de perda de um aparelho, encerre também a sessão na conta.

## Homologação isolada

Para testar o ambiente completo, siga a [configuração de provedores e clientes](piloto-0.2.1.md) em um projeto novo, exclusivo para Ouvira. Em banco vazio com Supabase Auth, aplique uma única vez, em ordem, as migrações `001_access.sql`, `002_sync.sql`, `003_organizations.sql`, `004_collection.sql`, `005_connect.sql` e `006_events.sql` em `backend/ouvira`. A migração 003 restringe as funções antigas de administração. Exponha apenas `public` no PostgREST. Mantenha `ouvira` privado. Use somente uma chave pública nos clientes. Para o Android, a configuração é feita na compilação. O Web usa `clients/web/sync-config.json` e o Windows lê as variáveis `OUVIRA_SUPABASE_URL` e `OUVIRA_SUPABASE_KEY`.

Para reproduzir o ensaio sem VPS, use Windows x64, Node 24, OpenSSL e uma pasta de dependências externa ao repositório. O script inicia um PostgreSQL temporário e o PostgREST em portas aleatórias de loopback. Ele cria identidades de teste, verifica a concorrência, testa a revogação por HTTP e recupera uma cópia física do banco de teste. O script encerra os processos temporários e não aceita endereço de banco externo.

```powershell
$deps = Join-Path $env:TEMP ("ouvira-test-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $deps
npm.cmd install --prefix $deps --ignore-scripts pg@8.23.1 @embedded-postgres/windows-x64@17.6.0-beta.15 @electric-sql/pglite@0.6.4
$zip = Join-Path $deps 'rest.zip'
Invoke-WebRequest -UseBasicParsing -OutFile $zip -Uri 'https://github.com/PostgREST/postgrest/releases/download/v14.12/postgrest-v14.12-windows-x86-64.zip'
if ((Get-FileHash $zip).Hash -ne '0265772defae0fc24615ccb1e5a40c3f81d59f8f2fbc57ab20ac8e1d1aa7d0a3') { throw 'Arquivo diferente do esperado' }
Expand-Archive -LiteralPath $zip -DestinationPath "$deps/rest"
.\backend\ouvira\verificar-homologacao.ps1 -Dependencies $deps
```

O teste HTTP usa tokens temporários emitidos pela própria suíte. O cadastro por e-mail, Google e Microsoft, o áudio em aparelhos físicos e a capacidade para milhares de usuários exigem validação separada antes da ativação pública.
