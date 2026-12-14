package chimahon.anki

import android.content.Context
import android.content.pm.PackageManager

/** An app that exposes the AnkiDroid content-provider API (official or a fork). */
data class AnkiApp(
    val packageName: String,
    val label: String,
) {
    val authority: String get() = "$packageName.flashcards"
    val readWritePermission: String get() = "$packageName.permission.READ_WRITE_DATABASE"
}

val KNOWN_ANKI_APPS = listOf(
    AnkiApp("com.ichi2.anki", "AnkiDroid"),
    AnkiApp("io.github.pedrubik2000.kuma3", "kuma3"),
    AnkiApp(AnkiAppSelection.ANKI_CONNECT_PACKAGE, "AnkiConnect"),
)

/**
 * The Anki backend every bridge factory talks to. Set at startup from saved
 * preferences and whenever the user changes Anki settings.
 */
object AnkiAppSelection {
    const val DEFAULT_PACKAGE = "com.ichi2.anki"
    const val ANKI_CONNECT_PACKAGE = "ankiconnect"
    const val DEFAULT_ANKI_CONNECT_URL = ""

    @Volatile
    var packageName: String = DEFAULT_PACKAGE

    @Volatile
    var ankiConnectUrl: String = DEFAULT_ANKI_CONNECT_URL

    fun isAnkiConnectSelected(packageName: String = this.packageName): Boolean =
        packageName == ANKI_CONNECT_PACKAGE

    fun app(packageName: String = this.packageName): AnkiApp =
        KNOWN_ANKI_APPS.firstOrNull { it.packageName == packageName }
            ?: AnkiApp(packageName, packageName)

    /** True when [packageName] is installed and exposes `<pkg>.flashcards`. */
    fun isInstalled(context: Context, packageName: String = this.packageName): Boolean {
        if (packageName.isBlank() || isAnkiConnectSelected(packageName)) return false
        return runCatching {
            context.packageManager.getPackageInfo(packageName, 0)
            context.packageManager
                .resolveContentProvider("$packageName.flashcards", 0)
                ?.packageName == packageName
        }.getOrDefault(false)
    }

    /**
     * The AnkiDroid API permission is a custom dangerous permission declared by
     * the Anki app. Android only lets a client request permissions listed in its
     * own manifest, so a fork whose permission is not built into Chimahon cannot
     * be used even though its provider is visible.
     */
    fun canRequestPermission(context: Context, packageName: String = this.packageName): Boolean {
        if (isAnkiConnectSelected(packageName)) return true
        val permission = app(packageName).readWritePermission
        return runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions
                ?.contains(permission) == true
        }.getOrDefault(false)
    }
}

/**
 * Selects the active [AnkiCardBridge]:
 * - Explicit [AnkiAppSelection.ANKI_CONNECT_PACKAGE] -> [AnkiConnectBridge]
 * - Installed AnkiDroid (or compatible fork) -> [AnkiDroidBridge]
 * - Automatic fallback when no AnkiDroid app is installed (e.g. Waydroid / desktop emulator) -> [AnkiConnectBridge]
 */
object AnkiBridgeFactory {
    fun create(
        context: Context,
        packageName: String = AnkiAppSelection.packageName,
        ankiConnectUrl: String = AnkiAppSelection.ankiConnectUrl,
    ): AnkiCardBridge {
        if (AnkiAppSelection.isAnkiConnectSelected(packageName)) {
            return AnkiConnectBridge(context, configuredUrl = ankiConnectUrl)
        }
        if (AnkiAppSelection.isInstalled(context, packageName)) {
            return AnkiDroidBridge(context, packageName)
        }
        return AnkiConnectBridge(context, configuredUrl = ankiConnectUrl)
    }

    fun isUsingAnkiConnect(
        context: Context,
        packageName: String = AnkiAppSelection.packageName,
    ): Boolean = AnkiAppSelection.isAnkiConnectSelected(packageName) ||
        !AnkiAppSelection.isInstalled(context, packageName)
}
