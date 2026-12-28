package org.cosmicide.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.bundling.Zip

private const val PLUGIN_MANIFEST_PATH = "src/main/plugin/plugin.json"

class CosmicPluginPackagingPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val pluginProjectName = project.name
        val manifest = project.layout.projectDirectory.file(PLUGIN_MANIFEST_PATH)
        val manifestText = project.providers.fileContents(manifest).asText
        val apkDirectory = project.layout.buildDirectory.dir("outputs/apk/prod/release")
        val nativeLibsDirectory = project.layout.buildDirectory.dir(
            "intermediates/stripped_native_libs/prodRelease/stripProdReleaseDebugSymbols/out/lib"
        )
        val artifactsDirectory =
            project.rootProject.layout.projectDirectory.dir("artifacts")
        val bundleName = manifestText.map { text ->
            "$pluginProjectName-${text.jsonString("version")}.zip"
        }

        project.tasks.register(
            "packageProdReleasePlugin",
            Zip::class.java
        ) {
            group = "distribution"
            description = "Builds the installable Cosmic IDE plugin bundle."
            dependsOn("assembleProdRelease")

            from(apkDirectory) {
                include("*.apk")
                rename { "plugin.apk" }
            }
            from(nativeLibsDirectory) {
                into("lib")
            }
            from(manifest)

            archiveFileName.set(bundleName)
            destinationDirectory.set(artifactsDirectory)
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
    }
}

internal fun String.jsonString(key: String): String {
    val value = Regex(""""${Regex.escape(key)}"\s*:\s*"([^"]+)"""")
        .find(this)
        ?.groupValues
        ?.get(1)
    require(!value.isNullOrBlank()) {
        "Plugin manifest has no non-blank '$key' string"
    }
    return value
}
