package com.nasahacker.convertit.nativecore

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class HistoryEntry(
    val id: String,
    val inputName: String,
    val outputUri: String?,
    val format: String,
    val sampleRate: Int?,
    val bitDepth: Int?,
    val bitrateKbps: Int?,
    val channels: Int?,
    val sizeBytes: Long?,
    val elapsedMs: Long,
    val finishedAt: Long,
    val status: String,
    val error: String? = null
)

/** Local history only. Invoke database operations on an IO worker. */
class ConversionHistory(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "conversion-history.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE history (
            id TEXT PRIMARY KEY NOT NULL, input_name TEXT NOT NULL,
            output_uri TEXT, format TEXT NOT NULL, sample_rate INTEGER,
            bit_depth INTEGER, bitrate INTEGER, channels INTEGER,
            size_bytes INTEGER, elapsed_ms INTEGER NOT NULL,
            finished_at INTEGER NOT NULL, status TEXT NOT NULL, error TEXT
        )""")
        db.execSQL("CREATE INDEX history_finished ON history(finished_at DESC, id DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw IllegalStateException("Missing history migration")
    }

    fun save(entry: HistoryEntry) {
        require(entry.status in setOf("completed", "failed", "cancelled"))
        require(entry.elapsedMs >= 0)
        require(entry.status != "completed" || !entry.outputUri.isNullOrBlank())
        val values = ContentValues().apply {
            put("id", entry.id)
            put("input_name", entry.inputName)
            put("output_uri", entry.outputUri)
            put("format", entry.format)
            put("sample_rate", entry.sampleRate)
            put("bit_depth", entry.bitDepth)
            put("bitrate", entry.bitrateKbps)
            put("channels", entry.channels)
            put("size_bytes", entry.sizeBytes)
            put("elapsed_ms", entry.elapsedMs)
            put("finished_at", entry.finishedAt)
            put("status", entry.status)
            put("error", entry.error)
        }
        writableDatabase.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            .also { check(it != -1L) { "Cannot save conversion history" } }
    }

    fun recent(limit: Int = 50, offset: Int = 0): List<HistoryEntry> {
        require(offset >= 0)
        return readableDatabase.query("history", null, null, null, null, null,
            "finished_at DESC, id DESC", "${limit.coerceIn(1, 200)} OFFSET $offset").use { c ->
            val result = mutableListOf<HistoryEntry>()
            fun index(name: String) = c.getColumnIndexOrThrow(name)
            fun str(name: String): String? = c.getString(index(name))
            fun int(name: String): Int? = index(name).let { if (c.isNull(it)) null else c.getInt(it) }
            fun long(name: String): Long? = index(name).let { if (c.isNull(it)) null else c.getLong(it) }
            while (c.moveToNext()) result.add(HistoryEntry(
                str("id")!!, str("input_name")!!, str("output_uri"), str("format")!!,
                int("sample_rate"), int("bit_depth"), int("bitrate"), int("channels"),
                long("size_bytes"), long("elapsed_ms")!!, long("finished_at")!!,
                str("status")!!, str("error")
            ))
            result
        }
    }

    /** Remove history records only; never delete exported audio. */
    fun remove(id: String): Boolean =
        writableDatabase.delete("history", "id = ?", arrayOf(id)) > 0

    fun clear(): Int = writableDatabase.delete("history", null, null)
}
