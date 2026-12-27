package dev.codexui.plugin

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

interface PluginStore {
    fun load(): List<PluginDefinition>
    fun save(plugins: List<PluginDefinition>)
    fun reset(): List<PluginDefinition>
}

class SharedPreferencesPluginStore(context: Context) : PluginStore {
    private val preferences = context.getSharedPreferences("codexui.plugins", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun load(): List<PluginDefinition> {
        val raw = preferences.getString(KEY, null) ?: return PluginDefaults.all
        return runCatching {
            json.decodeFromString(ListSerializer(PluginDefinition.serializer()), raw)
        }.getOrElse { PluginDefaults.all }
    }

    override fun save(plugins: List<PluginDefinition>) {
        preferences.edit()
            .putString(KEY, json.encodeToString(ListSerializer(PluginDefinition.serializer()), plugins))
            .apply()
    }

    override fun reset(): List<PluginDefinition> {
        val defaults = PluginDefaults.all
        save(defaults)
        return defaults
    }

    private companion object {
        const val KEY = "definitions.v1"
    }
}

class InMemoryPluginStore(initial: List<PluginDefinition> = PluginDefaults.all) : PluginStore {
    private var plugins = initial.toList()

    override fun load(): List<PluginDefinition> = plugins

    override fun save(plugins: List<PluginDefinition>) {
        this.plugins = plugins.toList()
    }

    override fun reset(): List<PluginDefinition> {
        plugins = PluginDefaults.all
        return plugins
    }
}
