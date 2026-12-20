package engine

import androidx.preference.CheckBoxPreference
import androidx.preference.DialogPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.preference.TwoStatePreference
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.androidimpl.CustomContext

@Serializable
data class PreferenceDto(
    val position: Int,
    val type: String,
    val key: String? = null,
    val title: String? = null,
    val summary: String? = null,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val value: JsonElement = JsonNull,
    val defaultValue: JsonElement = JsonNull,
    val entries: List<String>? = null,
    val entryValues: List<String>? = null,
    val dialogTitle: String? = null,
    val dialogMessage: String? = null,
)

@Serializable
data class PreferenceUpdateBody(
    val position: Int? = null,
    val key: String? = null,
    val value: JsonElement,
)

/** Reads a [ConfigurableAnimeSource]'s preference screen into serializable DTOs. */
fun listSourcePreferences(source: AnimeCatalogueSource): List<PreferenceDto> {
    if (source !is ConfigurableAnimeSource) return emptyList()
    val screen = buildPreferenceScreen(source)
    return screen.preferences.mapIndexed { index, pref -> pref.toDto(index) }
}

/**
 * Updates one preference on [source] (addressed by [PreferenceUpdateBody.position] or
 * [PreferenceUpdateBody.key]) and persists it into the source's SharedPreferences.
 * Returns true if a value was saved so the caller can reload the source instance.
 */
fun updateSourcePreference(
    source: AnimeCatalogueSource,
    update: PreferenceUpdateBody,
): Boolean {
    if (source !is ConfigurableAnimeSource) {
        throw IllegalArgumentException("Source ${source.id} has no configurable preferences")
    }
    val screen = buildPreferenceScreen(source)
    val pref =
        when {
            update.position != null ->
                screen.preferences.getOrNull(update.position)
                    ?: throw IllegalArgumentException("Preference position ${update.position} out of range")
            !update.key.isNullOrBlank() ->
                screen.preferences.firstOrNull { it.key == update.key }
                    ?: throw IllegalArgumentException("Unknown preference key ${update.key}")
            else -> throw IllegalArgumentException("Either position or key must be provided")
        }

    if (!pref.isEnabled) return false

    val typedValue: Any =
        when (preferenceTypeOf(pref)) {
            "switch", "checkbox" ->
                (update.value as? JsonPrimitive)?.booleanOrNull
                    ?: (update.value as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
                    ?: throw IllegalArgumentException("Expected boolean value for ${pref.key ?: pref.title}")
            "multi_select" -> {
                val arr = update.value as? JsonArray
                    ?: throw IllegalArgumentException("Expected string array for ${pref.key ?: pref.title}")
                val values =
                    arr.map { element ->
                        (element as? JsonPrimitive)?.contentOrNull
                            ?: throw IllegalArgumentException("Expected string items for ${pref.key ?: pref.title}")
                    }.toSet()
                val allowed = (pref as? MultiSelectListPreference)?.entryValues?.map { it.toString() }?.toSet()
                if (allowed != null && values.any { it !in allowed }) {
                    throw IllegalArgumentException("Selection contains an invalid option for ${pref.key ?: pref.title}")
                }
                values
            }
            "list" -> {
                val str = (update.value as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException("Expected string value for ${pref.key ?: pref.title}")
                val allowed = (pref as? ListPreference)?.entryValues?.map { it.toString() }
                if (allowed != null && str !in allowed) {
                    throw IllegalArgumentException("Invalid list value '$str' for ${pref.key ?: pref.title}")
                }
                str
            }
            else ->
                (update.value as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException("Expected string value for ${pref.key ?: pref.title}")
        }

    val accepted = runCatching { pref.callChangeListener(typedValue) }.getOrDefault(true)
    if (!accepted) return false
    pref.saveNewValue(typedValue)
    return true
}

private fun buildPreferenceScreen(source: ConfigurableAnimeSource): PreferenceScreen {
    val context = Injekt.get<CustomContext>()
    val screen = PreferenceScreen(context)
    screen.sharedPreferences = source.getSourcePreferences()
    source.setupPreferenceScreen(screen)
    return screen
}

internal fun preferenceTypeOf(pref: Preference): String =
    when (pref) {
        is SwitchPreferenceCompat -> "switch"
        is CheckBoxPreference -> "checkbox"
        is TwoStatePreference -> "switch"
        is MultiSelectListPreference -> "multi_select"
        is ListPreference -> "list"
        is EditTextPreference -> "edit_text"
        else ->
            when (runCatching { pref.defaultValueType }.getOrNull()) {
                "Boolean" -> "switch"
                "Set<String>" -> "multi_select"
                else -> "edit_text"
            }
    }

internal fun Preference.toDto(position: Int): PreferenceDto {
    val type = preferenceTypeOf(this)
    val current = runCatching { currentValue }.getOrNull()
    val default = runCatching { defaultValue }.getOrNull()
    val listEntries =
        when (this) {
            is ListPreference -> entries?.map { it.toString() }
            is MultiSelectListPreference -> entries?.map { it.toString() }
            else -> null
        }
    val listValues =
        when (this) {
            is ListPreference -> entryValues?.map { it.toString() }
            is MultiSelectListPreference -> entryValues?.map { it.toString() }
            else -> null
        }
    val dialog = this as? DialogPreference
    return PreferenceDto(
        position = position,
        type = type,
        key = key,
        title = title?.toString(),
        summary = runCatching { summary?.toString() }.getOrNull(),
        enabled = isEnabled,
        visible = visible,
        value = anyToJson(current),
        defaultValue = anyToJson(default),
        entries = listEntries,
        entryValues = listValues,
        dialogTitle = dialog?.dialogTitle?.toString(),
        dialogMessage = dialog?.dialogMessage?.toString(),
    )
}

private fun anyToJson(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Collection<*> -> JsonArray(value.map { JsonPrimitive(it?.toString().orEmpty()) })
        else -> JsonPrimitive(value.toString())
    }
