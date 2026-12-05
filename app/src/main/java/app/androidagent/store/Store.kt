package app.androidagent.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** On-device store for long-term memory and the action reliability log. */
class Store private constructor(context: Context) :
    SQLiteOpenHelper(context, "agent.db", null, 3) {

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
        createNotifications(db)
        createRoutes(db)
        db.execSQL(
            """CREATE TABLE task_log(
                id TEXT PRIMARY KEY,
                request TEXT NOT NULL,
                outcome TEXT,
                user_rating INTEGER,
                created_at INTEGER NOT NULL)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createNotifications(db)
        if (oldVersion < 3) createRoutes(db)
    }

    private fun createRoutes(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS routes(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                request TEXT NOT NULL,
                package TEXT NOT NULL,
                app TEXT NOT NULL,
                steps TEXT NOT NULL,
                params TEXT NOT NULL,
                ok INTEGER NOT NULL DEFAULT 0,
                fail INTEGER NOT NULL DEFAULT 0,
                last_used INTEGER NOT NULL,
                created_at INTEGER NOT NULL)"""
        )
    }

    /** A recorded screen flow, replayed without a model call per step. [steps] and [params] are JSON arrays. */
    data class RouteRow(
        val id: Long, val request: String, val pkg: String, val app: String, val steps: String, val params: String,
        val ok: Int, val fail: Int, val lastUsed: Long,
    )

    fun addRoute(request: String, pkg: String, app: String, steps: String, params: String): Long {
        val now = System.currentTimeMillis()
        return writableDatabase.insert("routes", null, ContentValues().apply {
            put("request", request); put("package", pkg); put("app", app); put("steps", steps); put("params", params)
            put("ok", 1); put("last_used", now); put("created_at", now)
        })
    }

    fun routes(limit: Int = 50): List<RouteRow> =
        readableDatabase.query("routes", arrayOf("id", "request", "package", "app", "steps", "params", "ok", "fail", "last_used"),
            null, null, null, null, "last_used DESC", limit.toString()).use { c ->
            val out = mutableListOf<RouteRow>()
            while (c.moveToNext()) out += RouteRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                c.getString(5), c.getInt(6), c.getInt(7), c.getLong(8))
            out
        }

    fun route(id: Long): RouteRow? = routes(500).firstOrNull { it.id == id }

    fun recordRouteRun(id: Long, worked: Boolean) {
        writableDatabase.execSQL(
            "UPDATE routes SET ${if (worked) "ok = ok + 1" else "fail = fail + 1"}, last_used = ? WHERE id = ?",
            arrayOf(System.currentTimeMillis(), id))
    }

    fun deleteRoute(id: Long) {
        writableDatabase.delete("routes", "id = ?", arrayOf(id.toString()))
    }

    private fun createNotifications(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS notification_log(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                key TEXT NOT NULL,
                package TEXT NOT NULL,
                app TEXT NOT NULL,
                title TEXT NOT NULL,
                text TEXT NOT NULL,
                can_reply INTEGER NOT NULL,
                posted_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notif_time ON notification_log(posted_at)")
    }

    data class NotificationRow(
        val id: Long, val key: String, val pkg: String, val app: String, val title: String,
        val text: String, val canReply: Boolean, val postedAt: Long,
    )

    fun addNotification(key: String, pkg: String, app: String, title: String, text: String, canReply: Boolean, postedAt: Long) {
        val db = writableDatabase
        // Messaging apps repost the same conversation notification as it grows; keep one row per message text.
        db.delete("notification_log", "key = ? AND text = ?", arrayOf(key, text))
        db.insert("notification_log", null, ContentValues().apply {
            put("key", key); put("package", pkg); put("app", app); put("title", title); put("text", text)
            put("can_reply", if (canReply) 1 else 0); put("posted_at", postedAt)
        })
        db.delete("notification_log", "posted_at < ?", arrayOf((System.currentTimeMillis() - RETENTION_MS).toString()))
    }

    fun notifications(app: String?, query: String?, sinceMs: Long, limit: Int = 40): List<NotificationRow> {
        val where = mutableListOf("posted_at >= ?")
        val args = mutableListOf(sinceMs.toString())
        app?.let { where += "(lower(app) LIKE ? OR lower(package) LIKE ?)"; args += "%${it.lowercase()}%"; args += "%${it.lowercase()}%" }
        query?.let { where += "(lower(title) LIKE ? OR lower(text) LIKE ?)"; args += "%${it.lowercase()}%"; args += "%${it.lowercase()}%" }
        readableDatabase.query("notification_log", null, where.joinToString(" AND "), args.toTypedArray(),
            null, null, "posted_at DESC", limit.toString()).use { c ->
            val out = mutableListOf<NotificationRow>()
            while (c.moveToNext()) out += NotificationRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                c.getString(4), c.getString(5), c.getInt(6) == 1, c.getLong(7))
            return out
        }
    }

    fun notificationByKey(key: String): NotificationRow? =
        readableDatabase.query("notification_log", null, "key = ?", arrayOf(key), null, null, "posted_at DESC", "1").use { c ->
            if (c.moveToFirst()) NotificationRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                c.getString(4), c.getString(5), c.getInt(6) == 1, c.getLong(7)) else null
        }

    fun clearNotifications() {
        writableDatabase.delete("notification_log", null, null)
    }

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
        /** Notifications are kept for 7 days, on this phone only. */
        const val RETENTION_MS = 7L * 24 * 3600 * 1000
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
 * DECLINED: the user said no on the confirmation card, so it wasn't attempted.
 */
enum class ActionStatus { DISPATCHED, VERIFIED, FAILED, DECLINED }
