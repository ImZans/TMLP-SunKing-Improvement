package app.com.tmlpocket.feature.plugins

import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginDescriptorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val firstPartyCert = "a".repeat(64)
    private val unknownCert = "b".repeat(64)

    @Test
    fun parsesValidFeaturePluginManifestAndVerifiesAssetDigests() {
        val payload = "hello sunking plugin".toByteArray()
        val digest = PluginDigestVerifier.sha256Hex(payload)
        val manifest = JSONObject()
            .put("protocolVersion", 1)
            .put(
                "plugins",
                JSONArray().put(
                    JSONObject()
                        .put("id", "fps-overlay")
                        .put("displayName", "SunKing FPS Overlay")
                        .put("description", "Lightweight frame-time HUD addon.")
                        .put("category", "tool")
                        .put("minLauncherVersion", "1.0.0")
                        .put("entryPoint", "dev.sunking.plugins.FpsOverlay")
                        .put("capabilities", JSONArray().put("launcher-tool").put("diagnostics"))
                        .put(
                            "assets",
                            JSONArray().put(
                                JSONObject()
                                    .put("fileName", "overlay.json")
                                    .put("assetPath", "sunking-plugin/overlay.json")
                                    .put("sha256", digest),
                            ),
                        ),
                ),
            )

        val result = PluginDescriptorParser.parse(
            packageName = "dev.sunking.plugin.fps",
            packageVersionName = "1.0.0",
            packageVersionCode = 1L,
            signingSha256 = setOf(firstPartyCert),
            json = manifest,
        )

        assertTrue(result.diagnostics.isEmpty())
        assertEquals(1, result.plugins.size)
        val plugin = result.plugins.single()
        assertEquals("dev.sunking.plugin.fps:fps-overlay", plugin.identity)
        assertEquals(PluginCategory.TOOL, plugin.category)
        assertEquals(setOf("launcher-tool", "diagnostics"), plugin.capabilities)
        assertTrue(PluginDigestVerifier.verify(ByteArrayInputStream(payload), digest))
        assertFalse(PluginDigestVerifier.verify(ByteArrayInputStream("tampered".toByteArray()), digest))
    }

    @Test
    fun rejectsPathTraversalInvalidProtocolAndUnknownCapabilities() {
        val badProtocol = JSONObject().put("protocolVersion", 2).put("plugins", JSONArray())
        assertThrows(IllegalArgumentException::class.java) {
            PluginDescriptorParser.parse("dev.sunking.bad", "1.0", 1, emptySet(), badProtocol)
        }

        val badManifest = JSONObject()
            .put("protocolVersion", 1)
            .put(
                "plugins",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "escape-attempt")
                            .put("displayName", "Escape")
                            .put("category", "feature")
                            .put(
                                "assets",
                                JSONArray().put(
                                    JSONObject()
                                        .put("fileName", "evil.json")
                                        .put("assetPath", "sunking-plugin/../secret.json")
                                        .put("sha256", "0".repeat(64)),
                                ),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("id", "bad-cap")
                            .put("displayName", "Bad Cap")
                            .put("category", "feature")
                            .put("capabilities", JSONArray().put("root-shell")),
                    ),
            )

        val result = PluginDescriptorParser.parse("dev.sunking.bad", "1.0", 1, emptySet(), badManifest)
        assertTrue(result.plugins.isEmpty())
        assertEquals(2, result.diagnostics.size)
    }

    @Test
    fun enforcesFirstPartyTrustAndDeveloperModeFallbackAndZeroOverheadWhenEmpty() {
        val assetBytes = "{\"enabled\":true}".toByteArray()
        val assetHash = PluginDigestVerifier.sha256Hex(assetBytes)
        val manifestText = JSONObject()
            .put("protocolVersion", 1)
            .put(
                "plugins",
                JSONArray().put(
                    JSONObject()
                        .put("id", "boss-tools")
                        .put("displayName", "SunKing Boss Tools")
                        .put("category", "gameplay")
                        .put(
                            "assets",
                            JSONArray().put(
                                JSONObject()
                                    .put("fileName", "config.json")
                                    .put("assetPath", "sunking-plugin/config.json")
                                    .put("sha256", assetHash),
                            ),
                        ),
                ),
            )
            .toString()

        var queryCount = 0
        val source = object : PluginPackageSource {
            override fun hostSigningDigests(): Set<String> = setOf(firstPartyCert)
            override fun queryInstalled(): List<InstalledPluginPackage> {
                queryCount++
                return listOf(
                    InstalledPluginPackage(
                        packageName = "dev.sunking.plugin.untrusted",
                        versionName = "0.1.0",
                        versionCode = 1L,
                        signingSha256 = setOf(unknownCert),
                        openAsset = { path ->
                            if (path.endsWith("manifest.json")) ByteArrayInputStream(manifestText.toByteArray())
                            else ByteArrayInputStream(assetBytes)
                        },
                    ),
                )
            }
        }

        val stateFile = File(temp.root, "plugins/state.json")
        val stagingRoot = File(temp.root, "plugins/staged")
        val repo = PluginRepository(source, stateFile, stagingRoot)

        // Zero overhead fast path when state file does not exist.
        assertTrue(repo.activeEnvironment().isEmpty())
        assertEquals(0, queryCount)

        // Untrusted package cannot be enabled until developer mode is turned on.
        val initial = repo.discover()
        assertEquals(PluginTrustStatus.UNTRUSTED, initial.featurePlugins.single().trust)
        assertThrows(IllegalArgumentException::class.java) {
            repo.setEnabled("dev.sunking.plugin.untrusted:boss-tools", true)
        }

        // Enabling developer mode allows enabling and staging verified assets.
        repo.setDeveloperMode(true)
        val enabled = repo.setEnabled("dev.sunking.plugin.untrusted:boss-tools", true)
        val plugin = enabled.featurePlugins.single()
        assertTrue(plugin.enabled)
        assertEquals(PluginTrustStatus.DEVELOPER_LOCAL, plugin.trust)
        assertNotNull(plugin.stagedDirectory)
        assertTrue(File(plugin.stagedDirectory, "config.json").isFile)
        assertEquals(
            "dev.sunking.plugin.untrusted:boss-tools",
            repo.activeEnvironment()["TML_SUNKING_PLUGINS"],
        )

        // Turning developer mode off revokes untrusted plugin and deletes staged files.
        val revoked = repo.setDeveloperMode(false)
        assertFalse(revoked.featurePlugins.single().enabled)
        assertFalse(File(plugin.stagedDirectory, "config.json").exists())
        assertTrue(repo.activeEnvironment().isEmpty())
    }

    @Test
    fun abortsStagingWhenAssetSha256DoesNotMatch() {
        val manifestText = JSONObject()
            .put("protocolVersion", 1)
            .put(
                "plugins",
                JSONArray().put(
                    JSONObject()
                        .put("id", "tampered")
                        .put("displayName", "Tampered")
                        .put("category", "tool")
                        .put(
                            "assets",
                            JSONArray().put(
                                JSONObject()
                                    .put("fileName", "data.json")
                                    .put("assetPath", "sunking-plugin/data.json")
                                    .put("sha256", "0".repeat(64)),
                            ),
                        ),
                ),
            )
            .toString()

        val source = object : PluginPackageSource {
            override fun hostSigningDigests(): Set<String> = setOf(firstPartyCert)
            override fun queryInstalled(): List<InstalledPluginPackage> = listOf(
                InstalledPluginPackage(
                    packageName = "dev.sunking.plugin.tampered",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    signingSha256 = setOf(firstPartyCert),
                    openAsset = { path ->
                        if (path.endsWith("manifest.json")) ByteArrayInputStream(manifestText.toByteArray())
                        else ByteArrayInputStream("corrupted bytes".toByteArray())
                    },
                ),
            )
        }

        val repo = PluginRepository(source, File(temp.root, "state.json"), File(temp.root, "staged"))
        assertThrows(IllegalStateException::class.java) {
            repo.setEnabled("dev.sunking.plugin.tampered:tampered", true)
        }
        assertFalse(repo.discover().featurePlugins.single().enabled)
    }
}
