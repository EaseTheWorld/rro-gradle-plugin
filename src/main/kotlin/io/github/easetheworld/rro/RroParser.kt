package io.github.easetheworld.rro

import org.gradle.api.GradleException
import java.io.File

private val safeDirPrefixRegex = Regex("^[a-z][a-z0-9_]*$")
private val safeTokenRegex = Regex("^[a-z0-9_]+$")
private val getpropLineRegex = Regex("^\\[([^\\]]+)]:\\s*\\[(.*)]$")
internal const val DEFAULT_FLATTENED_PRIORITY = 1000

internal data class FlattenedRroSpec(
    val configSlug: String,
    val applicationId: String,
    val priority: Int,
    val matchedTargets: List<RroTargetSpec>,
    val orderedSources: List<RroSourceDirSpec>,
    val resolvedProperties: Map<String, String>,
    val unsetPropertyNames: List<String>
)

/**
 * Validates declared [RequiredSystemProperty] schemas, values, and named groups.
 */
internal fun validatePropertySchema(properties: List<RequiredSystemProperty>) {
    require(properties.isNotEmpty()) {
        "[RRO Schema Error] At least one requiredSystemProperty must be declared."
    }
    val prefixes = properties.map { it.dirPrefix.lowercase() }
    require(prefixes.distinct().size == prefixes.size) {
        "[RRO Schema Error] Duplicate property dirPrefix found: $prefixes"
    }
    val propNames = properties.map { it.name }
    require(propNames.distinct().size == propNames.size) {
        "[RRO Schema Error] Duplicate system property names found: $propNames"
    }

    for (prop in properties) {
        require(safeDirPrefixRegex.matches(prop.dirPrefix) && !prop.dirPrefix.contains("__") && !prop.dirPrefix.contains("_or_")) {
            "[RRO Schema Error] Property dirPrefix '${prop.dirPrefix}' must start with [a-z], match [a-z0-9_]+, and not contain '__' or '_or_'."
        }
        require(!prop.dirPrefix.startsWith("test") && !prop.dirPrefix.startsWith("androidtest")) {
            "[RRO Schema Error] Property dirPrefix '${prop.dirPrefix}' cannot start with AGP-reserved prefix 'test' or 'androidtest'."
        }
        require(prop.name.isNotBlank() && !prop.name.contains(",")) {
            "[RRO Schema Error] System property name '${prop.name}' must be non-empty and not contain ','."
        }
        require(prop.values.size >= 2) {
            "[RRO Schema Error] Property '${prop.dirPrefix}' must declare at least 2 allowed values."
        }

        val valueByToken = linkedMapOf<String, RroValueSpec>()
        val seenPropertyValues = linkedSetOf<String>()
        for (value in prop.values) {
            require(safeTokenRegex.matches(value.dirToken) && !value.dirToken.contains("__") && !value.dirToken.contains("_or_")) {
                "[RRO Schema Error] dirToken '${value.dirToken}' in property '${prop.dirPrefix}' must match [a-z0-9_]+ and not contain '__' or '_or_'."
            }
            require(value.propertyValue.isNotBlank() && !value.propertyValue.contains(",")) {
                "[RRO Schema Error] propertyValue '${value.propertyValue}' in property '${prop.dirPrefix}' must be non-empty and not contain ','."
            }
            require(value.dirToken !in valueByToken) {
                "[RRO Schema Error] Duplicate dirToken '${value.dirToken}' in property '${prop.dirPrefix}'."
            }
            require(seenPropertyValues.add(value.propertyValue)) {
                "[RRO Schema Error] Duplicate propertyValue '${value.propertyValue}' in property '${prop.dirPrefix}'."
            }
            valueByToken[value.dirToken] = value
        }

        for ((rawDirAlias, members) in prop.groups) {
            val dirAlias = rawDirAlias.lowercase()
            require(safeTokenRegex.matches(dirAlias) && !dirAlias.contains("__") && !dirAlias.contains("_or_")) {
                "[RRO Schema Error] Group dirAlias '$rawDirAlias' in property '${prop.dirPrefix}' must match [a-z0-9_]+ and not contain '__' or '_or_'."
            }
            require(dirAlias !in valueByToken) {
                "[RRO Schema Error] Group dirAlias '$rawDirAlias' collides with a value dirToken in property '${prop.dirPrefix}'."
            }
            require(members.size >= 2) {
                "[RRO Schema Error] Group '$rawDirAlias' in property '${prop.dirPrefix}' must contain at least 2 values."
            }
            val resolved = members.map { member ->
                val expected = valueByToken[member.dirToken]
                require(expected != null && expected == member) {
                    "[RRO Schema Error] Group '$rawDirAlias' in property '${prop.dirPrefix}' references unknown value '$member'. " +
                        "Allowed values: ${prop.values.map { it.propertyValue }}"
                }
                expected
            }
            require(resolved.distinct().size == resolved.size) {
                "[RRO Schema Error] Group '$rawDirAlias' in property '${prop.dirPrefix}' contains duplicate values: ${members.map { it.propertyValue }}"
            }
            require(resolved.size < prop.values.size) {
                "[RRO Schema Error] Group '$rawDirAlias' in property '${prop.dirPrefix}' includes all allowed values; omit the property instead."
            }
        }
    }
}

