package com.krossreg.frostbooksplayer.core

/**
 * A reference to a book cover image. Covers are stored two ways in this app: inline bytes
 * in the DB (e.g. web-fetched art) or — far more commonly — a file path, since the SAF
 * scanner writes embedded artwork to filesDir/images/<id>.jpg and keeps only the path
 * (leaving the byte column empty).
 *
 * Carrying the cover as a reference lets the cover-grid pipeline pass either form around
 * without reading files until the adapter actually decodes (and caches) them, so repeated
 * ViewModel emissions never trigger redundant disk I/O.
 */
sealed class CoverRef {
    /** Stable identity for de-duping and cache keys (independent of array identity). */
    abstract val key: String

    class Bytes(val data: ByteArray) : CoverRef() {
        override val key: String get() = "b:${data.size}:${data.contentHashCode()}"
        override fun equals(other: Any?) = other is Bytes && other.key == key
        override fun hashCode() = key.hashCode()
    }

    data class Path(val path: String) : CoverRef() {
        override val key: String get() = "p:$path"
    }

    companion object {
        /** Build from a (bytes, path) pair, preferring inline bytes; null if neither is usable. */
        fun of(bytes: ByteArray?, path: String?): CoverRef? = when {
            bytes != null && bytes.isNotEmpty() -> Bytes(bytes)
            !path.isNullOrEmpty() -> Path(path)
            else -> null
        }
    }
}
