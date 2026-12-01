# Smartbox (bebedouro)

Integração BLE com a smartbox do bebedouro: o app procura as smartboxes da
fazenda, baixa as leituras guardadas e envia ao backend. A especificação completa
está no **guia de implementação da smartbox**, que é confidencial e não fica neste
repositório porque contém a chave K. A referência executável é
`spacevis-mobile/src/features/smartbox`.

Entrega em PRs pequenos:

| PR | Conteúdo | Estado |
|---|---|---|
| 1 | Protocolo, cripto, framing, sessão e descarga (JVM, contra simulador) + chave K pelo build | #19 |
| 2 | Conexão GATT, busca, coordenação do rádio com o leitor, tela Buscar, telemetria | #20 |
| 3 | Banco local, coleta automática, envio ao backend, tela de progresso | #21 |
| 4 | Diagnóstico e Reiniciar | #22 |
| 5 | Configurar | este |

## Chave K (confidencial)

São 32 bytes, iguais em todos os firmwares de produção e em todos os apps. A chave
vai dentro do APK de qualquer jeito, então o cuidado é **não espalhá-la**:

- **Nunca** no Git, em log, em teste, em issue, em chat ou em PR.
- Os testes usam só a chave **de bancada** do Anexo A (`00 01 … 1F`, pública) e chaves
  falsas. O app recusa a de bancada em produção.

Como ela entra no build (`build.gradle`), na ordem de prioridade:

1. `smartbox.bleKey=<64 hex>` no `local.properties` (ignorado pelo git): dev local.
2. `-PSMARTBOX_BLE_KEY=<64 hex>` na linha de comando.
3. Variável de ambiente `SMARTBOX_BLE_KEY`. No CI vem do secret do GitHub Actions
   de mesmo nome (`build-and-deploy.yml`).

A mesma chave vale para hml e prd, porque ela é do firmware e não do backend. Se a
chave faltar ou vier fora do formato (64 hex), o build **não falha**: sai um APK com a
Smartbox desligada, que mostra *"Chave da smartbox não configurada neste build. Avise o
suporte."*. O resto do app não muda. O Gradle só avisa que a chave está ausente e
nunca imprime o valor.

## Código (`com.uhflogger.smartbox.ble`)

| Arquivo | O quê |
|---|---|
| `Constants.kt` | UUIDs, opcodes, status, tamanhos e prazos: o contrato com o firmware |
| `Bytes.kt` | little-endian, hex, comparação em tempo constante |
| `Protocol.kt` | anúncio, CHALLENGE, respostas, LOTE/ACK, SET_FARM, WIFI_SCAN (puro) |
| `Crypto.kt` | HMAC-SHA256 e AES-128-GCM (`javax.crypto`), AUTH/AUTH_OK, Ks |
| `Framing.kt` | partes de `[cabeçalho 1 B][pedaço]` sobre o GATT |
| `Link.kt` | troca de mensagens sobre um `GattPort`; qualquer erro quebra o link de vez |
| `Session.kt` | handshake e chamadas cifradas, uma por vez |
| `Download.kt` | LOTE/ACK com as regras de ouro: commit antes do ACK; para só entre lotes |
| `FieldKey.kt` | lê e valida a K do `BuildConfig` |

Os testes ficam em `src/test/.../smartbox/ble/`. O `FakeSmartbox` simula o lado do
firmware (handshake, sessão cifrada, LOTE/ACK) com a mesma cripto.

## Conexão e busca (PR 2)

| Arquivo | O quê |
|---|---|
| `ble/GattClient.kt` | `BluetoothGatt` nativo em coroutines: uma operação por vez, com timeout e status GATT |
| `ble/SmartboxConnection.kt` | trava global (uma sessão por vez; ocupado = falha na hora), sequência da seção 4.3, 3 tentativas, telemetria, `yieldForCapture` |
| `ble/SmartboxScanner.kt` | um scan só, com filtro de manufacturer data no hardware; `ScanScheduler` (puro) aplica 6 s entre inícios, vigia de 30 s e reabertura a cada 25 min |
| `radio/RadioPolicy.kt` | convivência com o leitor (abaixo) |
| `domain/FarmRules.kt` | ações por fazenda; `FarmLabel` cita a fazenda pelo nome |
| `sync/SmartboxApi.kt` | cadastro do módulo no backend com a credencial do aparelho |
| `ui/SmartboxSearchActivity.kt` | tela de técnico Buscar + Cadastrar (Configurações → Smartbox) |

