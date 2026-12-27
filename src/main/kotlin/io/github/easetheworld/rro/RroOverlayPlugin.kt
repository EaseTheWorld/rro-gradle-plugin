package io.github.easetheworld.rro

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.DeviceTestBuilder
import com.android.build.api.variant.HostTestBuilder
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider
import java.io.File

private const val DEFAULT_COMPILE_SDK = 36
private const val DEFAULT_MIN_SDK = 29

@PublishedApi
internal fun defaultDirPrefix(enumClass: Class<out Enum<*>>): String {
    val simpleName = enumClass.simpleName
    require(simpleName.isNotEmpty()) {
        "[RRO Schema Error] Anonymous enum classes must specify an explicit 'dirPrefix'."
    }
    return simpleName
        .replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1_$2")
        .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
        .lowercase()
}

internal data class FinalizedRroState(
    val targetSpecByFlavor: Map<String, RroTargetSpec>,
    val packageTasksByBuildType: Map<String, TaskProvider<PackageRroApksTask>>
)

@RroDsl
open class RroOverlaysExtension(private val project: Project) {
    var targetPackage: String = ""
    var overlayPackagePrefix: String? = null
    var apkNamePrefix: String = project.name
    /**
     * Optional target base `res/` directories used for base-parity verification
     * (`[Missing Base Resource]`, `[Format Specifier Mismatch]`, base `[Redundant Override]`,
     * and base values in `generateRroMatrixReport`).
     *
     * Leave empty to skip base-parity checks (e.g. when targeting `android` framework resources
     * or a prebuilt APK whose resource sources are not in this repository).
     * When multiple directories are provided, later directories override earlier ones
     * (matching Android library-to-app resource merge precedence).
     */
    var baseResDirs: List<File> = emptyList()
    var overlaysDir: File = project.file("overlays")
    var generateManifest: Boolean? = null
    var compileSdk: Int? = null
    var minSdk: Int? = null
    var targetSdk: Int? = null
    var versionCode: Int? = null
    var versionName: String? = null

    internal val properties = mutableListOf<RequiredSystemProperty>()

    fun baseResDirs(vararg dirs: File) {
        baseResDirs = baseResDirs + dirs
    }

    fun baseResDirs(dirs: Iterable<File>) {
        baseResDirs = baseResDirs + dirs
    }

    @PublishedApi
    internal fun <E : Enum<E>> registerEnumProperty(
        name: String,
        dirPrefix: String,
        enumEntries: List<E>,
        block: RequiredSystemPropertyBuilder<E>.() -> Unit
    ) {
        properties += RequiredSystemPropertyBuilder(dirPrefix, name, enumEntries, order = properties.size)
            .apply(block)
            .build()
    }

    inline fun <reified E : Enum<E>> requiredSystemProperty(
        name: String,
        dirPrefix: String = defaultDirPrefix(E::class.java),
        noinline block: RequiredSystemPropertyBuilder<E>.() -> Unit = {}
    ) {
        registerEnumProperty(name, dirPrefix, enumValues<E>().toList(), block)
    }

    internal fun resolvedOverlayPackagePrefix(): String =
        overlayPackagePrefix?.trim()?.takeIf { it.isNotEmpty() } ?: "${targetPackage.trim()}.rro"

    internal fun schemaSignature(): String =
        "${targetPackage.trim()}|${resolvedOverlayPackagePrefix()}|$apkNamePrefix|$properties"

