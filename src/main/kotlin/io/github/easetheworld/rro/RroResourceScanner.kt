package io.github.easetheworld.rro

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

private val formatSpecifierRegex =
    Regex("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?([tT][a-zA-Z]|[bBhHsScCdoxXeEfgGaA%])")

private val arrayResourceTypes = setOf("string-array", "integer-array", "array")

internal sealed interface ScannedResource {
    val displayValue: String
    val comparableValue: String

    data class Value(
        override val displayValue: String,
        override val comparableValue: String = displayValue,
        val isFormattedString: Boolean = true
    ) : ScannedResource

    data class FileRef(val relativePath: String) : ScannedResource {
        override val displayValue: String get() = relativePath
        override val comparableValue: String get() = relativePath
    }
}

internal data class ScanResult(
    val resources: Map<RroResourceKey, ScannedResource>,
    val sourceFiles: Map<RroResourceKey, File>,
    val duplicates: Map<RroResourceKey, List<File>>
)

internal data class BaseScanResult(
    val resources: Map<RroResourceKey, ScannedResource>,
    val duplicatesByDir: List<Pair<File, Map<RroResourceKey, List<File>>>>
)

internal data class MergedEntry(
    val resource: ScannedResource,
    val originDir: String
)

internal data class MergeResult(
    val merged: Map<RroResourceKey, MergedEntry>,
    val errors: List<String>
)

/**
 * Extracts normalized Android/Java Formatter argument signature (1-based index -> conversion token)
 * from a `<string>` value, ignoring literal `%%`.
 * Supports sequential (`%d`, `%s`), reordered positional (`%2$s %1$d`), and date/time (`%tY`, `%1$tH`).
 */
internal fun extractFormatSpecifiers(text: String): Map<Int, String> = buildMap {
    var nextSequentialPos = 1
    for (match in formatSpecifierRegex.findAll(text)) {
        val rawConv = match.groupValues[2]
        if (rawConv == "%") continue
        val pos = match.groupValues[1].toIntOrNull() ?: nextSequentialPos++
        val normalizedConv = if (rawConv.length == 2 && rawConv[0].lowercaseChar() == 't') {
            "t${rawConv[1]}" // Preserve case of date/time suffix (%tY != %ty)
        } else {
            rawConv.lowercase()
        }
        put(pos, normalizedConv)
    }
}

private fun Element.childElements(tagName: String? = null): List<Element> = buildList {
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val child = nodes.item(i) as? Element ?: continue
        if (tagName == null || child.tagName == tagName) add(child)
    }
}

private fun createSecureDocumentBuilderFactory(): DocumentBuilderFactory =
    DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isIgnoringComments = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }

private fun extractScannedValue(type: String, elem: Element): ScannedResource.Value = when (type) {
    "style" -> {
        val parent = elem.getAttribute("parent").trim()
        val items = elem.childElements("item")
        val itemsDisplay = items.joinToString("; ") { "${it.getAttribute("name").trim()}=${it.textContent.trim()}" }
        val parentPrefix = if (parent.isNotEmpty()) "parent=$parent; " else ""
        ScannedResource.Value(
            displayValue = "$parentPrefix$itemsDisplay",
            comparableValue = "parent=$parent\u001E" + items.joinToString("\u001F") {
                "${it.getAttribute("name").trim()}=${it.textContent.trim()}"
            }
        )
    }
    "plurals" -> {
        val items = elem.childElements("item")
        ScannedResource.Value(
            displayValue = items.joinToString("; ") { "${it.getAttribute("quantity").trim()}: ${it.textContent.trim()}" },
            comparableValue = items.joinToString("\u001F") { "${it.getAttribute("quantity").trim()}=${it.textContent.trim()}" }
        )
    }
    in arrayResourceTypes -> {
        val items = elem.childElements("item")
        ScannedResource.Value(
            displayValue = "[${items.joinToString(", ") { it.textContent.trim() }}]",
            comparableValue = items.joinToString("\u001F") { it.textContent.trim() }
        )
    }
    else -> {
        val raw = elem.textContent.trim()
        val value = if (type == "string") raw else raw.replace(Regex("\\s+"), " ")
        val isFormatted = !elem.getAttribute("formatted").trim().equals("false", ignoreCase = true)
        ScannedResource.Value(displayValue = value, isFormattedString = isFormatted)
    }
}

/**
 * Shared Android `res/` directory walker used by [scanAndroidResDir] and [mergeAndroidResDirs].
 */