private data class ParsedSegment(
    val property: RequiredSystemProperty,
    val values: List<RroValueSpec>,
    val referencedGroups: Set<GroupRef>
)

/**
 * Parses a single property segment (`<dirPrefix>_<token>`, `<dirPrefix>_<group>`, or `<dirPrefix>_<t1>_or_<t2>`).
 * Supports multi-word `dirPrefix` (e.g. `drive_mode`), literal tokens, and declared group aliases.
 */
private fun parseSegment(
    segment: String,
    dirName: String,
    properties: List<RequiredSystemProperty>,
    propertiesByLongestPrefix: List<RequiredSystemProperty>
): ParsedSegment {
    val lowerSegment = segment.lowercase()
    val prop = propertiesByLongestPrefix.firstOrNull { lowerSegment.startsWith("${it.dirPrefix}_") }
        ?: throw GradleException(
            "[RRO Schema Error] Invalid or unknown property dirPrefix in segment '$segment' of overlay '$dirName'. " +
                "Expected '<dirPrefix>_<value|group>'. Allowed dirPrefixes: ${properties.map { it.dirPrefix }}"
        )

    val rawTokensPart = lowerSegment.substring(prop.dirPrefix.length + 1)
    if (rawTokensPart.isBlank()) {
        throw GradleException(
            "[RRO Schema Error] Missing value or group after dirPrefix '${prop.dirPrefix}_' in overlay '$dirName'."
        )
    }

    val rawTokens = rawTokensPart.split("_or_")
    if (rawTokens.isEmpty() || rawTokens.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid '_or_' token list in segment '$segment' of overlay '$dirName'."
        )
    }

    val indexByValue = prop.values.withIndex().associate { (idx, value) -> value to idx }
    val valueByToken = prop.values.associateBy { it.dirToken }
    val groupByDirAlias = prop.groups.entries.associate { (rawDirAlias, members) ->
        rawDirAlias.lowercase() to members.sortedBy { indexByValue.getValue(it) }
    }

    val referencedGroups = linkedSetOf<GroupRef>()
    val resolvedTokenPairs = rawTokens.map { rawToken ->
        when {
            rawToken in valueByToken -> rawToken to listOf(valueByToken.getValue(rawToken))
            rawToken in groupByDirAlias -> {
                referencedGroups += GroupRef(prop.dirPrefix, rawToken)
                rawToken to groupByDirAlias.getValue(rawToken)
            }
            else -> throw GradleException(
                "[RRO Schema Error] Invalid value or group '$rawToken' for property '${prop.dirPrefix}' in overlay '$dirName'. " +
                    "Allowed tokens: ${prop.values.map { it.dirToken }}" +
                    (if (prop.groups.isNotEmpty()) ", groups: ${prop.groups.keys}" else "") +
                    " (note: '_or_' is for same-property values/groups only)."
            )
        }
    }

    val expandedValues = resolvedTokenPairs.flatMap { it.second }
    if (expandedValues.distinct().size != expandedValues.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate or overlapping value in segment '$segment' of overlay '$dirName': ${expandedValues.map { it.dirToken }}"
        )
    }
    if (expandedValues.size == prop.values.size) {
        throw GradleException(
            "[RRO Schema Error] Redundant segment '$segment' in overlay '$dirName': " +
                "all allowed values of '${prop.dirPrefix}' are covered; omit '${prop.dirPrefix}' instead."
        )
    }

    // Enforce canonical token ordering by each token's earliest index in prop.values
    val canonicalTokens = resolvedTokenPairs
        .sortedBy { (_, vals) -> vals.minOf { indexByValue.getValue(it) } }
        .map { it.first }
    val actualTokens = resolvedTokenPairs.map { it.first }
    if (actualTokens != canonicalTokens) {
        val expectedSeg = "${prop.dirPrefix}_${canonicalTokens.joinToString("_or_")}"
        throw GradleException(
            "[RRO Schema Error] Non-canonical token order in '$segment' of overlay '$dirName'. " +
                "Use '$expectedSeg' (schema order: ${prop.values.map { it.dirToken }})."
        )
    }

    val canonicalExpandedValues = expandedValues.sortedBy { indexByValue.getValue(it) }
    return ParsedSegment(prop, canonicalExpandedValues, referencedGroups)
}

