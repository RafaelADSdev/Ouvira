# Ouvira 0.7.0 • Conectividade

Use **Ouvira Connect** no menu **Mais opções** do Android ou **Connect** na TV. As opções de biblioteca, transmissão e seleção para amigos funcionam sem uma Conta Ouvira. O controle remoto pela conta continua disponível separadamente.

## Ouvir a biblioteca do PC

1. Conecte o PC e o celular ou a TV à mesma rede privada de confiança. No Windows, abra **Conectividade → Biblioteca do PC**.
2. Use **Escolher arquivos locais** para selecionar até 500 arquivos que você tem autorização para transmitir. Arquivos disponíveis apenas na nuvem precisam estar no computador antes da seleção.
3. Selecione o endereço da rede privada, marque a autorização e use **Ativar compartilhamento**. Se precisar liberar o aplicativo no Firewall do Windows, limite a permissão à rede privada. Não encaminhe a porta 47824 no roteador.
4. No celular ou na TV, abra **Biblioteca do PC**. Cole o link completo do Windows, incluindo a impressão digital após `#sha256=`. Se digitar o endereço, preencha também a impressão digital. Confira os dados no computador antes de fornecer o código.
5. Digite os oito dígitos e selecione **Conectar**. Cada código vale uma vez por até dois minutos. Use **Gerar novo código** para outro aparelho.
6. Busque uma música e toque para ouvir. A reprodução vem do PC por HTTPS. A fila pessoal fica pausada e as músicas do computador ficam fora do histórico. Mantenha a tela aberta e o PC acordado. O temporizador da fila pessoal não interrompe o áudio do PC. Se um formato como WMA não tocar, experimente um MP3.

O acesso do aparelho dura até uma hora. O compartilhamento no PC dura até duas horas. **Desconectar aparelhos** interrompe os vínculos. **Revogar e desligar** encerra o servidor. A troca de perfil no Windows e o fechamento do aplicativo também encerram o compartilhamento.

Se o PC não aparecer, confira o endereço, o certificado e a hora dos dois aparelhos. Redes de convidados podem impedir a comunicação entre dispositivos. O endereço da ponte de controle remoto é diferente do link da biblioteca.

## Transmitir com Google Cast

No celular Android, escolha uma música local e abra **Ouvira Connect → Google Cast**. Toque no ícone de transmissão e escolha o receptor. Use **Transmitir faixa** e confirme. A reprodução começa no ponto atual. A tela oferece pausa, avanço ou recuo de 15 segundos e encerramento.

- O celular precisa do Google Play Services e de Wi-Fi na mesma sub-rede IPv4 privada do receptor. Mantenha esta tela aberta. Sair dela revoga o acesso ao arquivo. O receptor pode guardar alguns segundos já recebidos.
- A faixa vai por HTTP sem criptografia na rede local. Use somente uma rede de confiança. O link aleatório aceita conexões do IP do receptor escolhido e expira em até duas horas. O receptor recebe apenas a faixa autorizada, sem credenciais do Drive.
- Transmita uma faixa por vez. Comece com um MP3 acessível no aparelho. O suporte a outros formatos depende do receptor. Para músicas do Drive, prepare uma cópia offline local atualizada. O receptor controla o próprio volume.
- Perfis com proteção parental não podem transmitir nem abrir a biblioteca do PC. As seleções para amigos continuam sujeitas às permissões do perfil.
- Na Web, procure a reprodução remota na **Central de áudio**. A disponibilidade depende do navegador e do receptor. Alguns recusam arquivos locais do navegador. Nesse caso, use o emissor do celular Android.

## Trocar uma seleção com amigos

Abra **Seleção para amigos** no Ouvira Connect, em **Conectividade** no Windows ou em **Grupos e compartilhamento** na Web. Escolha um nome e revise o conteúdo da fila antes de salvar o arquivo `.ouvira.json`. No Android e em navegadores compatíveis, também é possível compartilhar pelo menu do sistema.

O arquivo contém o nome da seleção, títulos, artistas, álbuns e durações de até 500 faixas, com limite de 256 KiB. O destinatário precisa ter as músicas na própria biblioteca. O arquivo não dá acesso ao PC, não inclui áudio e não pode ser revogado depois de enviado.

Para ouvir, abra o arquivo e confira as correspondências. Resolva pendências ou ambiguidades antes de confirmar. A fila anterior fica salva para retomada. Se uma música se repete, cada ocorrência mantém seu lugar.

## Instalação do piloto

- **Android e TV** — Instale o APK assinado sobre o piloto anterior. O AAB é destinado à distribuição por loja.
- **Windows x64** — Extraia o ZIP e abra `Ouvira-Piloto.cmd` com o .NET Desktop Runtime 10 instalado.
- **Web** — Extraia o ZIP, execute `node clients/connect/cli.mjs` e abra `http://127.0.0.1:47821/`. Use o mesmo perfil de navegador e a mesma porta para conservar o acesso aos downloads anteriores.
