# Ouvira 0.2.6 • Integrações e busca

## Levar uma playlist para a biblioteca

1. Exporte os dados da sua própria playlist. Separe o arquivo JSON do Spotify, o CSV do YouTube Takeout ou a lista M3U/M3U8 de arquivos. No Android também é possível importar o XML do Música da Apple. Extraia o arquivo antes de escolhê-lo.
2. Adicione suas músicas no aparelho. No Android use **Pastas e contas** para incluir arquivos do celular ou do Drive. No Windows e na Web, abra os arquivos ou a pasta sincronizada.
3. Abra **Integrações e busca** ou, na Web, **Integrações** e importe o arquivo. No Android fica em Mais opções e na TV em Perfis. Confira o mapeamento das colunas quando usar CSV, revise os resultados e confirme.
4. Em **Pendências**, confira cada posição sem correspondência. Se a biblioteca mudou, refaça a busca. Associe uma versão manualmente quando houver dúvida. Decidir sobre uma ocorrência não troca as outras repetições da faixa.

O arquivo pode conter apenas o identificador de um vídeo. Nesse caso, o item permanece sem título até a revisão. Listas de transmissão HLS não são aceitas. Os limites de entrada são 8 MiB, 200 listas e 20 mil posições por arquivo.

## Atualizar uma lista no Android

Importe o novo arquivo, escolha a lista salva que será comparada e confira as inclusões, remoções, mudanças de ordem e conflitos. Decida se vai manter associações incertas antes de confirmar a atualização. Para guardar as duas versões, salve uma cópia separada. O arquivo original permanece intacto. A exportação em CSV no Android leva os metadados em UTF-8. Use o backup JSON para levar as associações manuais.

## Levar para outro aparelho

Exporte o backup JSON do Ouvira e abra-o com a opção de restauração no destino. O formato v1 preserva a ordem, repetições, referências e metadados das escolhas manuais. Ele não inclui arquivos de áudio nem o identificador local da música. Revise os metadados antes de compartilhar. Cada aparelho precisa ter acesso às suas músicas.

No Android, você pode compartilhar um link de serviço com o Ouvira ou colá-lo na central. O aplicativo identifica o serviço e permite abrir a página original ou importar um arquivo. O vínculo direto de contas de streaming e a sincronização bidirecional permanecem desativados. Downloads são destinados a arquivos próprios ou autorizados.

## Pacotes privados

- Android e TV usam o APK assinado. O AAB serve para distribuição por loja.
- No Windows x64, extraia o ZIP e abra Ouvira-Piloto.cmd com o .NET Desktop Runtime 10 instalado.
- Na Web, extraia o ZIP, execute `node clients/connect/cli.mjs` na pasta extraída e abra `http://127.0.0.1:47821/`.

A compilação do código sem parâmetros do piloto inicia em modo visitante. A conta Ouvira é opcional para importação e busca local.
