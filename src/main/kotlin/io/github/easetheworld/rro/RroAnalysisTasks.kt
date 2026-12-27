package io.github.easetheworld.rro

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

interface OrderedResDirInput {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val resDir: DirectoryProperty
}

interface RroPropertySpecInput {
    @get:Input
    val dirPrefix: Property<String>

    @get:Input
    val name: Property<String>

    @get:Input
    val order: Property<Int>

    /** Encoded as `"dirToken=propertyValue"` in canonical declaration order. */
    @get:Input
    val values: ListProperty<String>

    /** Map of group `dirAlias` to comma-joined member `dirToken`s. */
    @get:Input
    val groups: MapProperty<String, String>
}

interface RroOverlayConfigEntry {
    @get:Input
    val targetName: Property<String>

    @get:Input
    val applicationId: Property<String>

    @get:Input
    val layer: Property<Int>

    @get:Input
    val priority: Property<Int>

    @get:Input
    val requiredPropNames: Property<String>

    @get:Input
    val requiredPropValues: Property<String>
}

internal fun RroPropertySpecInput.toRequiredSystemProperty(): RequiredSystemProperty {
    val parsedValues = values.get().map { encoded ->
        RroValueSpec(
            dirToken = encoded.substringBefore('='),
            propertyValue = encoded.substringAfter('=')
        )
    }
    val valueByToken = parsedValues.associateBy { it.dirToken }
    val parsedGroups = groups.get().mapValues { (_, csvTokens) ->
        csvTokens.split(',').filter { it.isNotEmpty() }.map { valueByToken.getValue(it) }
    }
    return RequiredSystemProperty(
        dirPrefix = dirPrefix.get(),
        name = name.get(),
        values = parsedValues,
        groups = parsedGroups,
        order = order.get()
    )
}

@CacheableTask
abstract class VerifyRroOverlaysTask : DefaultTask() {
    @get:Input
    abstract val rroBasePackage: Property<String>

    @get:Nested
    abstract val properties: ListProperty<RroPropertySpecInput>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val overlaysDir: DirectoryProperty

    @get:Nested
    abstract val baseResDirs: ListProperty<OrderedResDirInput>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mainResDirs: ConfigurableFileCollection

    @get:OutputFile
    abstract val outputMarkerFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val declaredProperties = properties.get().map { it.toRequiredSystemProperty() }
        val resolvedBaseDirs = baseResDirs.get().map { it.resDir.get().asFile }
        val resolvedMainDirs = mainResDirs.files.filter { it.isDirectory }
        val (sourceSpecs, targetSpecs) = discoverOverlays(
            overlaysRoot = overlaysDir.get().asFile,
            properties = declaredProperties,
            rroBasePackage = rroBasePackage.get()
        )
        val errors = verifyOverlays(
            properties = declaredProperties,
            baseResDirs = resolvedBaseDirs,
            sourceSpecs = sourceSpecs,
            targetSpecs = targetSpecs,
            mainResDirs = resolvedMainDirs
        )
        if (errors.isNotEmpty()) {
            throw GradleException(
                "RRO overlay verification failed with ${errors.size} error(s):\n" +
                    errors.joinToString("\n") { "  - $it" }
            )
        }
        val baseNote = if (resolvedBaseDirs.isEmpty()) {
            " (base parity checks skipped: no baseResDirs configured)"
        } else {
            " against ${resolvedBaseDirs.size} base res dir(s)"
        }
        val summary = "[verifyRroOverlays] OK: Verified ${sourceSpecs.size} overlay directory(ies) -> " +
            "${targetSpecs.size} concrete APK(s) across ${countAllConfigurations(declaredProperties)} configurations" +
            "$baseNote with 0 errors."
        outputMarkerFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("$summary\n", Charsets.UTF_8)
        }
        logger.lifecycle(summary)
    }
}

@CacheableTask
abstract class GenerateRroMatrixReportTask : DefaultTask() {
    @get:Input
    abstract val rroBasePackage: Property<String>

    @get:Nested
    abstract val properties: ListProperty<RroPropertySpecInput>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val overlaysDir: DirectoryProperty

    @get:Nested
    abstract val baseResDirs: ListProperty<OrderedResDirInput>

    @get:OutputFile
    abstract val outputMarkdown: RegularFileProperty

    @TaskAction
    fun generate() {
        val declaredProperties = properties.get().map { it.toRequiredSystemProperty() }
        val resolvedBaseDirs = baseResDirs.get().map { it.resDir.get().asFile }
        val (sourceSpecs, targetSpecs) = discoverOverlays(
            overlaysRoot = overlaysDir.get().asFile,
            properties = declaredProperties,
            rroBasePackage = rroBasePackage.get()
        )
        val mdFile = outputMarkdown.get().asFile
        writeRroMatrixReport(
            properties = declaredProperties,
            baseResDirs = resolvedBaseDirs,
            sourceSpecs = sourceSpecs,
            targetSpecs = targetSpecs,
            mdFile = mdFile
        )
        logger.lifecycle("[generateRroMatrixReport] Generated: ${mdFile.path}")
    }
}

@CacheableTask
abstract class GenerateOverlayConfigTask : DefaultTask() {
    @get:Input
    abstract val projectPath: Property<String>

    @get:Nested
    abstract val entries: ListProperty<RroOverlayConfigEntry>

    @get:OutputFile
    abstract val outputXml: RegularFileProperty

    @TaskAction
    fun generate() {
        val xmlFile = outputXml.get().asFile
        val items = entries.get().map { entry ->
            OverlayConfigEntryData(
                targetName = entry.targetName.get(),
                applicationId = entry.applicationId.get(),
                layer = entry.layer.get(),
                priority = entry.priority.get(),
                requiredPropNames = entry.requiredPropNames.get(),
                requiredPropValues = entry.requiredPropValues.get()
            )
        }
        writeOverlayConfigEntries(
            projectPath = projectPath.get(),
            entries = items,
            configXmlFile = xmlFile
        )
        logger.lifecycle("[generateOverlayConfig] Generated: ${xmlFile.path}")
    }
}
