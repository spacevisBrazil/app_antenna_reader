# Analytics (Mixpanel)

Telemetria para rastrear em produção por que a conexão com o leitor falha ou cai,
e por que o envio ao backend para. Antes disso só existia `Log.e` no aparelho.

- **Projeto:** o mesmo do app de campo (`spacevis-mobile`). Filtre por `app = uhf_logger`.
- **Token:** `BuildConfig.MIXPANEL_TOKEN`, só no flavor `prd`. É o token público de
  cliente, que vai dentro de todo APK e não é segredo. No `hml` fica vazio e a
  fachada não faz nada: nada de homologação vai para o projeto de produção.
- **Código:** `analytics/Analytics.kt` (fachada, envio) e
  `analytics/ConnectionTelemetry.kt` (nomes e propriedades, lógica pura e testada).
- **Garantias:** `track()` nunca lança exceção e nunca bloqueia, porque tudo roda numa
  thread própria. Os eventos ficam na fila offline do SDK e saem quando houver rede.
  A instrumentação não muda retries, timeouts nem threads da conexão.

## Super properties (em todo evento)

| Propriedade | Origem |
|---|---|
| `app` | sempre `uhf_logger` |
| `app_version` / `app_build` | `versionName` / `versionCode` (ex.: `1.4.0-b7` / `107`) |
| `device_model` / `device_manufacturer` / `os_version` | `Build.MODEL` / `Build.MANUFACTURER` / `Build.VERSION.RELEASE` |
| `environment` | flavor: `prd` (o `hml` não envia) |
| `device_id` | `DeviceIdentity.readerId()`, o mesmo `reader_id` que vai ao backend. Também é o `distinct_id`. |
| `platform` | sempre `antenna` — mesmo eixo do hand held (`mobile`) e da plataforma (`web`) |
| `current_farm_id` / `current_farm_name` | fazenda selecionada no Servidor SpaceVis (id como texto, igual hand held/web; vazio sem fazenda) |
| `device_mode` | sempre `antenna` |
| `device_name` | nome do aparelho (o mesmo `reader_name` do backend e da pasta do Drive) |
| `device_account` | e-mail da conta-device da ativação |
| `activated` | o aparelho tem sessão ou segredo de ativação |
| `screen` | última tela aberta (ver `Screen Viewed`) |

Fazenda, conta e perfil acompanham o `backend_prefs` sozinhos (`AnalyticsBindings`): quem grava
a fazenda não precisa lembrar do analytics.

**Perfil (People):** um por aparelho (`distinct_id` = `reader_id`, como o bastão compartilhado do
hand held): `$name` (nome do aparelho), `device_account`, `farms`, `farms_count`,
`current_farm_name`, `app_version`, `platform`.

## Eventos

`transport` é sempre `bluetooth` ou `usb`. `attempt` vale `0` em início manual ou
retomada após restart do processo, e `n` na n-ésima tentativa do loop de reconexão.
`error_message` vem em uma linha, cortada em 160 caracteres.

### `App Started`
Um evento por início do **processo** (`UHFLoggerApplication.onCreate`), com a tela aberta ou
não (WorkManager, boot e serviço religado pelo Android também contam). Serve para ver a frota:
quem já está na versão nova (`app_version`) e se o aparelho está pronto para a Smartbox.

| Propriedade | |
|---|---|
| `smartbox_key_configured` | o build tem a chave K |
| `farm_selected` / `farm_id` | fazenda selecionada no Servidor SpaceVis |
| `backend_enabled` | envio do CSV ao servidor ligado |
| `smartbox_auto_collect` | preferência da coleta automática (padrão: ligada) |
| `bt_connect_granted` | permissão "Dispositivos próximos" concedida |
| `antenna_type` | antena configurada |
| `was_capturing` | o processo subiu com uma captura em andamento (restart/morte do processo) |

A coleta automática só roda com chave + fazenda + permissão + preferência ligada. Um
`App Started` com algum desses `false` explica uma smartbox que não está sendo baixada.

### `Reader Connection Opened`
A conexão ficou de pé (probe OK e captura iniciada).
Disparado em `startBtConnection` e `startUsbConnection`.

| Propriedade | |
|---|---|
| `transport`, `attempt` | |
| `duration_ms` | do `startCapture()` até a captura começar (no BT inclui o retry local do probe) |
| `resuming` | `true` = retomando uma sessão pausada por queda |
| `device_name` | nome do leitor BT (`SPACEVIS_RFID_…`) ou caminho USB |

### `Reader Connection Failed`
A tentativa de abrir não chegou ao fim.

