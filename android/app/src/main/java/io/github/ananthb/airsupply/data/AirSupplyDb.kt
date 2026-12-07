package io.github.ananthb.airsupply.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "machines")
data class MachineEntity(
    @PrimaryKey val address: String,
    val name: String,
    val masterPairKeyHex: String,
    val lastSyncedIso: String? = null,
    val lastReadAtMillis: Long? = null,
)

@Entity(tableName = "readings")
data class ReadingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val address: String,
    val recordedAtMillis: Long,
    val versionJson: String? = null,
    val dateTimeJson: String? = null,
    val settingsJson: String? = null,
    val metricsJson: String? = null,
    val therapyHours: Double? = null,
    val machineHours: Double? = null,
    val therapyMode: String? = null,
    val fgState: String? = null,
    val lastUsedIso: String? = null,
)

@Entity(tableName = "nightly_syncs")
data class NightlySyncEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val address: String,
    val syncedAtMillis: Long,
    val fromIso: String,
    val historyJson: String? = null,
    val loggedDataJson: String? = null,
    val chunkCount: Int = 0,
    val respiratoryEvents: Int = 0,
    val averageLeak: Double? = null,
    val averagePressure: Double? = null,
    val included25Hz: Boolean = false,
)

@Dao
interface MachineDao {
    @Query("SELECT * FROM machines ORDER BY lastReadAtMillis DESC")
    fun observeAll(): Flow<List<MachineEntity>>

    @Query("SELECT * FROM machines WHERE address = :address LIMIT 1")
    suspend fun get(address: String): MachineEntity?

    @Query("SELECT * FROM machines")
    suspend fun listAll(): List<MachineEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(machine: MachineEntity)

    @Query("DELETE FROM machines WHERE address = :address")
    suspend fun delete(address: String)
}

@Dao
interface ReadingDao {
    @Query("SELECT * FROM readings WHERE address = :address ORDER BY recordedAtMillis DESC LIMIT 1")
    fun observeLatest(address: String): Flow<ReadingEntity?>

    @Query("SELECT * FROM readings ORDER BY recordedAtMillis DESC LIMIT 50")
    fun observeRecent(): Flow<List<ReadingEntity>>

    @Insert
    suspend fun insert(reading: ReadingEntity): Long
}

@Dao
interface NightlySyncDao {
    @Query("SELECT * FROM nightly_syncs ORDER BY syncedAtMillis DESC LIMIT 60")
    fun observeRecent(): Flow<List<NightlySyncEntity>>

    @Query("SELECT * FROM nightly_syncs WHERE address = :address ORDER BY syncedAtMillis DESC LIMIT 1")
    suspend fun latestFor(address: String): NightlySyncEntity?

    @Insert
    suspend fun insert(sync: NightlySyncEntity): Long
}

@Database(
    entities = [MachineEntity::class, ReadingEntity::class, NightlySyncEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class AirSupplyDb : RoomDatabase() {
    abstract fun machines(): MachineDao
    abstract fun readings(): ReadingDao
    abstract fun nightlySyncs(): NightlySyncDao

    companion object {
        @Volatile
        private var INSTANCE: AirSupplyDb? = null

        fun get(context: Context): AirSupplyDb =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AirSupplyDb::class.java,
                    "airsupply.db",
                ).build().also { INSTANCE = it }
            }
    }
}
