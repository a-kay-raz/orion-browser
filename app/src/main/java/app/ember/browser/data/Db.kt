package app.ember.browser.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Entry(val id: Long, val url: String, val title: String, val time: Long, val parent: String? = null)

/** History and bookmarks in one small SQLite database. */
object Db {
    private lateinit var h: Helper

    fun init(c: Context) {
        h = Helper(c)
    }

    private class Helper(c: Context) : SQLiteOpenHelper(c, "ember.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY, url TEXT UNIQUE NOT NULL, title TEXT, visits INTEGER DEFAULT 1, last INTEGER, parent TEXT)")
            db.execSQL("CREATE INDEX history_last ON history(last)")
            db.execSQL("CREATE TABLE bookmarks(id INTEGER PRIMARY KEY, url TEXT NOT NULL, title TEXT, folder TEXT DEFAULT '', created INTEGER)")
        }

        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
            // v2: the page each visit was reached from (History's tree)
            if (o < 2) db.execSQL("ALTER TABLE history ADD COLUMN parent TEXT")
        }
    }

    // ---------- history ----------
    /** [setParent] false = keep the page's place in the tree (back/forward); [parent] null = a new root. */
    fun addVisit(url: String, title: String?, parent: String? = null, setParent: Boolean = false) {
        if (!url.startsWith("http")) return
        val now = System.currentTimeMillis()
        val db = h.writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("title", title ?: url); put("last", now)
                if (setParent) { if (parent != null && parent != url) put("parent", parent) else putNull("parent") }
            }
            val n = db.update("history", cv, "url=?", arrayOf(url))
            if (n == 0) {
                cv.put("url", url); cv.put("visits", 1)
                db.insert("history", null, cv)
            } else {
                db.execSQL("UPDATE history SET visits=visits+1 WHERE url=?", arrayOf(url))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateTitle(url: String, title: String) {
        h.writableDatabase.update("history", ContentValues().apply { put("title", title) }, "url=?", arrayOf(url))
    }

    private fun likeArg(s: String) = "%" + s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    fun history(filter: String = "", limit: Int = 500): List<Entry> = query(
        "SELECT id,url,title,last,parent FROM history WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' ORDER BY last DESC LIMIT $limit",
        likeArg(filter),
    )

    fun deleteHistory(id: Long) = h.writableDatabase.delete("history", "id=?", arrayOf(id.toString()))
    fun clearHistory() = h.writableDatabase.delete("history", null, null)

    // ---------- bookmarks ----------
    fun bookmarks(filter: String = ""): List<Entry> = query(
        "SELECT id,url,title,created FROM bookmarks WHERE url LIKE ?1 ESCAPE '\\' OR title LIKE ?1 ESCAPE '\\' ORDER BY title COLLATE NOCASE",
        likeArg(filter),
    )

    fun isBookmarked(url: String): Boolean =
        h.readableDatabase.rawQuery("SELECT 1 FROM bookmarks WHERE url=? LIMIT 1", arrayOf(url)).use { it.moveToFirst() }

    fun addBookmark(url: String, title: String) {
        if (isBookmarked(url)) return
        h.writableDatabase.insert("bookmarks", null, ContentValues().apply {
            put("url", url); put("title", title); put("created", System.currentTimeMillis())
        })
    }

    fun removeBookmark(url: String) = h.writableDatabase.delete("bookmarks", "url=?", arrayOf(url))
    fun deleteBookmark(id: Long) = h.writableDatabase.delete("bookmarks", "id=?", arrayOf(id.toString()))
    fun renameBookmark(id: Long, title: String, url: String) =
        h.writableDatabase.update("bookmarks", ContentValues().apply { put("title", title); put("url", url) }, "id=?", arrayOf(id.toString()))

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
        db.beginTransaction()
        try {
            for (m in re.findAll(html)) {
                val url = unesc(m.groupValues[1])
                if (!url.startsWith("http") || isBookmarked(url)) continue
                addBookmark(url, unesc(m.groupValues[2]).ifBlank { url }); n++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unesc(s: String) = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&amp;", "&")

    private fun query(sql: String, arg: String): List<Entry> =
        h.readableDatabase.rawQuery(sql, arrayOf(arg)).use { c ->
            val out = ArrayList<Entry>(c.count)
            while (c.moveToNext()) out.add(Entry(c.getLong(0), c.getString(1), c.getString(2) ?: "", c.getLong(3),
                if (c.columnCount > 4) c.getString(4) else null))
            out
        }
}