internal fun walkAndroidResDir(
    resDir: File,
    onValueElement: (folderName: String, qualifier: String, type: String, name: String, elem: Element, file: File) -> Unit,
    onResourceFile: (folderName: String, resType: String, qualifier: String, resName: String, file: File) -> Unit,
    onValuesRootElement: (folderName: String, root: Element) -> Unit = { _, _ -> }
) {
    if (!resDir.isDirectory) return
    val documentBuilder = createSecureDocumentBuilderFactory().newDocumentBuilder()

    val subDirs = resDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return
    for (subDir in subDirs) {
        val folderName = subDir.name
        val resTypeFolder = folderName.substringBefore('-')
        val qualifier = folderName.substringAfter('-', missingDelimiterValue = "")

        if (resTypeFolder == "values") {
            val xmlFiles = subDir.listFiles { f -> f.isFile && f.extension.equals("xml", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?: continue
            for (xmlFile in xmlFiles) {
                val root = documentBuilder.parse(xmlFile).documentElement ?: continue
                onValuesRootElement(folderName, root)
                for (elem in root.childElements()) {
                    val name = elem.getAttribute("name").trim()
                    if (name.isEmpty()) continue
                    val type = if (elem.tagName == "item") elem.getAttribute("type").trim() else elem.tagName
                    if (type.isEmpty()) continue
                    onValueElement(folderName, qualifier, type, name, elem, xmlFile)
                }
            }
        } else {
            val resFiles = subDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: continue
            for (file in resFiles) {
                val rawName = file.name
                val resName = when {
                    rawName.endsWith(".9.png", ignoreCase = true) -> rawName.removeSuffix(".9.png")
                    rawName.contains('.') -> rawName.substringBeforeLast('.')
                    else -> rawName
                }
                onResourceFile(folderName, resTypeFolder, qualifier, resName, file)
            }
        }
    }
}

internal fun scanAndroidResDir(resDir: File): ScanResult {
    val result = linkedMapOf<RroResourceKey, ScannedResource>()
    val sourceFiles = linkedMapOf<RroResourceKey, File>()
    val duplicates = linkedMapOf<RroResourceKey, MutableList<File>>()
    fun record(key: RroResourceKey, value: ScannedResource, file: File) {
        val previousFile = sourceFiles.put(key, file)
        if (result.put(key, value) != null && previousFile != null) {
            val files = duplicates.getOrPut(key) { mutableListOf(previousFile) }
            files += file
        }
    }
    walkAndroidResDir(
        resDir = resDir,
        onValueElement = { _, qualifier, type, name, elem, file ->
            record(RroResourceKey(type, name, qualifier), extractScannedValue(type, elem), file)
        },
        onResourceFile = { folderName, resType, qualifier, resName, file ->
            record(RroResourceKey(resType, resName, qualifier), ScannedResource.FileRef("res/$folderName/${file.name}"), file)
        }
    )
    return ScanResult(result, sourceFiles, duplicates)
}

/**
 * Scans zero or more target base `res/` directories in order.
 * Duplicate keys within a single directory are reported in [BaseScanResult.duplicatesByDir],
 * while later directories override earlier ones (matching Android library-to-app merge precedence).
 */
internal fun scanBaseResDirs(baseResDirs: List<File>): BaseScanResult {
    val merged = linkedMapOf<RroResourceKey, ScannedResource>()
    val duplicatesByDir = mutableListOf<Pair<File, Map<RroResourceKey, List<File>>>>()
    for (dir in baseResDirs) {
        val scan = scanAndroidResDir(dir)
        if (scan.duplicates.isNotEmpty()) {
            duplicatesByDir += dir to scan.duplicates
        }
        merged.putAll(scan.resources)
    }
    return BaseScanResult(merged, duplicatesByDir)
}

/**
 * Merges multiple `res/` directories (ordered broad group/`_or_` -> specific) into [outRoot].
 * Overwrites both XML value entries and file resources cleanly even when extensions change
 * (e.g. `ic_badge.png` overridden by `ic_badge.xml`).
 */
internal fun mergeAndroidResDirs(orderedSourceDirs: List<File>, outRoot: File) {
    if (outRoot.exists()) outRoot.deleteRecursively()
    outRoot.mkdirs()

    val mergedValuesByFolder = linkedMapOf<String, LinkedHashMap<String, Element>>()
    val mergedNamespacesByFolder = linkedMapOf<String, LinkedHashMap<String, String>>()
    val mergedFilesByFolder = linkedMapOf<String, LinkedHashMap<String, File>>()
    for (resDir in orderedSourceDirs) {
        walkAndroidResDir(
            resDir = resDir,
            onValueElement = { folderName, _, type, name, elem, _ ->
                mergedValuesByFolder.getOrPut(folderName) { linkedMapOf() }["$type/$name"] = elem
            },
            onResourceFile = { folderName, _, _, resName, file ->
                mergedFilesByFolder.getOrPut(folderName) { linkedMapOf() }[resName] = file
            },
            onValuesRootElement = { folderName, root ->
                val attrs = root.attributes
                for (i in 0 until attrs.length) {
                    val attr = attrs.item(i)
                    if (attr.nodeName == "xmlns" || attr.nodeName.startsWith("xmlns:")) {
                        mergedNamespacesByFolder.getOrPut(folderName) { linkedMapOf() }[attr.nodeName] = attr.nodeValue
                    }
                }
            }
        )
    }

    for ((folderName, filesByResName) in mergedFilesByFolder) {
        val destSubDir = File(outRoot, folderName).apply { mkdirs() }
        filesByResName.values.forEach { file ->
            file.copyTo(File(destSubDir, file.name), overwrite = true)
        }
    }

    val documentBuilder = createSecureDocumentBuilderFactory().newDocumentBuilder()
    val transformer = TransformerFactory.newInstance().newTransformer().apply {
        setOutputProperty(OutputKeys.INDENT, "yes")
        setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4")
        setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }

    for ((folderName, entries) in mergedValuesByFolder) {
        if (entries.isEmpty()) continue
        val outDoc = documentBuilder.newDocument()
        val resourcesElem = outDoc.createElement("resources")
        mergedNamespacesByFolder[folderName].orEmpty().forEach { (attrName, attrValue) ->
            resourcesElem.setAttribute(attrName, attrValue)
        }
        outDoc.appendChild(resourcesElem)
        entries.values.forEach { resourcesElem.appendChild(outDoc.importNode(it, true)) }

        val destSubDir = File(outRoot, folderName).apply { mkdirs() }
        transformer.transform(DOMSource(outDoc), StreamResult(File(destSubDir, "rro_merged_values.xml")))
    }
}

/**
 * Resolves merged resources for a concrete target APK from all its contributing sources
 * (broad shared group/`_or_` sources first, then specific single-target source overriding).
 */
internal fun resolveTargetMergedResources(
    target: RroTargetSpec,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>
): MergeResult {
    val contributorsByKey = linkedMapOf<RroResourceKey, MutableList<Pair<RroSourceDirSpec, ScannedResource>>>()
    for (source in target.sources) {
        for ((key, res) in sourceResMaps[source].orEmpty()) {
            contributorsByKey.getOrPut(key) { mutableListOf() } += source to res
        }
    }

    val merged = linkedMapOf<RroResourceKey, MergedEntry>()
    val errors = buildList {
        for ((key, entries) in contributorsByKey) {
            val minFanOut = entries.minOf { it.first.fanOutCount }
            val narrowest = entries.filter { it.first.fanOutCount == minFanOut }
            if (narrowest.map { it.second.comparableValue }.distinct().size > 1) {
                val details = narrowest.joinToString(" and ") { "'${it.first.dirName}' ('${it.second.displayValue}')" }
                add(
                    "[Intra-Target Collision] Target '${target.targetName}' receives conflicting values for '$key' " +
                        "from equally specific shared overlays $details. " +
                        "Define '$key' explicitly in '${target.targetName}' to resolve."
                )
            }
            val (winnerSource, winnerRes) = narrowest.last()
            merged[key] = MergedEntry(winnerRes, winnerSource.dirName)
        }
    }

    return MergeResult(merged, errors)
}

private fun levenshteinDistance(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var prev = IntArray(b.length + 1) { it }
    var curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        val ca = a[i - 1]
        for (j in 1..b.length) {
            val cost = if (ca == b[j - 1]) 0 else 1
            curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
        }
        val tmp = prev
        prev = curr
        curr = tmp
    }
    return prev[b.length]
}

private fun findSimilarBaseNames(name: String, candidates: Collection<String>): List<String> {
    val maxDistance = when {
        name.length <= 4 -> 1
        name.length <= 8 -> 2
        else -> 3
    }
    return candidates.asSequence()
        .filter { kotlin.math.abs(it.length - name.length) <= maxDistance }
        .map { it to levenshteinDistance(name, it) }
        .filter { (_, dist) -> dist in 1..maxDistance }
        .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first })
        .take(3)
        .map { it.first }
        .toList()
}

