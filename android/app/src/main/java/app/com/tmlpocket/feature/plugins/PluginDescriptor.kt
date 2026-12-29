package app.com.tmlpocket.feature.plugins

import java.io.InputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

enum class PluginCategory(val id: String) {
    FEATURE("feature"),
    GAMEPLAY("gameplay"),
    THEME("theme"),
    TOOL("tool");

    companion object {
        fun fromId(id: String): PluginCategory? = entries.firstOrNull { it.id == id }
    }
}

enum class PluginTrustStatus(val id: String) {
    TRUSTED_FIRST_PARTY("trusted"),
    DEVELOPER_LOCAL("developer"),
    UNTRUSTED("untrusted");

    val allowed: Boolean
        get() = this != UNTRUSTED
}

data class PluginAsset(
    val fileName: String,
    val assetPath: String,
    val sha256: String,
)

data class FeaturePluginDescriptor(
    val packageName: String,
    val packageVersionName: String?,
    val packageVersionCode: Long,
    val signingSha256: Set<String>,
    val pluginId: String,
    val displayName: String,
    val description: String,
    val category: PluginCategory,
    val minLauncherVersion: String,
    val entryPoint: String,
    val capabilities: Set<String>,
    val assets: List<PluginAsset>,
) {
    val identity: String
        get() = "$packageName:$pluginId"
}

data class PluginParseResult(
    val plugins: List<FeaturePluginDescriptor>,
    val diagnostics: List<String>,
)

object PluginTrustPolicy {
    fun evaluateTrust(
        signingSha256: Set<String>,
        trustedFingerprints: Set<String>,
        allowDeveloperPlugins: Boolean,
    ): PluginTrustStatus {
        val normalizedSigning = signingSha256.map { it.lowercase() }.toSet()
        val normalizedTrusted = trustedFingerprints.map { it.lowercase() }.toSet()
        if (normalizedSigning.isNotEmpty() && normalizedSigning.any { it in normalizedTrusted }) {
            return PluginTrustStatus.TRUSTED_FIRST_PARTY
        }
        return if (allowDeveloperPlugins) {
            PluginTrustStatus.DEVELOPER_LOCAL
        } else {
            PluginTrustStatus.UNTRUSTED
        }
    }
}

object PluginDigestVerifier {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(input: InputStream, expectedSha256: String): Boolean =
        sha256Hex(input).equals(expectedSha256, ignoreCase = false)
}

object PluginDescriptorParser {
    private val pluginIdPattern = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val sha256Pattern = Regex("^[0-9a-f]{64}$")
    private val versionPattern = Regex("^[0-9.a-zA-Z_-]{0,40}$")
    private val entryPointPattern = Regex("^[a-zA-Z0-9._$-]{0,120}$")
    private val fileNamePattern = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$")
    internal val supportedCapabilities = setOf(
        "gameplay-patch",
        "launcher-tool",
        "theme-pack",
        "offline-translation",
        "diagnostics",
        "controls-preset",
    )

    const val PROTOCOL_VERSION = 1
    const val ASSET_PREFIX = "sunking-plugin/"
    private const val MAX_PLUGINS_PER_PACKAGE = 16
    private const val MAX_ASSETS_PER_PLUGIN = 32