### MTU: o app não pede

A conexão fica no MTU padrão (23, partes de 20 B). Com o pedido de 517, o Bluetooth do
Android 14/15 aceita, a smartbox manda partes de 514 B e o próprio Android descarta
notificação acima de 512 B (`GATT_MAX_ATTR_LEN`), sem avisar o app. A parte 0 some e o
download quebra com `Parte fora de ordem (1)` sempre que o lote passa de ~25 leituras.
Pedir um valor menor não adianta, porque esse stack troca qualquer pedido por 517. Custo:
~500 leituras em ~7 s, igual em todo Android. Em novembro de 2026 foram 98 falhas assim,
todas em Android 15.

### Prioridade da leitura de brincos

A leitura de brincos **sempre** tem prioridade. A regra fica em `RadioPolicy.decide`:

| Leitor | Smartbox |
|---|---|
| Bluetooth conectando ou no loop de reconexão | não busca nem conecta |
| Captura por Bluetooth ou por USB | roda em segundo plano, sem tomar a tela |
| Parado | roda e pode mostrar a tela de progresso (PR 3) |

**Iniciar leitura com uma sessão de smartbox aberta:** `SmartboxConnection.yieldForCapture`
pede a parada normal, em que a descarga termina o lote em mãos (commit + ACK) e desconecta.
O teto é de 5 s. Se ele vencer, a sessão é cortada, mas **nunca entre o commit e o ACK**:
nesse caso a descarga espera o commit terminar e sai sem mandar o ACK (`DownloadControl`). O
lote volta na próxima conexão e o banco não duplica. Sem sessão aberta, a captura começa na
hora.

**Leitor Bluetooth caiu no meio de uma descarga:** quando o loop de reconexão começa, a coleta
chama o mesmo `yieldForCapture` (gatilho `reader_reconnect`) e só volta depois que o leitor
reconectou. A reconexão nunca disputa o rádio com a smartbox.

No caminhão de trato o leitor Bluetooth fica capturando a viagem inteira. Com a regra antiga
(Bluetooth capturando = bloqueio), o caminhão passava pelos bebedouros sem coletar e só
liberava parado, longe deles.

### Perfil e fazenda

- **Minha fazenda** é a selecionada no seletor do servidor SpaceVis. As outras aparecem
  pelo nome; uma fazenda desconhecida vira "outra fazenda (código N)".
- **Sem gestor:** o UHF Logger entra com a conta do aparelho, então Transferir, Padrão de
  fábrica e Tirar da fazenda ficam escondidos (`FarmRules.IS_MANAGER = false`). Essas
  ações são feitas no SpaceVis Field, com login de gestor.

## Coleta automática e envio (PR 3)

**Zero passo para o operador.** A coleta já vem ligada sempre que o build tem a chave K, o
aparelho tem fazenda selecionada e a permissão de Bluetooth foi dada. O ideal é a permissão
vir concedida pelo MDM. Sem qualquer um desses três, não sobe nada (nem serviço nem scan) e a
tela principal fica igual a antes (`AutoCollectRules.shouldRun`). Só o técnico desliga, em
Configurações → Smartbox → Coleta automática.

| Peça | O quê |
|---|---|
| `collect/SmartboxCollectService.kt` | serviço em primeiro plano `connectedDevice`, com canal, notificação (4201) e ID próprios; convive com o `UHFReaderService`. Sobe no `MainActivity.onStart` com o app na frente. Se o Android recusar, para quieto e não derruba nada |
| `collect/SmartboxCollector.kt` | laço da seção 7: procura → conecta → baixa → desconecta → respiro de 2 s. Cada sessão roda num Job filho (o corte do yield não mata o laço) e cede o rádio às telas de técnico (`hold`) |
| `collect/AutoCollectRules.kt` | candidatas e pausas (§7.2/7.3), regra de ligar e regra do aviso de 24 h. Puro e testado |
| `data/SmartboxDatabase.kt` | Room próprio (`smartbox.db`), separado do banco que já está em campo. Chave única (módulo, epc, porta, instante) + INSERT OR IGNORE; lote numa transação; pendente nunca é apagada; enviada some depois de 7 dias |
| `sync/SmartboxUploader.kt` | §9.3: lotes de 250 e a classificação do firmware. Cada leitura sobe para a fazenda da smartbox de onde veio (`uploadAllFarms`: uma rodada por fazenda; 401 numa não segura as outras). Puro e testado |
| `sync/SmartboxUploadWorker.kt` | WorkManager: só com rede, um por vez, retry com backoff. Disparado no fim de cada descarga, quando a coleta liga e pelo heartbeat da coleta (15 min) quando a lista de fazendas tem mais de 1 h. Renova a lista de fazendas da conta no máximo 1×/hora |
| `ui/SmartboxCollectActivity.kt` | tela de progresso que trava a navegação (leitor parado) |

