package io.github.easetheworld.rro

import java.io.File

private const val MAX_MATRIX_ROWS = 4_096L

private fun escapeMdCell(text: String): String =
    text.replace("|", "\\|").replace(Regex("\\r?\\n"), " ")

private fun sanitizeXmlComment(text: String): String =
    text.replace("--", "- -").trimEnd('-')

private fun escapeXmlAttr(text: String): String = text
    .replace("&", "&amp;")
    .replace("\"", "&quot;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")

internal fun writeRroMatrixReport(
    properties: List<RequiredSystemProperty>,
    baseResDirs: List<File>,
    sourceSpecs: List<RroSourceDirSpec>,
    targetSpecs: List<RroTargetSpec>,
    mdFile: File
) {
    val baseResources = scanBaseResDirs(baseResDirs).resources
    val sourceResMaps = sourceSpecs.associateWith { scanAndroidResDir(it.resDir).resources }
    val targetMergedResources = targetSpecs.associateWith { spec ->
        resolveTargetMergedResources(spec, sourceResMaps).merged
    }

    // Track only keys overridden by at least one overlay so pointing baseResDirs at full app modules
    // does not flood the matrix with hundreds of unrelated non-overlaid resources.
    val trackedKeys = targetMergedResources.values
        .flatMapTo(linkedSetOf()) { it.keys }
        .sortedWith(compareBy<RroResourceKey> { it.type }.thenBy { it.name }.thenBy { it.qualifier })

    val ambiguousNames = trackedKeys.groupBy { it.name }.filterValues { it.size > 1 }.keys
    val referencedPrefixes = targetSpecs.flatMapTo(hashSetOf()) { spec ->
        spec.conditions.map { it.property.dirPrefix }
    }
    val activeProperties = properties.filter { it.dirPrefix in referencedPrefixes }
    val unreferencedProperties = properties.filter { it.dirPrefix !in referencedPrefixes }
    val activeConfigCount = countAllConfigurations(activeProperties)
    val totalSchemaConfigCount = countAllConfigurations(properties)

    val md = buildString {
        appendLine("# Conditional RRO Resolution Matrix ($activeConfigCount Active Configurations)")
        appendLine()
        if (unreferencedProperties.isNotEmpty()) {
            val omittedLabel = unreferencedProperties.joinToString(", ") { "`${it.dirPrefix}`" }
            appendLine(
                "> Properties without any overlay directories are omitted from matrix dimensions ($omittedLabel; " +
                    "$totalSchemaConfigCount total schema combinations)."
            )
            appendLine()
        }
        appendLine("## Concrete RRO APKs (${targetSpecs.size} APKs from ${sourceSpecs.size} Overlay Directories)")
        appendLine()
        appendLine("| Concrete APK | Layer | Priority | Contributing Overlays (broad -> specific) | Required System Properties |")
        appendLine("| :--- | :---: | :---: | :--- | :--- |")
        for (spec in targetSpecs) {
            val condExpr = spec.conditions.joinToString(" && ") { "${it.property.name}=${it.value.propertyValue}" }
            val sourcesLabel = spec.sources.joinToString(" -> ") { "`${it.dirName}`" }
            appendLine("| `${spec.targetName}` | L${spec.layer} | `${spec.priority}` | $sourcesLabel | `$condExpr` |")
        }
        appendLine()
        appendLine("## Effective Resource Values Across All $activeConfigCount Active Combinations")
        appendLine()

        if (activeConfigCount > MAX_MATRIX_ROWS) {
            appendLine(
                "> Matrix table skipped: $activeConfigCount active property combinations exceed the report limit ($MAX_MATRIX_ROWS)."
            )
        } else {
            val allConfigs = generateAllConfigurations(activeProperties)
            val headerCols = listOf("Configuration", "Active APKs") + trackedKeys.map { key ->
                val label = if (key.name in ambiguousNames || key.qualifier.isNotEmpty()) key.toString() else key.name
                "`$label`"
            }
            appendLine("| ${headerCols.joinToString(" | ")} |")
            appendLine("| ${headerCols.joinToString(" | ") { ":---" }} |")

            for (config in allConfigs) {
                val configLabel = activeProperties.joinToString(" / ") { config.getValue(it.dirPrefix).propertyValue }
                val activeSpecs = targetSpecs.filter { it.matches(config) }.sortedBy { it.priority }
                val activeLabel = if (activeSpecs.isEmpty()) "(Base Only)" else activeSpecs.joinToString(", ") { "`${it.targetName}`" }

                val rowCols = listOf("`$configLabel`", activeLabel) + trackedKeys.map { key ->
                    val winningEntry = activeSpecs.mapNotNull { targetMergedResources[it]?.get(key) }.lastOrNull()
                    if (winningEntry != null) {
                        "**${escapeMdCell(winningEntry.resource.displayValue)}** _(${winningEntry.originDir})_"
                    } else if (baseResDirs.isEmpty()) {
                        "_(base)_"
                    } else {
                        escapeMdCell(baseResources[key]?.displayValue ?: "")
                    }
                }
                appendLine("| ${rowCols.joinToString(" | ")} |")
            }
        }
    }

    mdFile.parentFile.mkdirs()
    mdFile.writeText(md, Charsets.UTF_8)
}

internal data class OverlayConfigEntryData(
    val targetName: String,
    val applicationId: String,
    val layer: Int,
    val priority: Int,
    val requiredPropNames: String,
    val requiredPropValues: String
)

internal fun writeOverlayConfigEntries(
    projectPath: String,
    entries: List<OverlayConfigEntryData>,
    configXmlFile: File
) {
    val sorted = entries.sortedWith(compareBy<OverlayConfigEntryData> { it.priority }.thenBy { it.targetName })
    val taskPath = if (projectPath == ":") ":generateOverlayConfig" else "$projectPath:generateOverlayConfig"

    val xml = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<!-- Auto-generated by ${sanitizeXmlComment(taskPath)} -->")
        appendLine("<!-- Order determines precedence in Android 11+ OverlayConfig (bottom = highest priority) -->")
        appendLine("<config>")
        for (entry in sorted) {
            val commentText = if (entry.layer == 0) {
                "Flattened | priority=${entry.priority} | unconditional (${entry.targetName})"
            } else {
                "Layer ${entry.layer} | priority=${entry.priority} | ${entry.requiredPropNames} == ${entry.requiredPropValues}"
            }
            val comment = sanitizeXmlComment(commentText)
            appendLine("    <!-- $comment -->")
            appendLine("    <overlay package=\"${escapeXmlAttr(entry.applicationId)}\" mutable=\"false\" enabled=\"true\" />")
        }
        appendLine("</config>")
    }

    configXmlFile.parentFile.mkdirs()
    configXmlFile.writeText(xml, Charsets.UTF_8)
}

internal fun writeOverlayConfigXml(
    projectPath: String,
    targetSpecs: List<RroTargetSpec>,
    configXmlFile: File
) = writeOverlayConfigEntries(
    projectPath = projectPath,
    entries = targetSpecs.map { spec ->
        OverlayConfigEntryData(
            targetName = spec.targetName,
            applicationId = spec.applicationId,
            layer = spec.layer,
            priority = spec.priority,
            requiredPropNames = spec.requiredPropNames,
            requiredPropValues = spec.requiredPropValues
        )
    },
    configXmlFile = configXmlFile
)
