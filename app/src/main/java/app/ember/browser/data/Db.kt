package app.ember.browser.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Entry(
    val id: Long,
    val url: String,
    val title: String,
    val time: Long,
    val parent: String? = null,
    val visits: Int = 1,
    val spaceId: String = app.ember.browser.Spaces.DEFAULT_ID,
)

data class ExtRow(
    val id: String,
    val kind: String,
    val name: String,
    val version: String,
    val description: String,
    val sourceUrl: String?,
    val enabled: Boolean,
    val incognito: Boolean,
    val manifestJson: String,
    val entryPath: String,
    val installedAt: Long,
    val updatedAt: Long,
)

/** History, bookmarks, and installed extensions in one small SQLite database. */
object Db {
    private lateinit var h: Helper

    fun init(c: Context) {
        h = Helper(c)
    }

    private class Helper(c: Context) : SQLiteOpenHelper(c, "ember.db", null, 4) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.setForeignKeyConstraintsEnabled(true)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY, url TEXT UNIQUE NOT NULL, title TEXT, visits INTEGER DEFAULT 1, last INTEGER, parent TEXT, space_id TEXT NOT NULL DEFAULT 'default')")
            db.execSQL("CREATE INDEX history_last ON history(last)")
            db.execSQL("CREATE INDEX IF NOT EXISTS history_space_last ON history(space_id, last)")
            db.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT, folder TEXT DEFAULT '', created INTEGER)")
            createExtTables(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
            // v2: the page each visit was reached from (History's tree)
            if (o < 2) db.execSQL("ALTER TABLE history ADD COLUMN parent TEXT")
            // v3: installed extensions + key/value storage (userscripts and userstyles; legacy webext rows preserved on disk)
            if (o < 3) createExtTables(db)
            // v4: tag history entries with their Space ID (default = 'default')
            if (o < 4) {
                db.execSQL("ALTER TABLE history ADD COLUMN space_id TEXT NOT NULL DEFAULT 'default'")
                db.execSQL("CREATE INDEX IF NOT EXISTS history_space_last ON history(space_id, last)")
            }
        }

        private fun createExtTables(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS extensions(" +
                    "id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL, " +
                    "version TEXT NOT NULL DEFAULT '', description TEXT NOT NULL DEFAULT '', " +
                    "source_url TEXT, enabled INTEGER NOT NULL DEFAULT 1, incognito INTEGER NOT NULL DEFAULT 0, " +
                    "manifest_json TEXT NOT NULL, entry_path TEXT NOT NULL, installed_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS ext_storage(" +
                    "ext_id TEXT NOT NULL, k TEXT NOT NULL, v TEXT NOT NULL, " +
                    "PRIMARY KEY(ext_id, k), FOREIGN KEY(ext_id) REFERENCES extensions(id) ON DELETE CASCADE)"
            )
        }
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    // ---------- history ----------
    /** [setParent] false = keep the page's place in the tree (back/forward); [parent] null = a new root. */
    fun addVisit(
        url: String,
        title: String?,
        parent: String? = null,
        setParent: Boolean = false,
        spaceId: String = app.ember.browser.Spaces.DEFAULT_ID,
    ) {
        if (!isHttpUrl(url)) return
        val now = System.currentTimeMillis()
        val db = h.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply {
                put("title", title ?: url); put("last", now)
                // history.url is UNIQUE: a revisit tags the row with its most recent Space.
                put("space_id", spaceId)
                if (setParent) { if (parent != null && parent != url) put("parent", parent) else putNull("parent") }
            }
            val n = db.update("history", cv, "url=?", arrayOf(url))
            if (n == 0) {
                cv.put("url", url); cv.put("visits", 1)
                // conflict-safe: a racing addVisit for the same url must not crash on the UNIQUE constraint
                if (db.insertWithOnConflict("history", null, cv, SQLiteDatabase.CONFLICT_IGNORE) == -1L) {
                    cv.remove("url"); cv.remove("visits")
                    db.update("history", cv, "url=?", arrayOf(url))
                    db.execSQL("UPDATE history SET visits=visits+1 WHERE url=?", arrayOf(url))
                }
            } else {
                db.execSQL("UPDATE history SET visits=visits+1 WHERE url=?", arrayOf(url))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Reassign history rows from a deleted Space back to `'default'`. */
    fun remapHistorySpace(fromSpaceId: String, toSpaceId: String = app.ember.browser.Spaces.DEFAULT_ID) {
        h.writableDatabase.update(
            "history",
            ContentValues().apply { put("space_id", toSpaceId) },
            "space_id=?",
            arrayOf(fromSpaceId),
        )
    }

    fun updateTitle(url: String, title: String) {
        h.writableDatabase.update("history", ContentValues().apply { put("title", title) }, "url=?", arrayOf(url))
    }

    /** A LIKE pattern matching the search text literally: %, _ and \ are not wildcards. */
    private fun likeArg(s: String) = "%" + s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    fun history(filter: String = "", limit: Int = 500, spaceId: String? = null, offset: Int = 0): List<Entry> {
        val like = likeArg(filter)
        val safeLimit = limit.coerceAtLeast(1)
        val safeOffset = offset.coerceAtLeast(0)
        return if (spaceId == null) {
            query(
                "SELECT id,url,title,last,parent,visits,space_id FROM history WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' ORDER BY last DESC LIMIT $safeLimit OFFSET $safeOffset",
                arrayOf(like),
            )
        } else {
            query(
                "SELECT id,url,title,last,parent,visits,space_id FROM history WHERE space_id=?2 AND (url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\') ORDER BY last DESC LIMIT $safeLimit OFFSET $safeOffset",
                arrayOf(like, spaceId),
            )
        }
    }

    fun deleteHistory(id: Long) = h.writableDatabase.delete("history", "id=?", arrayOf(id.toString()))
    fun clearHistory() = h.writableDatabase.delete("history", null, null)

    /** Delete history rows matching the active search [filter] and/or [spaceId]. */
    fun clearHistoryFiltered(filter: String = "", spaceId: String? = null): Int {
        if (filter.isBlank() && spaceId == null) return clearHistory()
        val like = likeArg(filter)
        return if (spaceId == null) {
            h.writableDatabase.delete("history", "url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\'", arrayOf(like))
        } else if (filter.isBlank()) {
            h.writableDatabase.delete("history", "space_id=?", arrayOf(spaceId))
        } else {
            h.writableDatabase.delete(
                "history",
                "space_id=?2 AND (url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\')",
                arrayOf(like, spaceId),
            )
        }
    }

    // ---------- bookmarks ----------
    fun bookmarks(filter: String = ""): List<Entry> = query(
        "SELECT id,url,title,created FROM bookmarks WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' ORDER BY title COLLATE NOCASE",
        likeArg(filter),
    )

    // The menu asks this on the main thread at every open; a SQLite query
    // there is pure UI lag. Keep the bookmarked URLs in memory (loaded once,
    // kept in step by every write below) so the check is a set lookup.
    @Volatile private var bookmarkUrls: MutableSet<String>? = null
    private fun bookmarkUrlSet(): MutableSet<String> {
        bookmarkUrls?.let { return it }
        synchronized(this) {
            bookmarkUrls?.let { return it }
            val s = HashSet<String>()
            h.readableDatabase.rawQuery("SELECT url FROM bookmarks", null).use { c ->
                while (c.moveToNext()) c.getString(0)?.let { s.add(it) }
            }
            bookmarkUrls = s
            return s
        }
    }

    fun isBookmarked(url: String): Boolean = url in bookmarkUrlSet()

    fun addBookmark(url: String, title: String) {
        if (isBookmarked(url)) return
        h.writableDatabase.insert("bookmarks", null, ContentValues().apply {
            put("url", url); put("title", title); put("created", System.currentTimeMillis())
        })
        bookmarkUrls?.add(url)
    }

    fun removeBookmark(url: String): Int {
        val n = h.writableDatabase.delete("bookmarks", "url=?", arrayOf(url))
        bookmarkUrls?.remove(url)
        return n
    }

    fun deleteBookmark(id: Long): Int {
        val cached = bookmarkUrls
        val url = if (cached == null) null else h.readableDatabase
            .rawQuery("SELECT url FROM bookmarks WHERE id=?", arrayOf(id.toString()))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        val n = h.writableDatabase.delete("bookmarks", "id=?", arrayOf(id.toString()))
        if (url != null) cached?.remove(url)
        return n
    }

    fun renameBookmark(id: Long, title: String, url: String) {
        if (!isHttpUrl(url)) return
        val cached = bookmarkUrls
        val old = if (cached == null) null else h.readableDatabase
            .rawQuery("SELECT url FROM bookmarks WHERE id=?", arrayOf(id.toString()))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        h.writableDatabase.update("bookmarks", ContentValues().apply { put("title", title); put("url", url) }, "id=?", arrayOf(id.toString()))
        if (cached != null) { if (old != null) cached.remove(old); cached.add(url) }
    }

    /** Suggestions for the address bar: bookmarks first, then most visited history. */
    fun suggest(q: String, limit: Int = 5): List<Entry> {
        if (q.isBlank()) return emptyList()
        val like = likeArg(q)
        val b = query("SELECT id,url,title,created FROM bookmarks WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' LIMIT $limit", like)
        val hh = query(
            "SELECT id,url,title,last FROM history WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' ORDER BY visits DESC, last DESC LIMIT $limit",
            like,
        )
        return (b + hh).distinctBy { it.url }.take(limit)
    }

    /** Netscape bookmark HTML (what Chrome / Firefox / Via export and import). */
    fun exportBookmarksHtml(): String = buildString {
        append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
        append("<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n")
        for (e in bookmarks()) {
            append("    <DT><A HREF=\"").append(esc(e.url)).append("\" ADD_DATE=\"").append(e.time / 1000).append("\">")
                .append(esc(e.title)).append("</A>\n")
        }
        append("</DL><p>\n")
    }

    fun importBookmarksHtml(html: String): Int {
        val re = Regex("<A[^>]*HREF=\"([^\"]+)\"[^>]*>(.*?)</A>", RegexOption.IGNORE_CASE)
        var n = 0
        val db = h.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (m in re.findAll(html)) {
                val url = unesc(m.groupValues[1])
                if (!isHttpUrl(url) || isBookmarked(url)) continue
                addBookmark(url, unesc(m.groupValues[2]).ifBlank { url }); n++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    // ---------- extensions ----------

    private fun rowToExt(c: android.database.Cursor) = ExtRow(
        id = c.getString(0), kind = c.getString(1), name = c.getString(2),
        version = c.getString(3) ?: "", description = c.getString(4) ?: "",
        sourceUrl = c.getString(5), enabled = c.getInt(6) != 0, incognito = c.getInt(7) != 0,
        manifestJson = c.getString(8), entryPath = c.getString(9),
        installedAt = c.getLong(10), updatedAt = c.getLong(11),
    )

    fun extensions(): List<ExtRow> = h.readableDatabase.rawQuery(
        "SELECT id,kind,name,version,description,source_url,enabled,incognito,manifest_json,entry_path,installed_at,updated_at FROM extensions ORDER BY installed_at ASC",
        null,
    ).use { c ->
        ArrayList<ExtRow>(c.count).apply { while (c.moveToNext()) add(rowToExt(c)) }
    }

    fun extension(id: String): ExtRow? = h.readableDatabase.rawQuery(
        "SELECT id,kind,name,version,description,source_url,enabled,incognito,manifest_json,entry_path,installed_at,updated_at FROM extensions WHERE id=? LIMIT 1",
        arrayOf(id),
    ).use { c -> if (c.moveToFirst()) rowToExt(c) else null }

    /** Update existing row in place rather than REPLACE so ON DELETE CASCADE never wipes ext_storage. */
    fun upsertExtension(e: ExtRow) {
        val db = h.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val cv = ContentValues().apply {
                put("kind", e.kind); put("name", e.name); put("version", e.version)
                put("description", e.description)
                if (e.sourceUrl != null) put("source_url", e.sourceUrl) else putNull("source_url")
                put("enabled", if (e.enabled) 1 else 0); put("incognito", if (e.incognito) 1 else 0)
                put("manifest_json", e.manifestJson); put("entry_path", e.entryPath)
                put("installed_at", e.installedAt); put("updated_at", e.updatedAt)
            }
            if (db.update("extensions", cv, "id=?", arrayOf(e.id)) == 0) {
                cv.put("id", e.id)
                db.insert("extensions", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setExtensionEnabled(id: String, enabled: Boolean) =
        h.writableDatabase.update("extensions", ContentValues().apply { put("enabled", if (enabled) 1 else 0) }, "id=?", arrayOf(id))

    fun setExtensionIncognito(id: String, incognito: Boolean) =
        h.writableDatabase.update("extensions", ContentValues().apply { put("incognito", if (incognito) 1 else 0) }, "id=?", arrayOf(id))

    fun deleteExtension(id: String) = h.writableDatabase.delete("extensions", "id=?", arrayOf(id))

    fun extGet(extId: String, keys: List<String>? = null): Map<String, String> {
        if (keys != null && keys.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        if (keys == null) {
            h.readableDatabase.rawQuery("SELECT k,v FROM ext_storage WHERE ext_id=? ORDER BY k", arrayOf(extId)).use { c ->
                while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
            }
            return out
        }
        val db = h.readableDatabase
        for (chunk in keys.chunked(200)) {
            val ph = chunk.joinToString(",") { "?" }
            val args = arrayOf(extId) + chunk.toTypedArray()
            db.rawQuery("SELECT k,v FROM ext_storage WHERE ext_id=? AND k IN ($ph)", args).use { c ->
                while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
            }
        }
        return out
    }

    /**
     * Persist extension storage entries under the caller's quota. WebExtension
     * areas share this table under "local:"/"sync:" key prefixes, so the total
     * is counted only over [keyPrefix] keys (sync's 100 KB must not eat local's
     * budget, and unlimitedStorage local writes must not hit the 10 MB default);
     * quota accounting uses the unprefixed key, matching the wx layer.
     */
    fun extSet(
        extId: String,
        entries: Map<String, String>,
        maxTotalBytes: Int = app.ember.browser.ext.ExtMeta.EXT_MAX_TOTAL_BYTES,
        maxItemBytes: Int = app.ember.browser.ext.ExtMeta.EXT_MAX_VAL_BYTES,
        keyPrefix: String = "",
    ) {
        if (entries.isEmpty()) return
        for ((k, v) in entries) {
            app.ember.browser.ext.ExtMeta.validateKeyValueQuota(k.removePrefix(keyPrefix), v, maxItemBytes)
        }
        val db = h.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            var total = db.rawQuery(
                "SELECT COALESCE(SUM(LENGTH(CAST(k AS BLOB))-?+LENGTH(CAST(v AS BLOB))),0) FROM ext_storage WHERE ext_id=? AND k LIKE ?",
                arrayOf(keyPrefix.length.toString(), extId, "$keyPrefix%"),
            ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            for ((k, v) in entries) {
                val oldSize = db.rawQuery(
                    "SELECT COALESCE(LENGTH(CAST(k AS BLOB))-?+LENGTH(CAST(v AS BLOB)),0) FROM ext_storage WHERE ext_id=? AND k=?",
                    arrayOf(keyPrefix.length.toString(), extId, k),
                ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
                val newSize = k.removePrefix(keyPrefix).toByteArray(Charsets.UTF_8).size.toLong() +
                    v.toByteArray(Charsets.UTF_8).size.toLong()
                val nextTotal = total - oldSize + newSize
                if (nextTotal > maxTotalBytes) {
                    throw IllegalArgumentException("Extension storage quota ($maxTotalBytes bytes) exceeded")
                }
                total = nextTotal
                val cv = ContentValues().apply { put("ext_id", extId); put("k", k); put("v", v) }
                db.insertWithOnConflict("ext_storage", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun extClear(extId: String) =
        h.writableDatabase.delete("ext_storage", "ext_id=?", arrayOf(extId))

    fun extStorageBytes(extId: String): Long =
        h.readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(LENGTH(CAST(k AS BLOB))+LENGTH(CAST(v AS BLOB))),0) FROM ext_storage WHERE ext_id=?",
            arrayOf(extId),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    fun extRemove(extId: String, keys: List<String>) {
        if (keys.isEmpty()) return
        val db = h.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (k in keys) db.delete("ext_storage", "ext_id=? AND k=?", arrayOf(extId, k))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unesc(s: String) = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&amp;", "&")

    private fun query(sql: String, arg: String): List<Entry> = query(sql, arrayOf(arg))

    private fun query(sql: String, args: Array<String>): List<Entry> =
        h.readableDatabase.rawQuery(sql, args).use { c ->
            val out = ArrayList<Entry>(c.count)
            while (c.moveToNext()) out.add(
                Entry(
                    c.getLong(0), c.getString(1), c.getString(2) ?: "", c.getLong(3),
                    if (c.columnCount > 4) c.getString(4) else null,
                    if (c.columnCount > 5) c.getInt(5) else 1,
                    if (c.columnCount > 6 && !c.isNull(6)) c.getString(6) else app.ember.browser.Spaces.DEFAULT_ID,
                ),
            )
            out
        }
}