    internal fun finalizeInto(android: ApplicationExtension): FinalizedRroState {
        val targetPkg = targetPackage.trim()
        require(targetPkg.isNotEmpty() && targetPkg.none { it.isWhitespace() }) {
            "[RRO Config Error] 'targetPackage' must be a non-empty Android package name without whitespace. " +
                "Configure it inside the 'rroOverlays { ... }' block."
        }
        targetPackage = targetPkg

        val rroBasePackage = resolvedOverlayPackagePrefix()
        require(rroBasePackage.none { it.isWhitespace() }) {
            "[RRO Config Error] 'overlayPackagePrefix' must not contain whitespace: '$rroBasePackage'"
        }
        val validatedBaseResDirs = baseResDirs.map { dir ->
            require(dir.isDirectory) {
                "[RRO Config Error] Base resource directory not found: ${dir.path}"
            }
            dir
        }.distinctBy { it.canonicalFile }
        baseResDirs = validatedBaseResDirs

        val (sourceSpecs, targetSpecs) = discoverOverlays(
            overlaysRoot = overlaysDir,
            properties = properties,
            rroBasePackage = rroBasePackage
        )
        if (targetSpecs.isEmpty()) {
            val exampleProp = properties.first()
            val exampleDir = "${exampleProp.dirPrefix}_${exampleProp.values.first().dirToken}"
            throw GradleException(
                "[RRO Config Error] No RRO overlay directories found under ${overlaysDir.path}. " +
                    "Create an overlay directory such as '${overlaysDir.name}/$exampleDir/res/values/rro.xml'."
            )
        }

        val mainResDirs = android.sourceSets.getByName("main").res.directories.map { project.file(it) }
        val packageTasksByBuildType = registerRroTasks(sourceSpecs, targetSpecs, mainResDirs)
        configureAndroidExtension(android, rroBasePackage, targetSpecs)
        return FinalizedRroState(
            targetSpecByFlavor = targetSpecs.associateBy { it.flavorName },
            packageTasksByBuildType = packageTasksByBuildType
        )
    }

    private fun configureAndroidExtension(
        android: ApplicationExtension,
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>
    ) {
        configureManifestTemplate(android)

        val resolvedCompileSdk = compileSdk ?: android.compileSdk ?: DEFAULT_COMPILE_SDK
        val resolvedMinSdk = minSdk ?: android.defaultConfig.minSdk ?: DEFAULT_MIN_SDK
        val resolvedTargetSdk = targetSdk ?: android.defaultConfig.targetSdk ?: resolvedCompileSdk
        val resolvedVersionCode = versionCode ?: android.defaultConfig.versionCode ?: 1
        val resolvedVersionName = versionName ?: android.defaultConfig.versionName ?: "1.0"

        android.apply {
            namespace = rroBasePackage
            compileSdk = resolvedCompileSdk
            enableKotlin = false

            defaultConfig {
                minSdk = resolvedMinSdk
                targetSdk = resolvedTargetSdk
                versionCode = resolvedVersionCode
                versionName = resolvedVersionName
            }

            androidResources {
                additionalParameters += listOf(
                    "--no-resource-deduping",
                    "--no-resource-removal"
                )
            }

            dependenciesInfo {
                includeInApk = false
                includeInBundle = false
            }

            lint {
                checkReleaseBuilds = false
                disable += setOf(
                    "MissingApplicationIcon",
                    "ExtraTranslation",
                    "MissingDefaultResource",
                    "UnusedResources"
                )
            }

            configureSigningAndBuildTypes(this)

            flavorDimensions += "overlay"
            productFlavors {
                targetSpecs.forEach { spec ->
                    create(spec.flavorName) {
                        dimension = "overlay"
                        applicationId = spec.applicationId
                        manifestPlaceholders["rroTargetPackage"] = targetPackage
                        manifestPlaceholders["rroPriority"] = spec.priority.toString()
                        manifestPlaceholders["rroPropName"] = spec.requiredPropNames
                        manifestPlaceholders["rroPropValue"] = spec.requiredPropValues
                    }
                }
            }
        }
    }

    private fun configureManifestTemplate(android: ApplicationExtension) {
        val shouldGenerate = generateManifest ?: !project.file("src/main/AndroidManifest.xml").isFile
        if (!shouldGenerate) return

        val manifestOut = project.layout.buildDirectory.file("generated/rro/manifest/AndroidManifest.xml")
        val manifestTask = project.tasks.register("generateRroMainManifest", GenerateRroManifestTask::class.java) {
            group = "rro"
            description = "Generates default conditional static RRO AndroidManifest.xml template."
            outputManifest.set(manifestOut)
            mustRunAfter(project.tasks.named("clean"))
        }
        android.sourceSets.getByName("main").manifest.srcFile(manifestOut.get().asFile)
        project.tasks.named("preBuild") { dependsOn(manifestTask) }
        project.tasks.matching {
            it.name != "generateRroMainManifest" &&
                (it.name.contains("Manifest") || it.name.contains("Lint"))
        }.configureEach {
            dependsOn(manifestTask)
        }
    }