| `step` | Onde | Transporte |
|---|---|---|
| `permission` | `BLUETOOTH_CONNECT` não concedida | BT |
| `adapter` | aparelho sem adaptador BT | BT |
| `device_lookup` | leitor fora dos pareados, `SecurityException` lendo os pareados, ou USB não enumerado | BT/USB |
| `usb_permission` | `openDevice()` devolveu null | USB |
| `socket_connect` | `BluetoothSocket.connect()` falhou | BT |
| `usb_open` | `open()`/`setParameters()` da porta falhou | USB |
| `probe` | a porta abriu mas o módulo não respondeu (no BT, só depois do retry local). RoyalRay: `GET_INFO` inválido ou sem resposta (`error_message` = `royalray get_info: <motivo>`), ou RoyalRay com USB | BT/USB |
| `unexpected` | exceção fora dos passos acima | BT |

Outras propriedades: `transport`, `error_name`, `error_message`, `attempt`,
`duration_ms` e `bt_enabled` (só no BT; null quando não dá para saber).

### `Reader Connection Dropped`
Uma conexão aberta caiu sem o app pedir. Disparado em `handleRunError`, só depois
do `compareAndSet`: o Parar do usuário baixa `isRunning` antes de fechar a porta,
então não conta como queda.

| `reason` | |
|---|---|
| `read_error` | a leitura do socket/USB lançou (BT caiu, cabo desplugado) |
| `watchdog_silence` | o watchdog fechou a porta depois de sondas sem resposta (conexão zumbi) |
| `config_error` | falhou a configuração do Winnix logo depois de abrir; RoyalRay: comando sem resposta na sequência SET/START |

Outras propriedades: `transport`, `error_name`, `error_message` e `open_ms` (quanto
tempo ficou aberta).

### `Reader Reconnect Loop`
O loop de reconexão (`startBtReconnectLoop` / `startUsbReconnectLoop`) terminou.
O loop não desiste sozinho: ou reconecta, ou é parado (Parar, salvar após erro,
serviço destruído).

| Propriedade | |
|---|---|
| `transport` | |
| `outcome` | `reconnected` \| `cancelled` |
| `attempts` | quantas voltas o loop deu |
| `total_ms` | duração do loop |

### `Upload Failed`
Uma etapa do `BackendUploadWorker` falhou. Sai um evento por passada do worker,
então com o aparelho offline cada retry gera um evento com `status = 0`.

| Propriedade | |
|---|---|
| `step` | `open_capture` \| `send_batch` \| `close_capture` \| `exception` |
| `status` | HTTP status; `0` = sem conexão; ausente quando `step = exception` |
| `error_name`, `error_message` | só quando `step = exception` |

### Uso do app (produto)

Mesmos nomes e propriedades do hand held e da web quando o conceito é o mesmo, para um
gráfico cobrir as três plataformas separadas por `platform`. Código:
`analytics/ProductTelemetry.kt` (pura, testada) e `analytics/AnalyticsBindings.kt` (ligação).

| Evento | Quando | Propriedades |
|---|---|---|
| `App Opened` | app veio para o primeiro plano (0 → 1 Activity visível) | `cold_start` (primeira vez no processo) |
| `Screen Viewed` | Activity entrou em foco com tela diferente da anterior | `screen`, `previous_screen` (nome da classe em kebab: `main`, `settings`, `backend-settings`, `smartbox-search`…) |
| `login_success` | ativação por chave deu certo | `method` = `device_key` |
| `login_failed` | ativação por chave falhou | `method`, `reason`: `invalid_credentials` (400/404), `rate_limited` (429), `network`, `server_error`, `not_configured` |
| `Farm Switched` | fazenda mudou DE uma PARA outra (a primeira não conta) | `from_farm_id`, `to_farm_id`, `to_farm_name`, `source` (`selector` / `auto`) |
| `Capture Started` | primeira porta aberta da sessão de captura (também quando só abriu pelo loop de reconexão) | `transport`, `antenna_type`, `filter_enabled`, `auto_save_tags`, `auto_save_minutes`, `farm_id`, `backend_enabled` |
| `Capture Finished` | fim da sessão | `reason` (`user` = Parar; `after_error` = Parar depois de queda; `system` = Android derrubou o serviço e a captura retoma no próximo start), `tag_count`, `duration_ms`/`duration_min` (null se nunca abriu), `transport`, `antenna_type`, `file_saved` |
| `Capture Uploaded` | um arquivo terminou de subir e foi fechado no servidor | `farm_id`, `reading_lines`, `lag_ms` (da última escrita no arquivo até fechar no servidor) |
| `Setting Changed` | valor de um ajuste de fato mudou (lista fechada em `TRACKED_SETTINGS`; nunca token/segredo/estado interno) | `setting` (ex.: `winnix_power_dbm`, `backend.enabled`, `smartbox.auto_collect_enabled`), `value` |
| `App Error` | crash do processo | `source` = `global`, `fatal`, `error_name`, `message`, `thread`. Gravado com `commit()` no crash e enviado no **próximo** início do processo (o SDK não chega a gravar a fila antes de o processo morrer) |

`Capture Started` → `Capture Finished` → `Capture Uploaded` é o funil do trato: lido no campo,
chegou à plataforma, e quanto demorou.

