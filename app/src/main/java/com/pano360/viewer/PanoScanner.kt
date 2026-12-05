package com.pano360.viewer

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Remembers which files were already checked, so re-launches are instant. */
class ScanCache(ctx: Context) : SQLiteOpenHelper(ctx, "scan_cache.db", null, 1) {
    class Entry(val size: Long, val mtime: Long, val pano: Boolean)
    class Row(val path: String, val size: Long, val mtime: Long, val pano: Boolean)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS scan (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, pano INTEGER)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS scan")
        onCreate(db)
    }

    fun loadAll(): HashMap<String, Entry> {
        val map = HashMap<String, Entry>()
        readableDatabase.rawQuery("SELECT path,size,mtime,pano FROM scan", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = Entry(c.getLong(1), c.getLong(2), c.getInt(3) == 1)
            }
        }
        return map
    }

    fun putAll(rows: Collection<Row>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement("INSERT OR REPLACE INTO scan(path,size,mtime,pano) VALUES (?,?,?,?)")
            for (r in rows) {
                st.clearBindings()
                st.bindString(1, r.path)
                st.bindLong(2, r.size)
                st.bindLong(3, r.mtime)
                st.bindLong(4, if (r.pano) 1L else 0L)
                st.executeInsert()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}

/**
 * Walks every readable folder (hidden ".folders" included), reads only the metadata
 * header of each image and keeps the ones that are equirectangular photospheres.
 */
class PanoScanner(private val ctx: Context) {

    companion object {
        private const val MIN_BYTES = 32L * 1024
    }

    fun scan(cancel: AtomicBoolean, onUpdate: (List<PanoItem>, Boolean) -> Unit) {
        val cache = ScanCache(ctx)
        val known: HashMap<String, ScanCache.Entry> = try {
            cache.loadAll()
        } catch (t: Throwable) {
            HashMap()
        }

        // Show previously found photospheres immediately.
        val seeded = HashMap<String, PanoItem>()
        for ((p, e) in known) {
            if (e.pano) {
                val f = File(p)
                if (f.isFile) seeded[p] = PanoItem(p, f.name, f.lastModified(), f.length())
            }
        }

        val discovered = ConcurrentHashMap<String, PanoItem>()
        val newRows = ConcurrentLinkedQueue<ScanCache.Row>()
        val pool = Executors.newFixedThreadPool(4)
        var lastPublish = 0L
        var lastCount = -1

        fun publish() {
            val list = ArrayList<PanoItem>(discovered.values)
            for ((p, item) in seeded) if (!discovered.containsKey(p)) list.add(item)
            onUpdate(list, false)
        }

        fun handle(f: File) {
            val size = f.length()
            if (size < MIN_BYTES) return
            val mtime = f.lastModified()
            val path = f.path
            val e = known[path]
            if (e != null && e.size == size && e.mtime == mtime) {
                if (e.pano) discovered[path] = PanoItem(path, f.name, mtime, size)
                return
            }
            pool.execute {
                if (cancel.get()) return@execute
                try {
                    val isPano = PanoMeta.read(f) != null
                    if (isPano) discovered[path] = PanoItem(path, f.name, mtime, size)
                    newRows.add(ScanCache.Row(path, size, mtime, isPano))
                } catch (io: IOException) {
                    // transient / permission problem: do not cache
                } catch (t: Throwable) {
                    newRows.add(ScanCache.Row(path, size, mtime, false))
                }
            }
        }

        fun walk(dir: File, depth: Int) {
            if (cancel.get() || depth > 40) return
            val children = dir.listFiles() ?: return
            for (f in children) {
                if (cancel.get()) return
                val name = f.name
                if (isImageName(name) && f.isFile) {
                    handle(f)
                } else if (f.isDirectory) {
                    val p = f.path
                    if (p.endsWith("/Android/data") || p.endsWith("/Android/obb")) continue
                    walk(f, depth + 1)
                }
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastPublish > 600 && discovered.size != lastCount) {
                lastPublish = now
                lastCount = discovered.size
                publish()
            }
        }

        try {
            for (root in storageRoots()) walk(root, 0)
        } finally {
            if (cancel.get()) pool.shutdownNow() else pool.shutdown()
        }
        try {
            pool.awaitTermination(30, TimeUnit.MINUTES)
        } catch (ie: InterruptedException) {
            // ignore
        }
        if (cancel.get()) {
            cache.close()
            return
        }
        try {
            cache.putAll(newRows)
        } catch (t: Throwable) {
            // cache is only an optimisation
        }
        cache.close()
        onUpdate(ArrayList(discovered.values), true)
    }

    private fun isImageName(n: String): Boolean =
        n.endsWith(".jpg", true) || n.endsWith(".jpeg", true) ||
            n.endsWith(".png", true) || n.endsWith(".webp", true)

    @Suppress("DEPRECATION")
    private fun storageRoots(): List<File> {
        val roots = LinkedHashSet<File>()
        roots.add(Environment.getExternalStorageDirectory())
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
                for (v in sm.storageVolumes) v.directory?.let { roots.add(it) }
            } else {
                for (f in ctx.getExternalFilesDirs(null)) {
                    val p = f?.absolutePath ?: continue
                    val i = p.indexOf("/Android/")
                    if (i > 0) roots.add(File(p.substring(0, i)))
                }
            }
        } catch (t: Throwable) {
            // keep primary storage only
        }
        return roots.filter { it.exists() && it.canRead() }
    }
}
