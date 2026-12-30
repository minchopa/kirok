package io.github.stopthinkingman.kirok.data.backup

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.stopthinkingman.kirok.data.db.AppDatabase
import io.github.stopthinkingman.kirok.data.db.LargeText

/** One row as column → SQLite value (Long, Double, String, ByteArray or null). */
typealias SqlRow = Map<String, Any?>

/**
 * The few raw SQL operations the backup needs. The app runs them on Room's connection ([RoomBackupSql]); the JVM
 * tests run the very same statements on a real SQLite engine (sqlite-jdbc), so export → restore, the single restore
 * transaction, FTS rebuild and the change-mark triggers are tested against SQLite itself, not a fake.
 */
interface BackupSql {
    fun query(sql: String, args: List<Any?> = emptyList()): List<SqlRow>
    fun exec(sql: String, args: List<Any?> = emptyList())
    /** Plain INSERT (no conflict clause). Returns the new rowid, or -1 when no row was written (DbGuards RAISE(IGNORE)). */
    fun insert(table: String, values: SqlRow): Long
    /** Runs [block] in one transaction; an exception rolls everything back. Nested calls join the outer one. */
    fun <T> tx(block: () -> T): T
}

fun BackupSql.long(sql: String, args: List<Any?> = emptyList()): Long? =
    query(sql, args).firstOrNull()?.values?.firstOrNull()?.let { (it as? Number)?.toLong() ?: it.toString().toLongOrNull() }

fun BackupSql.string(sql: String, args: List<Any?> = emptyList()): String? =
    query(sql, args).firstOrNull()?.values?.firstOrNull()?.toString()

/** A large text column of one recording, in parts: the whole value may not fit one CursorWindow. Null: null or no row. */
fun BackupSql.largeText(recordingId: Long, column: String): String? = LargeText.join { from, length ->
    query("SELECT substr(`$column`, ?, ?) AS p FROM recordings WHERE id = ?", listOf(from, length, recordingId)).firstOrNull()?.get("p") as? String
}

/** Room's own connection, so Room's invalidation tracker sees restore writes after the transaction ends. */
class RoomBackupSql(private val db: AppDatabase) : BackupSql {
    private val w get() = db.openHelper.writableDatabase

    override fun query(sql: String, args: List<Any?>): List<SqlRow> =
        w.query(SimpleSQLiteQuery(sql, args.toTypedArray())).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val row = LinkedHashMap<String, Any?>(c.columnCount)
                    for (i in 0 until c.columnCount) {
                        row[c.getColumnName(i)] = when (c.getType(i)) {
                            android.database.Cursor.FIELD_TYPE_NULL -> null
                            android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                            android.database.Cursor.FIELD_TYPE_BLOB -> c.getBlob(i)
                            else -> c.getString(i)
                        }
                    }
                    add(row)
                }
            }
        }

    override fun exec(sql: String, args: List<Any?>) {
        if (args.isEmpty()) w.execSQL(sql) else w.execSQL(sql, args.toTypedArray())
    }

    override fun insert(table: String, values: SqlRow): Long {
        val cv = ContentValues(values.size)
        for ((k, v) in values) when (v) {
            null -> cv.putNull(k)
            is Long -> cv.put(k, v)
            is Int -> cv.put(k, v)
            is Double -> cv.put(k, v)
            is Boolean -> cv.put(k, if (v) 1 else 0)
            is ByteArray -> cv.put(k, v)
            else -> cv.put(k, v.toString())
        }
        return w.insert(table, SQLiteDatabase.CONFLICT_NONE, cv)
    }

    override fun <T> tx(block: () -> T): T = db.runInTransaction<T> { block() }
}
