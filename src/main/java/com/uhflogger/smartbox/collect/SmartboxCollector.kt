package com.uhflogger.smartbox.collect

import android.content.Context
import android.util.Log
import com.uhflogger.analytics.Analytics
import com.uhflogger.backend.BackendSettings
import com.uhflogger.smartbox.SmartboxPrefs
import com.uhflogger.smartbox.ble.DownloadControl
import com.uhflogger.smartbox.ble.DownloadException
import com.uhflogger.smartbox.ble.DownloadResult
import com.uhflogger.smartbox.ble.FieldKey
import com.uhflogger.smartbox.ble.NearbySmartbox
import com.uhflogger.smartbox.ble.SmartboxBusyException
import com.uhflogger.smartbox.ble.SmartboxConnection
import com.uhflogger.smartbox.ble.SmartboxMode
import com.uhflogger.smartbox.ble.SmartboxScanner
import com.uhflogger.smartbox.ble.SmartboxTarget
import com.uhflogger.smartbox.ble.SmartboxTelemetry
import com.uhflogger.smartbox.data.RoomSmartboxRepository
import com.uhflogger.smartbox.data.SmartboxRepository
import com.uhflogger.smartbox.ble.displayName
import com.uhflogger.smartbox.master.MasterRules
import com.uhflogger.smartbox.master.MasterSnapshot
import com.uhflogger.smartbox.master.MasterStore
import com.uhflogger.smartbox.master.MasterSync
import com.uhflogger.smartbox.master.MasterTelemetry
import com.uhflogger.smartbox.master.RoomMasterStore
import com.uhflogger.smartbox.passes.PassRecorder
import com.uhflogger.smartbox.passes.PassRules
import com.uhflogger.smartbox.radio.CollectMode
import com.uhflogger.smartbox.radio.RadioDecision
import com.uhflogger.smartbox.radio.ReaderRadio
import com.uhflogger.smartbox.sync.SmartboxUploadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coleta automática (seção 7 do guia + regras do Igor):
 *
 *   PROCURANDO → CONECTANDO → BAIXANDO → (desconecta SEMPRE) → RESPIRO 2 s → …
 *
 * - Ligada por padrão; sem chave no build, sem fazenda selecionada ou sem
 *   permissão, nem começa ([AutoCollectRules.shouldRun]).
 * - A leitura de brincos SEMPRE vence: com captura BT nem busca; com captura
 *   USB roda em segundo plano; com o leitor parado, roda na frente (a
 *   MainActivity abre a tela de progresso).
 * - Falhas são silenciosas: retenta com as pausas do §7, só telemetria.
 * - Cada sessão roda num Job filho: o corte do yield mata a sessão, não o laço.
 *
 * Vive no processo, ligado/desligado pelo [SmartboxCollectService].
 */
object SmartboxCollector {
    private const val TAG = "SmartboxCollector"
    private const val PICK_INTERVAL_MS = 1_000L
    private const val BREATH_MS = 2_000L
    private const val DONE_SHOW_MS = 3_000L
    private const val SEEN_WRITE_INTERVAL_MS = 60_000L
    private const val STALE_CHECK_INTERVAL_MS = 60_000L
    private const val READER_WATCH_INTERVAL_MS = 500L

    enum class Phase {
        OFF, WAITING_READER, PAUSED_FOR_TECHNICIAN, SEARCHING, CONNECTING, DOWNLOADING,
        /** Configuração master: "Conferindo configuração de SPV-…". */
        CHECKING_CONFIG,
        /** Configuração master: "Enviando configuração master para SPV-…". */
        SENDING_MASTER,
        DONE,
    }

