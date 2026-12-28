# Ouvira 0.4.0 • DJ, rádio e playlists por regras

## Comece por uma música

Abra os arquivos que você quer ouvir e escolha uma faixa de referência. O DJ monta uma seleção com músicas da sua biblioteca. Cada sugestão mostra o motivo da escolha. Com uma biblioteca pequena ou com poucos dados de artista e álbum, a rádio pode ser curta.

- **Android e TV** — No celular, toque nos três pontos de uma música e em **Rádio da faixa**. Também é possível abrir o DJ pelo ícone na biblioteca. Na TV, entre em **Perfis → Ouvira DJ**. No DJ, toque no ícone de rádio para usar a música atual ou pesquisar outra. Em **Próximas**, o app exige uma relação identificável entre as faixas. **Equilíbrio** e **Explorar** dão mais espaço a outros artistas.
- **Windows** — Abra **Ouvira DJ → Rádio**, use a faixa atual ou procure por título, artista ou álbum. Ajuste a diversidade, gere as sugestões e confira a seleção antes de tocar.
- **Web** — Em **Ouvira DJ → Rádio**, use a faixa atual ou a busca. Selecione **Só cópias offline** para ouvir arquivos já salvos nos Downloads do navegador.

Use **Mix do momento** para variar a seleção e **Redescobertas** para revisitar sua coleção. Quando houver dados de escuta disponíveis e autorizados, eles podem mudar a ordem das músicas. Os motivos e a ordem podem ser diferentes no celular, no navegador e no PC.

## Ajuste as recomendações

**Quero mais** dá prioridade à faixa. **Não sugerir** retira a faixa das sugestões e mantém o arquivo e suas playlists. No Android, abra **Ajustar sugestão** na faixa. Para rever suas escolhas, entre em **Ajustar DJ** no topo da tela. Nesse painel você também pode desligar **Usar minha escuta** e limpar a memória do aleatório ao desativá-la.

O DJ usa os metadados das faixas e as preferências locais. Não analisa o áudio ou a letra. O histórico depende dos controles de Minha escuta ou Replay. Desativar o uso do histórico mantém as escolhas explícitas, como favoritas. As regras e avaliações ficam no perfil deste aparelho.

## Monte uma playlist que acompanha a biblioteca

Por exemplo, crie uma lista de favoritas para ouvir sem conexão. Marque favoritas e o filtro offline, defina a ordem e o número máximo de músicas. Confira a prévia e salve as regras. Adicione outra favorita com cópia local e volte à lista para conferir o resultado.

- **Android e TV** — Abra **Playlists por regras** na seção de playlists ou no DJ. Na TV, use **Perfis**. Combine artista, álbum, texto, origem, duração e outros critérios. Todas as regras selecionadas precisam ser atendidas. A lista pode ter de 1 a 500 faixas como limite. A escuta recente considera 30 dias e a opção de músicas pouco ouvidas considera menos de 10 minutos registrados por faixa. Essas opções dependem da medição em Minha escuta.
- **Windows** — Abra **Playlists por regras** na navegação lateral.
- **Web** — Abra **Ouvira DJ → Playlists por regras**.

No Android, **Salvar para Viagem** cria uma playlist comum com o resultado daquele momento. Para manter essa cópia offline, abra **Downloads → Modo Viagem 2.0** e ative o acompanhamento na playlist criada. Se editar as regras, salve outra cópia para levar a nova seleção. A anterior é preservada.

## Instalação do piloto

- **Android e TV** — Instale o APK assinado sobre o piloto anterior. O AAB é para distribuição por loja.
- **Windows x64** — Extraia o ZIP e abra `Ouvira-Piloto.cmd` com o .NET Desktop Runtime 10 instalado.
- **Web** — Extraia o ZIP e rode `node clients/connect/cli.mjs` na pasta extraída. Abra `http://127.0.0.1:47821/` no mesmo perfil de navegador e na mesma porta usados para os downloads anteriores.

O DJ funciona no modo visitante. A reprodução de músicas do Drive ainda depende de autorização e conexão quando não houver uma cópia local.