### Smartbox (bebedouro)

Os eventos e as propriedades seguem os do spacevis-mobile, com dois acréscimos em todo
evento de sessão: `reader_state` (`idle` | `bt_capturing` | `bt_connecting` | `bt_reconnecting` |
`usb_capturing` | `usb_reconnecting`) e `collect_mode` (`blocking` | `background` |
`manual`). Código: `smartbox/ble/SmartboxTelemetry.kt`.

| Evento | Quando | Propriedades principais |
|---|---|---|
| `Smartbox Session Opened` | sessão autenticada | `module_id`, `purpose`, `connect_attempts`, `duration_ms`, `mtu`, `rssi_dbm`, `mode`, `adv_rssi_dbm`, `adv_age_ms` |
| `Smartbox Session Failed` | abertura ou ação falhou | `step` (`precheck`, `connect`, `mtu`, `discover`, `notify`, `handshake`, `action`), `android_error_code` (status GATT do callback, ou lido do texto do erro), `attempt_errors`, `error_name`, `error_message` |
| `Smartbox Session Dropped` | caiu depois de aberta, sem o app pedir | `reason`, `open_ms` |
| `Smartbox Scan Failed` | `onScanFailed` do Android (o app tenta de novo em 5 s) | `ble_error_code`, `error_message`, `scan_open_ms` |
| `Smartbox Collect Yielded` | a smartbox cedeu o rádio para a captura | `trigger` (`start_capture` \| `stop_button` \| `reader_reconnect`), `downloaded`, `remaining`, `waited_ms`, `forced_disconnect` |

#### Laço da coleta automática (antes da sessão)

Sem estes eventos, uma coleta que não acontece não deixa rastro: o serviço pode não ter
subido, a busca pode não achar nada ou a caixa pode ser descartada pelas regras do §7.2.
Código: `smartbox/collect/CollectorTelemetry.kt`.

| Evento | Quando | Propriedades principais |
|---|---|---|
| `Smartbox Collector Started` | o laço da coleta automática começou | `reader_state` |
| `Smartbox Collector Stopped` | o laço parou | `reason` (`disabled` = chave/fazenda/preferência/permissão; `stopped` = serviço parado), `running_ms`, `reader_state` |
| `Smartbox Collector Heartbeat` | a cada 15 min com o laço vivo | `phase`, `scanner_status`, `reader_state`, `nearby_count`, `own_farm_nearby`, `adv_received` e `scan_starts` (desde o heartbeat anterior), `running_ms` |
| `Smartbox Seen` | caixa vista na busca; de novo só se o veredito mudar ou após 30 min | `module_id`, `verdict` (`candidate` ou o bloqueio: `gone`, `protocol`, `other_farm`, `config_mode`, `paused`, `no_readings`; `weak_signal` não é mais enviado: sinal não bloqueia a coleta), `box_farm_id`, `my_farm_ids` (fazendas que o aparelho coleta, separadas por vírgula), `pending`, `rssi_dbm`, `adv_age_ms`, `proto`, `config_mode`, `memory_full`, `wifi`, `reader_state`, `collect_mode` |
| `Smartbox Service Refused` | o Android recusou subir o serviço da coleta | `step` (`start_service` \| `start_foreground`), `error_name`, `error_message` |
| `Smartbox Master Result` | um por desfecho da configuração master na coleta automática | `module_id`, `outcome` (`stopped`, `equal`, `applied`, `refused`, `firmware`, `not_stuck`, `check_error`, `check_dropped`, `check_cut`, `send_dropped`, `send_cut`, `store_error`), `changed_count`, `changed_fields` (só os NOMES dos campos, separados por vírgula; nunca valores), `store_error` (o banco local da master falhou ao gravar o desfecho) |
| `Smartbox Master Saved` | o técnico salvou a master de uma fazenda | `farm_id`, `first`, `changed_fields` (nomes) |
| `Smartbox Master Auto Toggled` | ligou/desligou o envio automático da master | `farm_id`, `on` |

Como ler "o caminhão não coletou":
- sem `Collector Started` no dia: o serviço não subiu (ver `Service Refused` e `App Started`);
- heartbeat com `scanner_status = scanning` e `adv_received = 0`: a busca não enxerga nenhuma caixa;
- `Smartbox Seen` com `verdict` diferente de `candidate`: a regra que descartou a caixa;
- `Smartbox Seen` com `candidate` e nenhuma `Session Opened`/`Failed` logo depois: bug no laço.

## Consultas úteis

- Taxa de falha por passo: `Reader Connection Failed`, quebrado por `step` e `transport`.
- Aparelho problemático: qualquer evento quebrado por `device_id`, para cruzar com
  o `reader_id` no backend.
- Tempo até reconectar: `Reader Reconnect Loop` com `outcome = reconnected`,
  mediana de `total_ms`.