private fun checkBaseAndSourceIntegrity(
    baseResDirs: List<File>,
    baseScan: BaseScanResult,
    sourceScans: Map<RroSourceDirSpec, ScanResult>
): List<String> = buildList {
    val hasBase = baseResDirs.isNotEmpty()
    val baseResourceIds = if (hasBase) baseScan.resources.keys.mapTo(hashSetOf()) { it.baseId } else emptySet()
    val baseTypesByName = if (hasBase) {
        baseScan.resources.keys.groupBy({ it.name }, { it.type }).mapValues { (_, types) -> types.toSortedSet() }
    } else {
        emptyMap()
    }
    val baseNamesByType = if (hasBase) {
        baseScan.resources.keys.groupBy({ it.type }, { it.name }).mapValues { (_, names) -> names.toSet() }
    } else {
        emptyMap()
    }
    val baseDirsLabel = baseResDirs.joinToString(", ") { it.path }

    for ((baseDir, dupFilesByKey) in baseScan.duplicatesByDir) {
        for ((dupKey, files) in dupFilesByKey) {
            val filesLabel = files.distinct().joinToString(", ") { it.path }
            add("[Duplicate Resource in Base] Base resources (${baseDir.path}) define '$dupKey' multiple times ($filesLabel).")
        }
    }

    for ((source, scan) in sourceScans) {
        for ((dupKey, files) in scan.duplicates) {
            val filesLabel = files.distinct().joinToString(", ") { it.path }
            add("[Duplicate Resource in Overlay] Overlay '${source.dirName}' defines '$dupKey' multiple times ($filesLabel).")
        }
        if (scan.resources.isEmpty()) {
            add("[Empty Overlay] '${source.dirName}' defines no resources under ${source.resDir}.")
        }
        if (!hasBase) continue
        for ((key, res) in scan.resources) {
            val loc = scan.sourceFiles[key]?.let { " (at ${it.path})" } ?: ""
            if (key.baseId !in baseResourceIds) {
                val otherTypes = baseTypesByName[key.name].orEmpty()
                val hint = when {
                    otherTypes.isNotEmpty() -> {
                        val actual = otherTypes.joinToString(", ") { "'$it/${key.name}'" }
                        " Type mismatch: base defines $actual."
                    }
                    else -> {
                        val suggestions = findSimilarBaseNames(key.name, baseNamesByType[key.type].orEmpty())
                        if (suggestions.isNotEmpty()) {
                            " Did you mean ${suggestions.joinToString(" or ") { "'${key.type}/$it'" }}?"
                        } else {
                            ""
                        }
                    }
                }
                add(
                    "[Missing Base Resource] Overlay '${source.dirName}' overrides '$key'$loc, " +
                        "but '${key.baseId}' does not exist in base resources ($baseDirsLabel).$hint"
                )
                continue
            }
            if (key.type == "string" && res is ScannedResource.Value) {
                val baseString = baseScan.resources[RroResourceKey("string", key.name, "")] as? ScannedResource.Value
                if (baseString != null && baseString.isFormattedString) {
                    val baseSpecifiers = extractFormatSpecifiers(baseString.comparableValue)
                    val overlaySpecifiers = if (res.isFormattedString) extractFormatSpecifiers(res.comparableValue) else emptyMap()
                    if (baseSpecifiers != overlaySpecifiers) {
                        add(
                            "[Format Specifier Mismatch] Overlay '${source.dirName}' overrides '$key'$loc with " +
                                "format specifiers $overlaySpecifiers, but base expects $baseSpecifiers."
                        )
                    }
                }
            }
        }
    }
}

