package io.github.easetheworld.rro

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Generates the default placeholder-based `AndroidManifest.xml` template for pure resource-only
 * conditional static RRO modules that do not supply a custom `src/main/AndroidManifest.xml`.
 */
@DisableCachingByDefault(because = "Writes a static placeholder AndroidManifest.xml template.")
abstract class GenerateRroManifestTask : DefaultTask() {
    @get:OutputFile
    abstract val outputManifest: RegularFileProperty

    @TaskAction
    fun generate() {
        val xml = """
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

        val outFile = outputManifest.get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(xml, Charsets.UTF_8)
    }
}
