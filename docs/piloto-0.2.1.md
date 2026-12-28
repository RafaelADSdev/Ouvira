# Ouvira 0.2.1 • Conta e sincronização de filas

O piloto funciona como visitante sem servidor. As compilações distribuídas na pasta local de entregas não trazem uma conta, um servidor ou uma chave pré-configurada. Os recursos de login e sincronização precisam de um ambiente de teste separado. A versão 0.2.0 permanece disponível em sua própria pasta.

## O que sincroniza

Uma pessoa escolhe uma fila e envia o nome, as ocorrências em ordem, os títulos, artistas, álbuns, durações, a posição, a repetição e o modo aleatório. O segundo aparelho procura cada gravação na sua própria biblioteca. A transferência não inclui áudio, arquivos do Drive, URLs de reprodução ou caminhos do dispositivo. O limite por fila é de 500 ocorrências.

- **Android e Android TV** — Em **Perfis locais → Conta Ouvira**, entre ou cadastre-se. No celular também há um atalho em **Mais opções → Conta Ouvira**. Na TV, a entrada por provedor depende de um navegador instalado. Salve a fila em **Sessões salvas**. Abra **Sincronizar filas**, vincule o aparelho a um perfil da conta e escolha **Enviar**. Em outro aparelho, entre na mesma conta e selecione o mesmo perfil da conta. Toque em **Sincronizar**, confira os resultados em **Na conta** e use **Copiar para Sessões salvas**. Só a restauração da sessão local altera a reprodução.
- **Web** — Inicie o [player local](../clients/README.md). Em **Conta e sincronização**, entre, selecione ou crie o perfil e vincule o navegador. Envie a fila ou revise as correspondências de uma fila recebida. A sessão fica na aba e não é compartilhada com o player Windows.
- **Windows** — Abra **Conta e sincronização**. Entre com uma conta existente, vincule o computador e selecione uma fila para envio ou recuperação. O estado da conta e os envios pendentes ficam em memória durante o uso do aplicativo. Ao sair, o cliente solicita o encerramento da sessão atual.
- **Em caso de conflito** — A versão da conta não substitui a fila local automaticamente. No Android, é possível manter a versão da conta ou enviar outra cópia. Após queda de rede, use **Sincronizar** para repetir operações pendentes. Abrir a tela consulta as mudanças sem reenviar. Revogar um vínculo interrompe as próximas operações desse identificador. Não apaga arquivos já salvos nem impede que uma pessoa com acesso à conta faça novo login.

O login Ouvira é separado da autorização de leitura do Google Drive. A escolha de perfil local ainda não tem PIN. Quem consegue abrir o perfil no Android pode usar a sessão associada. Use apenas em aparelhos de confiança.

## Ativação posterior em homologação

1. Prepare um projeto Supabase exclusivo para testes, sem dados de clientes. Em banco vazio com o esquema de autenticação instalado, aplique uma única vez [001_access.sql](../backend/ouvira/001_access.sql) e depois [002_sync.sql](../backend/ouvira/002_sync.sql). Se a primeira migração já estiver instalada, confira a revisão antes de aplicar a segunda. As seis funções de sincronização ficam no esquema public. Não exponha tabelas internas do esquema ouvira. Teste a restauração de um backup em ambiente vazio antes de qualquer aplicação na VPS.
2. Configure e-mail, Google e Microsoft Azure para esse ambiente. Restrinja os retornos ao aplicativo e às portas de teste. O Android usa `app.ouvira://auth/callback` com o parâmetro `state`. O Web usa a origem e caminho do player, por padrão `http://127.0.0.1:47821/`, com `attempt`. Windows recebe em `http://127.0.0.1:47822/auth/callback` com `attempt` pelo Connect local. Valide os retornos completos no projeto. Apple permanece oculta. Não coloque credenciais dos provedores nos clientes.
3. Para **Android**, disponibilize `OUVIRA_SUPABASE_URL` e `OUVIRA_SUPABASE_KEY` no ambiente da compilação e gere um novo APK. Para **Windows**, disponibilize as mesmas variáveis antes de abrir o executável. Use a origem HTTPS e exclusivamente uma chave pública publishable ou anon. O Windows requer .NET Desktop Runtime 10 x64. Para o **Web**, preencha os campos vazios em uma cópia local de [sync-config.json](../clients/web/sync-config.json). Mantenha a configuração versionada vazia. Nunca distribua chaves administrativas.
4. Faça um ensaio com dois aparelhos e duas contas fictícias independentes. Na primeira conta envie uma fila A, B, A com a segunda ocorrência de A selecionada. Verifique posição e ordem, repita com B ausente e depois com duas versões de B. A segunda conta não deve ver o perfil nem alterar os documentos da primeira. Revogue um vínculo e repita o envio. Simule queda de rede depois de salvar e antes de receber a resposta.
5. Para voltar ao modo visitante, encerre as sessões, remova a configuração e gere novamente o APK sem as variáveis. Preserve os bancos e arquivos existentes. O modo visitante não requer reversão do esquema local do piloto 0.2.0.

## Verificações reproduzíveis

- Android em Windows com JBR e SDK 36 — execute `.\verificar-piloto.ps1`.
- Web, Connect e cotas com Node 24 e OpenSSL — execute `node --test clients/connect/test/*.test.mjs backend/budget/quota.test.mjs`.
- Windows — execute `dotnet build clients/windows/Ouvira.Windows.sln -c Release` e `dotnet run --project clients/windows/Ouvira.Windows.Tests -c Release --no-build`.
- Banco embutido — execute `node backend/ouvira/access.test.mjs <caminho-do-pglite/dist/index.js>` e repita com `sync.test.mjs`.
- Concorrência em Windows x64 — em um diretório temporário separado instale `pg@8.23.1` e `@embedded-postgres/windows-x64@17.6.0-beta.15` com npm. Execute `node backend/ouvira/concurrency.test.mjs <diretório-temporário>`. O teste cria um banco novo em loopback, representa duas instalações do cliente Web, usa SQL real e simula Auth e o transporte HTTP. Ao finalizar, encerra o processo e remove o banco temporário.

## O que resta validar

Os testes locais não exercitam os provedores externos, SMTP, Android Keystore em celular físico, o fluxo completo em navegador, o uso de aparelhos reais na LAN ou o gateway da VPS. A sincronização é manual e restrita às filas pessoais. Ainda faltam entrada da conta por QR, vinculação de provedores adicionais à mesma conta, presença em tempo real, sincronização de todo o catálogo e das festas, cotas por conta e limpeza de versões e operações antigas. O teste com quatro conexões não mede capacidade para milhares de pessoas.
