import com.android.build.api.dsl.ApplicationExtension
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.cosmicide.buildlogic.CosmicPluginPackagingPlugin
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlinx.serialization) apply false
}

subprojects {
    if (path.startsWith(":plugins:")) {
        apply<CosmicPluginPackagingPlugin>()
        pluginManager.withPlugin("com.android.application") {
            afterEvaluate {
                val safePkg = name.replace(Regex("[^A-Za-z0-9]"), "_").lowercase()
                val repackageRules = layout.buildDirectory.file("generated/proguard/repackage.pro").get().asFile
                repackageRules.parentFile.mkdirs()
                repackageRules.writeText("-repackageclasses 'org.cosmicide.plugins.internal.$safePkg'\n")
                extensions.configure<ApplicationExtension> {
                    buildTypes.named("release") {
                        proguardFile(rootProject.layout.projectDirectory.file("proguard-common.pro").asFile)
                        proguardFile(repackageRules)
                    }
                }
            }
        }
    }
}

private fun fileSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    file.inputStream().buffered().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

tasks.register("packageReleasePlugins") {
    group = "distribution"
    description = "Packages release bundles for all plugins."
    val pluginProjects = subprojects.filter { it.path.startsWith(":plugins:") }.sortedBy { it.name }
    dependsOn(pluginProjects.map { "${it.path}:packageReleasePlugin" })
}

tasks.register("updatePluginsIndex") {
    group = "distribution"
    description = "Atomically updates plugins.json from all plugin manifests and built artifacts."
    val pluginProjects = subprojects.filter { it.path.startsWith(":plugins:") }.sortedBy { it.name }
    dependsOn(pluginProjects.map { "${it.path}:packageReleasePlugin" })
    val indexFile = layout.projectDirectory.file("plugins.json").asFile
    val artifactsDir = layout.projectDirectory.dir("artifacts").asFile
    val manifestEntries = pluginProjects.map { it.name to it.file("src/main/plugin/plugin.json") }

    doLast {
        val slurper = JsonSlurper()
        @Suppress("UNCHECKED_CAST")
        val existingList = (slurper.parse(indexFile) as List<Map<String, Any?>>)

        val parsedManifests = manifestEntries.mapNotNull { (projName, mfFile) ->
            if (!mfFile.isFile) return@mapNotNull null
            @Suppress("UNCHECKED_CAST")
            Triple(projName, mfFile, slurper.parse(mfFile) as Map<String, Any?>)
        }

        val updatedList = existingList.map { existing ->
            val map = LinkedHashMap<String, Any?>(existing)
            val id = map["id"] as String
            val match = parsedManifests.firstOrNull { (_, _, mf) -> mf["id"] == id }
            if (match != null) {
                val (projName, _, mf) = match
                val version = mf["version"] as String
                val zipName = "$projName-$version.zip"
                val zipFile = File(artifactsDir, zipName)
                require(zipFile.isFile) { "Missing artifact $zipName for plugin $id" }
                map["version"] = version
                map["downloadUrl"] = "https://raw.githubusercontent.com/Cosmic-Ide/plugins-repo/main/artifacts/$zipName"
                map["sha256"] = fileSha256(zipFile)
                val caps = mf["capabilities"]
                if (caps is List<*>) map["capabilities"] = caps
                val deps = mf["dependencies"]
                if (deps is List<*>) map["dependencies"] = deps
            }
            map
        }

        val seenIds = updatedList.mapTo(mutableSetOf()) { it["id"] as String }
        val additions = mutableListOf<Map<String, Any?>>()
        parsedManifests.forEach { (projName, _, mf) ->
            val id = mf["id"] as? String ?: return@forEach
            if (id in seenIds) return@forEach
            val version = mf["version"] as String
            val zipName = "$projName-$version.zip"
            val zipFile = File(artifactsDir, zipName)
            require(zipFile.isFile) { "Missing artifact $zipName for plugin $id" }
            val entry = LinkedHashMap<String, Any?>()
            entry["id"] = id
            entry["name"] = mf["name"] ?: id
            entry["version"] = version
            entry["author"] = mf["author"] ?: "Cosmic IDE"
            entry["description"] = mf["description"] ?: ""
            entry["detailedDescription"] = mf["detailedDescription"] ?: mf["description"] ?: ""
            entry["source"] = mf["source"] ?: "https://github.com/Cosmic-Ide/plugins-repo/tree/main/plugins/$projName"
            entry["downloadUrl"] = "https://raw.githubusercontent.com/Cosmic-Ide/plugins-repo/main/artifacts/$zipName"
            entry["sha256"] = fileSha256(zipFile)
            val caps = mf["capabilities"]
            if (caps is List<*>) entry["capabilities"] = caps
            val deps = mf["dependencies"]
            if (deps is List<*>) entry["dependencies"] = deps
            additions += entry
        }

        val finalJson = JsonOutput.prettyPrint(JsonOutput.toJson(updatedList + additions)) + "\n"
        indexFile.writeText(finalJson, Charsets.UTF_8)
        logger.lifecycle("Updated plugins.json (${updatedList.size + additions.size} entries)")
    }
}