    private fun configureSigningAndBuildTypes(android: ApplicationExtension) {
        val platformStorePath = project.providers.gradleProperty("rro.keystore.file").orNull
        if (platformStorePath != null) {
            android.signingConfigs {
                maybeCreate("platform").apply {
                    storeFile = project.file(platformStorePath)
                    storePassword = project.providers.gradleProperty("rro.keystore.password").getOrElse("")
                    keyAlias = project.providers.gradleProperty("rro.key.alias").getOrElse("platform")
                    keyPassword = project.providers.gradleProperty("rro.key.password").getOrElse("")
                }
            }
        }

        android.buildTypes {
            getByName("debug") {
                isDebuggable = false
                isMinifyEnabled = false
            }
            getByName("release") {
                isMinifyEnabled = false
                if (platformStorePath != null) {
                    signingConfig = android.signingConfigs.getByName("platform")
                } else if (signingConfig == null) {
                    signingConfig = android.signingConfigs.getByName("debug")
                }
            }
        }
    }

    internal fun configureVariant(variant: ApplicationVariant, state: FinalizedRroState) {
        val flavorName = variant.flavorName ?: return
        val spec = state.targetSpecByFlavor[flavorName] ?: return

        if (spec.sources.size == 1) {
            variant.sources.res?.addStaticSourceDirectory(spec.sources.single().resDir.path)
        } else {
            val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
            val mergeTask = project.tasks.register("mergeRroRes$variantCap", MergeRroResTask::class.java) {
                group = "rro"
                description = "Merges shared group/'_or_' and specific overlay resources for ${spec.targetName} (${variant.name})."
                spec.sources.forEach { src ->
                    orderedSourceDirs.add(project.layout.dir(project.provider { src.resDir }))
                }
            }
            variant.sources.res?.addGeneratedSourceDirectory(mergeTask, MergeRroResTask::outputDir)
        }

        val buildType = variant.buildType ?: return
        val apkDirProvider = variant.artifacts.get(SingleArtifact.APK)
        val artifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        state.packageTasksByBuildType[buildType]?.configure {
            apkInputs.add(
                project.objects.newInstance(RroApkInput::class.java).apply {
                    targetName.set(spec.targetName)
                    layer.set(spec.layer)
                    priority.set(spec.priority)
                    requiredPropNames.set(spec.requiredPropNames)
                    requiredPropValues.set(spec.requiredPropValues)
                    sourceDirNames.set(spec.sources.map { it.dirName })
                    apkDir.set(apkDirProvider)
                    builtArtifactsLoader.set(artifactsLoader)
                }
            )
        }
    }

    private fun registerRroTasks(
        sourceSpecs: List<RroSourceDirSpec>,
        targetSpecs: List<RroTargetSpec>,
        mainResDirs: List<File>
    ): Map<String, TaskProvider<PackageRroApksTask>> {
        val schemaSig = schemaSignature()
        val declaredProperties = properties.toList()
        val resolvedBaseResDirs = baseResDirs.toList()
        val resolvedOverlaysDir = overlaysDir
        val apkNamePrefixValue = apkNamePrefix
        val modulePath = project.path
        val buildDirectory = project.layout.buildDirectory

        val verifyRroOverlays = project.tasks.register("verifyRroOverlays") {
            group = "rro"
            description = "Validates RRO schema, unused groups, main res hygiene, base parity, duplicates, format specifiers, no-ops, and collisions."

            val markerOutput = buildDirectory.file("reports/rro/verify.ok")
            inputs.property("rroSchema", schemaSig)
            inputs.property("baseResDirCount", resolvedBaseResDirs.size)
            inputs.dir(resolvedOverlaysDir)
            resolvedBaseResDirs.forEachIndexed { index, dir ->
                inputs.dir(dir).withPropertyName("baseResDir_$index")
            }
            mainResDirs.filter { it.exists() }.forEachIndexed { index, dir ->
                inputs.dir(dir).withPropertyName("mainResDir_$index")
            }
            outputs.file(markerOutput)

            doLast {
                val errors = verifyOverlays(
                    properties = declaredProperties,
                    baseResDirs = resolvedBaseResDirs,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mainResDirs = mainResDirs
                )
                if (errors.isNotEmpty()) {
                    throw GradleException(
                        "RRO overlay verification failed with ${errors.size} error(s):\n" +
                            errors.joinToString("\n") { "  - $it" }
                    )
                }
                val baseNote = if (resolvedBaseResDirs.isEmpty()) {
                    " (base parity checks skipped: no baseResDirs configured)"
                } else {
                    " against ${resolvedBaseResDirs.size} base res dir(s)"
                }
                val summary = "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} overlay directory(ies) -> " +
                    "${targetSpecs.size} concrete APK(s) across ${countAllConfigurations(declaredProperties)} configurations" +
                    "$baseNote with 0 errors."
                markerOutput.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("$summary\n", Charsets.UTF_8)
                }
                logger.lifecycle(summary)
            }
        }

