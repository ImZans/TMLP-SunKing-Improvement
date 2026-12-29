# SunKing Plugin System (v1)

TMLP SunKing keeps the base launcher APK lean for low-end Android devices. Optional features, gameplay tweaks, tools, and themes are delivered through the **SunKing First-Party Plugin System** so disabled or uninstalled features consume **zero RAM, zero background threads, and zero APK space** in the core launcher.

## Hybrid Plugin Architecture

SunKing supports two complementary plugin formats under one unified registry (`feature/plugins`):

1. **Companion Feature Plugin APKs (`companion_apk`)**
   - Standalone Android APKs signed with the same first-party SunKing release keystore (or enabled locally via Developer Plugin Mode).
   - Discovered lazily via Android package visibility (`dev.sunking.tmlp.action.FEATURE_PLUGIN`).
   - Best suited for optional UI tools, themes, offline translation engines, diagnostic packs, or native assets.
   - Zero runtime cost when no plugin APKs are installed or enabled: the launcher does not bind services or load classes during startup.

2. **Gameplay Code Plugins (`code_patch` — `.tmlpatch` / `.cs`)**
   - Lightweight C# patches managed through the launcher's existing `CodePatchStore` (`feature/patches`).
   - Best suited for optional Terraria / tModLoader gameplay adjustments (for example, optional boss overlays, HUD tweaks, or mod adapters removed from the default APK).

---

## Companion Feature Plugin APK Contract (Protocol v1)

### 1. AndroidManifest Marker Service

Declare a non-running marker `<service>` in the plugin APK's `AndroidManifest.xml` so the launcher can discover it without executing code in the plugin package:

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.sunking.plugin.example">

    <application android:hasCode="false" android:label="SunKing Example Plugin">
        <service
            android:name=".SunKingPluginMarkerService"
            android:exported="true"
            android:enabled="true">
            <intent-filter>
                <action android:name="dev.sunking.tmlp.action.FEATURE_PLUGIN" />
            </intent-filter>
        </service>
    </application>
</manifest>
```

### 2. Plugin Manifest (`assets/sunking-plugin/manifest.json`)

Place the descriptor at `assets/sunking-plugin/manifest.json` inside the plugin APK (maximum 64 KiB):

```json
{
  "protocolVersion": 1,
  "plugins": [
    {
      "id": "fps-overlay",
      "displayName": "SunKing FPS Overlay",
      "description": "Optional lightweight frame-time and memory HUD addon.",
      "category": "tool",
      "minLauncherVersion": "1.0.0",
      "entryPoint": "dev.sunking.plugins.FpsOverlay",
      "capabilities": ["launcher-tool", "diagnostics"],
      "assets": [
        {
          "fileName": "overlay-config.json",
          "assetPath": "sunking-plugin/overlay-config.json",
          "sha256": "<lowercase-64-char-sha256>"
        }
      ]
    }
  ]
}
```

### Field Validation Rules

| Field | Rule |
| --- | --- |
| `protocolVersion` | Must be `1`. |
| `id` | `^[a-z0-9][a-z0-9._-]{0,63}$` (unique per package). |
| `displayName` | Non-empty string, max 80 characters. |
| `description` | Optional string, max 500 characters. |
| `category` | One of `feature`, `gameplay`, `theme`, `tool`. |
| `capabilities` | Subset of `gameplay-patch`, `launcher-tool`, `theme-pack`, `offline-translation`, `diagnostics`, `controls-preset`. |
| `assets[].fileName` | Safe single filename (`^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$`, no `..`). |
| `assets[].assetPath` | Must begin with `sunking-plugin/` with no `.` or `..` segments. |
| `assets[].sha256` | Lowercase 64-character hex SHA-256 digest verified before staging into app-private storage. |

---

## Trust & Verification Model

1. **First-Party Signing Match (`trusted`)**: `AndroidPluginPackageSource` compares the plugin APK's signing certificate SHA-256 against the launcher's own APK signing certificate. Any companion APK built and signed with your SunKing release keystore is trusted automatically without hardcoding secrets in Git.
2. **Developer Plugin Mode (`developer`)**: Disabled by default. When toggled on via `plugins.setDevMode`, local debug/unsigned companion APKs can be tested on device. Disabling Developer Plugin Mode immediately revokes untrusted plugins and deletes their staged assets.
3. **SHA-256 Asset Staging**: Enabling a companion plugin streams every declared asset into app-private `files/plugins/staged/<hash>/` and checks its SHA-256 digest before atomically committing the directory. Mismatches abort cleanly without leaving partial files behind.

---

## Launcher Request API

The launcher exposes the plugin registry over its existing request bus (`RequestRoute` / `LauncherController`):

- `plugins.list` (`RequestRoute.DETAILS`): Returns `{ protocolVersion, developerMode, plugins: [...], diagnostics: [...] }` combining discovered companion APKs and installed `.tmlpatch` / `.cs` gameplay plugins.
- `plugins.toggle` (`RequestRoute.SERIALIZED`, requires stopped game): Enables or disables a companion plugin (`id`, `enabled`) or delegates `code:` IDs to `PatchRepository`.
- `plugins.setDevMode` (`RequestRoute.SERIALIZED`, requires stopped game): Toggles local developer plugin trust mode (`enabled`).

When one or more companion plugins are enabled, launch preparation sets `TML_SUNKING_PLUGINS` (comma-separated active identities) and `TML_SUNKING_PLUGINS_DIR` (verified private staging root). When no companion plugins are enabled, `PluginRepository.activeEnvironment()` returns immediately without querying `PackageManager`.

---

## Recommended First-Party Repository Layout

Keep first-party plugins in a dedicated repository (for example, `ImZans/TMLP-SunKing-Plugins`):

```text
TMLP-SunKing-Plugins/
  plugins/
    fps-overlay/          Companion APK Gradle module
    offline-translation/  Optional offline translation companion APK
    boss-cursor/          Optional .tmlpatch gameplay plugin
  catalog.json            Signed plugin catalog metadata for future in-app downloads
```
