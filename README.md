# rro-gradle-plugin

A Gradle plugin for building **layered, conditional static Android Runtime Resource Overlay (RRO) APKs** from a **single Gradle module** — designed for Android Automotive (AAOS) and multi-SKU platform applications targeting **AGP 9+**.

## Why?

Conventional RRO setups suffer from combinatorial APK explosion (a full Cartesian product of hardware/region/powertrain SKUs), multi-module boilerplate, AOSP's lack of native `OR` conditions in `requiredSystemProperty*`, and silent runtime failures from typos or overlay collisions.

`io.github.easetheworld.rro-overlay` solves this with:

- **Single-Module Convention Over Configuration**: Add a new overlay by creating `overlays/<condition>/res/` — no edits to `build.gradle.kts`, no per-overlay modules, and no hand-written `AndroidManifest.xml` required.
- **Type-Safe Kotlin Enum DSL**: Declare orthogonal `requiredSystemProperty<E>` schemas with compile-time `group(...)`, `or`, `allExcept(...)`, and `-` set algebra.
- **Zero-Bloat `group` / `_or_` Merging**: Shared overlays (e.g. `region_overseas`, `fuel_ev_or_hev`) merge broad-to-specific into concrete target APKs via `@CacheableTask` (`MergeRroResTask`) without producing redundant APKs.
- **11 Build-Time Safety Checks**: Catches schema/casing/order mistakes, duplicate overlay scopes, unused groups, `src/main/res` contamination, missing base resources, duplicate resource keys, `<string>` format specifier mismatches, no-op redundant overrides, intra-target conflicts, and cross-layer collisions before packaging.
- **AGP 9 Ready**: Uses public `gradle-api` exclusively, disables Built-in Kotlin (`enableKotlin = false`) so `kotlin-stdlib` never bloats RRO `classes.dex`, wires APKs through `SingleArtifact.APK` + `BuiltArtifactsLoader`, and supports Gradle Configuration Cache & Build Cache.
- **Android 11–17+ `OverlayConfig` & Matrix Reports**: Generates priority-ordered `config.xml` and a full Markdown resolution matrix simulating every property combination.

## Requirements

- **Gradle**: `9.5+`
- **Android Gradle Plugin (AGP)**: `9.x` (compiled against public `gradle-api:9.3.1`)
- **JDK**: `17+`

## Installation

### Option 1: Composite Build (recommended during local development)

In your consuming project's `settings.gradle.kts`:

```kotlin
pluginManagement {
    includeBuild("../rro-gradle-plugin")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
```

### Option 2: Maven Local

Publish locally from this repository:

```bash
./gradlew publishToMavenLocal
```

Then in your consuming project's `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        mavenLocal()
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
```

And apply in your RRO module's `build.gradle.kts`:

```kotlin
plugins {
    id("com.android.application")
    id("io.github.easetheworld.rro-overlay") version "0.1.0"
}
```

### Option 3: JitPack

In `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "io.github.easetheworld.rro-overlay") {
                useModule("com.github.EaseTheWorld:rro-gradle-plugin:${requested.version}")
            }
        }
    }
}
```

## Quick Start

### 1. Module Layout

```text
rro-settings/
├── build.gradle.kts
├── base/                           # Optional nested Android library holding Layer 0 fallback resources
│   └── src/main/res/values/
│       └── rro_flags.xml
└── overlays/                       # Convention-discovered conditional overlays
    ├── steering_rhd/res/values/
    ├── region_overseas/res/values/
    ├── region_usa/res/values/
    ├── region_eur/res/values/
    ├── fuel_electrified/res/values/
    ├── fuel_ev/res/values/
    ├── fuel_hev/res/values/
    └── region_usa__fuel_ev/res/values/
```

> **Zero-boilerplate manifest**: If `src/main/AndroidManifest.xml` is omitted, the plugin automatically generates a `<manifest><application android:hasCode="false" /><overlay .../></manifest>` per variant. If you need custom manifest attributes (such as `android:targetName`), provide your own `src/main/AndroidManifest.xml` using placeholders `${rroTargetPackage}`, `${rroPriority}`, `${rroPropName}`, and `${rroPropValue}`.

### 2. Configure `build.gradle.kts`

```kotlin
import io.github.easetheworld.rro.RroPropertyValue

plugins {
    id("com.android.application")
    id("io.github.easetheworld.rro-overlay") version "0.1.0"
}

