package com.nuvio.app.features.livetv.ondemand

/** In-memory stand-in until Live TV is built for iOS. */
internal actual object OnDemandStore {
    private val items = HashMap<String, VodItem>()
    private val categories = HashMap<String, List<VodCategory>>()
    private val matches = HashMap<String, VodMatch>()
    private val prefixes = HashMap<String, Set<String>>()
    private val tidyTmdb = HashMap<String, MutableSet<String>>()
    private val tidyNames = HashMap<String, MutableSet<String>>()
    private val tidyGenres = HashMap<Int, MutableSet<String>>()
    private val regularItems = HashSet<String>()

    private fun key(pl: String, kind: VodKind) = "$pl|${kind.key}"

    actual fun replace(playlistId: String, kind: VodKind, categories: List<Pair<String, String>>, items: Sequence<VodItem>, publication: ((() -> Unit) -> Unit)?): Int {
        val incoming = items.toList()
        val publish = {
            this.items.filterKeys { it.startsWith(key(playlistId, kind) + "|") }.forEach { (k, item) -> removeTidy(k, item) }
            this.items.keys.removeAll { k -> k.startsWith(key(playlistId, kind) + "|") }
            val names = categories.toMap()
            incoming.forEach {
                val k = key(playlistId, kind) + "|" + it.id
                this.items[k] = it
                tidyTmdb.getOrPut("${kind.key}:${it.tmdbId.orEmpty()}") { HashSet() } += k
                tidyNames.getOrPut("${kind.key}:${VodTitles.normalize(it.name)}") { HashSet() } += k
                addTidyGenres(k, OnDemandTidyGenres.fromText(it.genre) or OnDemandTidyGenres.fromText(names[it.categoryId]))
            }
            this.categories[key(playlistId, kind)] = categories.map { (id, name) ->
                VodCategory(playlistId, kind, id, name, incoming.count { it.categoryId == id })
            }
        }
        if (publication != null) publication(publish) else publish()
        val n = incoming.size
        return n
    }

    actual fun removeExcept(keepPlaylistIds: Set<String>): Set<String> {
        val dropped = items.values.map { it.playlistId }.toSet() - keepPlaylistIds
        items.filterValues { it.playlistId in dropped }.forEach { (k, item) -> removeTidy(k, item) }
        items.values.removeAll { it.playlistId in dropped }
        categories.keys.removeAll { k -> k.substringBefore('|') in dropped }
        return dropped
    }

    actual fun hasAny(): Boolean = items.isNotEmpty()
    actual fun count(kind: VodKind): Int = items.values.count { it.kind == kind }

    actual fun categories(kind: VodKind): List<VodCategory> =
        categories.values.flatten().filter { it.kind == kind && it.count > 0 }

    actual fun items(kind: VodKind, category: VodCategory?, excludeCategories: Set<String>, limit: Int, offset: Int, sort: VodSort, merge: Boolean, seed: Long): List<VodItem> =
        items.values.filter { it.kind == kind && (category == null || (it.playlistId == category.playlistId && it.categoryId == category.id)) }
            .filter { "${it.kind.key}:${it.playlistId}:${it.categoryId}" !in excludeCategories }
            .let { rows -> if (sort == VodSort.SHUFFLE) rows.sortedBy { ((it.uid.hashCode().toLong() and 0x7fffffff) * 1103515245 + seed.coerceIn(1L, 2_000_000_000L)) % 2147483647 } else rows }
            .drop(offset).take(limit)

    actual fun search(kind: VodKind, text: String, excludeCategories: Set<String>, limit: Int, sort: VodSort, merge: Boolean, seed: Long): List<VodItem> {
        val q = VodTitles.normalize(text)
        if (q.isEmpty()) return emptyList()
        return items.values.filter { it.kind == kind && VodTitles.normalize(it.name).contains(q) }
            .filter { "${it.kind.key}:${it.playlistId}:${it.categoryId}" !in excludeCategories }
            .take(limit)
    }

    actual fun byTmdb(kind: VodKind, tmdbId: String): List<VodItem> =
        items.values.filter { it.kind == kind && it.tmdbId == tmdbId }

    actual fun byTitle(kind: VodKind, title: String): List<VodItem> {
        val norm = VodTitles.normalize(title)
        if (norm.isBlank()) return emptyList()
        return items.values.filter { it.kind == kind && VodTitles.normalize(it.name) == norm }
    }

    private fun removeTidy(k: String, item: VodItem) {
        regularItems.remove(k)
        tidyTmdb["${item.kind.key}:${item.tmdbId.orEmpty()}"]?.remove(k)
        tidyNames["${item.kind.key}:${VodTitles.normalize(item.name)}"]?.remove(k)
        tidyGenres.values.forEach { it.remove(k) }
    }

    private fun addTidyGenres(k: String, bits: Int) {
        val found = OnDemandTidyGenres.all.filter { bits and it.mask != 0 }.map { it.bit }.ifEmpty { listOf(-1) }
        if (bits != 0) tidyGenres[-1]?.remove(k)
        found.forEach { tidyGenres.getOrPut(it) { HashSet() } += k }
    }

    private fun tidyAllowed(item: VodItem, providers: Set<String>, excluded: Set<String>): Boolean =
        item.playlistId in providers && "${item.kind.key}:${item.playlistId}:${item.categoryId}" !in excluded &&
            !isAdult(item)

    actual fun isAdult(item: VodItem): Boolean {
        val k = key(item.playlistId, item.kind) + "|" + item.id
        val saved = items[k] ?: return true
        if (saved.name != item.name || saved.genre != item.genre || saved.categoryId != item.categoryId || saved.tmdbId != item.tmdbId) return true
        if (!item.tmdbId.isNullOrBlank() && k in regularItems) return false
        val category = categories[key(item.playlistId, item.kind)]?.firstOrNull { it.id == item.categoryId } ?: return true
        return com.nuvio.app.features.livetv.parental.ParentalControls.isAdultTitle(item.name, item.genre) ||
            com.nuvio.app.features.livetv.parental.ParentalControls.isAdult(category.name)
    }

    actual suspend fun refreshAdultMarks(scope: OnDemandTidyScope, current: () -> Boolean): OnDemandAdultProgress {
        if (!current()) throw kotlinx.coroutines.CancellationException("Adult index owner changed")
        return OnDemandAdultProgress(true) // In-memory reads classify current metadata directly.
    }

    actual fun tidyInOrder(kind: VodKind, picks: List<OnDemandTidyPick>, providers: Set<String>, excluded: Set<String>, limit: Int): List<Pair<Int, VodItem>> {
        val seen = HashSet<String>(); val out = ArrayList<Pair<Int, VodItem>>()
        for ((index, pick) in picks.take(300).withIndex()) {
            if (out.size >= limit.coerceIn(0, 60)) break
            val norm = VodTitles.normalize(pick.title)
            val keys = tidyTmdb["${kind.key}:${pick.tmdbId}"].orEmpty() + tidyNames["${kind.key}:$norm"].orEmpty()
            val candidates = keys.asSequence().mapNotNull { items[it] }.filter { tidyAllowed(it, providers, excluded) }
                .filter { it.tmdbId == pick.tmdbId || pick.year == null || it.year == null || kotlin.math.abs(it.year - pick.year) <= 1 }.take(40).toList()
            val best = candidates.firstOrNull { it.tmdbId == pick.tmdbId } ?: candidates.firstOrNull() ?: continue
            val identity = best.tmdbId?.let { "t$it" } ?: "n${VodTitles.normalize(best.name)}|${best.year}"
            if (seen.add(identity)) out += index to best.copy(copies = candidates.size)
        }
        return out
    }

    actual fun tidyGenreKeys(kind: VodKind, providers: Set<String>, excluded: Set<String>): Set<Int> = tidyGenres.filterValues { keys ->
        keys.any { k -> items[k]?.let { it.kind == kind && tidyAllowed(it, providers, excluded) } == true }
    }.keys

    actual fun tidyGenreItems(kind: VodKind, bit: Int, providers: Set<String>, excluded: Set<String>, offset: Int, limit: Int): List<VodItem> =
        tidyGenres[bit].orEmpty().asSequence().mapNotNull { items[it] }.filter { it.kind == kind && tidyAllowed(it, providers, excluded) }
            .sortedWith(compareByDescending<VodItem> { it.addedSec }.thenBy { it.uid }).distinctBy { VodTitles.languageKey(it) }
            .drop(offset.coerceAtLeast(0)).take(limit.coerceIn(1, 180)).toList()

    private fun tidyAdult(item: VodItem, kind: VodKind, providers: Set<String>, excluded: Set<String>) =
        item.kind == kind && item.playlistId in providers && "${item.kind.key}:${item.playlistId}:${item.categoryId}" !in excluded && isAdult(item)

    actual fun tidyAdultItems(kind: VodKind, providers: Set<String>, excluded: Set<String>, offset: Int, limit: Int): List<VodItem> =
        items.values.asSequence().filter { tidyAdult(it, kind, providers, excluded) }
            .sortedWith(compareByDescending<VodItem> { it.addedSec }.thenBy { it.uid }).distinctBy { VodTitles.languageKey(it) }
            .drop(offset.coerceAtLeast(0)).take(limit.coerceIn(1, 180)).toList()

    actual fun tidyHasAdult(kind: VodKind, providers: Set<String>, excluded: Set<String>): Boolean =
        items.values.any { tidyAdult(it, kind, providers, excluded) }

    actual fun tidyMovieSample(providers: Set<String>, excluded: Set<String>, limit: Int): List<VodItem> =
        tidyTmdb.asSequence().filter { it.key.startsWith("movie:") && it.key != "movie:" }.flatMap { it.value.asSequence() }
            .mapNotNull { items[it] }.filter { tidyAllowed(it, providers, excluded) }.take(96)
            .sortedByDescending { it.addedSec }.distinctBy { it.tmdbId }.take(limit.coerceIn(0, 24)).toList()

    actual fun cacheTidyGenres(kind: VodKind, tmdbId: String, bits: Int) {
        if (bits != 0) tidyTmdb["${kind.key}:$tmdbId"].orEmpty().take(400).forEach { addTidyGenres(it, bits); regularItems += it }
    }

    actual fun versions(item: VodItem): List<VodItem> = listOf(item)

    actual fun categoryNames(playlistId: String, kind: VodKind): Map<String, String> =
        categories[key(playlistId, kind)].orEmpty().associate { it.id to it.name }

    actual fun item(playlistId: String, kind: VodKind, id: String): VodItem? = items[key(playlistId, kind) + "|" + id]

    actual fun learnPrefixes(playlistId: String): Set<String> {
        prefixes[playlistId] = VodTitles.learnPrefixes(items.values.asSequence().filter { it.playlistId == playlistId }.map { it.name })
        return loadPrefixes()
    }

    actual fun hasLearnedPrefixes(playlistId: String): Boolean = prefixes.containsKey(playlistId)
    actual fun loadPrefixes(): Set<String> = prefixes.values.flatten().toSet()
    actual fun cachedMatch(uid: String): VodMatch? = matches[uid]
    actual fun cacheMatch(uid: String, match: VodMatch) { matches[uid] = match }
    actual fun compact() {}

    // "Hide Non-English Titles" isn't kept in this stand-in.
    actual fun setHideForeign(on: Boolean) {}
    actual fun markForeign(playlistId: String) {}
    actual fun markForeignAll() {}
    actual fun needingLanguage(limit: Int, retryBefore: Long): List<VodItem> = emptyList()
    actual fun knownLanguages(keys: Collection<String>, retryBefore: Long): Set<String> = keys.toSet()
    actual fun saveLanguages(found: Map<String, String>): Int = 0
}