private fun checkCrossLayerCollisions(
    properties: List<RequiredSystemProperty>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, MergedEntry>>
): List<String> = buildList {
    val reported = mutableSetOf<String>()
    val targetsByKey = linkedMapOf<RroResourceKey, MutableList<RroTargetSpec>>()
    for (spec in targetSpecs) {
        for (resKey in targetMergedResources[spec]?.keys.orEmpty()) {
            targetsByKey.getOrPut(resKey) { mutableListOf() } += spec
        }
    }

    for ((resKey, targetsForKey) in targetsByKey) {
        if (targetsForKey.size <= 1) continue

        // Restrict enumeration to only the properties referenced by targets that touch this key,
        // preventing combinatorial OOM on large schemas while remaining mathematically equivalent.
        val relevantPrefixes = targetsForKey.flatMapTo(hashSetOf()) { target ->
            target.conditions.map { it.property.dirPrefix }
        }
        val relevantProps = properties.filter { it.dirPrefix in relevantPrefixes }

        for (config in generateAllConfigurations(relevantProps)) {
            val contributors = targetsForKey.filter { it.matches(config) }
            if (contributors.size <= 1) continue

            val maxLayer = contributors.maxOf { it.layer }
            val topContributors = contributors.filter { it.layer == maxLayer }
            if (topContributors.size <= 1) continue

            val names = topContributors.map { it.targetName }.sorted().joinToString(" & ")
            if (!reported.add("$resKey::$names")) continue

            val suggestedOverlay = canonicalTargetName(
                topContributors.flatMap { it.conditions }.distinctBy { it.property.dirPrefix }
            )
            val configLabel = relevantProps.joinToString("+") { config.getValue(it.dirPrefix).propertyValue }
            add(
                "[Overlay Collision] Resource '$resKey' is overridden by multiple Layer-$maxLayer " +
                    "overlays ($names) in configuration [$configLabel]. " +
                    "Create a higher-layer resolution overlay '$suggestedOverlay' to explicitly define the winning value."
            )
        }
    }
}

