package io.github.adrianss31.lowfreqhunter.data

import android.content.Context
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
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val label: String,
    val startedAt: Long,          // epoch ms
    val endedAt: Long?,           // epoch ms, null = in corso
    val lastT: Long,              // epoch s dell'ultimo campione salvato
    val cfgJson: String,          // snapshot EngineCfg della sessione (prova dei parametri)
    val sampleRate: Int,
    val binHz: Double,
    val audioSource: String,      // UNPROCESSED / VOICE_RECOGNITION / MIC
    val eventsCount: Int = 0,
    val markersCount: Int = 0,
    val recovered: Boolean = false,
    @ColumnInfo(defaultValue = "'{}'") val contextJson: String = "{}",
    @ColumnInfo(defaultValue = "'{}'") val deviceJson: String = "{}",
)

@Entity(tableName = "samples", primaryKeys = ["sessionId", "t"])
data class SampleEntity(
    @ColumnInfo(index = true) val sessionId: String,
    val t: Long,                  // epoch s
    val lvJson: String,           // Map<bandId, dBFS>
    val ref: Double,              // broadband 20–500 Hz
    val domHz: Double,
    val vibDb: Double?,           // canale V, dB rel 1 g
    val battPct: Int?,
    @ColumnInfo(defaultValue = "'{}'") val promJson: String = "{}", // Map<bandId, prominenza dB>
    val subDb: Double? = null,    // 20–120 Hz media 1 s (dBFS)
    val highDb: Double? = null,   // 500–4000 Hz media 1 s (dBFS)
    val crestDb: Double? = null,  // impulsività 20 ms − media 1 s (dB)
)

/** Impatti / camminate classificati in tempo reale senza salvare audio WAV. */
@Entity(tableName = "impacts")
data class ImpactEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(index = true) val sessionId: String,
    val startMs: Long,
    val endMs: Long,
    val durationMs: Long,
    val category: String,
    val confidencePct: Int,
    val likelyExternal: Boolean,
    val peakSubDb: Double,
    val deltaSubDb: Double,
    val deltaMidDb: Double,
    val deltaHighDb: Double,
    val slabDeltaDb: Double,
    val slabRatioDb: Double,
    val attackMs: Int,
    val decayMs: Int,
    val peakHz: Double,
    val centroidHz: Double,
    val tonalityDb: Double,
    val flatness: Double,
    val subEnergyPct: Double,
    val stepCount: Int = 1,
    val cadenceHz: Double? = null,
    val stepIntervalMs: Int? = null,
    val stepJitterMs: Int? = null,
    val vibPeakDb: Double? = null,
)

@Entity(tableName = "events")
data class EventEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(index = true) val sessionId: String,
    val band: String,             // lettera banda, "V" o "gap"
    val startT: Long,
    val endT: Long,
    val durationS: Long,
    val peakDb: Double?,
    val avgDb: Double?,
    @ColumnInfo(defaultValue = "steady") val kind: String = "steady",  // "steady" | "pulse"
    @ColumnInfo(defaultValue = "'{}'") val metaJson: String = "{}",    // metadati (es. PulseMeta)
)

@Entity(tableName = "slices", primaryKeys = ["sessionId", "t"])
data class SliceEntity(
    @ColumnInfo(index = true) val sessionId: String,
    val t: Long,
    val bins: ByteArray,          // 64 bin 20–200 Hz quantizzati −110…−20 dB → 0…255
)

@Entity(tableName = "markers")
data class MarkerEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(index = true) val sessionId: String,
    val t: Long,
    val origin: String,           // "button" | "notification"
)

@Entity(tableName = "clips")
data class ClipEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(index = true) val sessionId: String,
    val band: String,
    val t: Long,
    val path: String,             // file .m4a nella dir dell'app
    val mime: String,
)

/** Rilievo: mappa della casa con punti di misura (heatmap per frequenza). */
@Entity(tableName = "surveys")
data class SurveyEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long,          // epoch ms
    val imagePath: String?,       // piantina in filesDir/surveys/, null = griglia
    val cfgJson: String,          // snapshot bande al momento della creazione
)

@Entity(tableName = "survey_points")
data class SurveyPointEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(index = true) val surveyId: String,
    val x: Float,                 // coordinate normalizzate 0..1 sulla mappa
    val y: Float,
    val levelsJson: String,       // Map<bandId, dBFS medio del dwell>
    val vibDb: Double?,           // canale vibrazioni medio, se attivo
    val t: Long,                  // epoch s della misura
    val dwellS: Int,              // durata della misura
)

/** Numero di punti per rilievo (chip della Mappa). */
data class SurveyCount(val surveyId: String, val n: Int)

@Dao
interface LfhDao {
    // sessioni
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(s: SessionEntity)