enum class Steering { LHD, RHD }
enum class Region { KOR, USA, EUR }
enum class Fuel { GASOLINE, EV, HEV }

// Optional: customize raw Android property string when it differs from enum.name
enum class Trim(override val propertyValue: String) : RroPropertyValue {
    BASE("base"),
    GT_LINE("gt-line")
}

rroOverlays {
    targetPackage = "com.example.settings"
    apkNamePrefix = "SettingsRro"
    // Optional target base res/ directories (0, 1, or N).
    // Omit to skip base-parity checks (e.g. for `targetPackage = "android"` or prebuilt APKs).
    // When multiple directories are listed, later directories override earlier ones.
    baseResDirs(
        file("base/src/main/res")
        // file("../core-ui/src/main/res"),
        // file("../app/src/main/res"),
    )
    // Optional overrides (omitted values respect existing `android { ... }` settings regardless of block order,
    // falling back to the defaults below):
    // overlayPackagePrefix = "$targetPackage.rro" // override e.g. for targetPackage = "android"
    // generateManifest = true    // auto-generates manifest when src/main/AndroidManifest.xml is absent
    // overlaysDir = file("overlays")
    // compileSdk = 36
    // minSdk = 29                // Android 10+ (supports multi-property AND & static RRO)
    // targetSdk = compileSdk     // tracks compileSdk by default (AGP 9 convention)
    // versionCode = 1
    // versionName = "1.0"

    // dirPrefix defaults to snake_case of the enum name (e.g. DriveMode -> "drive_mode"); pass dirPrefix = "..." to override.
    requiredSystemProperty<Steering>("persist.vendor.car.steering")

    requiredSystemProperty<Region>("persist.vendor.car.region") {
        group("overseas", allExcept(Region.KOR))
    }

    requiredSystemProperty<Fuel>("persist.vendor.car.fuel") {
        val electrified = group("electrified", allExcept(Fuel.GASOLINE))
        // Set algebra is also supported:
        // group("ev_only_subset", electrified - Fuel.HEV)
    }
}
```

## Overlay Directory Grammar

Directory names under `overlays/` follow a single POSIX-safe lowercase grammar (`[a-z0-9_]`):

| Pattern | Meaning | Concrete APKs Generated |
| :--- | :--- | :--- |
| `steering_rhd` | `steering == RHD` | `steering_rhd` |
| `region_overseas` | `region ∈ {USA, EUR}` (named group) | `region_usa`, `region_eur` |
| `fuel_ev_or_hev` | `fuel ∈ {EV, HEV}` (inline same-property OR) | `fuel_ev`, `fuel_hev` |
| `region_usa__fuel_ev` | `region == USA && fuel == EV` (Layer 2 AND) | `region_usa__fuel_ev` |
| `region_overseas__fuel_ev` | `(region ∈ {USA, EUR}) && fuel == EV` | `region_usa__fuel_ev`, `region_eur__fuel_ev` |

### Priority Formula

Priorities are deterministically computed by layer and declaration order (`order = 0, 1, 2, ...`):

```text
priority = layer * 1000 + sum((property.order + 1) * 10)
```

- **Layer 1**: `1010`, `1020`, `1030` ...
- **Layer 2**: `2030`, `2040`, `2050` ...
- **Layer 3**: `3060` ...

```mermaid
flowchart LR
    S["overlays/<br/>(group / _or_ / __)"] --> P["Discover & Verify<br/>(11 build-time checks)"]
    P --> M["MergeRroResTask<br/>(broad -> specific)"]
    M --> A["AGP 9 Packaging<br/>(enableKotlin = false)"]
    A --> O["packageAllRros{Debug,Release}<br/>SettingsRro_<target>.apk"]
    P --> R["generateRroMatrixReport<br/>generateOverlayConfig"]