/**
 * Parses an overlay authoring folder using the single uniform grammar:
 * `<dirPrefix1>_<val_or_group>__<dirPrefix2>_<val_or_group>`
 * - `__`   : cross-property AND
 * - `_or_` : same-property value/group OR
 */
internal fun parseOverlaySourceDir(
    dir: File,
    properties: List<RequiredSystemProperty>
): RroSourceDirSpec {
    val propertiesByLongestPrefix = properties.sortedByDescending { it.dirPrefix.length }
    val dirName = dir.name
    if (dirName != dirName.lowercase()) {
        throw GradleException(
            "[RRO Schema Error] Overlay directory '$dirName' must be lowercase (rename to '${dirName.lowercase()}')."
        )
    }
    val segments = dirName.split("__")
    if (segments.isEmpty() || segments.any { it.isBlank() }) {
        throw GradleException(
            "[RRO Schema Error] Invalid overlay directory '$dirName'. " +
                "Expected '<dirPrefix>_<value|group>' (use '_or_' for same-property OR and '__' for cross-property AND)."
        )
    }

    val propSelections = segments.map { parseSegment(it, dirName, properties, propertiesByLongestPrefix) }

    val prefixes = propSelections.map { it.property.dirPrefix }
    if (prefixes.distinct().size != prefixes.size) {
        throw GradleException(
            "[RRO Schema Error] Duplicate property in overlay '$dirName': $prefixes"
        )
    }

    // Enforce canonical property ordering across `__` segments
    val actualOrder = propSelections.map { it.property.order }
    if (actualOrder != actualOrder.sorted()) {
        val canonicalSegmentOrder = segments.zip(propSelections)
            .sortedBy { it.second.property.order }
            .joinToString("__") { it.first }
        throw GradleException(
            "[RRO Schema Error] Non-canonical overlay name '$dirName'. " +
                "Rename to '$canonicalSegmentOrder' (canonical order: ${properties.map { it.dirPrefix }})."
        )
    }

    val expandedTargets = propSelections.fold(listOf(emptyList<RroCondition>())) { acc, sel ->
        acc.flatMap { current -> sel.values.map { v -> current + RroCondition(sel.property, v) } }
    }

    val resDir = File(dir, "res")
    if (!resDir.isDirectory) {
        throw GradleException(
            "[RRO Schema Error] Missing 'res/' directory inside overlay '$dirName': ${resDir.path}"
        )
    }

    return RroSourceDirSpec(
        dirName = dirName,
        resDir = resDir,
        expandedTargets = expandedTargets,
        referencedGroups = propSelections.flatMapTo(linkedSetOf()) { it.referencedGroups }
    )
}

internal fun discoverOverlays(
    overlaysRoot: File,
    properties: List<RequiredSystemProperty>,
    rroBasePackage: String
): RroDiscoveryResult {
    validatePropertySchema(properties)
    if (!overlaysRoot.exists()) return RroDiscoveryResult(emptyList(), emptyList())

    val dirs = overlaysRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: emptyList()

    val parseErrors = mutableListOf<String>()
    val sourceSpecs = mutableListOf<RroSourceDirSpec>()
    for (dir in dirs) {
        try {
            sourceSpecs += parseOverlaySourceDir(dir, properties)
        } catch (e: GradleException) {
            parseErrors += e.message ?: "[RRO Schema Error] Invalid overlay directory '${dir.name}'."
        }
    }

    // Detect duplicate overlay scopes (e.g. `region_overseas` and `region_usa_or_eur` coexisting)
    val scopeOwners = linkedMapOf<Set<String>, String>()
    for (source in sourceSpecs) {
        val scope = source.expandedTargets.map { canonicalTargetName(it) }.toSet()
        val existingOwner = scopeOwners.putIfAbsent(scope, source.dirName)
        if (existingOwner != null) {
            parseErrors += "[Duplicate Overlay Scope] Overlays '$existingOwner' and '${source.dirName}' expand to the exact same " +
                "target APK set (${scope.sorted()}). Consolidate them into a single overlay directory."
        }
    }

    if (parseErrors.isNotEmpty()) {
        if (parseErrors.size == 1) {
            throw GradleException(parseErrors.single())
        }
        throw GradleException(
            "RRO overlay discovery failed with ${parseErrors.size} error(s):\n" +
                parseErrors.joinToString("\n") { "  - $it" }
        )
    }

    val targetsByName = linkedMapOf<String, Pair<List<RroCondition>, MutableList<RroSourceDirSpec>>>()
    for (source in sourceSpecs) {
        for (targetConds in source.expandedTargets) {
            val targetName = canonicalTargetName(targetConds)
            val entry = targetsByName.getOrPut(targetName) { targetConds to mutableListOf() }
            entry.second += source
        }
    }

    val targetSpecs = targetsByName.map { (targetName, pair) ->
        val (conditions, contributors) = pair
        val orderedSources = contributors.sortedWith(
            compareByDescending<RroSourceDirSpec> { it.fanOutCount }.thenBy { it.dirName }
        )

        RroTargetSpec(
            targetName = targetName,
            applicationId = "$rroBasePackage.$targetName",
            conditions = conditions,
            priority = computeDefaultPriority(conditions),
            sources = orderedSources
        )
    }.sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.targetName })

    return RroDiscoveryResult(sourceSpecs, targetSpecs)
}