    @Update
    suspend fun updateSession(s: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC")
    fun sessionsFlow(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC")
    suspend fun sessionsList(): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun session(id: String): SessionEntity?

    @Query("SELECT * FROM sessions WHERE endedAt IS NULL")
    suspend fun openSessions(): List<SessionEntity>

    // dati per sessione
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSamples(samples: List<SampleEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(e: EventEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSlice(s: SliceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMarker(m: MarkerEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertClip(c: ClipEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImpact(i: ImpactEntity)

    @Query("SELECT * FROM samples WHERE sessionId = :id ORDER BY t")
    suspend fun samples(id: String): List<SampleEntity>

    @Query("SELECT * FROM events WHERE sessionId = :id ORDER BY startT")
    suspend fun events(id: String): List<EventEntity>

    @Query("SELECT * FROM slices WHERE sessionId = :id ORDER BY t")
    suspend fun slices(id: String): List<SliceEntity>

    @Query("SELECT * FROM markers WHERE sessionId = :id ORDER BY t")
    suspend fun markers(id: String): List<MarkerEntity>

    @Query("SELECT * FROM clips WHERE sessionId = :id ORDER BY t")
    suspend fun clips(id: String): List<ClipEntity>

    @Query("SELECT * FROM impacts WHERE sessionId = :id ORDER BY startMs")
    suspend fun impacts(id: String): List<ImpactEntity>

    // eventi di più sessioni in un colpo (heatmap di ricorrenza)
    @Query("SELECT * FROM events WHERE sessionId IN (:ids)")
    suspend fun eventsForSessions(ids: List<String>): List<EventEntity>

    // letture incrementali per il server LAN (polling con ?since=)
    @Query("SELECT * FROM samples WHERE sessionId = :id AND t > :sinceT ORDER BY t")
    suspend fun samplesSince(id: String, sinceT: Long): List<SampleEntity>

    @Query("SELECT * FROM events WHERE sessionId = :id AND endT > :sinceT ORDER BY startT")
    suspend fun eventsSince(id: String, sinceT: Long): List<EventEntity>

    @Query("SELECT * FROM slices WHERE sessionId = :id AND t > :sinceT ORDER BY t")
    suspend fun slicesSince(id: String, sinceT: Long): List<SliceEntity>

    @Query("SELECT * FROM markers WHERE sessionId = :id AND t > :sinceT ORDER BY t")
    suspend fun markersSince(id: String, sinceT: Long): List<MarkerEntity>

    // Letture limitate alla notte selezionata: mai inviare tutto l'archivio al PC.
    @Query("SELECT * FROM sessions WHERE startedAt < :toMs AND COALESCE(endedAt, lastT * 1000 + 1000) > :fromMs ORDER BY startedAt")
    suspend fun sessionsInRange(fromMs: Long, toMs: Long): List<SessionEntity>

    @Query("SELECT * FROM samples WHERE sessionId = :id AND t >= :fromT AND t < :toT ORDER BY t")
    suspend fun samplesInRange(id: String, fromT: Long, toT: Long): List<SampleEntity>

    @Query("SELECT COUNT(*) FROM samples WHERE sessionId = :id AND t >= :fromT AND t < :toT")
    suspend fun sampleCountInRange(id: String, fromT: Long, toT: Long): Long

    @Query("SELECT * FROM events WHERE sessionId = :id AND endT > :fromT AND startT < :toT ORDER BY startT")
    suspend fun eventsInRange(id: String, fromT: Long, toT: Long): List<EventEntity>

    @Query("SELECT * FROM slices WHERE sessionId = :id AND t > :fromT AND t - 30 < :toT ORDER BY t")
    suspend fun slicesInRange(id: String, fromT: Long, toT: Long): List<SliceEntity>

    @Query("SELECT MAX(t) FROM slices WHERE sessionId = :id AND t <= :beforeT")
    suspend fun sliceEndBefore(id: String, beforeT: Long): Long?

    @Query("SELECT * FROM markers WHERE sessionId = :id AND t >= :fromT AND t < :toT ORDER BY t")
    suspend fun markersInRange(id: String, fromT: Long, toT: Long): List<MarkerEntity>

    // rilievi (mappa casa)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSurvey(s: SurveyEntity)

    @Query("SELECT * FROM surveys ORDER BY createdAt DESC")
    fun surveysFlow(): Flow<List<SurveyEntity>>

    @Query("SELECT * FROM surveys WHERE id = :id")
    suspend fun survey(id: String): SurveyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSurveyPoint(p: SurveyPointEntity)

    @Query("SELECT * FROM survey_points WHERE surveyId = :id ORDER BY t")
    fun surveyPointsFlow(id: String): Flow<List<SurveyPointEntity>>

    @Query("SELECT surveyId, COUNT(*) AS n FROM survey_points GROUP BY surveyId")
    fun surveyCountsFlow(): Flow<List<SurveyCount>>

    @Query("DELETE FROM survey_points WHERE id = :pointId")
    suspend fun deleteSurveyPoint(pointId: String)

    @Query("DELETE FROM survey_points WHERE surveyId = :id")
    suspend fun deleteSurveyPoints(id: String)

    @Query("DELETE FROM surveys WHERE id = :id")
    suspend fun deleteSurvey(id: String)

    // cancellazione sessione completa
    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun deleteSession(id: String)

    @Query("DELETE FROM samples WHERE sessionId = :id")
    suspend fun deleteSamples(id: String)

    @Query("DELETE FROM events WHERE sessionId = :id")
    suspend fun deleteEvents(id: String)

    @Query("DELETE FROM slices WHERE sessionId = :id")
    suspend fun deleteSlices(id: String)

    @Query("DELETE FROM markers WHERE sessionId = :id")
    suspend fun deleteMarkers(id: String)

    @Query("DELETE FROM clips WHERE sessionId = :id")
    suspend fun deleteClips(id: String)

    @Query("DELETE FROM impacts WHERE sessionId = :id")
    suspend fun deleteImpacts(id: String)
}

@Database(
    entities = [
        SessionEntity::class, SampleEntity::class, EventEntity::class,
        SliceEntity::class, MarkerEntity::class, ClipEntity::class,
        SurveyEntity::class, SurveyPointEntity::class, ImpactEntity::class,
    ],
    version = 6,
    exportSchema = false,
)
abstract class LfhDb : RoomDatabase() {
    abstract fun dao(): LfhDao

    companion object {
        // v1 → v2: tabelle dei rilievi (mappa casa). Migrazione additiva:
        // le sessioni registrate non si toccano.
        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `surveys` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`imagePath` TEXT, `cfgJson` TEXT NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `survey_points` (" +
                        "`id` TEXT NOT NULL, `surveyId` TEXT NOT NULL, `x` REAL NOT NULL, `y` REAL NOT NULL, " +
                        "`levelsJson` TEXT NOT NULL, `vibDb` REAL, `t` INTEGER NOT NULL, `dwellS` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_survey_points_surveyId` ON `survey_points` (`surveyId`)")
            }
        }

        // v2 → v3: tipo di evento (continuo/pulsante). Additiva.
        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `events` ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'steady'")
            }
        }

        internal val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN contextJson TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE sessions ADD COLUMN deviceJson TEXT NOT NULL DEFAULT '{}'")
            }
        }

        // v4 → v5: prominenza tonale sui campioni e metadati strutturati (periodicità) sugli eventi.
        internal val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE samples ADD COLUMN promJson TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE events ADD COLUMN metaJson TEXT NOT NULL DEFAULT '{}'")
            }
        }

