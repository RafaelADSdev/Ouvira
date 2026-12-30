# Conta, backup e escuta no Android · Ouvira 1.0.3

Em **Mais → Conta Ouvira**, escolha entre usar a conta para sincronizar dados e guardar uma cópia manual no Drive. A reprodução local continua disponível como visitante.

## Minha escuta

Abra **Mais → Minha escuta**. Com a medição ativada, o tempo ouvido avança a cada segundo enquanto toca uma música e o período selecionado inclui hoje. Ao pausar, o contador para. O relógio mostra a hora atual durante a reprodução. Consulte **Pico de escuta** para ver em qual horário você mais ouviu música no período.

## Conta Ouvira

**Continuar com Google** consulta o servidor e abre o login no navegador. Escolha a conta do convite. O Ouvira confere o retorno no perfil que iniciou o pedido. **Microsoft · Em breve** e **Apple · Em breve** ficam desativados. Quem recebeu uma senha do piloto também pode usar **Entrar com e-mail e senha**.

Depois de entrar, abra **Sincronização**, escolha o perfil e vincule o aparelho. A tela de coleção permite enviar ou recuperar playlists, favoritas, histórico recente e referências de faixas. Para filas, use a sincronização de filas. O acesso por convite continua sujeito às regras do servidor.

## Cópias no Google Drive

1. Em **Conta Ouvira**, toque em **Conectar Google Drive**. Confira o e-mail mostrado pelo Google e pelo Ouvira. Essa autorização é independente da leitura das pastas de música do Drive.
2. Toque em **Salvar backup**. Escolha se deseja incluir o histórico e os tempos de escuta. Confirme para enviar uma nova cópia. O Ouvira mantém as anteriores.
3. Em outro aparelho, importe suas músicas ou reconecte as pastas primeiro. Abra o mesmo perfil de destino e conecte a mesma conta Google. Quem tem acesso a essa conta pode recuperar as cópias guardadas nela.
4. Toque em **Restaurar backup**, selecione a data, confira quantas músicas foram identificadas e marque as preferências que deseja aplicar. As opções de histórico só aparecem com a medição habilitada.
5. Se faltarem faixas, adicione os arquivos e repita a restauração. As listas incompletas aguardam correspondências inequívocas. Repetir a restauração preserva o maior tempo registrado para cada faixa, dia e hora.

### Conteúdo

- Metadados da biblioteca autorizada, edições, favoritas, playlists locais e sessões. A última fila salva pelo player e as filas nomeadas compatíveis podem ser recuperadas como sessões, preservando ordem, repetições e posição. A fila que está tocando permanece intacta.
- Tema, cores dinâmicas, tela inicial, separação por origem, comportamento sem sinal, transição, widget, atalhos do Android Auto, equalização geral, volume uniforme, ajustes manuais de fones, carro e caixa, diversidade e avaliações do DJ.
- Histórico de reprodução e tempos já gravados, somente com consentimento. A restauração preserva a escolha local de medir o tempo.

O arquivo não contém áudio, capas, letras, downloads, credenciais, PIN, permissões, caminhos de pastas ou vínculos com dispositivos. Regras de playlists dinâmicas, importações pendentes, automação de downloads e filas restritas ao Modo Viagem não são transferidas. As cópias ficam na [pasta de dados do aplicativo](https://developers.google.com/workspace/drive/api/guides/appdata), acessível pelo Ouvira. A tela lista até 25 cópias recentes. Cada envio aceita até 4,9 MB compactados. O backup não aparece em perfis protegidos.

## Configuração do piloto

Para entrar pelo [Google](https://supabase.com/docs/guides/auth/social-sign-in/auth-google), use um cliente OAuth do tipo Web. A autorização do Drive no Android usa um cliente diferente.

- No Google, registre o endereço HTTPS público do serviço seguido por `/auth/v1/callback`. Use esse mesmo endereço em `GOTRUE_EXTERNAL_GOOGLE_REDIRECT_URI`. Guarde as credenciais em `oauth.env` no servidor, com acesso restrito ao administrador e backup criptografado.
- Mantenha o cadastro público desativado. Cadastre previamente o e-mail autorizado no Auth. O servidor precisa de saída HTTPS para o Google.
- No proxy, o navegador pode acessar por GET apenas `/auth/v1/authorize` e `/auth/v1/callback` sem a chave pública. A rota de autorização do piloto aceita o formato de parâmetros do Android com PKCE S256 e retorno `app.ouvira://auth/callback?state=…`. Mantenha a chave obrigatória na troca do código via `POST /auth/v1/token?grant_type=pkce` e nas demais rotas do cliente.
- Confira em `GET /auth/v1/settings` se `external.google` e `disable_signup` estão ativos e se `external.azure` e `external.apple` estão desativados. Teste entrada e cancelamento pelo navegador, retorno ao mesmo perfil e saída.
- No projeto do cliente Android, confira a API Drive, o certificado do aplicativo, o escopo `https://www.googleapis.com/auth/drive.appdata` e o acesso do participante à tela de consentimento. Valide envio e restauração com uma conta de teste.
