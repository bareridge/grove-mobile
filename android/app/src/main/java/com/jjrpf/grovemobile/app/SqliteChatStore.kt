package com.jjrpf.grovemobile.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * [ChatStore] on the phone's own SQLite (Android's, no library). Two tables:
 * `threads`, one row per (bridge, pane) with the transcript as one JSON blob, and `outbox`, one
 * row per unsent prompt. The policy is [ChatCache]'s and [Outbox]'s; this only reads and writes rows.
 */
class SqliteChatStore(context: Context) : SQLiteOpenHelper(context, "chat-cache.db", null, 1), ChatStore {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE threads (bridge TEXT NOT NULL, pane TEXT NOT NULL, workspace_id TEXT, workspace TEXT, name TEXT, agent TEXT, tab TEXT, grove TEXT,
               saved_at INTEGER NOT NULL, bytes INTEGER NOT NULL, blob TEXT NOT NULL, PRIMARY KEY (bridge, pane))""",
        )
        db.execSQL(
            """CREATE TABLE outbox (key TEXT PRIMARY KEY, bridge TEXT NOT NULL, pane TEXT NOT NULL, text TEXT NOT NULL, clear INTEGER NOT NULL,
               seq INTEGER NOT NULL, workspace TEXT, error TEXT)""",
        )
    }

    // Version 1 is the first. A later schema migrates here; a cache may also simply be dropped, but never the outbox.
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    override fun threads(): List<ThreadInfo> =
        readableDatabase.query("threads", arrayOf("bridge", "pane", "workspace_id", "workspace", "name", "agent", "tab", "grove", "saved_at", "bytes"), null, null, null, null, null).use { c ->
            buildList {
                while (c.moveToNext()) add(ThreadInfo(c.getString(0), c.getString(1), c.getString(2).orEmpty(), c.getString(3).orEmpty(), c.getString(4).orEmpty(), c.getString(5).orEmpty(), c.getString(6).orEmpty(), c.getString(7).orEmpty(), c.getLong(8), c.getLong(9)))
            }
        }

    override fun load(bridge: String, pane: String): String? =
        readableDatabase.query("threads", arrayOf("blob"), "bridge = ? AND pane = ?", arrayOf(bridge, pane), null, null, null).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    override fun save(info: ThreadInfo, blob: String) {
        writableDatabase.insertWithOnConflict("threads", null, ContentValues().apply {
            put("bridge", info.bridge); put("pane", info.pane); put("workspace_id", info.workspaceId); put("workspace", info.workspace)
            put("name", info.name); put("agent", info.agent); put("tab", info.tab); put("grove", info.grove)
            put("saved_at", info.savedAt); put("bytes", info.bytes); put("blob", blob)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun delete(bridge: String, pane: String) {
        writableDatabase.delete("threads", "bridge = ? AND pane = ?", arrayOf(bridge, pane))
    }

    override fun outbox(): List<OutboxEntry> =
        readableDatabase.query("outbox", arrayOf("key", "bridge", "pane", "text", "clear", "seq", "workspace", "error"), null, null, null, null, "seq").use { c ->
            buildList {
                while (c.moveToNext()) add(OutboxEntry(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0, c.getLong(5), c.getString(6).orEmpty(), c.getString(7).orEmpty()))
            }
        }

    override fun putOutbox(e: OutboxEntry) {
        writableDatabase.insertWithOnConflict("outbox", null, ContentValues().apply {
            put("key", e.key); put("bridge", e.bridge); put("pane", e.pane); put("text", e.text); put("clear", if (e.clear) 1 else 0)
            put("seq", e.seq); put("workspace", e.workspace); put("error", e.error)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun deleteOutbox(key: String) {
        writableDatabase.delete("outbox", "key = ?", arrayOf(key))
    }
}