tasks.register("verifyPluginManifests") {
    group = "verification"
    description = "Validates plugin manifests, plugins.json entries, and packaged artifact checksums."
    val pluginProjects = subprojects.filter { it.path.startsWith(":plugins:") }.sortedBy { it.name }
    val indexFile = layout.projectDirectory.file("plugins.json").asFile
    val artifactsDir = layout.projectDirectory.dir("artifacts").asFile
    val manifestEntries = pluginProjects.map { it.name to it.file("src/main/plugin/plugin.json") }

    doLast {
        val slurper = JsonSlurper()
        @Suppress("UNCHECKED_CAST")
        val indexEntries = slurper.parse(indexFile) as List<Map<String, Any?>>
        val seenIds = mutableSetOf<String>()
        val idRegex = Regex("^[A-Za-z0-9][A-Za-z0-9_-]*(\\.[A-Za-z0-9][A-Za-z0-9_-]*)*$")

        indexEntries.forEach { entry ->
            val id = entry["id"] as? String ?: error("plugins.json entry missing id")
            require(seenIds.add(id)) { "Duplicate plugin id in plugins.json: $id" }
            require(idRegex.matches(id)) { "Invalid plugin id in plugins.json: $id" }
            val downloadUrl = entry["downloadUrl"] as? String ?: error("$id missing downloadUrl")
            require(downloadUrl.startsWith("https://")) { "$id downloadUrl must use https://" }
            val zipName = downloadUrl.substringAfterLast('/')
            val zipFile = File(artifactsDir, zipName)
            require(zipFile.isFile && zipFile.length() > 0L) { "$id artifact missing or empty: $zipFile" }
            val expectedSha = (entry["sha256"] as? String)?.lowercase().orEmpty()
            val actualSha = fileSha256(zipFile)
            require(expectedSha == actualSha) { "$id SHA-256 mismatch: expected $expectedSha, got $actualSha" }
        }

        manifestEntries.forEach { (projName, mfFile) ->
            require(mfFile.isFile) { "Missing plugin.json in :plugins:$projName" }
            @Suppress("UNCHECKED_CAST")
            val mf = slurper.parse(mfFile) as Map<String, Any?>
            val id = mf["id"] as? String ?: error(":plugins:$projName plugin.json missing id")
            require(idRegex.matches(id)) { "Invalid plugin id in :plugins:$projName: $id" }
            require(id in seenIds) { ":plugins:$projName ($id) is missing from plugins.json" }
            val version = mf["version"] as? String ?: error(":plugins:$projName missing version")
            val indexVersion = indexEntries.first { it["id"] == id }["version"]
            require(version == indexVersion) { "$id version mismatch: manifest=$version, plugins.json=$indexVersion" }
        }
        logger.lifecycle("Verified ${manifestEntries.size} plugin manifests and ${indexEntries.size} artifacts")
    }
}