/**
 * Returns the origin label (`"base"` or an overlay dirName) if [target] unambiguously inherits
 * [value] for [key] from a broader shared source, a lower-layer overlay, or base; otherwise `null`.
 */
private fun findUnambiguousInheritedOrigin(
    source: RroSourceDirSpec,
    target: RroTargetSpec,
    key: RroResourceKey,
    value: ScannedResource,
    baseResources: Map<RroResourceKey, ScannedResource>,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, MergedEntry>>
): String? {
    // 1. Check broader shared source within the same target APK
    val broaderSameTarget = target.sources.filter {
        it.fanOutCount > source.fanOutCount && sourceResMaps[it]?.containsKey(key) == true
    }
    if (broaderSameTarget.isNotEmpty()) {
        val minBroaderFanOut = broaderSameTarget.minOf { it.fanOutCount }
        val narrowestBroader = broaderSameTarget.filter { it.fanOutCount == minBroaderFanOut }
        if (narrowestBroader.map { sourceResMaps[it]!!.getValue(key).comparableValue }.distinct().size > 1) {
            return null // Exempt: resolves an intra-target conflict among broader shared sources
        }
        val parent = narrowestBroader.last()
        return parent.dirName.takeIf { sourceResMaps[parent]!!.getValue(key).comparableValue == value.comparableValue }
    }

    // 2. Check lower-layer active APKs matching this target's conditions
    val targetCondMap = target.conditions.associate { it.property.dirPrefix to it.value }
    val lowerActive = targetSpecs.filter { other ->
        other.layer < target.layer &&
            other.conditions.all { targetCondMap[it.property.dirPrefix] == it.value } &&
            targetMergedResources[other]?.containsKey(key) == true
    }
    if (lowerActive.isEmpty()) {
        val baseVal = baseResources[key]
        return "base".takeIf { baseVal != null && baseVal.comparableValue == value.comparableValue }
    }

    val maxLowerLayer = lowerActive.maxOf { it.layer }
    val topLower = lowerActive.filter { it.layer == maxLowerLayer }
    if (topLower.size > 1) return null // Exempt: resolves a lower-layer cross-APK collision

    val inherited = targetMergedResources[topLower.single()]!!.getValue(key)
    return inherited.originDir.takeIf { inherited.resource.comparableValue == value.comparableValue }
}

/**
 * Detects redundant no-op overrides where a source sets a value identical to what would
 * already be inherited from base or a broader/lower-layer overlay (excluding intentional
 * collision resolutions where multiple lower-layer overlays conflict on that key).
 */
