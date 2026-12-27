# Kotlin, Flutter e React Native para o player de música

**Escolha para o Android.** Kotlin com Jetpack Compose foi escolhido para a primeira versão. A equipe pode manter a interface, a biblioteca do carro e os widgets no mesmo projeto Android, com acesso direto ao Media3. A vantagem esperada é simplificar a manutenção da reprodução quando o celular está bloqueado ou o carro inicia o app.

As três opções atendem ao visual inspirado no Samsung Music. O [Android Auto monta a interface do painel](https://developer.android.com/media/media3/session/serve-content) a partir do catálogo e da sessão que o app disponibiliza. A aparência do painel não depende do framework escolhido para as telas do celular.

## Comparação no mesmo cenário

| Critério | Kotlin + Compose | Flutter + Dart | React Native + TypeScript |
| --- | --- | --- | --- |
| Biblioteca grande | LazyColumn cria as linhas visíveis e reaproveita itens. | ListView.builder cria as linhas conforme a rolagem. | FlatList permite ajustar quantos itens ficam montados. |
| Animações | Compose Animation expande a capa do miniplayer. | Hero anima a capa entre telas. | Reanimated liga o movimento da capa ao gesto na tela. |
| Memória | Dimensionar as capas com Coil e limitar o cache. | Limitar a resolução das capas e o cache de imagens. | Ajustar o tamanho das capas e a janela da lista. |
| Android Auto | Media3 liga diretamente a fila e o catálogo ao carro. | audio_service expõe o catálogo e recebe buscas em Dart. | Audio Browser oferece menus e busca por voz via módulo nativo. |
| Manutenção | Interface, serviço de áudio e widgets em Kotlin. | Manter os plugins de áudio e a parte Android dos widgets. | Coordenar versões do React Native, animações e módulo de áudio. |
| Futuro iPhone | O projeto Android proposto exigiria uma adaptação. | Telas em Dart podem ser compartilhadas com iOS. | Telas em React e lógica em TypeScript podem ser compartilhadas. |

## Onde a escolha faz diferença

**Kotlin + Jetpack Compose.** Um toque em avançar no volante deve atualizar a faixa no miniplayer, no widget e na fila. A proposta é que o [serviço do Media3](https://developer.android.com/media/media3/session/background-playback) mantenha a reprodução e que [Compose](https://developer.android.com/media/media3/ui/compose) e [Glance](https://developer.android.com/develop/ui/compose/glance) usem a mesma sessão. Para a tela do celular, há suporte a [listas grandes](https://developer.android.com/develop/ui/compose/performance/bestpractices) e [transições de elementos compartilhados](https://developer.android.com/develop/ui/compose/animation/shared-elements). Se o iPhone entrar no escopo, é possível avaliar [Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/) para compartilhar partes do app. Os serviços de áudio e as integrações do sistema exigem trabalho por plataforma.

**Flutter + Dart.** Ganha apelo se a versão para iPhone for uma prioridade próxima. A interface pode compartilhar [animações de capa](https://docs.flutter.dev/ui/animations/hero-animations) e [listas sob demanda](https://docs.flutter.dev/perf/best-practices) entre as plataformas. O pacote [audio_service](https://pub.dev/packages/audio_service) oferece Android Auto. O app implementa a navegação e a busca no [AudioHandler](https://pub.dev/documentation/audio_service/latest/audio_service/AudioHandler-class.html). Com [home_widget](https://pub.dev/packages/home_widget), os widgets ainda precisam de uma parte nativa.

**React Native + TypeScript.** Ganha apelo se quem mantiver o app já trabalhar com React. O [Reanimated](https://docs.swmansion.com/react-native-reanimated/docs/guides/worklets/) permite executar animações ligadas aos gestos na própria interface. A [FlatList](https://reactnative.dev/docs/optimizing-flatlist-configuration) permite equilibrar memória e velocidade de rolagem. O [React Native Audio Browser](https://github.com/radio-garden/react-native-audio-browser) oferece árvore de navegação, início pelo carro e busca por voz. É preciso verificar a [compatibilidade das versões](https://docs.swmansion.com/react-native-reanimated/docs/guides/compatibility/) e testar o comportamento com o celular bloqueado.

## Como avaliar desempenho e consumo de memória

Esta comparação usa documentação. Ainda não existem medições do player. As decisões sobre [resolução das capas](https://developer.android.com/topic/performance/graphics/load-bitmap), cache e preparação da próxima música afetam o resultado em qualquer stack.

Para avaliar a opção escolhida, usar uma versão otimizada, no mesmo aparelho e com o mesmo catálogo e as mesmas capas a cada rodada.

- **Abertura e animações.** Medir o tempo até a biblioteca ficar utilizável e os atrasos de quadros ao rolar a lista, expandir o player e voltar, inclusive durante downloads. Usar [Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics) e conferir os quadros mais lentos.
- **Memória.** Comparar a [memória proporcional do processo no Android](https://developer.android.com/tools/dumpsys) ao abrir o app, após rolar por muitas capas e depois de bloquear a tela com o áudio tocando. Incluir eventuais processos de reprodução separados.
- **Áudio.** Iniciar uma playlist pelo Android Auto com o app fechado, cortar a rede antes da próxima faixa e testar o avanço pelo volante. Conferir se o carro e o celular mostram a mesma fila e se a faixa certa toca uma única vez.
- **Crossfade.** Validar a sobreposição ajustável entre áudio local e Drive no motor escolhido. A solicitação aparece no [Media3](https://github.com/androidx/media/issues/2) e no [just_audio](https://github.com/ryanheise/just_audio/issues/815). A documentação consultada do Audio Browser não confirma essa função. A animação da capa pode funcionar perfeitamente mesmo quando a transição de áudio ainda exige trabalho.