    data class State(
        val phase: Phase = Phase.OFF,
        val mode: CollectMode? = null,
        val moduleId: String? = null,
        val received: Int = 0,
        val total: Int? = null,
        val ratePerSecond: Int = 0,
        /** Leituras da descarga que acabou (fase DONE). */
        val doneReadings: Int = 0,
        /** Sobe a cada sessão: a tela de progresso abre uma vez por sessão. */
        val sessionSeq: Long = 0,
        /** Smartboxes da fazenda por perto sem baixar há 24 h (aviso amarelo). */
        val stale: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private val holds = AtomicInteger(0)
    private val pauses = ConcurrentHashMap<String, AutoCollectRules.Pause>()
    private val lastSeenWrite = HashMap<String, Long>()
    private var lastStaleCheck = 0L
    private var releaseScan: (() -> Unit)? = null

    // Telemetria do laço (CollectorTelemetry). Só o laço mexe nisto.
    private val seenReports = HashMap<String, CollectorTelemetry.SeenReport>()
    private var startedAt = 0L
    private var lastHeartbeatAt = 0L
    private var lastAdvCount = 0L
    private var lastScanStarts = 0L

    /** Fazendas cujas caixas este aparelho coleta ([AutoCollectRules.allowedFarms]). */
    fun allowedFarms(context: Context): Set<Long> = AutoCollectRules.allowedFarms(
        BackendSettings.getFarmId(context),
        BackendSettings.getFarms(context).map { it.first },
    )

    fun isEnabled(context: Context): Boolean = AutoCollectRules.shouldRun(
        keyConfigured = FieldKey.isConfigured,
        farmId = BackendSettings.getFarmId(context),
        enabledPref = SmartboxPrefs.isAutoEnabled(context),
        hasConnectPermission = SmartboxConnection.hasConnectPermission(context),
    )

    @Synchronized
    fun start(context: Context) {
        if (loopJob?.isActive == true) return
        val app = context.applicationContext
        loopJob = scope.launch {
            val runStartedAt = System.currentTimeMillis()
            startedAt = runStartedAt
            lastHeartbeatAt = runStartedAt
            lastAdvCount = SmartboxScanner.advReceived
            lastScanStarts = SmartboxScanner.scanStarts
            seenReports.clear()
            Analytics.track(CollectorTelemetry.EVENT_STARTED, CollectorTelemetry.started(ReaderRadio.current().telemetry))
            var stopReason = CollectorTelemetry.StopReason.STOPPED
            try {
                loop(app)
                // loop() só volta sozinho quando a coleta deixa de estar habilitada.
                stopReason = CollectorTelemetry.StopReason.DISABLED
            } finally {
                withContext(Dispatchers.Main.immediate + kotlinx.coroutines.NonCancellable) { releaseScanNow() }
                _state.update { State(stale = it.stale) }
                Analytics.track(
                    CollectorTelemetry.EVENT_STOPPED,
                    CollectorTelemetry.stopped(stopReason, System.currentTimeMillis() - runStartedAt, ReaderRadio.current().telemetry),
                )
            }
        }
    }

    @Synchronized
    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    /** Tela de técnico aberta: a coleta cede o rádio até soltar. Devolve quem solta (idempotente). */
    fun hold(): () -> Unit {
        holds.incrementAndGet()
        var released = false
        return {
            if (!released) {
                released = true
                holds.decrementAndGet()
            }
        }
    }

    private suspend fun requestScan(context: Context) = withContext(Dispatchers.Main.immediate) {
        if (releaseScan == null) releaseScan = SmartboxScanner.request(context, "auto-collect")
    }

    private fun releaseScanNow() {
        releaseScan?.invoke()
        releaseScan = null
    }

    private suspend fun releaseScan() = withContext(Dispatchers.Main.immediate) { releaseScanNow() }

    private suspend fun loop(context: Context) {
        val repo = RoomSmartboxRepository.get(context)
        // Ao ligar, manda o que ficou pendente de antes.
        SmartboxUploadWorker.scheduleNow(context)
        while (true) {
            if (!isEnabled(context)) {
                Log.i(TAG, "coleta desligada (chave/fazenda/preferência/permissão)")
                return
            }
            maybeHeartbeat(context, allowedFarms(context))
            if (holds.get() > 0) {
                releaseScan()
                _state.update { it.copy(phase = Phase.PAUSED_FOR_TECHNICIAN, moduleId = null) }
                delay(PICK_INTERVAL_MS)
                continue
            }
            val decision = ReaderRadio.decision()
            if (decision == RadioDecision.BLOCK) {
                // Nem procura: a busca já disputaria o rádio com o leitor BT.
                releaseScan()
                _state.update { it.copy(phase = Phase.WAITING_READER, moduleId = null) }
                delay(PICK_INTERVAL_MS)
                continue
            }
            requestScan(context)
            val farms = allowedFarms(context)
            val now = System.currentTimeMillis()
            val nearby = SmartboxScanner.nearby.value.values
            recordSeen(repo, nearby, farms, now)
            refreshStale(repo, now)
            val mode = if (decision == RadioDecision.FOREGROUND) CollectMode.BLOCKING else CollectMode.BACKGROUND
            reportSeen(context, nearby, farms, mode, now)
            // Passagem pelo bebedouro mesmo sem baixar (visto, fazenda de fora, modo configuração…).
            PassRecorder.observe(context, nearby, farms, selectedFarm(context), now)

            // Configuração master: "sem leituras" só bloqueia quem não precisa ser conferida (§5.2).
            val master = masterSnapshot(context)
            val needsCheck = { b: NearbySmartbox ->
                MasterRules.needsCheck(master.master(b.adv.farmId), master.box(b.adv.farmId, b.adv.moduleId), b.adv.configCounter, now)
            }
            val box = AutoCollectRules.pickCandidate(nearby, farms, pauses, now, needsCheck)
            if (box == null) {
                _state.update { it.copy(phase = Phase.SEARCHING, mode = null, moduleId = null) }
                delay(PICK_INTERVAL_MS)
                continue
            }
            collectOnce(context, repo, box, farms, mode)
            delay(BREATH_MS)
        }
    }

    private sealed class Attempt {
        object ConfigMode : Attempt()
        object OtherFarm : Attempt()
        class Done(val result: DownloadResult, val master: MasterSync.Result? = null) : Attempt()
    }

    private fun selectedFarm(context: Context): Long? = BackendSettings.getFarmId(context).toLong().takeIf { it > 0 }

    /** Uma tentativa numa caixa. Sempre desconecta (o withSession garante). */
    private suspend fun collectOnce(context: Context, repo: SmartboxRepository, box: NearbySmartbox, farms: Set<Long>, mode: CollectMode) {
        val moduleId = box.adv.moduleId
        val control = DownloadControl()
        // A candidata já é de uma fazenda do aparelho: a passagem sobe por ela.
        // Lido ANTES da sessão: dentro do withSession só atribuição em memória,
        // nada de disco/preferência enquanto o rádio está ocupado.
        val selected = selectedFarm(context)
        // Master: foto lida ao conectar (P12) e o banco para gravar no meio da sessão.
        val masterStore = masterStore(context)
        val master = masterSnapshot(context)
        var masterResult: MasterSync.Result? = null
        // Descarga concluída nesta sessão: um corte ou queda DEPOIS dela (na master) não desfaz o que baixou.
        var downloadDone: DownloadResult? = null
        var masterDropped = false
        // Em que pergunta da master a sessão está (para saber o que um corte forçado interrompeu).
        var masterStep: MasterSync.Step? = null
        val pass = PassRecorder.Session(
            moduleId = moduleId,
            farmId = PassRules.passFarmFor(box.adv.farmId, farms, selected) ?: box.adv.farmId,
            boxFarmId = box.adv.farmId.takeIf { it > 0 },
            pendingBefore = box.adv.pending,
            rssi = box.rssi,
        )
        _state.update {
            State(
                phase = Phase.CONNECTING, mode = mode, moduleId = moduleId, total = box.adv.pending,
                sessionSeq = it.sessionSeq + 1, stale = it.stale,
            )
        }

        var attempt: Attempt? = null
        var error: Throwable? = null
        coroutineScope {
            val yieldWatcher = launch { yieldWhenReaderClaimsRadio() }
            // Job filho: o corte do yieldForCapture cancela só este.
            val session = launch {
                try {
                    attempt = SmartboxConnection.withSession(
                        context, SmartboxTarget(box.address, moduleId), SmartboxTelemetry.Purpose.AUTO_COLLECT,
                        mode, control, box.rssi, box.seenAt,
                    ) { open ->
                        // O CHALLENGE é mais novo que o anúncio.
                        pass.boxFarmId = open.challenge.farmId.takeIf { it > 0 }
                        pass.pendingBefore = open.challenge.pending
                        pass.farmId = PassRules.passFarmFor(pass.boxFarmId, farms, selected) ?: pass.farmId
                        when {
                            open.challenge.mode != SmartboxMode.OPERATION -> Attempt.ConfigMode
                            // O anúncio pode estar velho: a fazenda que vale é a do CHALLENGE.
                            open.challenge.farmId !in farms -> Attempt.OtherFarm
                            else -> {
                                _state.update { it.copy(phase = Phase.DOWNLOADING, total = open.challenge.pending) }
                                // 1. DESCARGA sempre primeiro, mesmo com pend = 0 no anúncio.
                                // Leituras gravadas na fazenda da caixa: o envio sobe cada uma para a sua.
                                val result = SmartboxDownloads.run(open, moduleId, open.challenge.farmId, repo, control) { p ->
                                    _state.update {
                                        it.copy(
                                            received = p.received,
                                            total = p.remaining?.let { r -> (p.received + r).toInt() } ?: it.total,
                                            ratePerSecond = p.ratePerSecond,
                                        )
                                    }
                                }
                                downloadDone = result
                                // 2–7. Configuração master, na mesma sessão, só com a descarga em n = 0.
                                if (!result.stoppedEarly && result.remaining == 0L) {
                                    masterResult = runMaster(open, moduleId, box.adv.configCounter, master, masterStore, control) { masterStep = it }
                                }
                                Attempt.Done(result, masterResult)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    // Cortado pelo yield: não é erro. Cancelamento do laço inteiro segue adiante.
                    if (!control.stopRequested) throw e
                    if (masterResult == null) {
                        when (masterStep) {
                            // SET já pode ter saído: fica `aplicando`, pausa de falha e evento de queda.
                            MasterSync.Step.SENDING -> {
                                masterResult = MasterSync.Result(MasterSync.Outcome.SEND_CUT, text = "cortado pela leitura de brincos")
                                masterDropped = true
                            }
                            // Nada foi escrito na smartbox: só o evento de erro.
                            MasterSync.Step.CHECKING ->
                                masterResult = MasterSync.Result(MasterSync.Outcome.CHECK_CUT, text = "cortado pela leitura de brincos")
                            null -> Unit
                        }
                    }
                    downloadDone?.let { attempt = Attempt.Done(it, masterResult) }
                } catch (e: MasterSync.SessionDropped) {
                    // Descarga feita; caiu no GET/SET da master: falha de conexão (regra atual).
                    masterResult = e.result
                    masterDropped = true
                    downloadDone?.let { attempt = Attempt.Done(it, e.result) }
                    error = e.cause ?: e
                } catch (e: Throwable) {
                    error = e
                }
            }
            session.join()
            yieldWatcher.cancel()
        }

        val got = attempt
        val outcome = when {
            error is SmartboxBusyException -> null   // técnico usando o rádio: não é falha da caixa
            masterDropped -> AutoCollectRules.Outcome.FAILURE
            got is Attempt.Done -> if (got.result.stoppedEarly) AutoCollectRules.Outcome.YIELDED else AutoCollectRules.Outcome.SUCCESS
            got is Attempt.ConfigMode -> AutoCollectRules.Outcome.CONFIG_MODE
            // Não é desta fazenda: pausa de sucesso; o anúncio novo já tira ela das candidatas.
            got is Attempt.OtherFarm -> AutoCollectRules.Outcome.SUCCESS
            control.stopRequested -> AutoCollectRules.Outcome.YIELDED
            error is DownloadException -> AutoCollectRules.Outcome.CONFIG_MODE
            else -> AutoCollectRules.Outcome.FAILURE
        }
        if (outcome != null) pauses[moduleId] = AutoCollectRules.nextPause(pauses[moduleId], outcome, System.currentTimeMillis())
        // Toda tentativa vira passagem, com ou sem leitura. Rádio ocupado pelo
        // técnico e corte pelo leitor antes de abrir a sessão não são da caixa.
        when {
            error is SmartboxBusyException -> Unit
            got is Attempt.Done -> PassRecorder.downloaded(context, pass, got.result)
            got is Attempt.ConfigMode -> PassRecorder.blocked(context, pass, PassRules.Outcome.BLOCKED_CONFIG_MODE)
            got is Attempt.OtherFarm -> PassRecorder.blocked(context, pass, PassRules.Outcome.BLOCKED_OTHER_FARM)
            error != null -> PassRecorder.failed(context, pass, error!!)
        }
        if (error != null && error !is SmartboxBusyException) {
            // Silencioso para o operador: a telemetria (Session Failed) já registrou.
            Log.w(TAG, "$moduleId: ${error?.javaClass?.simpleName}: ${error?.message} → $outcome")
        }

        masterResult?.let { reportMaster(moduleId, it) }

        val downloaded = (got as? Attempt.Done)?.result?.readings ?: control.received
        if (downloaded > 0) SmartboxUploadWorker.scheduleNow(context)

        if (outcome == AutoCollectRules.Outcome.SUCCESS && got is Attempt.Done && mode == CollectMode.BLOCKING) {
            _state.update { it.copy(phase = Phase.DONE, doneReadings = got.result.readings) }
            delay(DONE_SHOW_MS)
        }
        _state.update { it.copy(phase = Phase.SEARCHING, moduleId = null, received = 0, total = null) }
    }

    private fun masterStore(context: Context): MasterStore = RoomMasterStore.get(context)

    /** Foto da master; falha no banco = segue sem master (a descarga nunca espera a configuração). */
    private suspend fun masterSnapshot(context: Context): MasterSnapshot = withContext(Dispatchers.IO) {
        try {
            masterStore(context).snapshot()
        } catch (e: Exception) {
            Log.w(TAG, "master indisponível: ${e.javaClass.simpleName}: ${e.message}")
            MasterSnapshot.EMPTY
        }
    }

    /**
     * Passos 2 a 7 do pedido (§5.3). Parar = yield do leitor, tela de técnico
     * aberta ou o leitor pedindo o rádio (P17/P28); o cancelamento do laço
     * chega como CancellationException.
     */
    private suspend fun runMaster(
        open: com.uhflogger.smartbox.ble.OpenSession,
        moduleId: String,
        advCfg: Int,
        snapshot: MasterSnapshot,
        store: MasterStore,
        control: DownloadControl,
        onStepSeen: (MasterSync.Step) -> Unit,
    ): MasterSync.Result = MasterSync.run(
        session = open.session,
        moduleId = moduleId,
        farmId = open.challenge.farmId,
        advCfg = advCfg,
        snapshot = snapshot,
        now = { System.currentTimeMillis() },
        shouldStop = { control.stopRequested || holds.get() > 0 || ReaderRadio.decision() == RadioDecision.BLOCK },
        onStep = { step ->
            onStepSeen(step)
            _state.update {
                it.copy(phase = if (step == MasterSync.Step.CHECKING) Phase.CHECKING_CONFIG else Phase.SENDING_MASTER)
            }
        },
        // Sempre sobre o registro atual do banco: nunca apaga exceção nem envios de D5 gravados por uma tela.
        update = { transform -> withContext(Dispatchers.IO) { store.updateBox(open.challenge.farmId, moduleId, transform) } },
    )

    /** Um evento por desfecho: moduleId, desfecho e só os nomes dos campos. */
    private fun reportMaster(moduleId: String, r: MasterSync.Result) {
        if (r.outcome == MasterSync.Outcome.NOT_NEEDED) return
        MasterSync.eventText(displayName(moduleId), r)?.let { Log.i(TAG, it) }
        r.storeError?.let { Log.w(TAG, "$moduleId: master não gravada: $it") }
        Analytics.track(MasterTelemetry.EVENT, MasterTelemetry.props(moduleId, r))
    }

    private suspend fun yieldWhenReaderClaimsRadio() {
        while (true) {
            delay(READER_WATCH_INTERVAL_MS)
            val readerClaimsRadio = ReaderRadio.decision() == RadioDecision.BLOCK
            if (readerClaimsRadio && SmartboxConnection.yieldForCapture(SmartboxTelemetry.YieldTrigger.READER_RECONNECT)) return
        }
    }

    /** Uma linha por caixa vista com o veredito das regras (limitada por [CollectorTelemetry.shouldReportSeen]). */
    private suspend fun reportSeen(context: Context, nearby: Collection<NearbySmartbox>, farms: Set<Long>, mode: CollectMode, now: Long) {
        if (nearby.isEmpty()) return
        val readerState = ReaderRadio.current().telemetry
        val master = masterSnapshot(context)
        for (box in nearby) {
            val moduleId = box.adv.moduleId
            val needsCheck = MasterRules.needsCheck(master.master(box.adv.farmId), master.box(box.adv.farmId, moduleId), box.adv.configCounter, now)
            val verdict = CollectorTelemetry.verdict(AutoCollectRules.blockReason(box, farms, pauses[moduleId], now, needsCheck))
            if (!CollectorTelemetry.shouldReportSeen(seenReports[moduleId], verdict, now)) continue
            seenReports[moduleId] = CollectorTelemetry.SeenReport(verdict, now)
            Analytics.track(CollectorTelemetry.EVENT_SEEN, CollectorTelemetry.seen(box, farms, verdict, readerState, mode.telemetry, now))
        }
    }

    private fun maybeHeartbeat(context: Context, farms: Set<Long>) {
        val now = System.currentTimeMillis()
        if (!CollectorTelemetry.shouldHeartbeat(lastHeartbeatAt, now)) return
        lastHeartbeatAt = now
        // Fazenda vinculada ao aparelho depois que a coleta subiu chega por aqui.
        SmartboxUploadWorker.scheduleFarmsRefreshIfDue(context)
        val adv = SmartboxScanner.advReceived
        val starts = SmartboxScanner.scanStarts
        val nearby = SmartboxScanner.nearby.value.values
        Analytics.track(
            CollectorTelemetry.EVENT_HEARTBEAT,
            CollectorTelemetry.heartbeat(
                phase = _state.value.phase.name,
                scannerStatus = SmartboxScanner.status.value.name,
                readerState = ReaderRadio.current().telemetry,
                nearbyCount = nearby.size,
                ownFarmNearby = nearby.count { it.adv.farmId in farms },
                advReceived = adv - lastAdvCount,
                scanStarts = starts - lastScanStarts,
                runningMs = now - startedAt,
            ),
        )
        lastAdvCount = adv
        lastScanStarts = starts
    }

    private suspend fun recordSeen(repo: SmartboxRepository, nearby: Collection<NearbySmartbox>, farms: Set<Long>, now: Long) {
        val mine = nearby.filter { it.adv.farmId in farms && now - (lastSeenWrite[it.adv.moduleId] ?: 0) >= SEEN_WRITE_INTERVAL_MS }
        if (mine.isEmpty()) return
        mine.forEach { lastSeenWrite[it.adv.moduleId] = now }
        withContext(Dispatchers.IO) {
            try {
                mine.forEach { repo.markSeen(it.adv.moduleId, it.adv.pending, now) }
            } catch (e: Exception) {
                Log.w(TAG, "markSeen falhou: ${e.message}")
            }
        }
    }

    private suspend fun refreshStale(repo: SmartboxRepository, now: Long) {
        if (now - lastStaleCheck < STALE_CHECK_INTERVAL_MS) return
        lastStaleCheck = now
        val stale = withContext(Dispatchers.IO) {
            try { repo.staleModules(now) } catch (_: Exception) { emptyList() }
        }
        _state.update { it.copy(stale = stale) }
    }
}
