package engine

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import xyz.nulldev.androidcompat.androidimpl.CustomContext
import java.util.Base64

@Serializable
data class MangaSourceDto(
    val id: String,
    val name: String,
    val lang: String,
    val baseUrl: String,
    val supportsLatest: Boolean,
    val pkg: String,
    val isConfigurable: Boolean = false,
    val hasIcon: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class MangaDto(
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val description: String? = null,
    val genre: String? = null,
    val status: Int = 0,
    val author: String? = null,
    val artist: String? = null,
    val initialized: Boolean = false,
)

@Serializable
data class MangaPageDto(
    val mangas: List<MangaDto>,
    val hasNextPage: Boolean,
)

@Serializable
data class ChapterDto(
    val url: String,
    val name: String,
    val chapterNumber: Float,
    val dateUpload: Long,
    val scanlator: String? = null,
)

@Serializable
data class MangaChapterPageDto(
    val index: Int,
    val url: String,
    val imageUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class MangaImageBytesDto(
    val contentType: String,
    val bodyBase64: String,
)

internal fun extractMangaCatalogueSources(
    instance: Any,
    className: String,
): List<CatalogueSource> =
    when (instance) {
        is Source -> listOf(instance)
        is SourceFactory -> instance.createSources()
        else -> throw ExtensionError("$className is not a Tachiyomi/Mihon manga source")
    }.filterIsInstance<CatalogueSource>()

internal fun CatalogueSource.toMangaSourceDto(
    pkg: String,
    hasIcon: Boolean,
): MangaSourceDto {
    val http = this as? HttpSource
    val hdrs =
        runCatching {
            http?.headers?.toMultimap()?.mapValues { it.value.joinToString(", ") }.orEmpty()
        }.getOrDefault(emptyMap())
    return MangaSourceDto(
        id = id.toString(),
        name = name,
        lang = lang,
        baseUrl = runCatching { http?.baseUrl }.getOrNull().orEmpty(),
        supportsLatest = supportsLatest,
        pkg = pkg,
        isConfigurable = this is ConfigurableSource,
        hasIcon = hasIcon,
        headers = hdrs,
    )
}

internal fun SManga.toMangaDto(): MangaDto =
    MangaDto(
        url = runCatching { url }.getOrDefault(""),
        title = runCatching { title }.getOrDefault(""),
        thumbnailUrl = thumbnail_url,
        description = description,
        genre = genre,
        status = status,
        author = author,
        artist = artist,
        initialized = initialized,
    )

internal fun MangasPage.toMangaPageDto(): MangaPageDto =
    MangaPageDto(mangas = mangas.map { it.toMangaDto() }, hasNextPage = hasNextPage)

internal fun SChapter.toChapterDto(): ChapterDto =
    ChapterDto(
        url = runCatching { url }.getOrDefault(""),
        name = runCatching { name }.getOrDefault(""),
        chapterNumber = chapter_number,
        dateUpload = date_upload,
        scanlator = scanlator,
    )

internal fun serializeMangaFilters(source: CatalogueSource): List<FilterDto> =
    runCatching { source.getFilterList().list.mapNotNull { it.toMangaFilterDto() } }.getOrDefault(emptyList())

private fun Filter<*>.toMangaFilterDto(): FilterDto? =
    when (this) {
        is Filter.Header -> FilterDto.Header(name)
        is Filter.Separator -> FilterDto.Separator(name)
        is Filter.Select<*> ->
            FilterDto.Select(
                name = name,
                values = values.map { it?.toString().orEmpty() },
                default = state.coerceIn(0, (values.size - 1).coerceAtLeast(0)),
            )
        is Filter.Text -> FilterDto.Text(name = name, default = state)
        is Filter.CheckBox -> FilterDto.CheckBox(name = name, default = state)
        is Filter.TriState ->
            FilterDto.TriState(
                name = name,
                default =
                    when (state) {
                        Filter.TriState.STATE_INCLUDE -> "INCLUDE"
                        Filter.TriState.STATE_EXCLUDE -> "EXCLUDE"
                        else -> "IGNORE"
                    },
            )
        is Filter.Sort ->
            FilterDto.Sort(
                name = name,
                values = values.toList(),
                default = state?.let { SortSelectionDto(it.index, it.ascending) },
            )
        is Filter.Group<*> ->
            FilterDto.Group(
                name = name,
                filters = state.mapNotNull { (it as? Filter<*>)?.toMangaFilterDto() },
            )
        else -> null
    }

internal fun applyMangaFilterChanges(
    source: CatalogueSource,
    changes: List<FilterChangeDto>,
): FilterList {
    val filterList = runCatching { source.getFilterList() }.getOrElse { return FilterList() }
    if (changes.isEmpty()) return filterList
    for (change in changes) {
        val target = filterList.list.getOrNull(change.position) ?: continue
        applyMangaFilterChange(target, change)
    }
    return filterList
}

private fun applyMangaFilterChange(
    filter: Filter<*>,
    change: FilterChangeDto,
) {
    when (filter) {
        is Filter.Select<*> -> {
            val next = change.selectState ?: return
            if (next in filter.values.indices) filter.state = next
        }
        is Filter.Text -> {
            val next = change.textState ?: return
            filter.state = next
        }
        is Filter.CheckBox -> {
            val next = change.checkBoxState ?: return
            filter.state = next
        }
        is Filter.TriState -> {
            val next =
                when (change.triState?.trim()?.uppercase()) {
                    "IGNORE", "0" -> Filter.TriState.STATE_IGNORE
                    "INCLUDE", "1" -> Filter.TriState.STATE_INCLUDE
                    "EXCLUDE", "2" -> Filter.TriState.STATE_EXCLUDE
                    else -> null
                } ?: return
            filter.state = next
        }
        is Filter.Sort -> {
            val next = change.sortState ?: return
            if (next.index in filter.values.indices) {
                filter.state = Filter.Sort.Selection(next.index, next.ascending)
            }
        }
        is Filter.Group<*> -> {
            val nested = change.groupChange ?: return
            val children = filter.state.filterIsInstance<Filter<*>>()
            val target = children.getOrNull(nested.position) ?: return
            applyMangaFilterChange(target, nested)
        }
        is Filter.Header, is Filter.Separator -> Unit
    }
}

private fun buildMangaPreferenceScreen(source: ConfigurableSource): PreferenceScreen {
    val context = Injekt.get<CustomContext>()
    val screen = PreferenceScreen(context)
    screen.sharedPreferences = source.getSourcePreferences()
    source.setupPreferenceScreen(screen)
    return screen
}

internal fun listMangaSourcePreferences(source: CatalogueSource): List<PreferenceDto> {
    if (source !is ConfigurableSource) return emptyList()
    val screen = buildMangaPreferenceScreen(source)
    return screen.preferences.mapIndexed { index, pref -> pref.toDto(index) }
}

internal fun updateMangaSourcePreference(
    source: CatalogueSource,
    update: PreferenceUpdateBody,
): Boolean {
    if (source !is ConfigurableSource) {
        throw IllegalArgumentException("Source ${source.id} has no configurable preferences")
    }
    val screen = buildMangaPreferenceScreen(source)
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

internal suspend fun fetchMangaPagesResolved(
    source: CatalogueSource,
    chapter: SChapter,
): List<MangaChapterPageDto> {
    val http = source as? HttpSource
    val hdrs =
        runCatching {
            http?.headers?.toMultimap()?.mapValues { it.value.joinToString(", ") }.orEmpty()
        }.getOrDefault(emptyMap())
    val pages = source.getPageList(chapter)
    return pages.mapIndexed { idx, p ->
        val resolvedUrl =
            if (!p.imageUrl.isNullOrBlank()) {
                p.imageUrl
            } else if (http != null && p.url.isNotBlank()) {
                runCatching { http.getImageUrl(p) }.getOrNull()
            } else {
                null
            }
        MangaChapterPageDto(
            index = idx,
            url = p.url,
            imageUrl = resolvedUrl,
            headers = hdrs,
        )
    }
}

internal suspend fun fetchMangaImageBytes(
    source: CatalogueSource,
    pageUrl: String,
    imageUrl: String?,
): MangaImageBytesDto {
    val http = source as? HttpSource
        ?: throw IllegalArgumentException("Source ${source.id} does not support HTTP image fetching")
    val resolvedImageUrl =
        if (!imageUrl.isNullOrBlank()) {
            imageUrl
        } else {
            http.getImageUrl(Page(0, pageUrl, null))
        }
    val page = Page(0, pageUrl, resolvedImageUrl)
    val response = http.getImage(page)
    response.use { res ->
        val bytes = res.body.bytes()
        val ct =
            res.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                ?: detectImageContentType(bytes)
        return MangaImageBytesDto(
            contentType = ct,
            bodyBase64 = Base64.getEncoder().encodeToString(bytes),
        )
    }
}
