package dev.starling.app

import android.content.Context
import android.system.Os
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Installazione automatica del runtime Java (OpenJDK 17 arm64).
 *
 * Il runtime NON viaggia nell'APK e non sta nel repository git (GitHub rifiuta
 * i file > 100 MB): viene scaricato una sola volta da una GitHub Release e
 * estratto in [home], cioè nella memoria INTERNA dell'app.
 *
 * Perché interna: su Android 10+ la storage esterna non è dlopen-abile, quindi
 * `libjvm.so` deve stare sotto `filesDir`.
 *
 * Layout atteso dell'archivio `.tar.xz` (build PojavLauncher per Android):
 *   lib/server/libjvm.so, lib/libjava.so, lib/libnet.so, ...
 * [GameInstaller.effectiveRuntimeLib] restituisce [libJvm] all'host C++, che
 * fa `dlopen` di quel percorso.
 */
object JreInstaller {

    /** Identifica l'archivio atteso: se cambia, si riscarica. */
    const val VERSION = "jre17-arm64-20210825"

    /** Asset pubblico della Release (OpenJDK 17 per Android arm64). */
    const val DEFAULT_URL =
        "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/" +
            "releases/download/jre17-ec28559/jre17-arm64-20210825-release.tar.xz"

    const val ARCHIVE_SIZE = 38_065_004L
    const val ARCHIVE_SHA256 =
        "c64583ac2e0ec8857e43456fa9adcf482c6a8e454a7133173bf15692d2478b8d"

    private const val PREFS = "starling_settings"
    private const val KEY_URL = "jre_url"
    private const val BUFFER = 64 * 1024

    /** Radice del runtime estratto (`<filesDir>/jre`). */
    fun home(ctx: Context): File = File(ctx.filesDir, "jre")

    /** `libjvm.so` del runtime scaricato. */
    fun libJvm(ctx: Context): File = File(home(ctx), "lib/server/libjvm.so")

    fun isInstalled(ctx: Context): Boolean = libJvm(ctx).isFile

    /** URL configurabile (default: [DEFAULT_URL]). */
    fun url(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URL, DEFAULT_URL)
            ?.trim()
            .takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_URL

    fun setUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_URL, url.trim()).apply()
    }

    /**
     * Scarica (se serve) ed estrae il runtime. Bloccante: chiamare su IO.
     * [onProgress] riceve percentuale (0..100), byte scaricati, totale e fase.
     *
     * @return il `libjvm.so` estratto.
     */
    fun ensure(
        ctx: Context,
        onProgress: (percent: Int, done: Long, total: Long, phase: String) -> Unit,
    ): File {
        val jvm = libJvm(ctx)
        if (jvm.isFile) return jvm

        val archive = File(ctx.cacheDir, "jre-$VERSION.tar.xz")
        if (!archive.isFile || archive.length() != ARCHIVE_SIZE) {
            archive.delete()
            download(url(ctx), archive) { done, total ->
                val safeTotal = if (total > 0L) total else ARCHIVE_SIZE
                val percent = (done * 80 / safeTotal).toInt().coerceIn(0, 80)
                onProgress(percent, done, safeTotal, "Download runtime Java…")
            }
        }

        val actual = sha256(archive)
        if (!actual.equals(ARCHIVE_SHA256, ignoreCase = true)) {
            archive.delete()
            throw IllegalStateException("checksum runtime non valido ($actual)")
        }

        onProgress(82, archive.length(), archive.length(), "Estrazione runtime Java…")

        val tmp = File(ctx.filesDir, "jre.tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        try {
            extractTarXz(archive, tmp)
            if (!File(tmp, "lib/server/libjvm.so").isFile) {
                throw IllegalStateException("archivio senza lib/server/libjvm.so")
            }
            home(ctx).deleteRecursively()
            if (!tmp.renameTo(home(ctx))) {
                throw IllegalStateException("impossibile spostare il runtime in filesDir")
            }
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }

        archive.delete()
        onProgress(95, 1L, 1L, "Runtime Java pronto")
        return libJvm(ctx)
    }

    // ------------------------------------------------------------------
    // Download
    // ------------------------------------------------------------------
    private fun download(url: String, dest: File, onChunk: (Long, Long) -> Unit) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "DogeClient")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code dal server del runtime")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: ARCHIVE_SIZE
            var done = 0L
            conn.inputStream.use { input ->
                dest.outputStream().buffered(BUFFER).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        onChunk(done, total)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    // ------------------------------------------------------------------
    // Estrazione .tar.xz (formato ustar standard, senza dipendenze extra)
    // ------------------------------------------------------------------
    private fun extractTarXz(archive: File, dest: File) {
        val root = dest.canonicalFile
        XZInputStream(archive.inputStream().buffered(BUFFER)).use { xz ->
            val header = ByteArray(512)
            while (true) {
                if (!readFully(xz, header)) return
                if (header.all { it == 0.toByte() }) return

                val name = cstr(header, 0, 100)
                val mode = cstr(header, 100, 8).trim().toIntOrNull(8) ?: 0
                val size = cstr(header, 124, 12).trim().toLongOrNull(8) ?: 0L
                val type = header[156].toInt().toChar()
                val link = cstr(header, 157, 100)
                val prefix = cstr(header, 345, 155)
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                val rel = path.removePrefix("./").trimStart('/')
                if (rel.isEmpty()) {
                    skipN(xz, size)
                    skipN(xz, padding(size))
                    continue
                }

                val out = File(dest, rel)
                val target = out.canonicalFile
                if (target != root && !target.path.startsWith(root.path + File.separator)) {
                    throw IllegalStateException("percorso non valido nell'archivio: $path")
                }

                when (type) {
                    '5' -> target.mkdirs()
                    '2' -> {
                        target.parentFile?.mkdirs()
                        target.delete()
                        runCatching { Os.symlink(link, target.absolutePath) }
                    }
                    '1' -> {
                        target.parentFile?.mkdirs()
                        val src = File(dest, link.removePrefix("./"))
                        runCatching { src.copyTo(target, overwrite = true) }
                    }
                    '0', '\u0000' -> {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered(BUFFER).use { output ->
                            copyN(xz, output, size)
                        }
                        if (mode and 0b001_001_001 != 0) target.setExecutable(true, true)
                    }
                    else -> Unit
                }

                // I tipi non-file non consumano il payload qui.
                if (type != '0' && type != '\u0000') skipN(xz, size)
                skipN(xz, padding(size))
            }
        }
    }

    private fun padding(size: Long): Long = (512L - (size % 512L)) % 512L

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun copyN(input: InputStream, output: OutputStream, size: Long) {
        var left = size
        val buffer = ByteArray(BUFFER)
        while (left > 0L) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw IllegalStateException("archivio troncato")
            output.write(buffer, 0, read)
            left -= read
        }
    }

    private fun skipN(input: InputStream, size: Long) {
        var left = size
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped > 0L) {
                left -= skipped
            } else if (input.read() < 0) {
                return
            } else {
                left -= 1
            }
        }
    }

    private fun cstr(bytes: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = minOf(offset + length, bytes.size)
        while (end < limit && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.ISO_8859_1)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