    fun parse(
        packageName: String,
        packageVersionName: String?,
        packageVersionCode: Long,
        signingSha256: Set<String>,
        json: JSONObject,
    ): PluginParseResult {
        require(json.optInt("protocolVersion", -1) == PROTOCOL_VERSION) {
            "Unsupported SunKing plugin protocol version"
        }
        val entries = json.optJSONArray("plugins") ?: error("Missing plugins array")
        require(entries.length() <= MAX_PLUGINS_PER_PACKAGE) {
            "Too many plugins declared in a single package"
        }

        val plugins = mutableListOf<FeaturePluginDescriptor>()
        val diagnostics = mutableListOf<String>()
        val seenIds = mutableSetOf<String>()

        for (index in 0 until entries.length()) {
            val raw = entries.optJSONObject(index)
            if (raw == null) {
                diagnostics += "Plugin entry $index is not an object"
                continue
            }
            val id = raw.optString("id")
            if (id in seenIds) {
                diagnostics += "Plugin entry $index duplicates id '$id'"
                continue
            }
            if (id.isNotEmpty()) seenIds += id
            runCatching {
                parseEntry(packageName, packageVersionName, packageVersionCode, signingSha256, raw)
            }.onSuccess(plugins::add).onFailure {
                diagnostics += "Plugin '$id': ${it.message ?: "invalid entry"}"
            }
        }
        return PluginParseResult(plugins, diagnostics)
    }

    private fun parseEntry(
        packageName: String,
        packageVersionName: String?,
        packageVersionCode: Long,
        signingSha256: Set<String>,
        raw: JSONObject,
    ): FeaturePluginDescriptor {
        val id = raw.getString("id")
        require(pluginIdPattern.matches(id)) { "invalid plugin id" }
        val name = raw.getString("displayName").trim()
        require(name.isNotEmpty() && name.length <= 80) { "invalid display name" }
        val description = raw.optString("description", "").trim()
        require(description.length <= 500) { "description is too long" }
        val category = PluginCategory.fromId(raw.optString("category", "feature"))
            ?: error("unsupported plugin category")
        val minLauncherVersion = raw.optString("minLauncherVersion", "").trim()
        require(versionPattern.matches(minLauncherVersion)) { "invalid minLauncherVersion" }
        val entryPoint = raw.optString("entryPoint", "").trim()
        require(entryPointPattern.matches(entryPoint)) { "invalid entryPoint" }

        val capabilities = parseCapabilities(raw.optJSONArray("capabilities"))
        val assets = parseAssets(raw.optJSONArray("assets"))

        return FeaturePluginDescriptor(
            packageName = packageName,
            packageVersionName = packageVersionName,
            packageVersionCode = packageVersionCode,
            signingSha256 = signingSha256,
            pluginId = id,
            displayName = name,
            description = description,
            category = category,
            minLauncherVersion = minLauncherVersion,
            entryPoint = entryPoint,
            capabilities = capabilities,
            assets = assets,
        )
    }

    private fun parseCapabilities(array: JSONArray?): Set<String> {
        if (array == null) return emptySet()
        val result = linkedSetOf<String>()
        for (i in 0 until array.length()) {
            val capability = array.getString(i)
            require(capability in supportedCapabilities) { "unsupported capability '$capability'" }
            result += capability
        }
        return result
    }

    private fun parseAssets(array: JSONArray?): List<PluginAsset> {
        if (array == null) return emptyList()
        require(array.length() <= MAX_ASSETS_PER_PLUGIN) { "too many declared assets" }
        val seenPaths = mutableSetOf<String>()
        val seenNames = mutableSetOf<String>()
        return List(array.length()) { index ->
            val raw = array.getJSONObject(index)
            val fileName = raw.getString("fileName")
            val assetPath = raw.getString("assetPath")
            val digest = raw.getString("sha256")
            require(fileNamePattern.matches(fileName) && ".." !in fileName) {
                "invalid asset fileName '$fileName'"
            }
            require(sha256Pattern.matches(digest)) { "SHA-256 must be lowercase hexadecimal" }
            val segments = assetPath.split('/')
            require(
                assetPath.startsWith(ASSET_PREFIX) &&
                    segments.size >= 2 &&
                    segments.none { it.isEmpty() || it == "." || it == ".." },
            ) {
                "invalid asset path '$assetPath'"
            }
            require(seenPaths.add(assetPath)) { "duplicate asset path '$assetPath'" }
            require(seenNames.add(fileName)) { "duplicate asset fileName '$fileName'" }
            PluginAsset(fileName = fileName, assetPath = assetPath, sha256 = digest)
        }
    }
}
