# Ouvira 0.7.0 • Conectividade

## Biblioteca do PC v1

O Windows oferece apenas os arquivos de áudio locais escolhidos para a sessão, por até 2 horas. Começa desligado e encerra ao mudar de perfil, fechar ou revogar. Não abrir firewall, usar rede pública, redirecionar ou enviar dados à VPS. Ouvir em primeiro plano no Android e na TV, preservando a fila pessoal.

- O usuário escolhe o IPv4 privado da LAN (RFC1918). HTTPS, porta 47824, certificado efêmero autoassinado com SAN contendo o IP. O par recebe o endereço copiável `https://192.168.1.10:47824/#sha256=<64 hex>` e, separadamente, o código temporário de 8 dígitos (uso único em até 120 s). Android também permite fornecer endereço e impressão separadamente. A impressão é o SHA-256 do certificado DER. Conferir o certificado antes de enviar dados, sem confiança global, sem desativar a validação do nome. Fragmento nunca enviado. Testes de servidor usam loopback e porta livre.
- `POST /v1/pair` com JSON UTF-8 `{"code":"12345678"}` → 200 `{"token":"<64 hex>","expiresIn":3600}` em segundos. Token aleatório de 32 bytes em RAM. Limitar tentativas por IP e globalmente. Demais rotas exigem `Authorization: Bearer <token>`. Sem cookies, CORS, redirecionamentos ou logs sensíveis.
- `GET /v1/tracks` → 200 `{"tracks":[{"id":"<UUID>","title":"Brisa","artist":"Lia","album":"","durationMs":123000,"mime":"audio/mpeg","size":512000}]}`. Até 500 faixas, 200 caracteres por campo de texto, duração de 0 a 604800000 ms. IDs aleatórios por sessão. Sem caminhos, URLs ou dados de conta.
- `GET /v1/audio/<UUID>` e HEAD. Áudio original autorizado, Content-Length, Accept-Ranges: bytes, faixa única 206 + Content-Range, inválida 416. Sem aceitar caminhos, links simbólicos ou arquivos substituídos. A revogação encerra inclusive streams ativos. Erros HTTP 400, 401/403, 404, 416 e 429 sem detalhes privados.
- `POST /v1/leave` com JSON `{}` → 200 `{"ok":true}` encerra o vínculo. Dados de conexão somente em memória.

## Seleção para amigos v1

Arquivo UTF-8 `.ouvira.json` com formato exato, exportação após prévia e confirmação. Exemplo sintético:

```json
{"format":"ouvira-selection","version":1,"name":"Encontro","items":[{"title":"Brisa","artist":"Lia","album":"","durationMs":123000}]}
```

Nome 1 a 64 caracteres. Aplicar as regras de privacidade e limites de seleção da 0.2.4 (1 a 500 itens, arquivo até 256 KiB, texto até 200 caracteres, título obrigatório, duração inteira de 0 a 604800000 ms, rejeitar campos extras, caminhos, URLs, e-mails, tokens e IDs). Nunca incluir áudio, capas, chaves ou localização. Prévia mostra ausências e ambiguidades. Somente com confirmação, perfil atual revalidado e todas as ocorrências autorizadas e identificadas localmente pode substituir a fila, preservando a anterior e a ordem A–B–A. Reusar a lógica das seleções em grupo. Funciona também no modo visitante e sem servidor.

## Verificação entre clientes

No Windows com .NET 10 e o SDK Android configurados, execute os comandos na raiz do projeto.

```powershell
dotnet build clients/windows/Ouvira.Windows.sln -c Release
dotnet run --project clients/windows/Ouvira.Windows.Tests -c Release --no-build
.\gradlew.bat :app:testDebugUnitTest --tests app.ouvira.PcWindowsInteropTest
node --test clients/connect/test/web-connectivity.test.mjs
```

O teste Kotlin inicia o executável de testes do Windows com entrada e saída redirecionadas, abre uma porta livre em loopback e verifica o pareamento, uma leitura parcial e a troca de uma seleção com repetição. Sem o executável Release ele é pulado. O teste usa arquivos sintéticos e não exige configuração de nuvem ou acesso à LAN.

## Google Cast

Envio voluntário de uma faixa autorizada pelo celular ao receptor escolhido na rede local. Sessão temporária e controles de reprodução. Sem acesso do receptor à biblioteca completa, às credenciais ou à conta Drive.
