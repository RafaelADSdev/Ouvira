# Ouvira 1.0.0 • Guia da versão candidata

A versão candidata permite testar a atualização do piloto. Guarde uma cópia da biblioteca antes do teste. Em **Gerenciar biblioteca**, exporte o backup e confira o arquivo salvo. O backup de metadados não inclui os arquivos de áudio. Conserve os originais e as pastas de download.

## Android e Android TV

1. Instale o arquivo APK. Para atualizar uma instalação anterior do piloto, abra o novo APK sobre ela, mantendo os dados. Se o aparelho recusar a atualização, confira a assinatura e a versão instalada antes de qualquer desinstalação. O AAB é destinado à distribuição pela loja.
2. Na biblioteca vazia, escolha uma pasta ou arquivos. O modo visitante permite começar sem criar conta. O navegador do Google Drive solicita autorização separada. É possível dispensar e reabrir a ajuda em cada perfil.
3. Abra **Mais opções → Sobre e privacidade**. Na TV, use o menu lateral. Ali você encontra a versão, as permissões, a conectividade e os recursos do aparelho. O diagnóstico é local. Revise o relatório antes de confirmar a cópia para a área de transferência.
4. Para ouvir sem sinal, escolha uma pasta de destino gravável. Em **Downloads**, acompanhe as cópias. A nova versão verifica os dados gravados e a reserva de espaço quando o provedor informa espaço livre. Ao retomar um download interrompido, a transferência recomeça do início.

### Depois de atualizar

- Abra uma playlist que contenha uma faixa repetida. Confira a ordem, a posição salva e as favoritas.
- Com um arquivo próprio já baixado, ative o modo avião e confirme a reprodução no Modo Viagem. Reconecte antes de testar o Drive.
- Na TV, use o controle para chegar ao diagnóstico e voltar. Em perfil protegido, confirme que os atalhos de administração permanecem restritos.
- Teste o microfone somente se desejar. O reconhecimento usa as referências locais selecionadas. Negar a permissão não impede a reprodução.

## Windows x64

Ambos os pacotes usam o **.NET Desktop Runtime 10 x64**. O pacote de instalação contém scripts PowerShell e CMD e não possui assinatura Authenticode. Confira o SHA-256 antes de executar. Se o Windows bloquear o script, use o portátil ou peça ajuda ao administrador.

- **Instalação por usuário**. Extraia o ZIP de instalação em uma pasta temporária. Feche o Ouvira e abra `Instalar-Ouvira.cmd`. O destino padrão é `%LOCALAPPDATA%\Programs\Ouvira`. Os atalhos são criados para o usuário atual. Para uma atualização posterior, repita o procedimento com o novo pacote.
- **Portátil**. Extraia o ZIP portátil. Abra `Ouvira.Windows.exe` em modo visitante. Para usar a configuração de conta do piloto, inicie por `Ouvira-Piloto.cmd` na mesma pasta.
- **Privacidade**. Abra **v1.0.0 · Privacidade** para conferir o modo atual. O aplicativo instalado não traz credenciais de conta. As configurações do servidor para Windows são lidas das variáveis de ambiente do processo.
- **Remoção**. Use o atalho de desinstalação do menu Iniciar ou a entrada do Ouvira em Aplicativos instalados. A biblioteca, o histórico e as cópias pessoais em `%LOCALAPPDATA%\Ouvira` permanecem no computador.

## Web e Connect

Extraia o ZIP da Web. Com o Node.js instalado, execute `node clients/connect/cli.mjs` a partir da pasta extraída e abra [o player](http://127.0.0.1:47821/) no mesmo computador. O servidor local usa o endereço de loopback por padrão.

Use a ajuda inicial para escolher arquivos e abrir o Modo Viagem. O botão de versão e privacidade no cabeçalho abre o diagnóstico do navegador. Quando o navegador bloqueia o armazenamento, alguns dados ficam disponíveis apenas durante a sessão. Verifique a disponibilidade de cópias antes de viajar. Não limpe os dados do site se depender dessas cópias.

## Conferir a entrega

No PowerShell, use `Get-FileHash -Algorithm SHA256 .\Ouvira-1.0.0.apk` e compare o resultado com a linha do arquivo em `SHA256SUMS.txt`. Repita para o pacote escolhido. O hash identifica os bytes distribuídos. A assinatura do Android é verificada separadamente.

## Limites do piloto

O acesso à conta depende de convite e configuração do servidor. Um diagnóstico de conexão bem-sucedido não confirma o login ou a sincronização entre clientes. A versão candidata ainda exige testes físicos de TV, Android Auto, Chromecast, microfone e uso em rede local. O piloto não publica faixas em serviços musicais nem extrai áudio desses serviços.
