# Ouvira 0.2.3 • Piloto privado

Nesta versão os pacotes de teste já conhecem o endereço HTTPS e o identificador público do piloto. O código-fonte continua abrindo em modo visitante quando compilado sem configuração. Sua senha, o arquivo de convite e as chaves administrativas ficam fora dos pacotes.

## Primeiro acesso

Use o convite pessoal entregue no computador de origem. No Windows, abra **Abrir meu acesso.cmd** na pasta **Ouvira → Piloto-023** em `%LOCALAPPDATA%`. O Windows só consegue ler esse convite no perfil em que ele foi protegido. O e-mail de teste é um identificador interno. Ainda não há envio de mensagens, recuperação por e-mail, Google ou Microsoft. O cadastro público fica fechado.

- **Android e TV** — Instale o APK assinado. Abra **Conta Ouvira**, toque em **Verificar opções de acesso** e entre com os dados do convite. A conta de música é independente do Google Drive.
- **Windows x64** — Mantenha o executável e **Ouvira-Piloto.cmd** na mesma pasta. Com o .NET Desktop Runtime 10 instalado, abra o iniciador do piloto. Em **Conta e sincronização**, verifique o servidor e entre. Abrir o EXE diretamente usa a configuração do ambiente, que por padrão fica sem servidor.
- **Web local** — Extraia o ZIP, abra um terminal na pasta extraída e execute `node clients/connect/cli.mjs` com Node 24. Abra `http://127.0.0.1:47821/` no próprio computador. Em **Conta e sincronização**, clique em **Verificar servidor**. O cliente usa a API remota do piloto. O player em si roda localmente.

## Conferir a sincronização

1. Crie um perfil remoto no primeiro aparelho. Nos demais selecione esse mesmo perfil e vincule cada aparelho com um nome diferente.
2. Envie uma fila de teste com três ocorrências, por exemplo A, B, A. No segundo cliente verifique a posição, a ordem e a faixa atual. A restauração exige confirmação. O áudio precisa estar disponível e autorizado no aparelho de destino.
3. Para usar o controle remoto, mantenha o destino Android ou Web em primeiro plano com o controle ativado. Selecione o destino em outro cliente e envie um comando. Ao sair da tela de controle, o destino pode deixar de responder.
4. Para festas ou grupos com outras pessoas, cada participante precisa de uma conta individual. O convite de uma sala ou organização não cria uma conta. Nunca compartilhe a senha do piloto.

O piloto permite até cinco perfis por conta, dez aparelhos ativos por perfil e três festas simultâneas por anfitrião. Há limites de 30 vínculos novos e 20 festas criadas em 24 horas por perfil. A exclusão de perfis ainda não está disponível nos clientes. Evite criar um perfil novo a cada acesso.

## Disponibilidade

O modo visitante continua utilizável sem internet. O servidor recebe metadados autorizados e comandos. O serviço não redistribui áudio. Grupos, sincronização da biblioteca e festas estão disponíveis no Android. O Windows envia comandos pela conta. O Web e o Android podem enviar e receber. A reprodução coletiva é aproximada.

Os testes automáticos cobrem os clientes de rede em ambiente de desenvolvimento. A validação da interface em aparelhos físicos, da continuidade na TV, do Android Auto em veículo e do comportamento sob carga continua pendente.
