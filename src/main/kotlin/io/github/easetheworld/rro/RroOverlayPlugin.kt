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
private const val OVERLAY_FLAVOR_DIMENSION = "overlay"
private const val FLATTENED_FLAVOR_NAME = "flattened"
private const val PROPERTIES_FILE_GRADLE_PROP = "rro.propertiesFile"
private val androidPackageSegmentRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]*$")

internal fun isValidAndroidPackageName(pkg: String, allowSingleSegment: Boolean = false): Boolean {
    if (pkg.isEmpty()) return false
    val segments = pkg.split('.')
    if (!allowSingleSegment && segments.size < 2) return false
    return segments.all { androidPackageSegmentRegex.matches(it) }
}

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
    val flattenedSpec: FlattenedRroSpec?,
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

    internal fun finalizeInto(android: ApplicationExtension): FinalizedRroState {
        val targetPkg = targetPackage.trim()
        require(isValidAndroidPackageName(targetPkg, allowSingleSegment = targetPkg == "android")) {
            "[RRO Config Error] 'targetPackage' ('$targetPkg') must be a valid Android package name " +
                "(e.g. 'com.example.settings' or 'android'). Configure it inside the 'rroOverlays { ... }' block."
        }
        targetPackage = targetPkg

        val rroBasePackage = resolvedOverlayPackagePrefix()
        require(isValidAndroidPackageName(rroBasePackage)) {
            "[RRO Config Error] 'overlayPackagePrefix' ('$rroBasePackage') must be a valid multi-segment " +
                "Android package name (e.g. 'com.example.settings.rro')."
        }
        val validatedBaseResDirs = baseResDirs.map { dir ->
            require(dir.isDirectory) {
                "[RRO Config Error] Base resource directory not found: ${dir.path}"
            }
            dir
        }.distinctBy { it.canonicalFile }
        baseResDirs = validatedBaseResDirs

        val (_, targetSpecs) = discoverOverlays(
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
        val flattenedSpec = resolveOptionalFlattenedSpec(rroBasePackage, targetSpecs)
        configureAndroidExtension(android, rroBasePackage, targetSpecs, flattenedSpec)
        val packageTasksByBuildType = registerRroTasks(
            buildTypeNames = android.buildTypes.names.toList(),
            rroBasePackage = rroBasePackage,
            targetSpecs = targetSpecs,
            flattenedSpec = flattenedSpec,
            mainResDirs = mainResDirs
        )
        return FinalizedRroState(
            targetSpecByFlavor = targetSpecs.associateBy { it.flavorName },
            flattenedSpec = flattenedSpec,
            packageTasksByBuildType = packageTasksByBuildType
        )
    }

    private fun resolvePropertiesFile(rawPath: String): File {
        val direct = File(rawPath)
        if (direct.isAbsolute) {
            require(direct.isFile) {
                "[RRO Flatten Error] Properties file not found: ${direct.path}"
            }
            return direct
        }
        val moduleRelative = project.file(rawPath)
        if (moduleRelative.isFile) return moduleRelative
        val rootRelative = project.rootProject.file(rawPath)
        if (rootRelative.isFile) return rootRelative
        throw GradleException(
            "[RRO Flatten Error] Properties file not found at '${moduleRelative.path}' or '${rootRelative.path}'."
        )
    }

    private fun resolveOptionalFlattenedSpec(
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>
    ): FlattenedRroSpec? {
        val rawPath = project.providers.gradleProperty(PROPERTIES_FILE_GRADLE_PROP).orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val resolvedFile = resolvePropertiesFile(rawPath)
        val content = project.providers
            .fileContents(project.layout.file(project.provider { resolvedFile }))
            .asText
            .get()
        val rawSystemProperties = parseSystemPropertiesText(content)
        return resolveFlattenedOverlay(
            properties = properties,
            targetSpecs = targetSpecs,
            rawSystemProperties = rawSystemProperties,
            rroBasePackage = rroBasePackage,
            sourceLabel = resolvedFile.path
        ).also { flat ->
            if (flat.unsetPropertyNames.isNotEmpty()) {
                project.logger.lifecycle(
                    "[rro-overlay] Unset properties in ${resolvedFile.name} (treated as unmatched): " +
                        flat.unsetPropertyNames.joinToString(", ")
                )
            }
            val matchedNames = if (flat.orderedSources.isEmpty()) "none (base only)" else flat.orderedSources.joinToString(" -> ") { it.dirName }
            project.logger.lifecycle(
                "[rro-overlay] Flattened RRO mode (${resolvedFile.name}): config='${flat.configSlug}', sources=[$matchedNames]"
            )
        }
    }

    private fun configureAndroidExtension(
        android: ApplicationExtension,
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>,
        flattenedSpec: FlattenedRroSpec?
    ) {
        configureManifestTemplate(android, isFlattenedMode = flattenedSpec != null)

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

            if (OVERLAY_FLAVOR_DIMENSION !in flavorDimensions) {
                flavorDimensions += OVERLAY_FLAVOR_DIMENSION
            }
            productFlavors {
                if (flattenedSpec != null) {
                    create(FLATTENED_FLAVOR_NAME) {
                        dimension = OVERLAY_FLAVOR_DIMENSION
                        applicationId = flattenedSpec.applicationId
                        manifestPlaceholders["rroTargetPackage"] = targetPackage
                        manifestPlaceholders["rroPriority"] = flattenedSpec.priority.toString()
                        manifestPlaceholders["rroPropName"] = ""
                        manifestPlaceholders["rroPropValue"] = ""
                    }
                } else {
                    targetSpecs.forEach { spec ->
                        create(spec.flavorName) {
                            dimension = OVERLAY_FLAVOR_DIMENSION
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
    }

    private fun configureManifestTemplate(android: ApplicationExtension, isFlattenedMode: Boolean) {
        val customManifestFile = project.file("src/main/AndroidManifest.xml")
        val shouldGenerateDefault = generateManifest ?: !customManifestFile.isFile
        if (!shouldGenerateDefault && !isFlattenedMode) return

        val manifestOut = project.layout.buildDirectory.file("generated/rro/manifest/AndroidManifest.xml")
        val manifestTask = project.tasks.register("generateRroMainManifest", GenerateRroManifestTask::class.java) {
            group = "rro"
            description = if (isFlattenedMode) {
                "Generates unconditional static RRO AndroidManifest.xml template for flattened mode."
            } else {
                "Generates default conditional static RRO AndroidManifest.xml template."
            }
            includeRequiredSystemProperties.set(!isFlattenedMode)
            if (!shouldGenerateDefault && customManifestFile.isFile) {
                sourceCustomManifest.set(customManifestFile)
            }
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
            findByName("debug")?.apply {
                isDebuggable = false
                isMinifyEnabled = false
            }
            findByName("release")?.apply {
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
        val overlayFlavorName = variant.productFlavors
            .firstOrNull { (dimension, _) -> dimension == OVERLAY_FLAVOR_DIMENSION }
            ?.second
            ?: return

        val buildType = variant.buildType ?: return
        val extraFlavorTokens = variant.productFlavors
            .filter { (dimension, _) -> dimension != OVERLAY_FLAVOR_DIMENSION }
            .map { (_, flavor) -> flavor }

        val flat = state.flattenedSpec
        if (flat != null && overlayFlavorName == FLATTENED_FLAVOR_NAME) {
            wireVariantResources(variant, flat.configSlug, flat.orderedSources)
            val outputTargetName = if (extraFlavorTokens.isEmpty()) {
                flat.configSlug
            } else {
                (extraFlavorTokens + flat.configSlug).joinToString("_")
            }
            wireVariantApkInput(
                variant = variant,
                buildType = buildType,
                state = state,
                outputTargetName = outputTargetName,
                layer = 0,
                priority = flat.priority,
                requiredPropNames = "",
                requiredPropValues = "",
                sources = flat.orderedSources
            )
            return
        }

        val spec = state.targetSpecByFlavor[overlayFlavorName] ?: return
        wireVariantResources(variant, spec.targetName, spec.sources)
        val outputTargetName = if (extraFlavorTokens.isEmpty()) {
            spec.targetName
        } else {
            (extraFlavorTokens + spec.targetName).joinToString("_")
        }
        wireVariantApkInput(
            variant = variant,
            buildType = buildType,
            state = state,
            outputTargetName = outputTargetName,
            layer = spec.layer,
            priority = spec.priority,
            requiredPropNames = spec.requiredPropNames,
            requiredPropValues = spec.requiredPropValues,
            sources = spec.sources
        )
    }

    private fun wireVariantResources(
        variant: ApplicationVariant,
        label: String,
        sources: List<RroSourceDirSpec>
    ) {
        when (sources.size) {
            0 -> Unit
            1 -> variant.sources.res?.addStaticSourceDirectory(sources.single().resDir.path)
            else -> {
                val variantCap = variant.name.replaceFirstChar { it.uppercaseChar() }
                val mergeTask = project.tasks.register("mergeRroRes$variantCap", MergeRroResTask::class.java) {
                    group = "rro"
                    description = "Merges overlay resources in priority order for $label (${variant.name})."
                    sources.forEach { src ->
                        orderedSourceDirs.add(project.layout.dir(project.provider { src.resDir }))
                    }
                }
                variant.sources.res?.addGeneratedSourceDirectory(mergeTask, MergeRroResTask::outputDir)
            }
        }
    }

    private fun wireVariantApkInput(
        variant: ApplicationVariant,
        buildType: String,
        state: FinalizedRroState,
        outputTargetName: String,
        layer: Int,
        priority: Int,
        requiredPropNames: String,
        requiredPropValues: String,
        sources: List<RroSourceDirSpec>
    ) {
        val apkDirProvider = variant.artifacts.get(SingleArtifact.APK)
        val artifactsLoader = variant.artifacts.getBuiltArtifactsLoader()
        state.packageTasksByBuildType[buildType]?.configure {
            apkInputs.add(
                project.objects.newInstance(RroApkInput::class.java).apply {
                    targetName.set(outputTargetName)
                    this.layer.set(layer)
                    this.priority.set(priority)
                    this.requiredPropNames.set(requiredPropNames)
                    this.requiredPropValues.set(requiredPropValues)
                    sourceDirNames.set(sources.map { it.dirName })
                    apkDir.set(apkDirProvider)
                    builtArtifactsLoader.set(artifactsLoader)
                }
            )
        }
    }

    private fun toPropertySpecInputs(props: List<RequiredSystemProperty>): List<RroPropertySpecInput> =
        props.map { prop ->
            project.objects.newInstance(RroPropertySpecInput::class.java).apply {
                dirPrefix.set(prop.dirPrefix)
                name.set(prop.name)
                order.set(prop.order)
                values.set(prop.values.map { "${it.dirToken}=${it.propertyValue}" })
                groups.set(prop.groups.mapValues { (_, members) -> members.joinToString(",") { it.dirToken } })
            }
        }

    private fun toOrderedResDirInputs(dirs: List<File>): List<OrderedResDirInput> =
        dirs.map { dir ->
            project.objects.newInstance(OrderedResDirInput::class.java).apply {
                resDir.set(dir)
            }
        }

    private fun registerRroTasks(
        buildTypeNames: List<String>,
        rroBasePackage: String,
        targetSpecs: List<RroTargetSpec>,
        flattenedSpec: FlattenedRroSpec?,
        mainResDirs: List<File>
    ): Map<String, TaskProvider<PackageRroApksTask>> {
        val declaredProperties = properties.toList()
        val resolvedBaseResDirs = baseResDirs.toList()
        val resolvedOverlaysDir = overlaysDir
        val apkNamePrefixValue = apkNamePrefix
        val modulePath = project.path
        val buildDirectory = project.layout.buildDirectory

        val verifyRroOverlays = project.tasks.register("verifyRroOverlays", VerifyRroOverlaysTask::class.java) {
            group = "rro"
            description = "Validates RRO schema, unused groups, main res hygiene, base parity, duplicates, format specifiers, no-ops, and collisions."
            this.rroBasePackage.set(rroBasePackage)
            this.properties.set(toPropertySpecInputs(declaredProperties))
            this.overlaysDir.set(resolvedOverlaysDir)
            this.baseResDirs.set(toOrderedResDirInputs(resolvedBaseResDirs))
            this.mainResDirs.from(mainResDirs)
            this.outputMarkerFile.set(buildDirectory.file("reports/rro/verify.ok"))
        }

        project.tasks.register("generateRroMatrixReport", GenerateRroMatrixReportTask::class.java) {
            group = "rro"
            description = "Simulates all active property configurations and writes Markdown resolution matrix report."
            dependsOn(verifyRroOverlays)
            this.rroBasePackage.set(rroBasePackage)
            this.properties.set(toPropertySpecInputs(declaredProperties))
            this.overlaysDir.set(resolvedOverlaysDir)
            this.baseResDirs.set(toOrderedResDirInputs(resolvedBaseResDirs))
            this.outputMarkdown.set(buildDirectory.file("reports/rro/rro-matrix.md"))
        }

        project.tasks.register("generateOverlayConfig", GenerateOverlayConfigTask::class.java) {
            group = "rro"
            description = "Generates priority-ordered Android 11+ OverlayConfig config.xml."
            dependsOn(verifyRroOverlays)
            this.projectPath.set(modulePath)
            val configEntries = if (flattenedSpec != null) {
                listOf(
                    project.objects.newInstance(RroOverlayConfigEntry::class.java).apply {
                        targetName.set(flattenedSpec.configSlug)
                        applicationId.set(flattenedSpec.applicationId)
                        layer.set(0)
                        priority.set(flattenedSpec.priority)
                        requiredPropNames.set("")
                        requiredPropValues.set("")
                    }
                )
            } else {
                targetSpecs.map { spec ->
                    project.objects.newInstance(RroOverlayConfigEntry::class.java).apply {
                        targetName.set(spec.targetName)
                        applicationId.set(spec.applicationId)
                        layer.set(spec.layer)
                        priority.set(spec.priority)
                        requiredPropNames.set(spec.requiredPropNames)
                        requiredPropValues.set(spec.requiredPropValues)
                    }
                }
            }
            this.entries.set(configEntries)
            val xmlRelativePath = if (flattenedSpec != null) {
                "outputs/rro/flattened/aosp/config.xml"
            } else {
                "outputs/rro/aosp/config.xml"
            }
            this.outputXml.set(buildDirectory.file(xmlRelativePath))
        }

        val packageTasksByBuildType = if (flattenedSpec != null) {
            buildTypeNames.associateWith { buildType ->
                val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
                project.tasks.register("packageAllRros$buildTypeCap") {
                    group = "rro"
                    description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                    doLast {
                        throw GradleException(
                            "[RRO Config Error] Task 'packageAllRros$buildTypeCap' cannot run while '-P$PROPERTIES_FILE_GRADLE_PROP' is set. " +
                                "Remove '-P$PROPERTIES_FILE_GRADLE_PROP' for conditional APKs, or run 'packageFlattenedRro$buildTypeCap' instead."
                        )
                    }
                }
                project.tasks.register("packageFlattenedRro$buildTypeCap", PackageRroApksTask::class.java) {
                    group = "rro"
                    description = "Validates, flattens matching overlays from '-P$PROPERTIES_FILE_GRADLE_PROP', and packages a single unconditional RRO ($buildType) APK."
                    buildTypeName.set(buildType)
                    apkNamePrefix.set(apkNamePrefixValue)
                    outputDir.set(buildDirectory.dir("outputs/rro/flattened/$buildType"))
                }
            }
        } else {
            buildTypeNames.associateWith { buildType ->
                val buildTypeCap = buildType.replaceFirstChar { it.uppercaseChar() }
                project.tasks.register("packageFlattenedRro$buildTypeCap") {
                    group = "rro"
                    description = "Builds a single flattened unconditional RRO ($buildType) APK from '-P$PROPERTIES_FILE_GRADLE_PROP=<path>' (e.g. 'adb shell getprop > properties.txt')."
                    doLast {
                        throw GradleException(
                            "[RRO Flatten Error] Task 'packageFlattenedRro$buildTypeCap' requires '-P$PROPERTIES_FILE_GRADLE_PROP=<path>' " +
                                "(e.g. generated via 'adb shell getprop > properties.txt')."
                        )
                    }
                }
                project.tasks.register("packageAllRros$buildTypeCap", PackageRroApksTask::class.java) {
                    group = "rro"
                    description = "Validates, builds, and collects all conditional RRO ($buildType) APKs into build/outputs/rro/$buildType/."
                    buildTypeName.set(buildType)
                    apkNamePrefix.set(apkNamePrefixValue)
                    outputDir.set(buildDirectory.dir("outputs/rro/$buildType"))
                }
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
