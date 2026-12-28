# Ouvira 0.3.0 • Downloads e Modo Viagem 2.0

## Antes de sair

1. Abra as músicas que você tem autorização para copiar. Se trouxe uma playlist do Spotify ou do YouTube Music, revise as correspondências em Integrações. A lista contém referências. Uma música ausente precisa de uma cópia sua.
2. Escolha a fila ou uma playlist e confira quais músicas já estão disponíveis no aparelho. Se uma faixa aparece duas vezes, ela pode tocar duas vezes e ocupar o espaço de uma única cópia.
3. Autorize as cópias desejadas e aguarde a conclusão. Faça um teste sem rede antes de viajar. Uma faixa pendente, pausada ou com erro ainda pode precisar da origem.
4. Para acompanhar mudanças em uma playlist, ative **Sempre offline** no perfil que vai ouvir. Ao desligar, as cópias prontas ficam no aparelho. Atualizar uma playlist importada requer atualizar o arquivo no Ouvira.

## Android e TV

Instale o APK assinado sobre a versão anterior do piloto. O AAB é destinado à distribuição por loja. No celular, abra **Mais opções → Downloads**. Na TV, abra **Perfis → Downloads**.

- Escolha a **Pasta de destino**. Para preparar viagens, use uma pasta gravável no aparelho. Em **Ajustes de downloads** escolha se permite dados móveis e revise os downloads automáticos por pasta ou ao escutar.
- Abra **Modo Viagem 2.0**. Selecione a fila a partir da faixa atual, as favoritas ou uma playlist local ou importada. Confira as faixas prontas, faltantes, pendentes e indisponíveis. **Tocar faixas prontas** usa somente as cópias locais. Se uma delas desaparecer, atualize a seleção. A retomada automática preserva essa restrição.
- Em **Armazenamento e nuvens**, defina a reserva de espaço do perfil. O padrão é 512 MiB. A estimativa desconta os pedidos pendentes. As regras automáticas dependem de espaço e tamanho conhecidos. Quando faltar uma estimativa, revise a faixa individualmente.
- Acompanhe a **Fila de downloads**. Toque na faixa para pausar, retomar ou repetir uma falha. Os botões de lote atuam no filtro exibido. Retomar reinicia o arquivo interrompido. Cancelar preserva os originais e impede que as regras automáticas recoloquem a faixa na fila enquanto a origem continuar vinculada. Um novo pedido manual permite baixá-la de novo.
- **Importar por link** aceita um arquivo de áudio próprio ou autorizado, por HTTPS direto, até 200 MiB. Mantenha o app aberto. Essa transferência é individual, com cancelamento durante a recepção. O link não fica na fila persistente.

O acompanhamento é do perfil ativo. A cópia em segundo plano depende das condições de rede e armazenamento do Android. O seletor do sistema e o Google Drive continuam sujeitos às permissões de cada conta.

## Windows

Extraia o ZIP para uma pasta e execute `Ouvira-Piloto.cmd` em Windows x64 com .NET Desktop Runtime 10. Abra **Downloads e viagem**, autorize as cópias e escolha a margem de disco. Use **Baixar offline** na biblioteca ou marque uma playlist importada em **Integrações e busca**.

O player salva as cópias na pasta local do Ouvira para o perfil ativo. A fila permite pausar, verificar o trecho já copiado ao retomar e repetir falhas. Depois de reiniciar o programa, confira os pedidos pendentes e retome a fila. Arquivos disponíveis apenas na nuvem precisam ser trazidos para o computador pelo provedor antes da cópia.

## Web

Extraia o ZIP e execute `node clients/connect/cli.mjs` na pasta extraída. Acesse `http://127.0.0.1:47821/` no navegador. Abra **Downloads**, autorize o armazenamento e selecione os arquivos locais ou a playlist importada. Mantenha a aba aberta durante a cópia.

As músicas ficam no IndexedDB do navegador. Reabra o player no mesmo navegador, perfil e endereço, incluindo a porta. Para abrir a página local, mantenha o servidor do pacote em execução. A cota depende do navegador e do espaço disponível. Limpar os dados do site pode apagar as cópias. Guarde seus originais.

## Privacidade

Cada aparelho mantém as próprias cópias. O modo visitante funciona sem uma conta Ouvira. O compartilhamento de uma seleção e os backups de playlists continuam transportando metadados. O Ouvira não extrai áudio de serviços de streaming.
