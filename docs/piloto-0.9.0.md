# Ouvira 0.9.0 • Navegação, busca e retomada

## Como abrir

- **Android e Android TV**. Instale o APK sobre o piloto anterior. O pacote AAB é para distribuição pela loja. Para atualizar, preserve a instalação e os dados locais.
- **Windows x64**. Extraia o ZIP inteiro. Com o .NET Desktop Runtime 10 instalado, abra `Ouvira.Windows.exe` para usar a biblioteca local ou `Ouvira-Piloto.cmd` para habilitar a configuração de conta do piloto.
- **Web**. Extraia o ZIP e execute `node clients/connect/cli.mjs` na pasta extraída com Node.js instalado. Abra [o player local](http://127.0.0.1:47821/) no mesmo computador. O endereço padrão fica restrito a esse computador.

É possível usar o modo visitante nas três plataformas. Recursos ligados à conta exigem acesso autorizado ao piloto. Antes de testar trocas de fila, salve a sessão atual.

## Android

Em **Mais opções**, use **Buscar opção**. Digite “backup” para abrir **Gerenciar biblioteca**, “viagem” para encontrar **Downloads** ou “Chromecast” para ir ao **Ouvira Connect**. O filtro aceita palavras sem acentos e em qualquer ordem. Limpar a busca exibe as quatro seções novamente.

A busca de músicas mantém a aba e a origem escolhidas. Em bibliotecas com pelo menos mil faixas, o aplicativo aguarda 150 ms depois da última tecla para evitar buscas intermediárias. Enviar pelo teclado ou limpar o campo tem efeito imediato.

Em **Reconhecer música**, a análise pode reaproveitar assinaturas de arquivos que continuam iguais. Ao sair da tela ou colocar o aplicativo em segundo plano, a escuta pelo microfone é interrompida. Se a permissão chegar depois da interrupção, toque novamente para começar. O seletor de arquivo permite retornar ao Ouvira para concluir a comparação.

## TV e controle remoto

Use as setas para alternar entre o menu, a biblioteca e o painel de reprodução. No campo de busca, pressione **OK** para editar. Ao voltar do menu para a biblioteca, confira se o foco retornou à música anterior. Quando houver uma faixa escolhida, selecione **Abrir player** para acessar os controles completos. A tela inicial já contém o player e dispensa o miniplayer sobre a lista.

## Windows

O menu agrupa as telas em **Biblioteca**, **Descoberta**, **Reprodução** e **Conexões**. Clique no nome de um grupo para recolher suas opções. Pressione **F1** para consultar os atalhos, **Ctrl+F** para buscar e **F6** ou **Shift+F6** para mudar a área em foco. Em janelas menores, use **Menu** ou **Player** para liberar espaço para a lista.

## Web

No celular, toque em **Seções** para abrir a navegação completa. Os atalhos para músicas, filas, downloads e Connect permanecem à mão. No teclado, use **Alt+N** para localizar uma seção, **Enter** para abrir a primeira correspondência e **/** para buscar músicas. Em filas longas, escolha **Ir para a faixa atual**. A paginação limita quantas linhas aparecem de cada vez e preserva a fila inteira.

## O que conferir no piloto

1. **Retomada no Android**. Coloque uma música do Drive entre duas faixas locais. Com a opção de recuperar depois, interrompa a rede e altere a fila antes de reconectar. Confira se a faixa atual é preservada e se músicas que não foram puladas aparecem uma única vez. Novos salvamentos após o fim da fila retomam a última faixa desde o início. Checkpoints antigos não são reescritos durante a instalação.
2. **Troca entre plataformas**. Exporte em **Seleção para amigos** uma fila com três posições, por exemplo A, B e A. Importe o arquivo `.ouvira.json` nos outros clientes e confira o título, os acentos e as duas ocorrências de A. O arquivo contém metadados. Cada aparelho precisa ter acesso às próprias gravações. Se faltar uma, a prévia deve preservar a fila anterior.
3. **Bibliotecas grandes**. Procure termos sem acentos, edite um título e repita a busca. Verifique a atualização dos resultados. No Windows e na Web, troque de perfil e confirme que as cópias exclusivas do perfil antigo ficam indisponíveis.
4. **Uso em aparelhos**. Confira o foco do controle na TV, o teclado do celular, a leitura com fonte ampliada, a captura pelo microfone e a retomada no Android Auto com o veículo parado. Os testes locais e as simulações não avaliam os dispositivos físicos.