/**
 * Parses Android `adb shell getprop` output (`[key]: [value]`) and/or standard
 * `.prop` / `key=value` lines, ignoring blank lines, `#`/`!` comments, and unrelated
 * multiline output. Later occurrences of the same key overwrite earlier ones.
 */
internal fun parseSystemPropertiesText(content: String): Map<String, String> {
    val result = linkedMapOf<String, String>()
    val cleaned = content.removePrefix("\uFEFF")
    for (rawLine in cleaned.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue
        val getpropMatch = getpropLineRegex.matchEntire(line)
        if (getpropMatch != null) {
            val key = getpropMatch.groupValues[1].trim()
            val value = getpropMatch.groupValues[2].trim()
            if (key.isNotEmpty()) result[key] = value
            continue
        }
        val eqIdx = line.indexOf('=')
        if (eqIdx > 0) {
            val key = line.substring(0, eqIdx).trim()
            val value = line.substring(eqIdx + 1).trim()
            if (key.isNotEmpty()) result[key] = value
        }
    }
    return result
}

/**
 * Resolves a concrete device property snapshot (from `properties.txt` / `adb shell getprop`)
 * against the declared [properties] schema and discovered [targetSpecs], returning the
 * priority-ordered contributing overlays to merge into a single unconditional static RRO APK.
 */
internal fun resolveFlattenedOverlay(
    properties: List<RequiredSystemProperty>,
    targetSpecs: List<RroTargetSpec>,
    rawSystemProperties: Map<String, String>,
    rroBasePackage: String,
    sourceLabel: String = "properties file"
): FlattenedRroSpec {
    val errors = mutableListOf<String>()
    val resolvedConditions = mutableListOf<RroCondition>()
    val resolvedByPrefix = linkedMapOf<String, RroValueSpec>()
    val resolvedDisplay = linkedMapOf<String, String>()
    val unsetNames = mutableListOf<String>()

    for (prop in properties) {
        val rawValue = rawSystemProperties[prop.name]?.trim().orEmpty()
        if (rawValue.isEmpty()) {
            unsetNames += prop.name
            continue
        }
        val matchedValue = prop.values.firstOrNull { it.propertyValue == rawValue }
        if (matchedValue == null) {
            errors += "[RRO Flatten Error] Unknown value '$rawValue' for property '${prop.name}' in $sourceLabel. " +
                "Allowed values: ${prop.values.map { it.propertyValue }}"
        } else {
            resolvedConditions += RroCondition(prop, matchedValue)
            resolvedByPrefix[prop.dirPrefix] = matchedValue
            resolvedDisplay[prop.name] = matchedValue.propertyValue
        }
    }

    if (errors.isNotEmpty()) {
        if (errors.size == 1) throw GradleException(errors.single())
        throw GradleException(
            "RRO flatten property resolution failed with ${errors.size} error(s):\n" +
                errors.joinToString("\n") { "  - $it" }
        )
    }

    val matchedTargets = targetSpecs
        .filter { spec -> spec.conditions.all { cond -> resolvedByPrefix[cond.property.dirPrefix] == cond.value } }
        .sortedWith(compareBy<RroTargetSpec> { it.priority }.thenBy { it.targetName })

    val orderedSources = matchedTargets.flatMap { it.sources }
    val configSlug = if (resolvedConditions.isNotEmpty()) {
        canonicalTargetName(resolvedConditions)
    } else {
        "base"
    }

    return FlattenedRroSpec(
        configSlug = configSlug,
        applicationId = rroBasePackage,
        priority = DEFAULT_FLATTENED_PRIORITY,
        matchedTargets = matchedTargets,
        orderedSources = orderedSources,
        resolvedProperties = resolvedDisplay,
        unsetPropertyNames = unsetNames
    )
}
