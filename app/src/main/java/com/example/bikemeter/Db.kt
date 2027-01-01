package com.example.bikemeter

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Locale

data class Trip(
    val id: Long = 0,
    val startedAt: Long = 0,
    val endedAt: Long? = null,      // null = active / checkpointed, not finished
    val km: Double = 0.0,
    val movingMs: Long = 0,
    val topSpeed: Double = 0.0      // km/h
) {
    val avg get() = if (movingMs > 0) km / (movingMs / 3_600_000.0) else 0.0
    val isActive get() = endedAt == null
}

data class Fill(
    val id: Long = 0,
    val odoKm: Double = 0.0,
    val litres: Double = 0.0,
    val createdAt: Long = 0
)

data class FillEntry(
    val fill: Fill,
    val kmPerLitre: Double?
)

class Db private constructor(context: Context) :
    SQLiteOpenHelper(context, "bike.db", null, DATABASE_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    companion object {
        private const val DATABASE_VERSION = 1
        private const val KEY_OFFSET = "odometer_offset_km"

        @Volatile
        private var instance: Db? = null

        fun getInstance(context: Context): Db =
            instance ?: synchronized(this) {
                instance ?: Db(context.applicationContext).also { instance = it }
            }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE trips(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "started_at INTEGER NOT NULL, ended_at INTEGER, " +
                "km REAL NOT NULL DEFAULT 0, moving_ms INTEGER NOT NULL DEFAULT 0, " +
                "top_speed REAL NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE fills(id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "odo_km REAL NOT NULL, litres REAL NOT NULL, created_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    // Never leave this empty again: bump DATABASE_VERSION and add one branch
    // per version step, e.g. for v2: if (old < 2) db.execSQL("ALTER TABLE ...").
    // Test the upgrade path with a v1 database before shipping a v2.
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        check(new > old) { "Database version must increase" }
    }

    // ---- active trip lifecycle -------------------------------------------------

    /** Returns the unfinished trip if one exists, otherwise creates a new one. */
    @Synchronized
    fun getOrCreateActiveTrip(): Trip {
        activeTrip()?.let { return it }
        val now = System.currentTimeMillis()
        val id = writableDatabase.insert("trips", null, ContentValues().apply {
            put("started_at", now)
            put("km", 0.0)
            put("moving_ms", 0L)
            put("top_speed", 0.0)
        })
        return Trip(id = id, startedAt = now)
    }

    fun activeTrip(): Trip? =
        readableDatabase.rawQuery(
            "SELECT id, started_at, ended_at, km, moving_ms, top_speed " +
                "FROM trips WHERE ended_at IS NULL ORDER BY id DESC LIMIT 1", null
        ).use { if (it.moveToFirst()) it.toTrip() else null }

    @Synchronized
    fun checkpointTrip(id: Long, km: Double, movingMs: Long, topSpeed: Double) {
        writableDatabase.update("trips", ContentValues().apply {
            put("km", km); put("moving_ms", movingMs); put("top_speed", topSpeed)
        }, "id = ? AND ended_at IS NULL", arrayOf(id.toString()))
    }

    @Synchronized
    fun finishTrip(id: Long, km: Double, movingMs: Long, topSpeed: Double) {
        writableDatabase.update("trips", ContentValues().apply {
            put("km", km); put("moving_ms", movingMs); put("top_speed", topSpeed)
            put("ended_at", System.currentTimeMillis())
        }, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun discardTrip(id: Long) =
        writableDatabase.delete("trips", "id = ?", arrayOf(id.toString()))

    @Synchronized
    fun deleteTrip(id: Long) =
        writableDatabase.delete("trips", "id = ?", arrayOf(id.toString()))

    fun recentTrips(limit: Int = 10): List<Trip> =
        readableDatabase.rawQuery(
            "SELECT id, started_at, ended_at, km, moving_ms, top_speed " +
                "FROM trips WHERE ended_at IS NOT NULL ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { buildList { while (it.moveToNext()) add(it.toTrip()) } }

    /** Distance from finished trips only — the active trip is added by the UI exactly once. */
    fun finishedKm(): Double =
        readableDatabase.rawQuery(
            "SELECT IFNULL(SUM(km), 0) FROM trips WHERE ended_at IS NOT NULL", null
        ).use { it.moveToFirst(); it.getDouble(0) }

    // ---- odometer offset --------------------------------------------------------

    fun offsetKm(): Double =
        readableDatabase.rawQuery(
            "SELECT value FROM settings WHERE key = ?", arrayOf(KEY_OFFSET)
        ).use { if (it.moveToFirst()) it.getString(0).toDoubleOrNull() ?: 0.0 else 0.0 }

    @Synchronized
    fun setOffsetKm(value: Double) {
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply {
            put("key", KEY_OFFSET); put("value", value.toString())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---- fuel fills / mileage ---------------------------------------------------

    @Synchronized
    fun addFill(odoKm: Double, litres: Double): Long {
        require(odoKm > 0 && litres > 0) { "Invalid fill" }
        return writableDatabase.insert("fills", null, ContentValues().apply {
            put("odo_km", odoKm)
            put("litres", litres)
            put("created_at", System.currentTimeMillis())
        })
    }

    @Synchronized
    fun deleteFill(id: Long) =
        writableDatabase.delete("fills", "id = ?", arrayOf(id.toString()))

    fun recentFills(limit: Int = 5): List<Fill> =
        readableDatabase.rawQuery(
            "SELECT id, odo_km, litres, created_at FROM fills ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { buildList { while (it.moveToNext()) add(it.toFill()) } }

    fun recentFillsWithMileage(limit: Int = 10): List<FillEntry> {
        val fills = recentFills(limit + 1)
        return fills.take(limit).mapIndexed { index, fill ->
            val prev = fills.getOrNull(index + 1)
            val kmPerL = if (prev != null && fill.litres > 0) {
                val diff = fill.odoKm - prev.odoKm
                if (diff > 0) diff / fill.litres else null
            } else null
            FillEntry(fill = fill, kmPerLitre = kmPerL)
        }
    }

    // km per litre between the last two full tanks; null if data is unusable
    fun mileage(): Double? =
        readableDatabase.rawQuery(
            "SELECT odo_km, litres FROM fills ORDER BY id DESC LIMIT 2", null
        ).use {
            if (it.count < 2) return null
            it.moveToFirst()
            val odo = it.getDouble(0)
            val litres = it.getDouble(1)
            it.moveToNext()
            val diff = odo - it.getDouble(0)
            if (litres <= 0 || diff <= 0) null else diff / litres
        }

    // ---- CSV export (backup) ----------------------------------------------------

    fun exportTripsCsv(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("started_at,ended_at,km,moving_minutes,avg_kmh,top_kmh\n")
        readableDatabase.rawQuery(
            "SELECT started_at, ended_at, km, moving_ms, top_speed FROM trips ORDER BY id", null
        ).use {
            while (it.moveToNext()) {
                val km = it.getDouble(2)
                val movingMs = it.getLong(3)
                val avg = if (movingMs > 0) km / (movingMs / 3_600_000.0) else 0.0
                val ended = if (it.isNull(1)) 0L else it.getLong(1)
                sb.append(fmt.format(it.getLong(0))).append(',')
                    .append(if (ended > 0) fmt.format(ended) else "").append(',')
                    .append("%.3f".format(Locale.US, km)).append(',')
                    .append(movingMs / 60_000).append(',')
                    .append("%.1f".format(Locale.US, avg)).append(',')
                    .append("%.1f".format(Locale.US, it.getDouble(4))).append('\n')
            }
        }
        return sb.toString()
    }

    fun exportFillsCsv(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("created_at,odo_km,litres\n")
        readableDatabase.rawQuery(
            "SELECT created_at, odo_km, litres FROM fills ORDER BY id", null
        ).use {
            while (it.moveToNext()) {
                sb.append(fmt.format(it.getLong(0))).append(',')
                    .append("%.3f".format(Locale.US, it.getDouble(1))).append(',')
                    .append("%.3f".format(Locale.US, it.getDouble(2))).append('\n')
            }
        }
        return sb.toString()
    }

    private fun android.database.Cursor.toTrip() = Trip(
        id = getLong(0), startedAt = getLong(1),
        endedAt = getLong(2).takeIf { !isNull(2) },
        km = getDouble(3), movingMs = getLong(4), topSpeed = getDouble(5)
    )

    private fun android.database.Cursor.toFill() = Fill(
        id = getLong(0), odoKm = getDouble(1), litres = getDouble(2), createdAt = getLong(3)
    )
}
