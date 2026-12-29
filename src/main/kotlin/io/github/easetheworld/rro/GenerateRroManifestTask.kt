package io.github.easetheworld.rro

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.w3c.dom.Element
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

private const val ANDROID_XML_NS = "http://schemas.android.com/apk/res/android"

/**
 * Generates the placeholder-based `AndroidManifest.xml` template for static RRO modules.
 * - Conditional mode (`includeRequiredSystemProperties = true`): emits `<overlay>` with `requiredSystemProperty*`.
 * - Flattened unconditional mode (`includeRequiredSystemProperties = false`):
 *   - If [sourceCustomManifest] is absent, emits a minimal unconditional `<overlay>` template.
 *   - If [sourceCustomManifest] is present, copies the user's custom manifest while stripping
 *     `android:requiredSystemPropertyName` / `android:requiredSystemPropertyValue` from `<overlay>`
 *     elements so all other custom attributes (e.g. `android:targetName`) are preserved intact.
 */
@DisableCachingByDefault(because = "Generates or sanitizes a lightweight AndroidManifest.xml template.")
abstract class GenerateRroManifestTask : DefaultTask() {
    @get:Input
    abstract val includeRequiredSystemProperties: Property<Boolean>

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceCustomManifest: RegularFileProperty

    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    @TaskAction
    fun generate() {
        val outFile = outputManifest.get().asFile
        outFile.parentFile.mkdirs()

        val customSource = sourceCustomManifest.orNull?.asFile
        if (customSource != null && !includeRequiredSystemProperties.get()) {
            val doc = createSecureDocumentBuilder().parse(customSource)
            val overlays = doc.getElementsByTagName("overlay")
            for (i in 0 until overlays.length) {
                val elem = overlays.item(i) as? Element ?: continue
                elem.removeAttributeNS(ANDROID_XML_NS, "requiredSystemPropertyName")
                elem.removeAttributeNS(ANDROID_XML_NS, "requiredSystemPropertyValue")
                elem.removeAttribute("android:requiredSystemPropertyName")
                elem.removeAttribute("android:requiredSystemPropertyValue")
            }
            val transformer = TransformerFactory.newInstance().newTransformer().apply {
                setOutputProperty(OutputKeys.INDENT, "yes")
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            }
            transformer.transform(DOMSource(doc), StreamResult(outFile))
            return
        }

        val xml = if (includeRequiredSystemProperties.get()) {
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
        } else {
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:hasCode="false" />
                <overlay
                    android:targetPackage="${'$'}{rroTargetPackage}"
                    android:isStatic="true"
                    android:priority="${'$'}{rroPriority}" />
            </manifest>
            """.trimIndent() + "\n"
        }
        outFile.writeText(xml, Charsets.UTF_8)
    }
}
