package org.cosmicide.plugins.dap.session

import org.cosmicide.plugins.dap.api.ContributedDapAdapter
import org.cosmicide.plugins.dap.protocol.DapLaunchConfig
import org.cosmicide.project.Project
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Merges language-plugin contributed [ContributedDapAdapter] definitions with project-specific
 * `.cosmic/launch.json` DAP launch configurations.
 */
object DapLaunchConfigStore {

    private const val CONFIG_RELATIVE_PATH = ".cosmic/launch.json"

    fun getConfigFile(project: Project): File =
        File(project.root, CONFIG_RELATIVE_PATH)

    fun loadConfigs(
        project: Project?,
        activeFile: File?,
        contributedProviders: List<ContributedDapAdapter>
    ): List<DapLaunchConfig> {
        val dynamicConfigs = DapLaunchConfig.buildConfigsFromProviders(
            providers = contributedProviders,
            project = project,
            activeFile = activeFile
        )
        if (project == null) return dynamicConfigs

        val file = getConfigFile(project)
        if (!file.exists()) return dynamicConfigs

        val savedConfigs = runCatching {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("configurations") ?: JSONArray()
            val list = mutableListOf<DapLaunchConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(DapLaunchConfig.fromJson(obj))
            }
            list
        }.getOrNull().orEmpty()

        if (savedConfigs.isEmpty()) return dynamicConfigs

        val savedNames = savedConfigs.map { it.name }.toSet()
        return savedConfigs + dynamicConfigs.filter { it.name !in savedNames }
    }

    fun saveConfigs(project: Project, configs: List<DapLaunchConfig>): File {
        val file = getConfigFile(project)
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        for (cfg in configs) {
            arr.put(cfg.toJson())
        }
        val root = JSONObject().apply {
            put("version", "0.2.0")
            put("configurations", arr)
        }
        file.writeText(root.toString(2))
        return file
    }

    fun ensureDefaultLaunchJson(
        project: Project,
        activeFile: File?,
        contributedProviders: List<ContributedDapAdapter>
    ): File {
        val file = getConfigFile(project)
        if (file.exists()) return file
        val all = loadConfigs(project, activeFile, contributedProviders)
        return saveConfigs(project, all)
    }
}
