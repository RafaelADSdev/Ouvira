# Ouvira 0.6.0 • Áudio e filas

## Para começar

No Android, abra **Mais opções → Áudio e filas**. O mesmo atalho está em **Configurações → Reprodução**. Na TV, entre em **Perfis → Áudio e filas**. No Windows, abra **Áudio e filas**. Na Web, abra **Central de áudio**.

O volume uniforme começa desligado. Ative-o se você costuma ajustar o volume ao trocar de gravação. Ele reduz faixas mais fortes e preserva as mais baixas. O controle de volume do sistema continua com você. O resultado pode variar entre aparelhos e formatos.

## Volume uniforme

- **Android e TV** — Escolha **Por faixa** para uma seleção variada ou **Por álbum** para preservar diferenças intencionais entre as músicas de um disco. O player lê os dados de ganho disponíveis na faixa selecionada. Quando faltam os dados do álbum, usa os da faixa. Sem informações de ganho compatíveis, mantém o nível original. Ao tocar, confira a explicação logo abaixo do seletor. Cada lado da transição usa os dados da respectiva música.
- **Windows** — O aplicativo mede os trechos audíveis dos primeiros 45 segundos de áudio decodificado localmente. O início da reprodução pode aguardar a primeira análise por até seis segundos. O resultado é reutilizado em memória enquanto o arquivo continuar igual.
- **Web** — A análise usa o áudio decodificado no navegador. Para limitar o uso de memória, arquivos acima de 32 MiB ficam no volume original. A reprodução pode começar antes de a análise terminar.

## Equalizador por saída

No Android e na TV, inicie uma música e deixe o ajuste em **Automático**. Quando aparecer o nome da saída, ative **Ajustes próprios desta saída**. O app usa as preferências gerais como ponto de partida. Abra **Equalizador** e escolha um estilo ou ajuste as bandas disponíveis. Volte à saída anterior para conferir o resultado. A quantidade de bandas e o suporte ao efeito dependem do aparelho.

Se o Android não distinguir dois dispositivos, escolha **Fones**, **Carro** ou **Caixa de som**. Esses ajustes são independentes. A seleção manual permanece até você escolher **Automático**. Mudar o ajuste de som não muda a conexão Bluetooth nem a saída escolhida no sistema. Desativar os ajustes próprios de uma saída pede confirmação antes de removê-los.

No Windows, crie um perfil de som e ajuste graves, médios e agudos. Use **Vincular à saída atual** para aplicar o perfil automaticamente. A seleção manual mantém o perfil ao mudar de dispositivo. A equalização aceita fontes mono ou estéreo. Se o formato ou a saída forem incompatíveis, o app informa a limitação e retoma pelo player padrão, sem equalização.

Na Web, abra **Saída e equalizador**. A seleção depende das permissões do navegador. Escolha a saída novamente ao reabrir a página. Para manter um ajuste de som sem selecionar uma saída, escolha **Fones**, **Caixas de som** ou **Carro** no perfil manual.

## Filas independentes

Uma fila guarda a sequência, a ocorrência atual e o ponto de retomada. Você pode continuar uma seleção sem perder o ponto em outra. A fila não contém os arquivos de música. Conserve as permissões e as cópias locais necessárias. Os ajustes de som e as filas são locais ao perfil e não entram no backup portátil da biblioteca.

No Android e na TV, abra **Áudio e filas → Minhas filas** e escolha **Criar a partir da fila em uso**. Ao confirmar uma troca, a fila escolhida abre em pausa. Se a anterior estiver vinculada, o Ouvira atualiza o ponto de retomada dela. As outras ficam em **Fila anterior**, com até cinco cópias automáticas entre as 20 filas do perfil. Renomeie uma cópia automática para mantê-la. Cada fila comporta até 5.000 faixas. Apagar uma fila preserva as músicas.

No Windows, abra **Filas salvas** e salve a fila em reprodução ou crie uma vazia. Na Web, use **Abrir filas de reprodução**. Ao trocar, os dois aplicativos guardam o ponto da fila anterior e abrem a outra em pausa. Se faltar uma faixa, recupere o acesso ao arquivo antes de tentar de novo. Na Web, mantenha pelo menos uma fila.

## Instalação do piloto

- **Android e TV** — Instale o APK assinado sobre o piloto anterior. O AAB é para distribuição por loja.
- **Windows x64** — Extraia o ZIP e abra `Ouvira-Piloto.cmd` com o .NET Desktop Runtime 10 instalado.
- **Web** — Extraia o ZIP e execute `node clients/connect/cli.mjs`. Abra `http://127.0.0.1:47821/` no mesmo perfil de navegador e na mesma porta usados para os downloads anteriores.
