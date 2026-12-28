# Piloto 0.2.4 • Armazenamento híbrido e compartilhamento

Cada integrante mantém sua própria fonte de áudio autorizada. Compartilhar uma seleção envia apenas metadados revisados, com confirmação do usuário e autorização verificada no servidor. Não enviar links, endereços, áudio, IDs de arquivo, tokens ou caminhos. Arquivos locais, OneDrive, Dropbox, Drive e NAS podem ser fornecidos pelas pastas sincronizadas ou pelo seletor de documentos do sistema. Distinguir esses acessos do OAuth direto. Nunca excluir originais ou iniciar upload silencioso. Preservar o modo visitante sem rede, pt-BR e interfaces da 0.2.3.

## Contrato de rede obrigatório

PostgREST /rest/v1/rpc/ouvira_<método> como em 0.2.3, POST de objeto JSON com p_profile e p_device UUID obrigatórios em todas as chamadas. Grupos acessíveis por org_list da 003 (inspecionar o SQL). Prefixo novo share_. O servidor verifica conta, vínculo, membro atual e autorização a cada chamada.

- share_list(p_group uuid) → {"items":[{"id":"UUID","name":"Seleção","count":3,"mine":true,"canRemove":true}]}.
- share_publish(p_group uuid,p_id uuid,p_name text,p_body jsonb) → {"id":"UUID"}. Mesmo p_id e mesmo conteúdo pelo mesmo autor devem ser idempotentes. Nunca sobrescrever. Membros autorizados a contribuir via ADD_TRACK. O nome tem de 1 a 64 caracteres. p_body exatamente {"items":[{"title":"Faixa","artist":"Artista","album":"Álbum","durationMs":150000}]} (1 a 500, no máximo 256 KiB, ouvira.collection_ref da 004, título obrigatório, artista e álbum podem estar vazios, ordem e repetições preservadas).
- share_get(p_group uuid,p_id uuid) → {"id":"UUID","name":"Seleção","body":{"items":[...]},"mine":true,"canRemove":true}. Leitura autorizada de metadados. Revalidar no servidor antes de reproduzir. A aplicação deve também verificar se a reprodução local é autorizada. Sem áudio de terceiros.
- share_remove(p_group uuid,p_id uuid) → {"removed":true}. Autor ainda membro ou responsável autorizado. Remover apenas a publicação.
- Campos adicionais podem ser ignorados pelos clientes. Todas as respostas são objetos. Erros 42501 para autorização, 22023 para entrada inválida. Mesma restrição de privacidade e permissões da 007. Os três clientes devem mostrar a prévia e bloquear a substituição da fila se faltar qualquer correspondência ou houver ambiguidade, exigir confirmação se completa. Não armazenar cópias de metadados de grupos no disco. Evitar consultas em segundo plano. Não misturar perfis. Preservar APIs existentes.