```

## Gradle Tasks

| Task | Description |
| :--- | :--- |
| `verifyRroOverlays` | Runs all 11 static checks (wired into `preBuild` and `check`). |
| `packageAllRrosDebug` | Builds and collects all concrete debug RRO APKs into `build/outputs/rro/debug/`. |
| `packageAllRrosRelease` | Builds and collects all concrete release RRO APKs into `build/outputs/rro/release/`. *(Custom buildTypes such as `staging` also get `packageAllRros<BuildType>` automatically.)* |
| `packageFlattenedRroDebug` / `Release` | Flattens all matching overlays for a target device's `-Prro.propertiesFile=<path>` into a single unconditional static RRO APK under `build/outputs/rro/flattened/<buildType>/`. |
| `generateRroMatrixReport` | Simulates all active property combinations and writes `build/reports/rro/rro-matrix.md`. |
| `generateOverlayConfig` | Writes priority-ordered Android 11–17+ `OverlayConfig` to `build/outputs/rro/aosp/config.xml` (or `build/outputs/rro/flattened/aosp/config.xml` in flattened mode). |

### Flattened Single Unconditional RRO APK (Dedicated-Image Mode)

For dedicated vehicle/SKU images that ship a **single unconditional static RRO APK** (without `requiredSystemProperty*`) instead of a conditional APK set, pass a properties snapshot file via `-Prro.propertiesFile`:

```bash
# Capture directly from a device (supports both `[key]: [value]` getprop output and `key=value` .prop files)
adb shell getprop > properties.txt

./gradlew :rro-settings:packageFlattenedRroRelease \
  -Prro.propertiesFile=properties.txt
```

- Matches against the declared Android system property keys (e.g. `persist.vendor.car.region`, not folder aliases) and merges all matching overlays in priority order (L1 → L2 → L3, broad → specific).
- Strips `android:requiredSystemPropertyName` / `Value` from the packaged manifest (works with both auto-generated and custom `src/main/AndroidManifest.xml`).
- Outputs a single APK (`build/outputs/rro/flattened/release/<apkNamePrefix>_<configSlug>.apk`) and single-entry `OverlayConfig` (`generateOverlayConfig`).

### Platform Signing (Release)

Supply platform keystore credentials via Gradle properties (CLI `-P` or `gradle.properties`):

```bash
./gradlew :rro-settings:packageAllRrosRelease \
  -Prro.keystore.file=/path/to/platform.keystore \
  -Prro.keystore.password=... \
  -Prro.key.alias=platform \
  -Prro.key.password=...
```

### Android 11–17+ `OverlayConfig` Note

When preloading RRO APKs onto a system/product/vendor partition that includes `/<partition>/overlay/config/config.xml`, Android ignores manifest `android:isStatic` and `android:priority` in favor of declaration order and `mutable="false" enabled="true"` in `config.xml`, while still evaluating `android:requiredSystemPropertyName` / `Value` at boot. Ship the output of `generateOverlayConfig` alongside your APKs.

## Build-Time Verification Checks

1. **Schema & Naming Validation** — lowercase dirs, `[a-z]`-prefixed non-`test` `dirPrefix`, canonical property/token order, valid tokens/groups (aggregates all folder errors in a single report).
2. **`[Duplicate Overlay Scope]`** — prevents two folders (e.g. `region_overseas` and `region_usa_or_eur`) from targeting the exact same APK set.
3. **`[Unused Group]`** — flags declared `group(...)` aliases never referenced by any overlay directory.
4. **`[Main Res Contamination]`** — ensures module main `res/` directories remain empty so resources never bleed into every RRO APK.
5. **`[Empty Overlay]`** — rejects overlay directories with no resources.
6. **`[Duplicate Resource in Base]` / `[Duplicate Resource in Overlay]`** — catches duplicate keys across XML files within the same directory (with file paths; across multiple `baseResDirs`, later directories override earlier ones).
7. **`[Missing Base Resource]`** — verifies every overlaid resource exists in `baseResDirs` with matching type, reporting source file path, type-mismatch diagnostics, and typo suggestions (skipped when `baseResDirs` is omitted).
8. **`[Format Specifier Mismatch]`** — checks `<string>` formatter placeholders (`%s`, `%1$d`, `%tY`, ignoring `%%` and `formatted="false"`) against effective base strings with source file paths (skipped when `baseResDirs` is omitted).
9. **`[Intra-Target Collision]`** — detects conflicting values from equally specific shared overlays feeding the same target APK.
10. **`[Overlay Collision]`** — simulates every property combination and requires an explicit higher-layer resolution overlay when multiple same-layer APKs override the same key.
11. **`[Redundant Override]`** — detects no-op overrides (with source file paths) whose value already matches an unambiguous inherited layer or (when `baseResDirs` is configured) base.

## License

Apache License 2.0 — see [LICENSE](LICENSE).
