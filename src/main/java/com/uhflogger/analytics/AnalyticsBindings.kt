package com.uhflogger.analytics

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import com.uhflogger.BuildConfig
import com.uhflogger.backend.BackendSettings
import com.uhflogger.backend.DeviceIdentity

/**
 * Liga o analytics ao resto do app sem espalhar chamadas — o equivalente do
 * `bindings.ts` do hand held:
 *  - `App Opened` / `Screen Viewed` + super property `screen`, pelo ciclo de vida das Activities;
 *  - fazenda e conta do aparelho como super properties e perfil, acompanhando o
 *    `backend_prefs` (quem grava não precisa lembrar do analytics);
 *  - `Farm Switched` e `Setting Changed`, pelas mudanças das preferências;
 *  - `App Error` de crash, entregue no próximo início do processo.
 *
 * [start] é chamado uma vez, no `Application.onCreate`.
 */
object AnalyticsBindings {
    private const val TAG = "AnalyticsBindings"

    private const val PENDING_PREFS = "analytics_pending"
    private const val KEY_CRASH_NAME = "crash_name"
    private const val KEY_CRASH_MESSAGE = "crash_message"
    private const val KEY_CRASH_THREAD = "crash_thread"

    private val CONTEXT_KEYS = setOf("farm_id", "farm_name", "farms", "device_email", "access_token")

    @Volatile private var started = false

    /**
     * Quem trocou a fazenda. O seletor marca antes de gravar; o resto (ativação
     * que resolve a fazenda sozinha) é `auto`. Lido e limpo no listener.
     */
    @Volatile private var farmSourceHint: String? = null

