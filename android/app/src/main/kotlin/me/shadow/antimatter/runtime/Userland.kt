package me.shadow.antimatter.runtime

import android.os.Build
import java.io.File

/**
 * Fixed locations and clean environment of the bundled Bionic userland.
 *
 * The bootstrap archive is built for this exact prefix; binaries must not be
 * moved or have their prefixes rewritten.
 */
object Userland {
    const val APP_PACKAGE = "me.shadow.antimatter"
    const val DATA_DIR = "/data/data/$APP_PACKAGE"
    const val FILES_DIR = "$DATA_DIR/files"
    const val PREFIX = "$FILES_DIR/usr"
    const val HOME = "$FILES_DIR/home"
    const val PROJECTS = "$FILES_DIR/projects"
    const val PREFIX_BIN = "$PREFIX/bin"
    const val TMPDIR = "$PREFIX/tmp"
    const val SSL_CERT_FILE = "$PREFIX/etc/tls/cert.pem"

    const val TERM = "xterm-256color"
    const val LANG = "C.UTF-8"
    const val PATH = "$PREFIX_BIN:/system/bin"

    const val REQUIRED_ABI = "arm64-v8a"
    const val ARCHIVE_ASSET = "bootstrap-aarch64.zip"
    const val SHA256_ASSET = "bootstrap-aarch64.zip.sha256"
    const val MARKER_PATH = "$FILES_DIR/bootstrap.sha256"

    fun isSupportedAbi(supportedAbis: Array<String> = Build.SUPPORTED_ABIS): Boolean =
        supportedAbis.contains(REQUIRED_ABI)

    fun reportedAbis(supportedAbis: Array<String> = Build.SUPPORTED_ABIS): String =
        supportedAbis.joinToString(", ")

    /** Clean process environment required for every userland command. */
    fun cleanEnvironment(): Map<String, String> = mapOf(
        "HOME" to HOME,
        "PREFIX" to PREFIX,
        "PATH" to PATH,
        "TMPDIR" to TMPDIR,
        "TERM" to TERM,
        "LANG" to LANG,
        "SSL_CERT_FILE" to SSL_CERT_FILE,
    )

    fun filesDir(): File = File(FILES_DIR)
    fun prefixDir(): File = File(PREFIX)
    fun homeDir(): File = File(HOME)
    fun projectsDir(): File = File(PROJECTS)
    fun tmpDir(): File = File(TMPDIR)
}