private fun checkRedundantOverrides(
    baseResources: Map<RroResourceKey, ScannedResource>,
    sourceSpecs: List<RroSourceDirSpec>,
    sourceScans: Map<RroSourceDirSpec, ScanResult>,
    sourceResMaps: Map<RroSourceDirSpec, Map<RroResourceKey, ScannedResource>>,
    targetSpecs: List<RroTargetSpec>,
    targetMergedResources: Map<RroTargetSpec, Map<RroResourceKey, MergedEntry>>
): List<String> = buildList {
    val targetByName = targetSpecs.associateBy { it.targetName }

    for (source in sourceSpecs) {
        val expandedTargets = source.expandedTargets.mapNotNull { targetByName[canonicalTargetName(it)] }
        if (expandedTargets.isEmpty()) continue
        val sourceFiles = sourceScans[source]?.sourceFiles.orEmpty()

        for ((key, res) in sourceResMaps[source].orEmpty()) {
            if (res is ScannedResource.FileRef) continue

            val origins = expandedTargets.map { target ->
                findUnambiguousInheritedOrigin(
                    source, target, key, res, baseResources, sourceResMaps, targetSpecs, targetMergedResources
                )
            }
            if (origins.all { it != null }) {
                val loc = sourceFiles[key]?.let { " (at ${it.path})" } ?: ""
                add(
                    "[Redundant Override] Overlay '${source.dirName}' sets '$key'$loc to '${res.displayValue}', " +
                        "which is already identical to '${origins.last()}'. Remove the duplicate entry."
                )
            }
        }
    }
}

/**
 * Pure verification engine used by `verifyRroOverlays` task and unit tests.
 * Returns a list of human-readable error strings (empty if valid).
 */
internal fun verifyOverlays(
    properties: List<RequiredSystemProperty>,
    baseResDirs: List<File>,
    sourceSpecs: List<RroSourceDirSpec>,
    targetSpecs: List<RroTargetSpec>,
    mainResDirs: List<File> = emptyList()
): List<String> = buildList {
    val baseScan = scanBaseResDirs(baseResDirs)
    val sourceScans = sourceSpecs.associateWith { scanAndroidResDir(it.resDir) }
    val sourceResMaps = sourceScans.mapValues { it.value.resources }

    // 0a. Guard against placing resources in main res directories (which would bleed into EVERY RRO APK)
    for (mainResDir in mainResDirs) {
        val mainScan = scanAndroidResDir(mainResDir)
        if (mainScan.resources.isNotEmpty()) {
            val sampleFiles = mainScan.sourceFiles.values.distinct().take(3).joinToString(", ") { it.path }
            val baseHint = if (baseResDirs.isNotEmpty()) {
                "place base defaults in ${baseResDirs.joinToString(", ") { "'${it.path}'" }} and overrides under the configured overlays directory."
            } else {
                "place overrides under the configured overlays directory."
            }
            add(
                "[Main Res Contamination] Module main res directory (${mainResDir.path}) must not contain resources " +
                    "(found in: $sampleFiles); $baseHint"
            )
        }
    }

    // 0b. Detect declared groups never referenced by any overlay directory
    val usedGroups = sourceSpecs.flatMapTo(linkedSetOf()) { it.referencedGroups }
    for (prop in properties) {
        for (dirAlias in prop.groups.keys) {
            if (GroupRef(prop.dirPrefix, dirAlias.lowercase()) !in usedGroups) {
                add(
                    "[Unused Group] Group '$dirAlias' in property '${prop.dirPrefix}' is not referenced by any overlay directory. " +
                        "Remove it, or use a local 'val' union (e.g. 'val $dirAlias = ...') if it is only used for composing other groups."
                )
            }
        }
    }

    // 1. Base & source integrity (duplicate keys, empty overlays, and when baseResDirs is provided: missing base & format specifiers)
    addAll(checkBaseAndSourceIntegrity(baseResDirs, baseScan, sourceScans))

    // 2. Merge each concrete target's contributing sources & check intra-target conflicts
    val targetMergedResources = linkedMapOf<RroTargetSpec, Map<RroResourceKey, MergedEntry>>()
    for (spec in targetSpecs) {
        val mergeResult = resolveTargetMergedResources(spec, sourceResMaps)
        targetMergedResources[spec] = mergeResult.merged
        addAll(mergeResult.errors)
    }

    // 3. Detect orthogonal same-layer collisions across all property combinations
    addAll(checkCrossLayerCollisions(properties, targetSpecs, targetMergedResources))

    // 4. Detect redundant no-op overrides (identical to base or unambiguous parent/lower-layer value)
    addAll(checkRedundantOverrides(baseScan.resources, sourceSpecs, sourceScans, sourceResMaps, targetSpecs, targetMergedResources))
}
