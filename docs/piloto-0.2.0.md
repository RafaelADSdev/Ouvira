# Ouvira 0.2.0 em teste local

A versão 0.1.9 continua sendo o piloto publicado. Esta atualização junta as quatro frentes no mesmo projeto. O [plano do ecossistema](planejamento/melhorias-ouvira.md) descreve também etapas futuras.

## Roteiro para conhecer o Android

1. Abra **Mais opções → Perfis locais**. O perfil Principal usa a biblioteca antiga. Cada novo perfil começa vazio e mantém seus próprios favoritos, pastas, histórico, ajustes, playlists e sessões. Ao trocar, o player pausa. Se o Android Auto mantiver a sessão aberta ou houver um download em andamento, termine a operação antes da troca.
2. Abra **Playlists → Importar e revisar playlists**. Selecione um JSON de playlists do Spotify, um CSV do YouTube/Takeout, uma lista M3U/M3U8 de arquivos ou um XML do app Música da Apple. Confira a prévia e ajuste as associações ambíguas. Um ID de vídeo isolado pode ficar pendente. A tela de importação mantém suas próprias listas por perfil. O backup dessas listas leva referências e associações, sem incluir os áudios ou a biblioteca completa.
3. Em **Downloads**, escolha uma pasta. Use os downloads em lote das listas ou **Importar por link** para um arquivo próprio ou autorizado. Também é possível compartilhar texto com o app. O link deve apontar diretamente para o áudio por HTTPS na porta padrão, sem redirecionamento, com extensão e tipo compatíveis. O limite é de 200 MiB. Mantenha o app aberto durante a cópia. A importação de playlists não obtém o áudio dos serviços de streaming.
4. Use **Ouvira DJ** no topo da biblioteca. Experimente o filtro offline, Mix do momento, Redescobertas, Rádio e Aleatório. A rádio usa artista e álbum. Nas letras sincronizadas, ajuste o tempo em passos de 250 ms por música e perfil.
5. Em **Sessões salvas**, salve uma fila com a mesma faixa em duas posições. Restaure a fila inteira, acrescente ao fim ou retome só a faixa. A sessão anterior fica guardada ao substituir uma fila existente.
6. Em **Grupos e permissões**, teste convites e bloqueios entre perfis do mesmo aparelho. O motor considera origem, grupo, perfil, playlist, faixa, ação e prazo. A exceção precisa apontar a regra exata e não supera um bloqueio da origem. O catálogo pessoal, a busca, o acesso ao áudio e os downloads validam as origens antes de agrupar cópias. A interface ainda não expõe todas as regras nem distribui os arquivos de um perfil para outro.
7. Em **Festa local**, passe o aparelho entre convidados. Use apelidos para fazer pedidos e votar. O anfitrião pode ordenar por chegada, votos ou turnos e aprovar pedidos. **Tocar fila da festa** copia a ordem daquele momento para a fila pessoal e salva a fila anterior. Novos votos só alteram a próxima cópia. A escuta entra no histórico do anfitrião. A sala é temporária e não sincroniza entre aparelhos.
8. Na TV, use a entrada Ouvira do lançador para navegar com o controle, buscar e tocar músicas. O seletor de arquivos depende do fabricante. O [guia dos clientes](../clients/README.md) explica como iniciar o player Web, o Windows e a ponte HTTPS opcional para o controle remoto.

## Limites da versão

- Qualquer pessoa com o aparelho desbloqueado pode trocar de perfil e escolher um apelido. O isolamento local não equivale a autenticação, PIN ou controle parental. Arquivos salvos em pastas compartilhadas continuam acessíveis a outros aplicativos com permissão.
- Os clientes Web e Windows tocam coleções locais independentes. Login Ouvira, sincronização pela internet, provedores musicais ao vivo, distribuição entre nuvens, IA externa e cobrança permanecem desativados. Não houve alteração na VPS. O [SQL](../backend/ouvira/001_access.sql) foi preparado para ensaio isolado. Antes de ativá-lo, substituir as referências que contêm e-mail por identificadores opacos e concluir os testes de recuperação e carga.
- O [controle de cota](../backend/budget/quota.mjs) reserva unidades por serviço e ciclo em SQLite e impede reservas concorrentes acima da franquia. É um componente local em teste. Não está ligado ao faturamento de provedores.
- A migração Room 2 → 3 conserva o banco original e adiciona sessões salvas. Evite instalar um APK antigo sobre o novo banco. O backup de listas importadas não substitui uma cópia integral dos dados.

## Como verificar

- Android com JDK compatível e SDK 36, execute `.\verificar-piloto.ps1`. O script compila, testa e compara os certificados do APK e AAB locais.
- Web e cotas com Node 24 e OpenSSL, execute `node --test clients/connect/test/*.test.mjs backend/budget/quota.test.mjs`.
- Windows com .NET 10, execute `dotnet run --project clients/windows/Ouvira.Windows.Tests -c Release`. O executável compacto depende do .NET Desktop Runtime 10 x64.
- SQL com PGlite, execute `node backend/ouvira/access.test.mjs <caminho-para-pglite/dist/index.js>`. O teste cria contas fictícias e substitutos locais das funções de autenticação.

Os ensaios automatizados cobrem migração, regras e interface simulada, filas, formatos de arquivo, chamadas HTTP locais e revogação pela ponte TLS em loopback. Ainda faltam os testes em celular, TV e carro reais, reprodução audível no Windows e navegador, exportações de contas reais, HTTPS entre dois aparelhos e restauração em um ambiente Supabase de teste.
