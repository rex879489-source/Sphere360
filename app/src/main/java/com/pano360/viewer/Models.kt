package com.pano360.viewer

data class PanoItem(val path: String, val name: String, val mtime: Long, val size: Long)

enum class SortMode(val label: String) {
    DATE_DESC("Newest"),
    DATE_ASC("Oldest"),
    NAME_ASC("Name A\u2013Z"),
    NAME_DESC("Name Z\u2013A");

    fun comparator(): Comparator<PanoItem> = when (this) {
        DATE_DESC -> Comparator { a, b ->
            val c = b.mtime.compareTo(a.mtime)
            if (c != 0) c else byName(a, b)
        }
        DATE_ASC -> Comparator { a, b ->
            val c = a.mtime.compareTo(b.mtime)
            if (c != 0) c else byName(a, b)
        }
        NAME_ASC -> Comparator { a, b -> byName(a, b) }
        NAME_DESC -> Comparator { a, b -> byName(b, a) }
    }

    private fun byName(a: PanoItem, b: PanoItem): Int {
        val c = NaturalOrder.compare(a.name, b.name)
        return if (c != 0) c else a.path.compareTo(b.path)
    }
}

/** Case-insensitive "natural" order: img2 < img10. */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ie = i
                while (ie < a.length && a[ie].isDigit()) ie++
                var je = j
                while (je < b.length && b[je].isDigit()) je++
                var si = i
                while (si < ie - 1 && a[si] == '0') si++
                var sj = j
                while (sj < je - 1 && b[sj] == '0') sj++
                val la = ie - si
                val lb = je - sj
                if (la != lb) return la.compareTo(lb)
                for (k in 0 until la) {
                    val d = a[si + k].compareTo(b[sj + k])
                    if (d != 0) return d
                }
                i = ie
                j = je
            } else {
                val x = ca.lowercaseChar()
                val y = cb.lowercaseChar()
                if (x != y) return x.compareTo(y)
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }
}
