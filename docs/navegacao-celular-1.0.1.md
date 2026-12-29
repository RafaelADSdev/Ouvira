# Navegação do Ouvira no celular · 1.0.1

Para atualizar o aplicativo, baixe o [APK da versão 1.0.1](https://github.com/RafaelADSdev/Ouvira/releases/download/v1.0.1/Ouvira-1.0.1.apk) e instale sobre a versão anterior do piloto. No celular, a barra inferior reúne **Biblioteca**, **DJ**, **Downloads** e **Mais**. A TV mantém a navegação por controle remoto.

## Onde encontrar cada função

| Quero… | Caminho |
| --- | --- |
| Ver meus álbuns, artistas ou pastas | Biblioteca → Categorias |
| Abrir playlists, favoritas ou recentes | Biblioteca → Categorias |
| Ouvir o que já está no aparelho | Biblioteca → Categorias → Offline |
| Preparar uma viagem | Downloads → Modo Viagem 2.0 |
| Atualizar as músicas das pastas | Biblioteca → Categorias → Atualizar biblioteca |
| Ver sugestões e montar um mix | DJ |
| Ver estatísticas | Ícone de barras no topo da biblioteca ou Mais → Minha escuta |
| Tocar uma faixa logo depois da atual | Três pontos da faixa → Tocar a seguir |
| Ouvir outras músicas relacionadas | Três pontos da faixa → Rádio da faixa |
| Abrir a letra, a fila, o equalizador ou o temporizador | Toque na faixa do miniplayer e escolha a ferramenta |
| Encontrar uma ferramenta pelo que ela faz | Mais → Buscar opção. Experimente “aumentar os graves”, “transmitir para a televisão” ou “sem internet”. |

A categoria **Offline** filtra a biblioteca. **Downloads** gerencia as transferências. No modo de biblioteca separada, o filtro de origem continua disponível. A escolha de **Ao abrir o app** é mantida.

## Por que mudou

A barra anterior colocava oito categorias lado a lado. Em telas estreitas, a quarta opção já podia aparecer cortada. O seletor mostra a categoria atual e abre uma grade com as oito opções. O custo é um segundo toque para trocar de categoria. Com fonte ampliada em uma tela estreita, o título e o botão Categorias formam um único controle. As opções podem ocupar uma só coluna.

O Android recomenda [três a cinco destinos principais](https://developer.android.com/develop/ui/compose/components/navigation-bar) em telas compactas e [menus para ações menos frequentes](https://developer.android.com/design/ui/mobile/guides/layout-and-content/layout-and-nav-patterns). No Ouvira, a barra reúne três destinos e o botão Mais. O miniplayer fica acima dela. Os controles seguem a referência de [48 dp para toque](https://developer.android.com/develop/ui/compose/accessibility/api-defaults). A distinção entre navegar e filtrar a coleção também aparece no [guia da biblioteca do Spotify](https://support.spotify.com/us/article/sort-and-filter/).

## Teste com ouvintes

A revisão usou uma captura da interface anterior, o código, documentação e testes automatizados. Ainda não há resultados de entrevistas. Para conferir se as mudanças ajudam, deixe cada pessoa usar a própria biblioteca e proponha estas tarefas sem indicar onde tocar.

1. Encontre uma música favorita que esteja disponível sem internet.
2. Abra um álbum no meio da lista, entre no DJ e retorne ao mesmo lugar.
3. Coloque outra faixa para tocar em seguida sem interromper a atual.
4. Programe o fim da reprodução em 30 minutos e cancele a programação.
5. Encontre onde preparar músicas para uma viagem.

Registre se cada tarefa foi concluída sem ajuda, qual foi o primeiro toque e onde houve dúvida. Repita com fonte ampliada. Não é necessário coletar nomes de músicas, capturas pessoais ou dados da conta.
