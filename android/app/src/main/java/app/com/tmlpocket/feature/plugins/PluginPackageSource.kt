package app.com.tmlpocket.feature.plugins

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.InputStream

data class InstalledPluginPackage(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val signingSha256: Set<String>,
    val openAsset: (String) -> InputStream,
)

interface PluginPackageSource {
    fun queryInstalled(): List<InstalledPluginPackage>
    fun hostSigningDigests(): Set<String> = emptySet()
}

class AndroidPluginPackageSource(private val context: Context) : PluginPackageSource {
    override fun queryInstalled(): List<InstalledPluginPackage> {
        val intent = Intent(ACTION_FEATURE_PLUGIN)
        val services = context.packageManager.queryIntentServices(intent, 0)
        if (services.isEmpty()) return emptyList()
        return services.mapNotNull { resolveInfo ->
            val packageName = resolveInfo.serviceInfo?.packageName ?: return@mapNotNull null
            runCatching {
                val info = loadPackageInfo(packageName) ?: return@runCatching null
                val packageContext = context.createPackageContext(packageName, 0)
                val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                InstalledPluginPackage(
                    packageName = packageName,
                    versionName = info.versionName,
                    versionCode = versionCode,
                    signingSha256 = extractSigningDigests(info),
                    openAsset = { path -> packageContext.assets.open(path.removePrefix("assets/")) },
                )
            }.getOrNull()
        }.distinctBy { it.packageName }
    }

    override fun hostSigningDigests(): Set<String> =
        runCatching { loadPackageInfo(context.packageName)?.let(::extractSigningDigests) }
            .getOrNull()
            .orEmpty()

    private fun loadPackageInfo(packageName: String): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= 28) {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }

    private fun extractSigningDigests(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
            else signingInfo.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures?.map { PluginDigestVerifier.sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
    }

    companion object {
        const val ACTION_FEATURE_PLUGIN = "dev.sunking.tmlp.action.FEATURE_PLUGIN"
        const val DESCRIPTOR_ASSET = "assets/sunking-plugin/manifest.json"
    }
}