    // SharedPreferences guarda os listeners por referência FRACA: sem estes
    // campos, o GC apaga os listeners e os eventos param sem erro nenhum.
    private var readerPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var backendPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var smartboxPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun start(app: Application) {
        if (started || !Analytics.enabled) return
        started = true
        try {
            installCrashHandler(app)
            reportPendingCrash(app)
            syncContext(app)
            bindPreferences(app)
            app.registerActivityLifecycleCallbacks(LifecycleTracker)
        } catch (t: Throwable) {
            // Analytics nunca derruba o app.
            Log.w(TAG, "bindings falharam (ignorado): ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Chamado pelo seletor de fazenda logo antes de gravar a escolha. */
    fun markFarmChangeFromSelector() {
        farmSourceHint = ProductTelemetry.FarmSource.SELECTOR
    }

    // ── Contexto: fazenda, conta, perfil ─────────────────────────────────────

    private fun syncContext(context: Context) {
        val app = context.applicationContext
        Analytics.submit {
            val farmId = BackendSettings.getFarmId(app)
            val farmName = BackendSettings.getFarmName(app)
            val deviceName = DeviceIdentity.readerName(app)
            val account = BackendSettings.getDeviceEmail(app)
            Analytics.register(
                ProductTelemetry.contextProperties(
                    farmId = farmId,
                    farmName = farmName,
                    deviceName = deviceName,
                    deviceAccount = account,
                    activated = BackendSettings.getAccessToken(app).isNotEmpty() ||
                        BackendSettings.hasDeviceSecret(app),
                ),
            )
            Analytics.setProfile(
                ProductTelemetry.peopleProfile(
                    deviceName = deviceName,
                    deviceAccount = account,
                    farms = BackendSettings.getFarms(app),
                    currentFarmName = if (farmId > 0) farmName else "",
                    appVersion = BuildConfig.VERSION_NAME,
                ),
            )
        }
    }

    // ── Preferências: fazenda e ajustes ──────────────────────────────────────

    private fun bindPreferences(app: Application) {
        val reader = app.getSharedPreferences("uhf_logger_prefs", Context.MODE_PRIVATE)
        val backend = app.getSharedPreferences("backend_prefs", Context.MODE_PRIVATE)
        val smartbox = app.getSharedPreferences("smartbox", Context.MODE_PRIVATE)

        var lastFarmId = backend.getInt("farm_id", 0)

        readerPrefsListener = settingListener("uhf_logger_prefs").also {
            reader.registerOnSharedPreferenceChangeListener(it)
        }
        smartboxPrefsListener = settingListener("smartbox").also {
            smartbox.registerOnSharedPreferenceChangeListener(it)
        }
        backendPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == null) return@OnSharedPreferenceChangeListener
            safely {
                trackSettingIfTracked("backend_prefs", key, prefs)
                if (key !in CONTEXT_KEYS) return@safely
                if (key == "farm_id") {
                    val current = prefs.getInt("farm_id", 0)
                    if (ProductTelemetry.isFarmSwitch(lastFarmId, current)) {
                        val source = farmSourceHint ?: ProductTelemetry.FarmSource.AUTO
                        Analytics.track(
                            ProductTelemetry.EVENT_FARM_SWITCHED,
                            ProductTelemetry.farmSwitched(
                                lastFarmId, current, prefs.getString("farm_name", "").orEmpty(), source,
                            ),
                        )
                    }
                    farmSourceHint = null
                    lastFarmId = current
                }
                syncContext(app)
            }
        }.also { backend.registerOnSharedPreferenceChangeListener(it) }
    }

    private fun settingListener(prefsFile: String) =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key != null) safely { trackSettingIfTracked(prefsFile, key, prefs) }
        }

    /** O listener só é chamado quando o valor MUDA de fato, não a cada put. */
    private fun trackSettingIfTracked(prefsFile: String, key: String, prefs: SharedPreferences) {
        val name = ProductTelemetry.settingName(prefsFile, key)
        if (!ProductTelemetry.isTrackedSetting(name)) return
        Analytics.track(
            ProductTelemetry.EVENT_SETTING_CHANGED,
            ProductTelemetry.settingChanged(name, prefs.all[key]),
        )
    }

    // ── Telas e abertura do app ──────────────────────────────────────────────

    private object LifecycleTracker : Application.ActivityLifecycleCallbacks {
        private var startedActivities = 0
        private var openedOnce = false
        private var previousScreen: String? = null

        override fun onActivityStarted(activity: Activity) {
            safely {
                startedActivities++
                if (startedActivities == 1) {
                    Analytics.track(ProductTelemetry.EVENT_APP_OPENED, ProductTelemetry.appOpened(!openedOnce))
                    openedOnce = true
                }
            }
        }

        override fun onActivityResumed(activity: Activity) {
            safely {
                val screen = ProductTelemetry.screenName(activity.javaClass.simpleName)
                if (screen == previousScreen) return@safely
                Analytics.register(mapOf("screen" to screen))
                Analytics.track(ProductTelemetry.EVENT_SCREEN_VIEWED, ProductTelemetry.screenViewed(screen, previousScreen))
                previousScreen = screen
            }
        }

        override fun onActivityStopped(activity: Activity) {
            safely {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                // Indo para o fundo: o sistema pode matar o processo — manda a fila.
                if (startedActivities == 0) Analytics.flush()
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    // ── Crash ────────────────────────────────────────────────────────────────

    /**
     * O processo morre logo depois do handler, antes de a fila do SDK chegar ao
     * disco. Então o crash é gravado com `commit()` (síncrono) e vira
     * `App Error` no próximo início — que, com o START_STICKY do serviço, vem logo.
     */
    private fun installCrashHandler(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                app.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CRASH_NAME, error.javaClass.simpleName)
                    .putString(KEY_CRASH_MESSAGE, ConnectionTelemetry.truncate(error.message))
                    .putString(KEY_CRASH_THREAD, thread.name)
                    .commit()
            } catch (_: Throwable) {
                // Nada a fazer: o crash original é o que importa.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun reportPendingCrash(app: Application) {
        val prefs = app.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        val name = prefs.getString(KEY_CRASH_NAME, null) ?: return
        Analytics.track(
            ProductTelemetry.EVENT_APP_ERROR,
            ProductTelemetry.appError(
                errorName = name,
                message = prefs.getString(KEY_CRASH_MESSAGE, null),
                fatal = true,
                thread = prefs.getString(KEY_CRASH_THREAD, null),
            ),
        )
        prefs.edit().clear().apply()
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "analytics falhou (ignorado): ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