        // v5 → v6: telemetria zero-WAV per impatti/passi (subDb, highDb, crestDb su samples + tabella impacts).
        internal val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE samples ADD COLUMN subDb REAL")
                db.execSQL("ALTER TABLE samples ADD COLUMN highDb REAL")
                db.execSQL("ALTER TABLE samples ADD COLUMN crestDb REAL")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `impacts` (" +
                        "`id` TEXT NOT NULL, `sessionId` TEXT NOT NULL, " +
                        "`startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, " +
                        "`category` TEXT NOT NULL, `confidencePct` INTEGER NOT NULL, `likelyExternal` INTEGER NOT NULL, " +
                        "`peakSubDb` REAL NOT NULL, `deltaSubDb` REAL NOT NULL, `deltaMidDb` REAL NOT NULL, `deltaHighDb` REAL NOT NULL, " +
                        "`slabDeltaDb` REAL NOT NULL, `slabRatioDb` REAL NOT NULL, " +
                        "`attackMs` INTEGER NOT NULL, `decayMs` INTEGER NOT NULL, " +
                        "`peakHz` REAL NOT NULL, `centroidHz` REAL NOT NULL, `tonalityDb` REAL NOT NULL, " +
                        "`flatness` REAL NOT NULL, `subEnergyPct` REAL NOT NULL, " +
                        "`stepCount` INTEGER NOT NULL, `cadenceHz` REAL, `stepIntervalMs` INTEGER, `stepJitterMs` INTEGER, `vibPeakDb` REAL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_impacts_sessionId` ON `impacts` (`sessionId`)")
            }
        }

        @Volatile private var instance: LfhDb? = null

        fun get(context: Context): LfhDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, LfhDb::class.java, "lfh.db")
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .build()
                    .also { instance = it }
            }
    }
}
