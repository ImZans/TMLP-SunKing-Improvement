package app.com.tmlpocket.feature.plugins

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class InstalledFeaturePlugin(
    val descriptor: FeaturePluginDescriptor,
    val trust: PluginTrustStatus,
    val enabled: Boolean,
    val stagedDirectory: File?,
) {
    val identity: String
        get() = descriptor.identity
}

data class PluginCatalogSnapshot(
    val developerMode: Boolean,
    val featurePlugins: List<InstalledFeaturePlugin>,
    val diagnostics: List<String>,
)

class PluginRepository(
    private val packageSource: PluginPackageSource,
    private val stateFile: File,
    private val stagingRoot: File,
    private val extraTrustedFingerprints: Set<String> = emptySet(),
) {
    private data class SavedState(
        val developerMode: Boolean,
        val enabledIdentities: Set<String>,
    )

    fun isDeveloperModeEnabled(): Boolean = readState().developerMode

    fun setDeveloperMode(enabled: Boolean): PluginCatalogSnapshot {
        val current = readState()
        writeState(current.copy(developerMode = enabled))
        val snapshot = discover()
        if (!enabled) {
            // Immediately disable and clean up any plugins that are no longer trusted.
            val allowed = snapshot.featurePlugins.filter { it.trust.allowed }.map { it.identity }.toSet()
            val filtered = current.enabledIdentities.filter { it in allowed }.toSet()
            if (filtered != current.enabledIdentities) {
                writeState(SavedState(developerMode = false, enabledIdentities = filtered))
                for (retired in current.enabledIdentities - filtered) {
                    removeStagedDirectory(retired)
                }
            }
        }
        return discover()
    }

    fun discover(): PluginCatalogSnapshot {
        val state = readState()
        val trustedFingerprints = packageSource.hostSigningDigests() + extraTrustedFingerprints
        val packages = packageSource.queryInstalled()
        val plugins = mutableListOf<InstalledFeaturePlugin>()
        val diagnostics = mutableListOf<String>()

        for (pkg in packages) {
            val parsed = runCatching {
                pkg.openAsset(AndroidPluginPackageSource.DESCRIPTOR_ASSET).bufferedReader().use { reader ->
                    val text = reader.readText()
                    require(text.length <= MAX_MANIFEST_CHARS) { "Plugin manifest exceeds size limit" }
                    PluginDescriptorParser.parse(
                        packageName = pkg.packageName,
                        packageVersionName = pkg.versionName,
                        packageVersionCode = pkg.versionCode,
                        signingSha256 = pkg.signingSha256,
                        json = JSONObject(text),
                    )
                }
            }.getOrElse { error ->
                diagnostics += "${pkg.packageName}: ${error.message ?: "could not read manifest"}"
                continue
            }

            diagnostics += parsed.diagnostics
            val trust = PluginTrustPolicy.evaluateTrust(
                signingSha256 = pkg.signingSha256,
                trustedFingerprints = trustedFingerprints,
                allowDeveloperPlugins = state.developerMode,
            )
            for (descriptor in parsed.plugins) {
                val active = trust.allowed && descriptor.identity in state.enabledIdentities
                val staged = if (active) stagedDirectory(descriptor.identity).takeIf { it.isDirectory } else null
                plugins += InstalledFeaturePlugin(
                    descriptor = descriptor,
                    trust = trust,
                    enabled = active,
                    stagedDirectory = staged,
                )
            }
        }

        return PluginCatalogSnapshot(
            developerMode = state.developerMode,
            featurePlugins = plugins.sortedBy { it.descriptor.displayName.lowercase() },
            diagnostics = diagnostics,
        )
    }

    fun setEnabled(identity: String, enabled: Boolean): PluginCatalogSnapshot {
        val state = readState()
        val packages = packageSource.queryInstalled()
        val trustedFingerprints = packageSource.hostSigningDigests() + extraTrustedFingerprints

        if (!enabled) {
            writeState(state.copy(enabledIdentities = state.enabledIdentities - identity))
            removeStagedDirectory(identity)
            return discover()
        }

        var matchedPackage: InstalledPluginPackage? = null
        var matchedDescriptor: FeaturePluginDescriptor? = null
        for (pkg in packages) {
            val parsed = runCatching {
                pkg.openAsset(AndroidPluginPackageSource.DESCRIPTOR_ASSET).bufferedReader().use { reader ->
                    PluginDescriptorParser.parse(
                        packageName = pkg.packageName,
                        packageVersionName = pkg.versionName,
                        packageVersionCode = pkg.versionCode,
                        signingSha256 = pkg.signingSha256,
                        json = JSONObject(reader.readText()),
                    )
                }
            }.getOrNull() ?: continue
            val found = parsed.plugins.firstOrNull { it.identity == identity }
            if (found != null) {
                matchedPackage = pkg
                matchedDescriptor = found
                break
            }
        }

        val descriptor = requireNotNull(matchedDescriptor) { "Plugin '$identity' is not installed." }
        val pkg = requireNotNull(matchedPackage)
        val trust = PluginTrustPolicy.evaluateTrust(
            signingSha256 = pkg.signingSha256,
            trustedFingerprints = trustedFingerprints,
            allowDeveloperPlugins = state.developerMode,
        )
        require(trust.allowed) {
            "Plugin '${descriptor.displayName}' is not signed with a trusted SunKing key. Enable developer plugin mode to allow local unsigned builds."
        }

        stageAndVerifyAssets(pkg, descriptor)
        writeState(state.copy(enabledIdentities = state.enabledIdentities + identity))
        return discover()
    }

    /**
     * Returns launch environment overrides for enabled companion plugins.
     * Fast-paths to an empty map with zero PackageManager IPC when no plugins are enabled.
     */
    fun activeEnvironment(): Map<String, String> {
        if (!stateFile.isFile) return emptyMap()
        val state = readState()
        if (state.enabledIdentities.isEmpty()) return emptyMap()
        val snapshot = discover()
        val active = snapshot.featurePlugins.filter { it.enabled }
        if (active.isEmpty()) return emptyMap()
        val summary = active.joinToString(",") { it.identity }
        return linkedMapOf(
            "TML_SUNKING_PLUGINS" to summary,
            "TML_SUNKING_PLUGINS_DIR" to stagingRoot.absolutePath,
        )
    }

    fun toJson(gameplayPatches: JSONArray = JSONArray()): JSONObject {
        val snapshot = discover()
        val items = JSONArray()
        for (plugin in snapshot.featurePlugins) {
            val d = plugin.descriptor
            items.put(
                JSONObject()
                    .put("id", plugin.identity)
                    .put("kind", "companion_apk")
                    .put("packageName", d.packageName)
                    .put("pluginId", d.pluginId)
                    .put("name", d.displayName)
                    .put("version", d.packageVersionName.orEmpty())
                    .put("versionCode", d.packageVersionCode)
                    .put("category", d.category.id)
                    .put("description", d.description)
                    .put("minLauncherVersion", d.minLauncherVersion)
                    .put("entryPoint", d.entryPoint)
                    .put("capabilities", JSONArray(d.capabilities.toList()))
                    .put("trust", plugin.trust.id)
                    .put("trusted", plugin.trust.allowed)
                    .put("enabled", plugin.enabled)
                    .put("assetCount", d.assets.size),
            )
        }
        for (i in 0 until gameplayPatches.length()) {
            val patch = gameplayPatches.optJSONObject(i) ?: continue
            if (!patch.optBoolean("codePatch")) continue
            items.put(
                JSONObject()
                    .put("id", patch.optString("id"))
                    .put("kind", "code_patch")
                    .put("name", patch.optString("name"))
                    .put("version", patch.optString("version"))
                    .put("category", PluginCategory.GAMEPLAY.id)
                    .put("description", patch.optString("description"))
                    .put("trust", PluginTrustStatus.DEVELOPER_LOCAL.id)
                    .put("trusted", true)
                    .put("enabled", patch.optBoolean("enabled"))
                    .put("revision", patch.optString("revision")),
            )
        }
        return JSONObject()
            .put("protocolVersion", PluginDescriptorParser.PROTOCOL_VERSION)
            .put("developerMode", snapshot.developerMode)
            .put("plugins", items)
            .put("diagnostics", JSONArray(snapshot.diagnostics))
    }

    private fun stageAndVerifyAssets(pkg: InstalledPluginPackage, descriptor: FeaturePluginDescriptor) {
        if (descriptor.assets.isEmpty()) return
        val targetDir = stagedDirectory(descriptor.identity)
        val tempDir = File(stagingRoot, ".staging-${safeDirectoryName(descriptor.identity)}-${System.nanoTime()}")
        check(tempDir.mkdirs()) { "Could not prepare plugin staging directory." }
        try {
            for (asset in descriptor.assets) {
                val outFile = File(tempDir, asset.fileName)
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                pkg.openAsset(asset.assetPath).use { input ->
                    outFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            totalBytes += read
                            require(totalBytes <= MAX_ASSET_BYTES) {
                                "Plugin asset '${asset.fileName}' exceeds maximum allowed size."
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                check(actualHex == asset.sha256) {
                    "SHA-256 verification failed for plugin asset '${asset.fileName}'."
                }
            }
            if (targetDir.exists()) targetDir.deleteRecursively()
            check(stagingRoot.isDirectory || stagingRoot.mkdirs())
            check(tempDir.renameTo(targetDir)) { "Could not commit verified plugin assets." }
        } catch (error: Exception) {
            tempDir.deleteRecursively()
            throw error
        }
    }

    private fun stagedDirectory(identity: String): File = File(stagingRoot, safeDirectoryName(identity))

    private fun removeStagedDirectory(identity: String) {
        val dir = stagedDirectory(identity)
        if (dir.exists()) dir.deleteRecursively()
    }

    private fun safeDirectoryName(identity: String): String =
        PluginDigestVerifier.sha256Hex(identity.toByteArray(Charsets.UTF_8)).take(32)

    private fun readState(): SavedState {
        if (!stateFile.isFile) return SavedState(developerMode = false, enabledIdentities = emptySet())
        return runCatching {
            val json = JSONObject(stateFile.readText())
            val enabledArray = json.optJSONArray("enabled") ?: JSONArray()
            val enabled = buildSet {
                for (i in 0 until enabledArray.length()) {
                    val value = enabledArray.optString(i)
                    if (value.isNotEmpty()) add(value)
                }
            }
            SavedState(
                developerMode = json.optBoolean("developerMode", false),
                enabledIdentities = enabled,
            )
        }.getOrElse {
            SavedState(developerMode = false, enabledIdentities = emptySet())
        }
    }

    private fun writeState(state: SavedState) {
        val parent = stateFile.parentFile ?: error("Missing plugin state directory")
        check(parent.isDirectory || parent.mkdirs()) { "Could not create plugin state directory" }
        val payload = JSONObject()
            .put("version", 1)
            .put("developerMode", state.developerMode)
            .put("enabled", JSONArray(state.enabledIdentities.sorted()))
            .toString(2)
        val temp = File.createTempFile("plugin-state-", ".tmp", parent)
        try {
            temp.writeText(payload)
            try {
                Files.move(temp.toPath(), stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                check(temp.renameTo(stateFile)) { "Could not save plugin state" }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        private const val MAX_MANIFEST_CHARS = 64 * 1024
        private const val MAX_ASSET_BYTES = 32L * 1024 * 1024

        fun create(context: Context): PluginRepository {
            val root = File(context.filesDir, "plugins")
            return PluginRepository(
                packageSource = AndroidPluginPackageSource(context),
                stateFile = File(root, "state.json"),
                stagingRoot = File(root, "staged"),
            )
        }
    }
}
