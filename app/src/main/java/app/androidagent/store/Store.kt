package app.androidagent.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** On-device store for long-term memory and the action reliability log. */
class Store private constructor(context: Context) :
    SQLiteOpenHelper(context, "agent.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE memory(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                text TEXT NOT NULL,
                source TEXT NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE action_log(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL,
                tool TEXT NOT NULL,
                args TEXT NOT NULL,
                status TEXT NOT NULL,
                detail TEXT NOT NULL,
                duration_ms INTEGER NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE task_log(
                id TEXT PRIMARY KEY,
                request TEXT NOT NULL,
                outcome TEXT,
                user_rating INTEGER,
                created_at INTEGER NOT NULL)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    data class Memory(val id: Long, val text: String, val source: String, val createdAt: Long)

    fun addMemory(text: String, source: String): Long = writableDatabase.insert(
        "memory", null,
        ContentValues().apply {
            put("text", text)
            put("source", source)
            put("created_at", System.currentTimeMillis())
        }
    )

    fun deleteMemory(id: Long) {
        writableDatabase.delete("memory", "id = ?", arrayOf(id.toString()))
    }

    fun memories(query: String? = null, limit: Int = 200): List<Memory> {
        val words = query?.lowercase()?.split(Regex("\\W+"))?.filter { it.length > 2 }.orEmpty()
        val where = if (words.isEmpty()) null else words.joinToString(" OR ") { "lower(text) LIKE ?" }
        val args = if (words.isEmpty()) null else words.map { "%$it%" }.toTypedArray()
        readableDatabase.query("memory", null, where, args, null, null, "created_at DESC", limit.toString())
            .use { c ->
                val out = mutableListOf<Memory>()
                while (c.moveToNext()) {
                    out += Memory(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3))
                }
                return out
            }
    }

    fun startTask(id: String, request: String) {
        writableDatabase.insert("task_log", null, ContentValues().apply {
            put("id", id)
            put("request", request)
            put("created_at", System.currentTimeMillis())
        })
    }

    fun finishTask(id: String, outcome: String) {
        writableDatabase.update("task_log", ContentValues().apply { put("outcome", outcome) },
            "id = ?", arrayOf(id))
    }

    fun rateTask(id: String, worked: Boolean) {
        writableDatabase.update("task_log", ContentValues().apply { put("user_rating", if (worked) 1 else 0) },
            "id = ?", arrayOf(id))
    }

    fun logAction(taskId: String, tool: String, args: String, status: ActionStatus, detail: String, durationMs: Long) {
        writableDatabase.insert("action_log", null, ContentValues().apply {
            put("task_id", taskId)
            put("tool", tool)
            put("args", args.take(2000))
            put("status", status.name)
            put("detail", detail.take(2000))
            put("duration_ms", durationMs)
            put("created_at", System.currentTimeMillis())
        })
    }

    data class ToolStats(
        val tool: String, val total: Int, val verified: Int, val dispatched: Int,
        val failed: Int, val avgMs: Long,
    )

    fun toolStats(): List<ToolStats> =
        readableDatabase.rawQuery(
            """SELECT tool, COUNT(*),
                SUM(status = 'VERIFIED'), SUM(status = 'DISPATCHED'), SUM(status = 'FAILED'),
                AVG(duration_ms)
               FROM action_log GROUP BY tool ORDER BY COUNT(*) DESC""", null
        ).use { c ->
            val out = mutableListOf<ToolStats>()
            while (c.moveToNext()) {
                out += ToolStats(c.getString(0), c.getInt(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5))
            }
            out
        }

    data class TaskStats(val total: Int, val rated: Int, val worked: Int)

    fun taskStats(): TaskStats =
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COUNT(user_rating), SUM(user_rating = 1) FROM task_log", null
        ).use { c ->
            c.moveToFirst()
            TaskStats(c.getInt(0), c.getInt(1), c.getInt(2))
        }

    data class ActionRow(val tool: String, val status: String, val detail: String, val createdAt: Long)

    fun recentActions(limit: Int = 50): List<ActionRow> =
        readableDatabase.query("action_log", arrayOf("tool", "status", "detail", "created_at"),
            null, null, null, null, "id DESC", limit.toString()).use { c ->
            val out = mutableListOf<ActionRow>()
            while (c.moveToNext()) out += ActionRow(c.getString(0), c.getString(1), c.getString(2), c.getLong(3))
            out
        }

    companion object {
        @Volatile private var instance: Store? = null
        fun get(context: Context): Store =
            instance ?: synchronized(this) {
                instance ?: Store(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * DISPATCHED: Android accepted the action (intent started, gesture performed).
 * VERIFIED: a post-check confirmed the effect.
 * FAILED: the action could not be performed.
 */
enum class ActionStatus { DISPATCHED, VERIFIED, FAILED }
