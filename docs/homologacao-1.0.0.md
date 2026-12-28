# Homologação local do backend • 1.0.0

Este ensaio confere as migrações 001 a 008, o controle de acesso e a troca de dados entre perfis e aparelhos. Ele roda inteiro no PC, com bancos temporários e contas fictícias. Não usa a VPS, `.env`, credenciais reais ou Docker.

## Como repetir

Requisitos: Windows x64, Node.js 24, SDK do .NET 10 e uma pasta de dependências fora do repositório com:

- `node_modules/pg` e `node_modules/@embedded-postgres/windows-x64`
- `rest/postgrest.exe`
- `node_modules/@electric-sql/pglite`, ou o caminho dele em `-Pglite`

```powershell
.\backend\ouvira\verificar-homologacao.ps1 -Dependencies <pasta> -Pglite <caminho de pglite/dist/index.js>
```

Use `-SomenteBackend` para deixar de fora os testes de Web, Connect e custos. O script roda até quatro partes por vez e termina com erro se qualquer uma falhar. PostgreSQL e PostgREST escutam apenas em `127.0.0.1`, em portas temporárias. Os processos e as pastas do ensaio são removidos no fim.

## Resultado em 28/12/2026

| Parte | Testes | Resultado |
| --- | --- | --- |
| SQL em PGlite, 8 suítes | 79 | aprovados |
| PostgreSQL e PostgREST reais | 20 | aprovados |
| Web, Connect e limites de custo | 108 | aprovados |

A execução completa levou 41 segundos neste PC.

## Defeitos corrigidos

Os quatro foram reproduzidos no PostgreSQL antes da correção. O PGlite tem uma única conexão e não os mostra.

| Situação | Antes | Agora |
| --- | --- | --- |
| Dois aparelhos se revogam ao mesmo tempo | Travamento cruzado, erro `40P01` | O primeiro vence e o outro recebe `42501` |
| O aparelho confirma um comando enquanto o controle é desligado | Travamento cruzado, erro `40P01` | As duas chamadas terminam |
| Dois aparelhos voltam com comandos vencidos há mais de 10 minutos | Travamento cruzado, erro `40P01` | As duas limpezas terminam |
| Um comando é enviado durante o desligamento do controle | Ficava pendente e chegava se o controle fosse ligado de novo dentro da validade | É recusado no desligamento |

A correção está em `ouvira.connect_lock_device`, na 005. As chamadas do Connect no mesmo perfil, exceto a listagem de aparelhos, passam a entrar em fila. Perfis diferentes não esperam um pelo outro. Tabelas, assinaturas e respostas não mudaram, e os clientes não precisam de atualização.

### Atualizar um piloto existente

Uma instalação nova já recebe a correção. **Um piloto que aplicou a 005 anterior continua com os defeitos até esta etapa ser feita.** No piloto Ouvira, a troca foi aplicada e verificada por HTTPS após a validação da cópia de segurança.

Faça uma cópia validada e, na pasta privada do piloto, com a 005 atual, aplique somente essa função:

```sh
{ echo 'set role ouvira_owner;'; sed -n '/^create or replace function ouvira.connect_lock_device/,/^end \$\$;/p' 005_connect.sql; } |
  docker compose exec -T db psql -U postgres -d ouvira -Xq -v ON_ERROR_STOP=1
```

Não reaplique a 005 inteira. A troca preserva o dono e mantém a função fechada aos clientes. O ensaio confere a reaplicação isolada e os privilégios.

## O que o ensaio cobre

- **Acesso.** As 42 RPCs são lidas do catálogo e chamadas por HTTP. Todas recusam chamadas anônimas. As 38 que exigem aparelho recusam outra conta, aparelho revogado, aparelho desconhecido, aparelho de outro perfil da mesma conta e perfil inexistente, com `403` e `42501`. Também são recusados tokens vencidos, adulterados, assinados com outra chave ou com outro papel. Tabelas e funções internas não têm rota.
- **Revogação.** Vale para envio, leitura, grupos e Connect, inclusive quando está em andamento durante outra chamada. O aparelho revogado não volta com o mesmo identificador. Um vínculo novo funciona.
- **Concorrência.** Registro, envio repetido, conflito de versão, comando repetido, limites do piloto, convites de uso único, remoção durante uma publicação, rebaixamento durante um convite e avanço duplicado da festa.
- **Troca entre clientes.** O código real da Web e do Windows usa o PostgREST local. A fila com repetição, acentos e posição passa por Web, Windows e Android. O ensaio também confere conflito, controle do Connect, seleção de grupo entre duas contas, perda de acesso ao sair do grupo e revogação.

## Limites

- **Android.** O ensaio envia os corpos JSON do aplicativo, mas não executa o código Kotlin. Em uma execução separada contra o piloto HTTPS, o `PilotInteropTest` passou em JVM após o envio da fila pela Web e a leitura pelo Windows. Os três vínculos preservaram a ordem A–B–A, a posição e a repetição. A conta de ensaio foi removida.
- **Auth.** O login é simulado e os tokens são assinados pelo próprio ensaio. No piloto, `verify.py --https` passou com contas descartáveis, renovação de sessão, isolamento, grupos, eventos e comandos. O login por OAuth continua sem validação física.
- **Papel das migrações.** No ensaio, elas rodam com o superusuário do banco temporário. No piloto, rodam com `ouvira_owner`.
- **Revogar um aparelho não encerra a sessão da conta.** Quem ainda tem o login pode criar outro vínculo, listar ou revogar aparelhos. Em caso de perda ou roubo, encerre também as sessões e troque a senha.
- **Carga, rede instável e aparelhos físicos** não foram avaliados.
