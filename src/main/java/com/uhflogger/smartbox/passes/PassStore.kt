package com.uhflogger.smartbox.passes

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/** Fila local de passagens. Interface para o envio ser testado sem Android. */
interface PassStore {
    fun insert(pass: Pass)

    /** Fazendas com passagem pendente, em ordem. */
    fun farmsWithPending(): List<Long>

    fun nextPending(farmId: Long, limit: Int): List<Pass>

    fun markSent(clientIds: List<String>, now: Long)

    fun markRejected(clientIds: List<String>, error: String)

    /** Apaga enviadas antigas, pendentes que o backend já descartaria e o excesso de observações. */
    fun cleanup(now: Long)
}

object PassState {
    const val PENDING = 0
    const val SENT = 1
    const val REJECTED = 2
}

/**
 * Banco PRÓPRIO das passagens, como o smartbox.db é separado do banco de
 * upload: não mexe na versão/migração de nenhum banco que já está em campo
 * (migração errada no Room derruba o app ao abrir).
 */
@Entity(
    tableName = "smartbox_pass",
    indices = [Index(value = ["state", "farm_id", "occurred_at"])],
)
data class PassEntity(
    @PrimaryKey @ColumnInfo(name = "client_id") val clientId: String,
    @ColumnInfo(name = "module_id") val moduleId: String,
    val outcome: String,
    @ColumnInfo(name = "occurred_at") val occurredAt: Long,
    @ColumnInfo(name = "farm_id") val farmId: Long,
    @ColumnInfo(name = "box_farm_id") val boxFarmId: Long?,
    @ColumnInfo(name = "pending_before") val pendingBefore: Int?,
    @ColumnInfo(name = "pending_after") val pendingAfter: Long?,
    @ColumnInfo(name = "readings_downloaded") val readingsDownloaded: Int?,
    val rssi: Int?,
    @ColumnInfo(name = "duration_ms") val durationMs: Long?,
    @ColumnInfo(name = "error_code") val errorCode: String?,
    @ColumnInfo(name = "error_message") val errorMessage: String?,
    @ColumnInfo(name = "app_version") val appVersion: String?,
    val state: Int = PassState.PENDING,
    val error: String? = null,
    @ColumnInfo(name = "sent_at") val sentAt: Long? = null,
)

@Dao
interface PassDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(row: PassEntity)

    @Query("SELECT DISTINCT farm_id FROM smartbox_pass WHERE state = 0 ORDER BY farm_id")
    fun farmsWithPending(): List<Long>

    @Query("SELECT * FROM smartbox_pass WHERE state = 0 AND farm_id = :farmId ORDER BY occurred_at, client_id LIMIT :limit")
    fun nextPending(farmId: Long, limit: Int): List<PassEntity>

    @Query("UPDATE smartbox_pass SET state = 1, sent_at = :now, error = NULL WHERE client_id IN (:ids)")
    fun markSent(ids: List<String>, now: Long)

    @Query("UPDATE smartbox_pass SET state = 2, error = :error WHERE client_id IN (:ids)")
    fun markRejected(ids: List<String>, error: String)

    @Query("DELETE FROM smartbox_pass WHERE state <> 0 AND COALESCE(sent_at, occurred_at) < :before")
    fun deleteFinishedBefore(before: Long)

    @Query("DELETE FROM smartbox_pass WHERE state = 0 AND occurred_at < :before")
    fun deletePendingOlderThan(before: Long)

    /** Mantém só as [keep] observações pendentes mais novas. */
    @Query(
        """DELETE FROM smartbox_pass WHERE state = 0 AND outcome IN ('seen', 'blocked_weak_signal')
           AND client_id NOT IN (
             SELECT client_id FROM smartbox_pass WHERE state = 0 AND outcome IN ('seen', 'blocked_weak_signal')
             ORDER BY occurred_at DESC LIMIT :keep
           )""",
    )
    fun trimObservations(keep: Int)
}

@Database(entities = [PassEntity::class], version = 1, exportSchema = false)
abstract class PassDatabase : RoomDatabase() {
    abstract fun dao(): PassDao

    companion object {
        @Volatile private var instance: PassDatabase? = null

        fun get(context: Context): PassDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, PassDatabase::class.java, "smartbox_passes.db")
                .build()
                .also { instance = it }
        }
    }
}

class RoomPassStore(private val db: PassDatabase) : PassStore {
    private val dao = db.dao()

    override fun insert(pass: Pass) = dao.insert(
        PassEntity(
            clientId = pass.clientId,
            moduleId = pass.moduleId,
            outcome = pass.outcome.wire,
            occurredAt = pass.occurredAt,
            farmId = pass.farmId,
            boxFarmId = pass.boxFarmId,
            pendingBefore = pass.pendingBefore,
            pendingAfter = pass.pendingAfter,
            readingsDownloaded = pass.readingsDownloaded,
            rssi = pass.rssi,
            durationMs = pass.durationMs,
            errorCode = pass.errorCode?.take(120),
            errorMessage = pass.errorMessage?.take(500),
            appVersion = pass.appVersion,
        ),
    )

    override fun farmsWithPending(): List<Long> = dao.farmsWithPending()

    override fun nextPending(farmId: Long, limit: Int): List<Pass> = dao.nextPending(farmId, limit).mapNotNull { e ->
        // Outcome desconhecido (versão futura gravou e voltou?): não trava a fila, só não sobe.
        val outcome = PassRules.Outcome.entries.firstOrNull { it.wire == e.outcome } ?: return@mapNotNull null
        Pass(
            clientId = e.clientId, moduleId = e.moduleId, outcome = outcome, occurredAt = e.occurredAt,
            farmId = e.farmId, boxFarmId = e.boxFarmId, pendingBefore = e.pendingBefore, pendingAfter = e.pendingAfter,
            readingsDownloaded = e.readingsDownloaded, rssi = e.rssi, durationMs = e.durationMs,
            errorCode = e.errorCode, errorMessage = e.errorMessage, appVersion = e.appVersion,
        )
    }

    override fun markSent(clientIds: List<String>, now: Long) {
        if (clientIds.isNotEmpty()) dao.markSent(clientIds, now)
    }

    override fun markRejected(clientIds: List<String>, error: String) {
        if (clientIds.isNotEmpty()) dao.markRejected(clientIds, error.take(500))
    }

    override fun cleanup(now: Long) = db.runInTransaction {
        dao.deleteFinishedBefore(now - PassRules.SENT_RETENTION_MS)
        dao.deletePendingOlderThan(now - PassRules.MAX_AGE_MS)
        dao.trimObservations(PassRules.MAX_PENDING_OBSERVATIONS)
    }

    companion object {
        @Volatile private var instance: RoomPassStore? = null

        fun get(context: Context): RoomPassStore = instance ?: synchronized(this) {
            instance ?: RoomPassStore(PassDatabase.get(context)).also { instance = it }
        }
    }
}
