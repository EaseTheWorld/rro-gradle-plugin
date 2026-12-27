package io.github.easetheworld.rro

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RroOverlayPluginFunctionalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val agpVersion: String
        get() = System.getProperty("rro.test.agpVersion", "9.3.1")

    private fun resolveAndroidSdkDir(): File? {
        val candidates = listOfNotNull(
            System.getenv("ANDROID_HOME"),
            System.getenv("ANDROID_SDK_ROOT"),
            System.getenv("LOCALAPPDATA")?.let { "$it/Android/Sdk" },
            System.getProperty("user.home")?.let { "$it/Android/Sdk" },
            System.getProperty("user.home")?.let { "$it/Library/Android/sdk" }
        ).map(::File)
        return candidates.firstOrNull { it.isDirectory && File(it, "platforms").isDirectory }
    }

    private fun resolveInstalledCompileSdk(sdkDir: File): Int {
        val platforms = File(sdkDir, "platforms").listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
            .orEmpty()
            .mapNotNull { it.name.removePrefix("android-").substringBefore('.').toIntOrNull() }
        return if (37 in platforms) 37 else platforms.maxOrNull() ?: 37
    }

    private fun writeBaseProjectScaffold(
        projectDir: File,
        sdkDir: File,
        compileSdk: Int,
        includeCustomManifest: Boolean
    ) {
        File(projectDir, "local.properties").outputStream().use { out ->
            java.util.Properties().apply { setProperty("sdk.dir", sdkDir.absolutePath) }.store(out, null)
        }
        File(projectDir, "gradle.properties").writeText(
            """
            org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
            org.gradle.configuration-cache=true
            org.gradle.caching=true
            """.trimIndent() + "\n"
        )
        File(projectDir, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
            }
            rootProject.name = "test-rro"
            """.trimIndent() + "\n"
        )
        val androidBlock = if (includeCustomManifest) {
            """
            android {
                compileSdk = $compileSdk
                defaultConfig {
                    minSdk = 30
                }
                buildTypes {
                    create("staging") {
                        initWith(getByName("debug"))
                    }
                }
            }
            """.trimIndent()
        } else {
            ""
        }
        val rroSdkLines = if (includeCustomManifest) "" else "compileSdk = $compileSdk"
        val baseResConfigLine = if (includeCustomManifest) {
            """baseResDirs(file("base/src/main/res"))"""
        } else {
            """baseResDirs(file("base-core/src/main/res"), file("base-app/src/main/res"))"""
        }
        val pluginsBlock = if (includeCustomManifest) {
            // Also verify plugin order independence (rro-overlay applied BEFORE com.android.application)
            """
            plugins {
                id("io.github.easetheworld.rro-overlay")
                id("com.android.application")
            }
            """.trimIndent()
        } else {
            """
            plugins {
                id("com.android.application")
                id("io.github.easetheworld.rro-overlay")
            }
            """.trimIndent()
        }
        val rroBlock = """
            rroOverlays {
                targetPackage = "com.example.targetapp"
                apkNamePrefix = "SampleRro"
                $baseResConfigLine
                $rroSdkLines

                requiredSystemProperty<Region>("persist.vendor.car.region") {
                    group("overseas", allExcept(Region.KOR))
                }
                requiredSystemProperty<Fuel>("persist.vendor.car.fuel")
            }
        """.trimIndent()
        // For includeCustomManifest, intentionally place rroOverlays {} ABOVE android {} to verify finalizeDsl order independence
        val configBlocks = if (includeCustomManifest) {
            "$rroBlock\n\n$androidBlock"
        } else {
            "$androidBlock\n\n$rroBlock"
        }
        File(projectDir, "build.gradle.kts").writeText(
            """
            $pluginsBlock

            enum class Region { KOR, USA, EUR }
            enum class Fuel { GASOLINE, EV, HEV }

            $configBlocks
            """.trimIndent() + "\n"
        )

        if (includeCustomManifest) {
            File(projectDir, "src/main").apply { mkdirs() }.let {
                File(it, "AndroidManifest.xml").writeText(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                        <application android:hasCode="false" />
                        <overlay
                            android:targetPackage="${'$'}{rroTargetPackage}"
                            android:isStatic="true"
                            android:priority="${'$'}{rroPriority}"
                            android:requiredSystemPropertyName="${'$'}{rroPropName}"
                            android:requiredSystemPropertyValue="${'$'}{rroPropValue}" />
                    </manifest>
                    """.trimIndent() + "\n"
                )
            }
            File(projectDir, "base/src/main/res/values").apply { mkdirs() }.let {
                File(it, "rro_base.xml").writeText(
                    """
                    <resources>
                        <bool name="rro_hipass">true</bool>
                        <string name="rro_port">N/A</string>
                    </resources>
                    """.trimIndent() + "\n"
                )
            }
        } else {
            File(projectDir, "base-core/src/main/res/values").apply { mkdirs() }.let {
                File(it, "rro_core.xml").writeText(
                    """
                    <resources>
                        <bool name="rro_hipass">true</bool>
                        <string name="rro_port">CORE-DEFAULT</string>
                    </resources>
                    """.trimIndent() + "\n"
                )
            }
            File(projectDir, "base-app/src/main/res/values").apply { mkdirs() }.let {
                File(it, "rro_app.xml").writeText(
                    """
                    <resources>
                        <string name="rro_port">N/A</string>
                    </resources>
                    """.trimIndent() + "\n"
                )
            }
        }

        File(projectDir, "overlays/region_overseas/res/values").apply { mkdirs() }.let {
            File(it, "rro.xml").writeText("""<resources><bool name="rro_hipass">false</bool></resources>""")
        }
        File(projectDir, "overlays/region_usa/res/values").apply { mkdirs() }.let {
            File(it, "rro.xml").writeText("""<resources><string name="rro_port">CCS1</string></resources>""")
        }
        File(projectDir, "overlays/fuel_ev/res/values").apply { mkdirs() }.let {
            File(it, "rro.xml").writeText("""<resources><string name="rro_port">EV-STD</string></resources>""")
        }
        File(projectDir, "overlays/region_usa__fuel_ev/res/values").apply { mkdirs() }.let {
            File(it, "rro.xml").writeText("""<resources><string name="rro_port">NACS</string></resources>""")
        }
    }

    @Test
    fun `zero-manifest project packages APKs, reports, OverlayConfig, and reuses configuration cache`() {
        val sdkDir = resolveAndroidSdkDir()
        Assume.assumeNotNull("Skipping TestKit Android build: Android SDK not found", sdkDir)
        val compileSdk = resolveInstalledCompileSdk(sdkDir!!)

        val projectDir = tempFolder.newFolder("rro-zero-manifest")
        writeBaseProjectScaffold(projectDir, sdkDir, compileSdk, includeCustomManifest = false)

        val tasks = listOf(
            "packageAllRrosDebug",
            "generateRroMatrixReport",
            "generateOverlayConfig",
            "check"
        )
        val firstRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(tasks + "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, firstRun.task(":verifyRroOverlays")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, firstRun.task(":packageAllRrosDebug")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, firstRun.task(":generateRroMatrixReport")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, firstRun.task(":generateOverlayConfig")?.outcome)
        assertTrue(
            "Expected Built-in Kotlin to stay disabled (no compile*Kotlin tasks), got tasks: ${firstRun.tasks.map { it.path }}",
            firstRun.tasks.none { it.path.contains("Kotlin") }
        )
        assertTrue("Expected Configuration Cache stored", firstRun.output.contains("Configuration cache entry stored"))

        val apkDir = File(projectDir, "build/outputs/rro/debug")
        val expectedApks = listOf(
            "SampleRro_region_eur.apk",
            "SampleRro_region_usa.apk",
            "SampleRro_fuel_ev.apk",
            "SampleRro_region_usa__fuel_ev.apk"
        )
        for (apkName in expectedApks) {
            val apk = File(apkDir, apkName)
            assertTrue("Missing expected APK: $apkName", apk.isFile && apk.length() > 0L)
        }

        val matrixMd = File(projectDir, "build/reports/rro/rro-matrix.md").readText()
        assertTrue(matrixMd.contains("**NACS** _(region_usa__fuel_ev)_"))

        val configXml = File(projectDir, "build/outputs/rro/aosp/config.xml").readText()
        assertTrue(configXml.contains("""package="com.example.targetapp.rro.region_usa""""))
        assertTrue(
            configXml.indexOf("com.example.targetapp.rro.fuel_ev") <
                configXml.indexOf("com.example.targetapp.rro.region_usa__fuel_ev")
        )

        val secondRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(tasks)
            .build()

        assertTrue(
            "Expected Configuration Cache reused, got:\n${secondRun.output}",
            secondRun.output.contains("Reusing configuration cache")
        )

        val cleanRebuild = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("clean", "packageAllRrosDebug", "generateRroMatrixReport", "generateOverlayConfig")
            .build()

        assertEquals(TaskOutcome.SUCCESS, cleanRebuild.task(":generateRroMainManifest")?.outcome)
        assertEquals(TaskOutcome.FROM_CACHE, cleanRebuild.task(":verifyRroOverlays")?.outcome)
        assertEquals(TaskOutcome.FROM_CACHE, cleanRebuild.task(":generateRroMatrixReport")?.outcome)
        assertEquals(TaskOutcome.FROM_CACHE, cleanRebuild.task(":generateOverlayConfig")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, cleanRebuild.task(":packageAllRrosDebug")?.outcome)
    }

    @Test
    fun `custom manifest template works with placeholders and verifyRroOverlays catches missing base keys`() {
        val sdkDir = resolveAndroidSdkDir()
        Assume.assumeNotNull("Skipping TestKit Android build: Android SDK not found", sdkDir)
        val compileSdk = resolveInstalledCompileSdk(sdkDir!!)

        val projectDir = tempFolder.newFolder("rro-custom-manifest")
        writeBaseProjectScaffold(projectDir, sdkDir, compileSdk, includeCustomManifest = true)

        val okRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("packageAllRrosDebug", "packageAllRrosStaging", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, okRun.task(":packageAllRrosDebug")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, okRun.task(":packageAllRrosStaging")?.outcome)
        assertTrue(File(projectDir, "build/outputs/rro/debug/SampleRro_region_usa.apk").isFile)
        assertTrue(File(projectDir, "build/outputs/rro/staging/SampleRro_region_usa.apk").isFile)

        // Introduce an unknown resource key not declared in base/src/main/res
        File(projectDir, "overlays/region_usa/res/values/rro.xml").writeText(
            """<resources><bool name="rro_typo_not_in_base">true</bool></resources>"""
        )

        val failRun = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("verifyRroOverlays")
            .buildAndFail()

        assertTrue(
            "Expected [Missing Base Resource] failure with file path, got:\n${failRun.output}",
            failRun.output.contains("[Missing Base Resource]") && failRun.output.contains("rro.xml")
        )
    }

    @Test
    fun `framework RRO without baseResDirs builds APKs, matrix report, and OverlayConfig cleanly`() {
        val sdkDir = resolveAndroidSdkDir()
        Assume.assumeNotNull("Skipping TestKit Android build: Android SDK not found", sdkDir)
        val compileSdk = resolveInstalledCompileSdk(sdkDir!!)

        val projectDir = tempFolder.newFolder("rro-no-base")
        File(projectDir, "local.properties").outputStream().use { out ->
            java.util.Properties().apply { setProperty("sdk.dir", sdkDir.absolutePath) }.store(out, null)
        }
        File(projectDir, "gradle.properties").writeText(
            """
            org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
            org.gradle.configuration-cache=true
            org.gradle.caching=true
            """.trimIndent() + "\n"
        )
        File(projectDir, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
            }
            rootProject.name = "framework-rro"
            """.trimIndent() + "\n"
        )
        File(projectDir, "build.gradle.kts").writeText(
            """
            plugins {
                id("com.android.application")
                id("io.github.easetheworld.rro-overlay")
            }

            enum class DriveMode { NORMAL, SPORT }

            rroOverlays {
                targetPackage = "android"
                overlayPackagePrefix = "com.oem.rro.framework"
                apkNamePrefix = "FrameworkRro"
                compileSdk = $compileSdk

                // dirPrefix defaults to snake_case of enum name ("drive_mode")
                requiredSystemProperty<DriveMode>("persist.vendor.car.drive_mode")
            }
            """.trimIndent() + "\n"
        )
        File(projectDir, "overlays/drive_mode_sport/res/values").apply { mkdirs() }.let {
            File(it, "rro.xml").writeText("""<resources><bool name="config_enableAutoPowerModes">true</bool></resources>""")
        }

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments("packageAllRrosDebug", "generateRroMatrixReport", "generateOverlayConfig", "check", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":verifyRroOverlays")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":packageAllRrosDebug")?.outcome)
        assertTrue(
            "Expected skipped base parity note in log, got:\n${result.output}",
            result.output.contains("base parity checks skipped")
        )
        assertTrue(File(projectDir, "build/outputs/rro/debug/FrameworkRro_drive_mode_sport.apk").isFile)
        assertTrue(File(projectDir, "build/reports/rro/rro-matrix.md").readText().contains("_(base)_"))
        assertTrue(File(projectDir, "build/outputs/rro/aosp/config.xml").readText().contains("""package="com.oem.rro.framework.drive_mode_sport""""))
    }
}
