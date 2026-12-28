# Ouvira 0.2.4 • Fontes e seleções de grupo

O modo visitante continua disponível. Para compartilhar, entre com a conta de convidado e vincule o aparelho ao perfil. No Android, crie um grupo em Organizações e use um convite para adicionar o outro perfil.

## Ouvir em mais de um aparelho

1. Abra a mesma coleção em cada aparelho. No Android, use Armazenamento para escolher o Drive ou outra origem pelo seletor de documentos. No Windows, use Fontes e nuvem. Na Web, selecione os arquivos ou uma pasta.
2. Monte a fila, escolha o grupo em Seleções compartilhadas, confira o nome e as músicas e confirme a publicação.
3. No outro aparelho, abra a seleção. A prévia indica músicas ausentes e correspondências duvidosas. Resolva essas pendências na biblioteca antes de substituir a fila. A ordem e as repetições são preservadas.

O grupo recebe título, artista, álbum e duração. Cada pessoa precisa ter acesso ao próprio áudio. Remover uma publicação preserva os arquivos e as filas que já foram abertas. Por padrão, integrantes diretos podem ler. Colaboradores, moderadores, administradores e proprietários podem publicar. Cada seleção aceita até 500 faixas e 256 KiB. Há espaço para até 100 seleções por grupo e 30 por autor no grupo.

## Espaço e acesso offline

No Android a sugestão de downloads considera fila, favoritos, transferências e uma reserva inicial de 512 MiB por perfil. Confira o espaço antes de confirmar. O resultado depende da informação que o provedor fornece. OneDrive, Dropbox e NAS usam o seletor do sistema ou pastas sincronizadas. No Windows marque arquivos como disponíveis localmente no provedor antes de usá-los.

## Pacotes privados

- Android e TV usam o APK assinado. O AAB é para distribuição por loja.
- No Windows x64, extraia o ZIP e abra Ouvira-Piloto.cmd com o .NET Desktop Runtime 10 instalado. O executável avulso usa as variáveis do ambiente.
- Na Web, extraia o ZIP, execute `node clients/connect/cli.mjs` na pasta extraída e acesse `http://127.0.0.1:47821/`.

Os backups diários da VPS protegem o banco e a configuração do piloto. Mantenha cópias próprias dos arquivos de música e dos dados que ficaram apenas no aparelho.