### Vagão de grupo de fazendas

A coleta automática baixa smartbox de **qualquer fazenda que a conta do aparelho acessa**
(`users_farms` no servidor, a mesma lista do seletor e a mesma regra que autoriza o envio),
mais a selecionada (`AutoCollectRules.allowedFarms`). Caso real: o vagão de trato do grupo
Locks atende as fazendas 119, 120 e 122 com um aparelho só. A fazenda da leitura é a que a
caixa informa no CHALLENGE, e o envio sobe cada leitura para a sua.

Para liberar, basta vincular a conta do aparelho às fazendas na plataforma. O app pega a
lista nova em até ~1 h 15 min, mesmo com o app aberto há dias (ou na hora, ao abrir a configuração do servidor). As telas de técnico (Buscar,
Baixar, Configurar) continuam usando só a fazenda selecionada (decisão H4).

Os **brincos** seguem a mesma ideia: o envio do CSV abre a captura pela rota do aparelho
(`/api/antenna/v1/device/captures`, `backend/CaptureRoutes.kt`) e o servidor põe cada leitura
na fazenda onde o animal estava cadastrado naquele instante. Conta que não é de aparelho
recebe `antennaFarmIdsRequired`, e o app repete uma vez com a fazenda do arquivo.

### O que o operador vê

| Leitor | Tela principal |
|---|---|
| Bluetooth conectando ou reconectando | linha discreta "Smartbox: aguardando a leitura parar" |
| Captura por Bluetooth ou por USB | linha "Smartbox SPV-…: baixando N de M" + notificação com progresso |
| Parado | tela de progresso: nome, barra, "N de M leituras", tempo estimado e um único botão, **Parar e ler brincos**. No fim, "Pronto: N leituras guardadas, enviando ao servidor" por ~3 s, e ela fecha sozinha |

- **Parar e ler brincos** não tem lógica própria: faz o mesmo que **Iniciar leitura**
  (`startCaptureYieldingSmartbox`), ou seja, a smartbox termina o lote em mãos, desconecta, e a
  captura começa.
- **Falhas** (fora de alcance, conexão caiu) são silenciosas: o app tenta de novo com as pausas
  do §7 e registra só na telemetria.
- **Aviso amarelo** quando uma smartbox da fazenda está por perto (vista na última hora) há
  24 h com leituras sem conseguir baixar: "A smartbox X não está sendo baixada. Avise o
  suporte."

## Diagnóstico (PR 4)

Na tela de técnico Buscar, toque em **Diagnóstico** numa smartbox desta fazenda ou sem
fazenda. A tela faz uma conexão curta (conecta, `GET_DIAG`, desconecta) e mostra:

- **Cabeçalho**, com dados do CHALLENGE: firmware, protocolo, MAC, modo (e o motivo, se em
  configuração), pendentes e a fazenda pelo nome.
- **Estado interno** legível, com as cores da seção 13.2 (`domain/DiagFormat.kt`, puro e
  testado): relógio comparado com o aparelho no instante da leitura, antenas juntas e em ordem
  (antena ausente nunca vira 0), temperatura numa linha só. Também dá para ver o **texto cru**.
- **Reiniciar smartbox**, com confirmação e uma conexão nova. Só aparece em caixa minha ou sem
  fazenda, segundo o CHALLENGE.
- **Padrão de fábrica** não existe no UHF Logger: só o gestor faz, no SpaceVis Field.

As ações manuais usam `waitIfBusy`: se a coleta automática estiver terminando um lote, a ação
espera em vez de falhar.

## Configurar (PR 5)

