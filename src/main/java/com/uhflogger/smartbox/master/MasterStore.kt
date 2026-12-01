package com.uhflogger.smartbox.master

import android.content.Context
import android.util.Log
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import org.json.JSONArray

/**
 * Master e conferências, no aparelho (D8). Interface para o fluxo ser testado
 * sem Android. Bloqueante: chamar fora da main.
 */
interface MasterStore {
    /** Foto em memória de tudo (tabelas pequenas). A coleta consulta a cada volta. */
    fun snapshot(): MasterSnapshot

    fun saveMaster(farmId: Long, form: String, signature: String, now: Long)

    fun setAuto(farmId: Long, on: Boolean)

    /**
     * Atualização atômica do registro de UMA smartbox: [transform] recebe o
     * registro ATUAL do banco (relido dentro da trava/transação, nunca de uma
     * foto velha) e devolve o novo. Devolver o mesmo objeto = não grava.
     * Quem escreve muda só os seus campos sobre o atual: a coleta nunca mexe em
     * `exception`; as telas mexem só em `exception` ou nos campos de retry/limpar.
     */
    fun updateBox(farmId: Long, moduleId: String, transform: (MasterBoxRecord?) -> MasterBoxRecord): MasterBoxRecord
}

data class MasterSnapshot(
    val masters: Map<Long, MasterConfig>,
    val boxes: Map<Pair<Long, String>, MasterBoxRecord>,
) {
    fun master(farmId: Long): MasterConfig? = masters[farmId]
    fun box(farmId: Long, moduleId: String): MasterBoxRecord? = boxes[farmId to moduleId]
    fun boxesOf(farmId: Long): List<MasterBoxRecord> = boxes.values.filter { it.farmId == farmId }

    companion object {
        val EMPTY = MasterSnapshot(emptyMap(), emptyMap())
    }
}

// ── Room ────────────────────────────────────────────────────────────────────
//
// Banco PRÓPRIO (smartbox_master.db), como o das passagens: não mexe na
// versão/migração do smartbox.db, que guarda as leituras pendentes que ainda
// não subiram (P29). Nada é apagado ou recriado.

@Entity(tableName = "config_master")
data class ConfigMasterEntity(
    @PrimaryKey val fazenda: Long,
    /** JSON do formulário (mesmo formato do modelo, sem rede/senha/chave). */
    val form: String,
    val assinatura: String,
    val auto: Int,
    val atualizadoEm: Long,
)

@Entity(tableName = "config_master_box", primaryKeys = ["fazenda", "moduleId"])
data class ConfigMasterBoxEntity(
    val fazenda: Long,
    val moduleId: String,
    val assinatura: String?,
    val estado: String?,
    val cfgConferido: Int?,
    val cfgAntes: Int?,
    @ColumnInfo(defaultValue = "'[]'") val aplicacoes: String = "[]",
    @ColumnInfo(defaultValue = "0") val erros: Int = 0,
    val proxima: Long?,
    val texto: String?,
    @ColumnInfo(defaultValue = "0") val excecao: Int = 0,
    val quando: Long?,
)

@Dao
interface MasterDao {
    @Query("SELECT * FROM config_master")
    fun masters(): List<ConfigMasterEntity>

    @Query("SELECT * FROM config_master_box")
    fun boxes(): List<ConfigMasterBoxEntity>

    @Query("SELECT * FROM config_master_box WHERE fazenda = :farmId AND moduleId = :moduleId")
    fun box(farmId: Long, moduleId: String): ConfigMasterBoxEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertMaster(row: ConfigMasterEntity)

    @Query("UPDATE config_master SET auto = :auto WHERE fazenda = :farmId")
    fun setAuto(farmId: Long, auto: Int)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertBox(row: ConfigMasterBoxEntity)
}

/**
 * Versão 1. QUALQUER mudança de schema futura exige subir a versão com uma
 * Migration de verdade (addMigrations); nunca fallbackToDestructiveMigration:
 * apagaria a master e os registros (exceções e o contador de envios de D5).
 * exportSchema fica desligado como nos outros bancos do app (sem pasta de schemas no build).
 */
