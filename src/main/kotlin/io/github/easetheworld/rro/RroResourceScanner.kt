package io.github.easetheworld.rro

import org.gradle.api.GradleException
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.File
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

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

private fun Element.childElements(tagName: String? = null): List<Element> = buildList {
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val child = nodes.item(i) as? Element ?: continue
        if (tagName == null || child.tagName == tagName) add(child)
    }
}

internal fun createSecureDocumentBuilder(): DocumentBuilder =
    DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isIgnoringComments = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }.newDocumentBuilder().apply {
        setErrorHandler(object : ErrorHandler {
            override fun warning(exception: SAXParseException) = Unit
            override fun error(exception: SAXParseException) = throw exception
            override fun fatalError(exception: SAXParseException) = throw exception
        })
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
    val documentBuilder = createSecureDocumentBuilder()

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
                val root = try {
                    documentBuilder.parse(xmlFile).documentElement
                } catch (e: SAXParseException) {
                    throw GradleException(
                        "[RRO XML Parse Error] Failed to parse ${xmlFile.path}:${e.lineNumber}:${e.columnNumber}: ${e.message}",
                        e
                    )
                } catch (e: SAXException) {
                    throw GradleException(
                        "[RRO XML Parse Error] Failed to parse ${xmlFile.path}: ${e.message}",
                        e
                    )
                } ?: continue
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

    val documentBuilder = createSecureDocumentBuilder()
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
