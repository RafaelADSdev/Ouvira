# Ouvira 0.2.1 • Contrato do piloto de sincronização

Cada conta Supabase tem perfis pessoais na tabela ouvira.profiles. O cliente escolhe explicitamente um desses perfis. O aplicativo permanece utilizável como visitante sem credenciais. O login Ouvira é independente do Drive. A ativação em produção é posterior.

## Transporte

Base HTTPS de Supabase. Cabeçalhos apikey com a chave pública, Authorization Bearer com a sessão do usuário e Content-Type application/json. As funções RPC ficam no esquema public e devolvem um único objeto JSON, inclusive para listas. Identidade sempre de auth.uid(). Acesso exclusivo do dono do perfil. Todos os IDs são UUIDs. Timestamps de comandos em UTC. A base e a chave pública são de configuração local, nunca obter segredos de produção.

- POST /rest/v1/rpc/ouvira_profiles com {} devolve {"profiles":[{"id":"uuid","name":"Principal"}]}.
- POST /rest/v1/rpc/ouvira_register com {"p_name":"Principal","p_profile":"uuid ou null","p_device":"uuid","p_label":"Android"}. Se p_profile for null, cria perfil com p_name, senão usa o perfil pessoal escolhido. Retorna {"profile":{"id":"uuid","name":"Principal"},"device":"uuid"}. Reenvio do mesmo dispositivo é idempotente. Gerar o UUID por vínculo. Não reativar dispositivo revogado.
- POST /rest/v1/rpc/ouvira_devices com {"p_profile":"uuid"} retorna {"devices":[{"id":"uuid","label":"Android","revoked":false}]}.
- POST /rest/v1/rpc/ouvira_revoke com {"p_profile":"uuid","p_device":"uuid"} retorna {"revoked":true}.
- POST /rest/v1/rpc/ouvira_pull com {"p_profile":"uuid","p_device":"uuid","p_after":0} retorna {"cursor":2,"more":false,"documents":[{"id":"uuid","version":1,"seq":2,"deleted":false,"body":{}}]}. Cursor monotônico por perfil. Paginar sem saltar alterações. Dispositivo ativo obrigatório.
- POST /rest/v1/rpc/ouvira_push com {"p_profile":"uuid","p_device":"uuid","p_op":"uuid","p_id":"uuid","p_base":0,"p_body":{},"p_deleted":false} retorna {"status":"applied","document":{"id":"uuid","version":1,"seq":2,"deleted":false,"body":{}}}. Para conflito, status "conflict" e document atual ou null se inexistente. Base 0 para criar. Idempotência por operação, rejeitar reuso com outro conteúdo. Tombstone tem body null. O push nunca adianta o cursor de pull. Conflito não substitui a cópia local automaticamente.

## Documento de fila

Formato exato de body (valores de exemplo).

```json
{"kind":"queue","name":"Viagem","items":[{"id":"UUID da ocorrência","title":"Exemplo","artist":"Artista","album":"Disco","durationMs":180000}],"current":0,"positionMs":0,"shuffle":false,"repeat":0}
```

Fila de 1 a 500 ocorrências com UUIDs distintos, ordem e repetições preservadas. Nome de 1 a 80 caracteres. Título obrigatório, artista e álbum podem ser vazios. Metadados de até 200 caracteres cada. Posição e duração inteiras entre zero e 604800000 ms, índice válido, repeat em 0,1,2 como Media3. Somente metadados escolhidos para sincronização. Proibir campos extras, e-mails, URIs e caminhos locais. Nunca transportar Song.id, origem, tokens, mídia ou links privados. Aplicar a uma biblioteca exige correspondência local e confirmação. Dúvidas ou ausências não autorizam apagar a fila atual.

## Ativação

As integrações começam desativadas sem servidor de testes configurado. E-mail e senha, Google e Microsoft (azure) com PKCE, Apple oculta. Endereço e chave pública devem vir de configuração confiável do operador. Não solicitar credenciais reais durante os testes. Não aplicar SQL à VPS nesta etapa.

## Comportamento do servidor

- O código PostgreSQL `42501` indica acesso negado. O código `22023` indica pedido inválido. Um cursor à frente do servidor precisa de nova leitura a partir do zero depois de verificar a origem e o estado do banco restaurado.
- Cada página contém até 50 documentos ou cerca de 2 MB, incluindo ao menos um quando houver dados. Confirmar o cursor somente após validar e armazenar toda a página.
- A exclusão exige base positiva e corpo nulo. Uma nova versão sobre a versão de exclusão pode recriar o documento. Reenviar uma operação aplicada preserva o recibo original. Uma operação em conflito exige novo identificador após a escolha da pessoa.
- Perfil e nome de aparelho admitem de 1 a 64 caracteres no servidor. Para filas, remova links, e-mails e caminhos privados de todos os textos. A implementação atual não define prazo de retenção para recibos nem registros de exclusão.
