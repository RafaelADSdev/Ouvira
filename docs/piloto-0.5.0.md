# Ouvira 0.5.0 • Biblioteca portátil

## Leve suas listas para outro aparelho

1. Na origem, escolha o perfil e abra **Gerenciar biblioteca** pelo menu do Android ou por **Perfis** na TV. No Windows e na Web, abra **Central de biblioteca**.
2. No Android e na TV, abra **Backup e restauração → Exportar backup**. No Windows, use **Backup → Exportar backup**. No navegador, escolha **Backup portátil → Baixar backup JSON**. Guarde o arquivo em local privado. Ele pode revelar suas músicas favoritas e os nomes das listas.
3. No destino, adicione os arquivos de música à biblioteca e confira o perfil ativo. Abra o backup e revise as correspondências antes de confirmar.
4. Se uma música estiver ausente ou houver mais de uma correspondência, verifique os arquivos e as informações da gravação. Depois abra o backup novamente. Listas e sessões com pendências ficam de fora para não perder trechos da fila.

Depois da restauração, abra a playlist na biblioteca ou acesse as sessões salvas. No Windows, as listas e sessões recuperadas ficam em **Central de biblioteca → Coleções**. Na Web, use **Tocar playlist** ou **Abrir sessão** na central. No Windows, as favoritas e sessões de versões anteriores ficam no modo visitante ao atualizar.

O backup registra informações das faixas, correções de título, artista e álbum, favoritas, playlists e sessões salvas. Mantém a ordem e as repetições, inclusive a posição na ocorrência que estava selecionada em uma sessão. A restauração preserva a fila em uso e as edições locais. Se houver uma lista diferente com o mesmo nome, a nova recebe um sufixo.

O arquivo não contém áudio, capas, contas, credenciais, histórico de escuta, regras dinâmicas ou permissões. O acesso ao Drive continua dependendo da conta do aparelho. O formato é diferente do backup de playlists importadas da seção Integrações. Para levar uma seleção dinâmica, salve uma playlist comum ou uma sessão com as faixas desejadas.

A identificação usa os dados originais de título, artista e álbum e aceita até três segundos de diferença quando as duas durações são conhecidas. Arquivos com tags incompletas ou lidos de forma diferente em cada plataforma podem ficar sem correspondência. A prévia permite conferir o que será aplicado. O limite do arquivo é 8 MiB, com até 20 mil referências de músicas, 200 playlists, 100 sessões e 50 mil posições somadas.

## Corrija informações e capas

Busque a música na central. No Android, também é possível tocar nos três pontos da faixa e em **Editar informações**. Corrija o título, o artista e o álbum e salve. Para desfazer, restaure os dados originais. A capa tem controle independente. Escolha uma imagem no aparelho ou remova a personalização para voltar à capa automática.

No Windows, use PNG ou JPEG de até 5 MiB e 4096 × 4096 pixels. Na Web, a capa pode ser JPEG, PNG ou WebP de até 512 KiB. As alterações ficam no perfil local. Os arquivos de áudio e de imagem escolhidos continuam intactos. Na Web, limpar os dados do site pode remover edições e capas locais. Exporte o backup antes de trocar de navegador e mantenha as imagens originais.

## Confira possíveis duplicatas

Compare artista, álbum e duração antes de decidir se duas faixas são cópias ou versões diferentes. No Android, **Comparar arquivos** verifica o conteúdo de arquivos locais elegíveis. Uma diferença de bytes pode vir das tags ou da codificação. **Ignorar sugestão** tira o grupo da revisão naquele perfil. Em **Ignoradas**, use **Mostrar novamente** para rever a decisão. A revisão não apaga músicas.

## Instalação do piloto

- **Android e TV** — Instale o APK assinado sobre a versão anterior. O banco do perfil é atualizado ao abrir o app. O AAB é destinado à distribuição por loja.
- **Windows x64** — Extraia o ZIP e abra `Ouvira-Piloto.cmd` com o .NET Desktop Runtime 10 instalado.
- **Web** — Extraia o ZIP e execute `node clients/connect/cli.mjs` na pasta extraída. Abra `http://127.0.0.1:47821/` no mesmo perfil de navegador e na mesma porta usados anteriormente.