@Database(entities = [ConfigMasterEntity::class, ConfigMasterBoxEntity::class], version = 1, exportSchema = false)
abstract class MasterDatabase : RoomDatabase() {
    abstract fun dao(): MasterDao
}

object MasterRows {
    fun toRecord(e: ConfigMasterBoxEntity) = MasterBoxRecord(
        farmId = e.fazenda,
        moduleId = e.moduleId,
        signature = e.assinatura,
        state = MasterState.fromWire(e.estado),
        cfgChecked = e.cfgConferido,
        cfgBefore = e.cfgAntes,
        applications = parseApplications(e.aplicacoes),
        errors = e.erros,
        next = e.proxima,
        text = e.texto,
        exception = e.excecao != 0,
        at = e.quando,
    )

    fun toEntity(r: MasterBoxRecord) = ConfigMasterBoxEntity(
        fazenda = r.farmId,
        moduleId = r.moduleId,
        assinatura = r.signature,
        estado = r.state?.wire,
        cfgConferido = r.cfgChecked,
        cfgAntes = r.cfgBefore,
        aplicacoes = JSONArray(r.applications).toString(),
        erros = r.errors,
        proxima = r.next,
        texto = r.text?.take(500),
        excecao = if (r.exception) 1 else 0,
        quando = r.at,
    )

    fun parseApplications(json: String): List<Long> = try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { arr.getLong(it) }
    } catch (_: Exception) {
        emptyList()
    }
}

class RoomMasterStore private constructor(private val db: MasterDatabase) : MasterStore {
    private val dao = db.dao()
    @Volatile private var cache: MasterSnapshot? = null

    @Synchronized
    override fun snapshot(): MasterSnapshot = cache ?: load().also { cache = it }

    private fun load(): MasterSnapshot = try {
        val masters = dao.masters().mapNotNull { e ->
            try {
                e.fazenda to MasterConfig(e.fazenda, MasterRules.fromJson(e.form), e.assinatura, e.auto != 0, e.atualizadoEm)
            } catch (ex: Exception) {
                Log.w(TAG, "master da fazenda ${e.fazenda} ilegível: ${ex.javaClass.simpleName}")
                null
            }
        }.toMap()
        val boxes = dao.boxes().map(MasterRows::toRecord).associateBy { it.farmId to it.moduleId }
        MasterSnapshot(masters, boxes)
    } catch (e: Exception) {
        Log.w(TAG, "não leu a master: ${e.javaClass.simpleName}: ${e.message}")
        throw e
    }

    @Synchronized
    override fun saveMaster(farmId: Long, form: String, signature: String, now: Long) {
        val auto = snapshot().master(farmId)?.auto ?: false
        dao.upsertMaster(ConfigMasterEntity(farmId, form, signature, if (auto) 1 else 0, now))
        cache = null
    }

    @Synchronized
    override fun setAuto(farmId: Long, on: Boolean) {
        dao.setAuto(farmId, if (on) 1 else 0)
        cache = null
    }

    @Synchronized
    override fun updateBox(farmId: Long, moduleId: String, transform: (MasterBoxRecord?) -> MasterBoxRecord): MasterBoxRecord {
        var out: MasterBoxRecord? = null
        db.runInTransaction {
            val cur = dao.box(farmId, moduleId)?.let(MasterRows::toRecord)
            val next = transform(cur)
            require(next.farmId == farmId && next.moduleId == moduleId) { "registro de outra smartbox" }
            if (next !== cur && next != cur) dao.upsertBox(MasterRows.toEntity(next))
            out = next
        }
        val rec = out!!
        cache = cache?.let { it.copy(boxes = it.boxes + ((farmId to moduleId) to rec)) }
        return rec
    }

    companion object {
        private const val TAG = "MasterStore"
        @Volatile private var instance: RoomMasterStore? = null

        fun get(context: Context): RoomMasterStore = instance ?: synchronized(this) {
            instance ?: RoomMasterStore(
                Room.databaseBuilder(context.applicationContext, MasterDatabase::class.java, "smartbox_master.db").build(),
            ).also { instance = it }
        }
    }
}
