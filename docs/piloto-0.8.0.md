# Ouvira 0.8.0 • Reconhecimento e serviços

O Ouvira compara o som de um trecho com músicas que você escolheu no aparelho. Para testar, use uma gravação sua com alguma variação sonora. Escolha um trecho que comece dentro dos dois primeiros minutos da mesma gravação. Se a música estiver fora da seleção, o Ouvira não terá como identificá-la pelo som.

## Android e Android TV

1. No celular, abra **Mais opções → Reconhecer música**. Na TV, entre em **Perfis → Integrações e busca → Reconhecer música**.
2. Marque até 50 faixas locais e selecione **Analisar seleção**. Se uma faixa estiver só no Drive, baixe uma cópia autorizada para o aparelho antes de analisar. Um provedor de arquivos desconhecido pode ficar fora da seleção.
3. Para usar o microfone, selecione **Ouvir por 10 segundos** e permita o acesso quando o Android pedir. A reprodução do Ouvira fica pausada. Use **Cancelar** para interromper. Se o aparelho não tiver microfone, escolha **Comparar arquivo local**. A comparação usa os dez primeiros segundos do arquivo.
4. Confira a faixa sugerida e a posição aproximada do trecho. A pontuação indica semelhança entre os sinais. Se não houver identificação segura, tente um trecho mais claro, sem fala por cima. Versões ao vivo, gravações aceleradas ou várias cópias semelhantes podem impedir a identificação.
5. Escolha tocar, conferir os dados ou abrir a busca em outros serviços. Nenhuma sugestão é aplicada automaticamente.

O índice fica no armazenamento privado do perfil, fora do backup. Para trocar as referências, marque a nova seleção e escolha **Substituir índice pela seleção**. Confira a contagem de faixas analisadas. **Apagar índice deste perfil** remove as assinaturas e mantém as músicas, playlists e favoritas. Depois de substituir um arquivo, atualize a biblioteca e refaça a análise. Perfis protegidos do Android não podem usar o reconhecimento ou fazer consultas externas.

## Windows

Extraia o ZIP e execute `Ouvira-Piloto.cmd` com o runtime .NET Desktop 10 x64 instalado. Em **Reconhecimento e serviços → Reconhecimento local**, escolha referências da biblioteca e analise uma amostra de arquivo de até 30 segundos ou autorize uma escuta de até 10 segundos. A leitura depende dos formatos disponíveis no Windows. Ao fechar o aplicativo, as assinaturas em memória são descartadas. A opção de perfil protegido nesta tela é um bloqueio local da sessão, sem sincronização com o PIN do Android.

## Web

Extraia o ZIP e inicie `node clients/connect/cli.mjs` na pasta extraída. Abra o endereço local mostrado no terminal e selecione **Reconhecimento e busca**. Escolha as faixas de referência, confirme a análise e compare um arquivo ou autorize o microfone. Use o endereço local ou HTTPS para que o navegador possa oferecer a permissão. As assinaturas ficam em memória na aba. Fechar ou recarregar a página exige repetir a análise. Se o navegador recusar a captura, experimente um arquivo local compatível.

## Dados, capas e buscas externas

- No Android, entre em **Gerenciar biblioteca → Dados e capas**. No Windows, use **Metadados e capas**. Confira sugestões pelo nome do arquivo e revise cada campo antes de salvar. As alterações ficam no Ouvira e podem ser desfeitas. As tags do arquivo original ficam intactas.
- Nesses dois clientes, pesquisar no MusicBrainz envia os termos revisados. Ao pedir uma capa, o cliente consulta o Cover Art Archive com o identificador do lançamento. Verifique a edição do álbum e a prévia antes de aplicar. Na Web, use a busca oficial e o editor local da biblioteca para escolher a capa.
- Em **Integrações e busca** no Android, selecione **Buscar em outros serviços**. Revise o texto e o domínio de destino antes de prosseguir. Remova nomes pessoais e termos privados. A pesquisa abre o aplicativo ou navegador e segue as regras do serviço. Para trazer uma playlist, continue usando o importador de arquivos.
- O reconhecimento não envia amostras nem assinaturas a serviços externos. A consulta opcional de metadados funciona separadamente. O piloto não oferece identificação em um catálogo mundial, sincronização direta com serviços de streaming ou extração de áudio dessas plataformas.

## Conferência do piloto

Teste com um trecho conhecido e outro de uma gravação diferente. Confirme que negar a permissão mantém a opção por arquivo. Interrompa a captura, troque de tela e confira o indicador do microfone. Troque de perfil e confirme que os resultados anteriores não aparecem. Revise uma sugestão sem salvá-la e verifique que os dados permanecem iguais. Para validar a recuperação, aplique uma correção em uma faixa de teste e restaure o dado original.