        project.tasks.register("generateRroMatrixReport") {
            group = "rro"
            description = "Simulates all active property configurations and writes Markdown resolution matrix report."
            dependsOn(verifyRroOverlays)

            val mdOutput = buildDirectory.file("reports/rro/rro-matrix.md")
            inputs.property("rroSchema", schemaSig)
            inputs.property("baseResDirCount", resolvedBaseResDirs.size)
            inputs.dir(resolvedOverlaysDir)
            resolvedBaseResDirs.forEachIndexed { index, dir ->
                inputs.dir(dir).withPropertyName("baseResDir_$index")
            }
            outputs.file(mdOutput)

            doLast {
                val mdFile = mdOutput.get().asFile
                writeRroMatrixReport(
                    properties = declaredProperties,
                    baseResDirs = resolvedBaseResDirs,
                    sourceSpecs = sourceSpecs,
                    targetSpecs = targetSpecs,
                    mdFile = mdFile
                )
                logger.lifecycle("[generateRroMatrixReport] Generated: ${mdFile.path}")
            }
        }

        project.tasks.register("generateOverlayConfig") {
            group = "rro"
            description = "Generates priority-ordered Android 11+ OverlayConfig config.xml."
            dependsOn(verifyRroOverlays)

            val configXmlOut = buildDirectory.file("outputs/rro/aosp/config.xml")
            inputs.property("rroSchema", schemaSig)
            inputs.dir(resolvedOverlaysDir)
            outputs.file(configXmlOut)

            doLast {
                val xmlFile = configXmlOut.get().asFile
                writeOverlayConfigXml(
                    projectPath = modulePath,
                    targetSpecs = targetSpecs,
                    configXmlFile = xmlFile
                )
                logger.lifecycle("[generateOverlayConfig] Generated: ${xmlFile.path}")
            }
        }

        val packageTasksByBuildType = listOf("debug", "release").associateWith { buildType ->
            val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
            project.tasks.register("packageAllRros$buildTypeCap", PackageRroApksTask::class.java) {
                group = "rro"
                description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                buildTypeName.set(buildType)
                apkNamePrefix.set(apkNamePrefixValue)
                outputDir.set(buildDirectory.dir("outputs/rro/$buildType"))
            }
        }

        project.tasks.named("preBuild") {
            dependsOn(verifyRroOverlays)
        }

        project.tasks.named("check") {
            dependsOn(verifyRroOverlays)
        }

        return packageTasksByBuildType
    }
}

class RroOverlayPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create("rroOverlays", RroOverlaysExtension::class.java, project)
        var agpApplied = false

        project.plugins.withId("com.android.application") {
            agpApplied = true
            val androidComponents = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
            var finalizedState: FinalizedRroState? = null

            androidComponents.finalizeDsl { android ->
                finalizedState = extension.finalizeInto(android)
            }
            androidComponents.beforeVariants { variantBuilder ->
                variantBuilder.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = false
                variantBuilder.deviceTests[DeviceTestBuilder.ANDROID_TEST_TYPE]?.enable = false
            }
            androidComponents.onVariants { variant ->
                val state = finalizedState ?: return@onVariants
                extension.configureVariant(variant, state)
            }
        }

        project.afterEvaluate {
            if (!agpApplied) {
                throw GradleException(
                    "Plugin 'com.android.application' must be applied alongside 'io.github.easetheworld.rro-overlay'."
                )
            }
        }
    }
}