O **Configurar** fica no cartão da tela Buscar e no topo do Diagnóstico, em caixa desta fazenda
ou sem fazenda. Ele abre uma **sessão longa** (`ConfigSession`): conecta uma vez para ler,
procurar redes e salvar, manda keep-alive `GET_DIAG` a cada 20 s parado e fecha sozinho depois
de 10 min sem ação. Se a conexão cair, não reconecta sozinho: oferece **Reconectar**, que mantém
o que foi digitado.

Contrato com o firmware (`domain/ConfigForm.kt`, puro, porte do `configForm.ts` com os testes):

- **Checkbox:** presente = marcado, ausente = desmarcado. O formulário vai sempre inteiro.
- **`password` e `act_code`:** nunca voltam do `GET_CONFIG`; em branco, a smartbox mantém o
  valor salvo. A senha só pode ficar em branco se a rede for a mesma (comparando os bytes) e a
  original não for aberta.
- **Chaves desconhecidas** (firmware mais novo) voltam iguais no `SET_CONFIG`.
- **Modo Window** é validado e enviado mesmo desligado.
- **Tamanhos** contam bytes UTF-8, não letras: SSID ≤ 31, senha de 8 a 63.
- **Validação** usa os textos e a ordem do firmware, e para no primeiro erro.
- **Resumo antes de salvar:** uma linha "• Grupo · Rótulo: antes → depois" por mudança.
  Bluetooth → Wi-Fi mostra "**Passar para Wi-Fi?**" com o botão como ação destrutiva.
- **Envio:** tudo em ASCII urlencoded, até 1023 bytes, com `farm_id` da fazenda do aparelho no
  fim. Status 4/5 = a configuração **foi salva**, só a fazenda foi recusada.

**Redes Wi-Fi** (`domain/WifiOptions.kt`):
- **Pela smartbox** (só em modo configuração): guarda os bytes exatos do SSID.
- **Pelo aparelho:** marca como incompatível, com o motivo, na ordem 5 GHz > Enterprise > WPA3.

**Modelos** (`ConfigTemplates.kt`):
- "Padrão de fábrica" mantém envio, rede, senha e chave.
- Os modelos salvos não guardam a chave de ativação. A senha do Wi-Fi fica cifrada com uma
  chave do **Android Keystore**.

## Configuração master

Em **Configurações → Smartbox (técnico) → Configuração master** o técnico monta uma
configuração por **fazenda** (a selecionada), sem conectar em nenhuma smartbox, e liga o
**Envio automático da configuração master**. Pedido completo: `PEDIDO_CONFIG_MASTER.md`
(decisões D1–D8, problemas P1–P31).

- **Sempre Bluetooth** (`envio=1`), sem rede, senha, chave nem `farm_id`. O editor reaproveita
  os grupos Leitor RFID e Modo Window da tela Configurar (`ui/ConfigFormParts.kt`).
- **Só dentro da coleta automática**: com a coleta desligada o interruptor fica desabilitado.
  Na mesma sessão, depois da descarga terminar com `n = 0`: `GET_CONFIG` → compara só leitor,
  Window e envio (por valor; extras e fazenda não entram) → se diferente, grava `aplicando` e
  manda `SET_CONFIG` com os extras desta smartbox de volta → desconecta (ela reinicia).
- **Quem é conferida** (`MasterRules.needsCheck`): sem registro, master nova, `cfg` do anúncio
  diferente do conferido (só igualdade), `aplicando`/`aplicada`, ou `erro` depois da espera
  (10 min × 2^(n−1), até 2 h). Para essas, "sem leituras" não bloqueia a coleta.
- **No máximo 2 envios automáticos por smartbox em 24 h**; passou disso, `nao_ficou` até
  "Tentar de novo". Exceção por smartbox ("Não aplicar a master nesta smartbox").
- **Banco próprio** `smartbox_master.db` (`config_master`, `config_master_box`), como o das
  passagens: o `smartbox.db` com as leituras pendentes não muda de versão.
- Na tela Configurar: "Aplicar Master" primeiro nos modelos, a linha "Master: igual /
  diferente (N campos) / exceção", o interruptor da exceção, o aviso de conflito no salvar e a
  conferência limpa depois de salvar.

Código: `smartbox/master/` (`MasterRules` puro, `MasterSync` dentro da sessão, `MasterStore`).
