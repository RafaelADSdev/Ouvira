# Ouvira 0.2.5 • Família e Replay

Esta edição privada inclui as fontes e seleções de grupo da 0.2.4. Para ouvir arquivos locais, use o modo visitante. Para acessar os grupos e sincronizar filas, entre com sua conta convidada e vincule o aparelho.

## Como abrir

- **Android e TV** — instale o APK do piloto sobre a versão anterior. Mantenha os dados do app. O AAB é o pacote para distribuição por loja.
- **Windows x64** — extraia o ZIP e use Ouvira-Piloto.cmd com o .NET Desktop Runtime 10 instalado. Abrir apenas o executável sem configurar o ambiente inicia em modo visitante.
- **Web** — extraia o ZIP, abra o terminal na pasta extraída, execute `node clients/connect/cli.mjs` e acesse `http://127.0.0.1:47821/`. Mantenha o terminal aberto durante o uso.

## Proteger um perfil no Android e na TV

1. Em **Mais opções → Perfis locais**, abra o **Principal**. Na TV, use **Perfis**.
2. Em **Controle parental**, cadastre e confirme um PIN de 6 a 12 dígitos. Guarde-o em local seguro. O piloto não tem recuperação de PIN por e-mail.
3. Crie ou abra um perfil secundário. Adicione as fontes autorizadas desse perfil. Volte a **Controle parental → Desbloquear configurações** e informe o PIN.
4. Escolha a política, defina os horários permitidos e o limite de volume. Abra **Revisar faixas** para aprovar, bloquear ou retirar uma decisão. Ative a proteção e confira a biblioteca antes de entregar o aparelho.
5. Ao terminar a configuração, saia da tela de edição. Para sair do perfil protegido será preciso confirmar o PIN. A criação de outros perfis fica indisponível enquanto a proteção estiver ativa.

| Política | Como trata músicas sem decisão |
| --- | --- |
| Revisão assistida | Mantém pendentes até a revisão do responsável. |
| Bloqueio por padrão | Exige aprovação antes de ouvir. |
| Permissão por padrão | Libera a faixa, que pode ter conteúdo explícito. |
| Biblioteca infantil independente | Mostra apenas as faixas escolhidas pelo responsável no perfil. |

As permissões da fonte continuam valendo. Uma faixa aprovada não pode passar por um bloqueio da origem. Sem intervalos cadastrados, todos os horários estão liberados. Os intervalos são diários, usam o relógio local e podem atravessar a meia-noite. O volume limita a saída do player do Ouvira. O volume físico do aparelho continua independente.

A proteção é local ao aplicativo Android e à TV. Não se propaga para Windows, Web ou outros aparelhos. A pessoa com acesso às configurações do sistema pode alterar o relógio ou apagar dados. O PIN não controla outros players nem os arquivos originais.

## Sugestões de classificação

A opção usa as decisões anteriores daquele perfil sobre título, artista e álbum. São necessários pelo menos três exemplos distintos de aprovação e três de bloqueio. Mesmo com esse mínimo, a sugestão só aparece quando há evidência suficiente. O modelo explica o motivo e pode errar. Ele não escuta o áudio nem lê letras. A decisão continua com o responsável e nada é enviado a serviços de IA.

## Minha escuta

- **Android e TV** — abra Minha escuta pelo atalho da biblioteca ou, na TV, em Perfis. Consulte o período, o Replay mensal ou anual e a seção Seu ritmo. É possível pausar a medição e apagar os tempos registrados. A medição local que já existia continua ligada por padrão. A limpeza preserva favoritos, contadores, histórico recente e arquivos.
- **Windows** — em Estatísticas / Replay, ative a medição para o perfil desejado. Escolha 7 dias, 30 dias ou o último ano. O histórico dessa área guarda até 400 dias.
- **Web** — em Minha escuta, ative a medição para o perfil atual. Confira tendências, rankings e sugestões. Apagar os dados do navegador também remove esses registros.

Windows e Web iniciam com a medição desligada. Os tempos e sugestões desta edição ficam no aparelho e são separados por perfil. A sincronização opcional de histórico recente continua sendo uma operação separada.

## Compartilhar uma seleção

Monte uma fila com músicas presentes nos dois aparelhos. Escolha o grupo e confirme a publicação dos metadados. No segundo aparelho, confira as correspondências antes de trocar a fila. A pessoa precisa de acesso próprio ao áudio. Você pode remover a publicação sem apagar a música nem a fila já aberta no outro aparelho.
