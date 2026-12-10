package io.github.ikramarshad.nearbynest.core.transfer

/**
 * Receiver-side rules for paths in an offer. Both apps apply exactly these rules (see PROTOCOL.md),
 * and the shared test vectors check them.
 */
object PathRules {
    private val reserved = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }
    private const val INVALID = "<>:\"|?*\\"
    const val MAX_PATH_CHARS = 1024
    const val MAX_SEGMENT_BYTES = 255
    const val MAX_DEPTH = 32

    /** Returns safe path segments, or null if the path must be rejected. */
    fun sanitize(path: String): List<String>? {
        if (path.isEmpty() || path.length > MAX_PATH_CHARS) return null
        if (path.startsWith("/")) return null
        val parts = path.split('/')
        if (parts.size > MAX_DEPTH) return null
        val out = ArrayList<String>(parts.size)
        for (raw in parts) {
            if (raw.isEmpty() || raw == "." || raw == "..") return null
            if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
            // A drive letter or UNC-like first segment such as "C:" is an absolute Windows path.
            if (out.isEmpty() && raw.length == 2 && raw[1] == ':' && raw[0].isLetter()) return null
            var s = buildString { raw.forEach { append(if (INVALID.indexOf(it) >= 0) '_' else it) } }
            s = s.trimEnd('.', ' ')
            if (s.isEmpty() || s == "..") s = "_"
            val stem = s.substringBefore('.').uppercase()
            if (stem in reserved) s = "_$s"
            if (s.toByteArray(Charsets.UTF_8).size > MAX_SEGMENT_BYTES) return null
            out.add(s)
        }
        return out
    }

    /** "name.ext" -> "name (n).ext"; names without an extension or starting with a dot get " (n)" at the end. */
    fun numbered(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0) "$name ($n)" else "${name.substring(0, dot)} ($n)${name.substring(dot)}"
    }

    /** First free name: name, name (1), name (2), ... */
    fun unique(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        var n = 1
        while (true) {
            val candidate = numbered(name, n)
            if (!exists(candidate)) return candidate
            n++
        }
    }
}
