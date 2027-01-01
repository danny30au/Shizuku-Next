package moe.shizuku.manager.ui.screen

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Star
import moe.shizuku.manager.ui.component.AppAlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.install.AppInstall
import moe.shizuku.manager.module.ModuleCatalog
import moe.shizuku.manager.module.ModuleRepo
import moe.shizuku.manager.ui.component.televisionTextInput
import moe.shizuku.manager.ui.component.PillButton
import moe.shizuku.manager.ui.component.ScrollToTopButton
import moe.shizuku.manager.ui.component.PillButtonQuiet
import moe.shizuku.manager.ui.component.cardOutline
import moe.shizuku.manager.utils.CustomTabsHelper
import moe.shizuku.manager.utils.ExternalApkInstaller
import moe.shizuku.manager.utils.MemoryCacheBudget

/** What a catalog lists. */
enum class CatalogKind {
    /** Modules, found by the topic their authors put on them. */
    MODULES,

    /** Everything in the community's index of repositories. */
    APPS,
}

/** Their order options, in their order, each with the comparison it means. */
private enum class CatalogSort(val label: Int, val order: Comparator<ModuleRepo>) {
    STARS(R.string.catalog_sort_stars, compareByDescending { it.stars }),
    NAME(R.string.catalog_sort_name, compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }),
    RELEASED(R.string.catalog_sort_released, latestFirst { it.releasedAt }),
    ADDED(R.string.catalog_sort_added, latestFirst { it.addedAt }),
}

/**
 * How recently the downloadable release was published: three windows and any
 * time at all, the last spelled as a day count of none.
 */
private enum class UpdatedWithin(val label: Int, val days: Int) {
    ANY(R.string.catalog_updated_any, 0),
    LAST_7(R.string.catalog_updated_last_7, 7),
    LAST_30(R.string.catalog_updated_last_30, 30),
    LAST_90(R.string.catalog_updated_last_90, 90),
}

/** Newest first, with an app that has no such date at all last rather than first. */
private fun latestFirst(date: (ModuleRepo) -> String): Comparator<ModuleRepo> =
    compareBy<ModuleRepo> { date(it).isEmpty() }.thenByDescending { date(it) }

/**
 * Whether a publication date is within the last [days] days, where none means any time.
 *
 * The stamp is parsed by hand: the app runs on Android 7, where java.time is not available without
 * desugaring, and SimpleDateFormat is what the rest of this app reads dates with anyway.
 */
private fun withinDays(timestamp: String, days: Int, now: Long): Boolean {
    if (days <= 0) return true

    val at = isoMillis(timestamp) ?: return false

    return now - at in 0L..days * 86_400_000L
}

private val isoDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

private fun parseIsoDigits(s: String, start: Int, count: Int): Int {
    var value = 0
    for (i in start until start + count) {
        val d = s[i] - '0'
        if (d !in 0..9) return -1
        value = value * 10 + d
    }
    return value
}

/** Proleptic Gregorian civil date to days since 1970-01-01 (Howard Hinnant). */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = (year - if (month <= 2) 1 else 0).toLong()
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146097 + doe - 719468
}

/** An ISO 8601 UTC stamp in milliseconds, or null when it is empty or not one. */
private fun isoMillis(timestamp: String): Long? {
    if (timestamp.length >= 19 &&
        timestamp[4] == '-' && timestamp[7] == '-' &&
        timestamp[10] == 'T' && timestamp[13] == ':' && timestamp[16] == ':'
    ) {
        val year = parseIsoDigits(timestamp, 0, 4)
        val month = parseIsoDigits(timestamp, 5, 2)
        val day = parseIsoDigits(timestamp, 8, 2)
        val hour = parseIsoDigits(timestamp, 11, 2)
        val minute = parseIsoDigits(timestamp, 14, 2)
        val second = parseIsoDigits(timestamp, 17, 2)
        if (year >= 0 && month in 1..12 && day in 1..31 &&
            hour in 0..23 && minute in 0..59 && second in 0..59
        ) {
            var rest = 19
            if (rest < timestamp.length && timestamp[rest] == '.') {
                rest++
                while (rest < timestamp.length && timestamp[rest] in '0'..'9') rest++
            }
            if (rest == timestamp.length || (rest == timestamp.length - 1 && timestamp[rest] == 'Z')) {
                val days = daysFromCivil(year, month, day)
                val secs = days * 86_400L + hour * 3_600L + minute * 60L + second
                return secs * 1_000L
            }
        }
    }
    if (timestamp.isBlank()) return null

    // GitHub's stamps carry whole seconds and the directory's added_at carries milliseconds, so
    // the fraction is trimmed and the one pattern reads both.
    val whole = timestamp.substringBefore('.').substringBefore('Z') + "Z"

    return runCatching {
        synchronized(isoDateFormat) { isoDateFormat.parse(whole)?.time }
    }.getOrNull()
}

/**
 * One of the site's three controls: a button carrying the value in force, and its options behind it.
 *
 * A menu rather than a row of chips, because that is what the site has: the chips this screen used
 * to show were its own invention, and there are nine options between the three of these.
 */
@Composable
private fun <T> CatalogFilter(
    label: String,
    text: @Composable (T) -> String,
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }

    Box {
        FilledTonalButton(onClick = { open = true }) {
            // The name of the control rather than the value in force: three of these sit in a row,
            // and three answers spelled out do not fit. What each is set to is in its menu.
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(text(option)) },
                    trailingIcon = { Checkbox(checked = option == selected, onCheckedChange = null) },
                    onClick = {
                        onSelect(option)
                        open = false
                    }
                )
            }
        }
    }
}

/**
 * Repositories as a list of cards, for modules and for apps alike.
 *
 * One screen for both because they are the same list of the same kind of thing - a repository with
 * an avatar, a paragraph and a release - and the only differences are where the list comes from and
 * what a card offers: a module's card installs, an app's card opens on GitHub. The search, the sort
 * and the language filter are the app's own, since a list of over a thousand repositories is not
 * something to read in order.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CatalogScreen(
    kind: CatalogKind,
    installedKeys: Set<String>,
    onBack: () -> Unit,
    onInstalled: () -> Unit,
) {
    // The modules list is their Module Repo screen; this screen is only the apps list now. The
    // kind is kept so both callers read the same either way.
    if (kind == CatalogKind.MODULES) {
        ModuleRepoScreen(
            installedKeys = installedKeys,
            onBack = onBack,
            onInstalled = onInstalled
        )
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val releaseChecks by ModuleCatalog.appReleases.collectAsStateWithLifecycle()

    var repos by remember { mutableStateOf<List<ModuleRepo>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshRequest by remember { mutableIntStateOf(0) }
    var filterVersion by remember { mutableIntStateOf(0) }
    var refreshCursor by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    // The directory site's three controls, initially latest release, every category and any age.
    var sort by remember { mutableStateOf(CatalogSort.RELEASED) }
    var category by remember { mutableStateOf<String?>(null) }
    var updatedWithin by remember { mutableStateOf(UpdatedWithin.ANY) }

    var searching by remember { mutableStateOf(false) }
    var openRepo by remember { mutableStateOf<String?>(null) }
    var installing by remember { mutableStateOf<String?>(null) }
    var installOutcome by remember { mutableStateOf<String?>(null) }

    val all = repos ?: emptyList()

    // Every category the list carries, which is what the site's own category menu offers. The
    // few languages this screen used to filter by were this app's invention, not the site's.
    val categories = remember(all) {
        all.mapNotNullTo(HashSet()) { it.category.takeIf(String::isNotBlank) }.sorted()
    }

    val matches = remember(all, query, category) {
        all.filter { repo ->
            // Their search box matches what theirs does: what the app is called, what it says
            // about itself, the topics on it, its language, and who wrote it.
            val matchesQuery = query.isBlank() ||
                repo.fullName.contains(query, ignoreCase = true) ||
                repo.description.contains(query, ignoreCase = true) ||
                repo.language.orEmpty().contains(query, ignoreCase = true) ||
                repo.owner?.login.orEmpty().contains(query, ignoreCase = true) ||
                repo.topics.any { it.contains(query, ignoreCase = true) }

            val matchesCategory = category == null || repo.category == category
            matchesQuery && matchesCategory
        }
    }
    val categoryOptions = remember(categories) { listOf(null) + categories }

    val ageRefreshKey = if (updatedWithin != UpdatedWithin.ANY) refreshRequest else 0
    val shown = remember(matches, sort, updatedWithin, releaseChecks, ageRefreshKey, filterVersion) {
        val days = updatedWithin.days
        val now = if (days > 0) System.currentTimeMillis() else 0L
        val filtered = ArrayList<ModuleRepo>(matches.size)
        for (repo in matches) {
            val selected = if (releaseChecks.isEmpty()) null else releaseChecks[repo.fullName.lowercase(Locale.ROOT)]
            val resolvedRelease = ModuleCatalog.effectiveAppRelease(repo, selected)
            val effective = if (resolvedRelease === repo.release) repo else repo.copy(release = resolvedRelease)
            if (days <= 0 || withinDays(effective.releasedAt, days, now)) {
                filtered.add(effective)
            }
        }
        filtered.sortedWith(sort.order)
    }

    LaunchedEffect(refreshRequest) {
        refreshing = true
        try {
            if (repos == null) {
                repos = ModuleCatalog.index().distinctBy { it.fullName.lowercase(Locale.ROOT) }
                error = null
                return@LaunchedEffect
            }
            val filtered = updatedWithin != UpdatedWithin.ANY
            val shownNames = shown.mapTo(HashSet(shown.size)) { it.fullName }
            val onScreen = listState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }
                .filter { it in shownNames }.take(8)
            val preferred = listOfNotNull(openRepo?.takeIf { it in shownNames })
            val visible = if (filtered) (preferred + onScreen).distinct().take(4) else preferred.ifEmpty { onScreen }
            val visibleSet = visible.toHashSet()
            val names = matches.mapNotNull { repo -> repo.fullName.takeIf { it !in visibleSet } }
            val start = if (names.isEmpty()) 0 else refreshCursor % names.size
            val slots = if (filtered || visible.isEmpty()) 8 - visible.size else 0
            val batch = List(minOf(slots, names.size)) { names[(start + it) % names.size] }
            refreshCursor = start + batch.size
            for (name in visible + batch) ModuleCatalog.checkAppRelease(name, explicit = true, refresh = true)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = e.message
        } finally {
            refreshing = false
        }
    }

    /**
     * Installs the verified APK of [repo], with the directory download as a fallback.
     *
     * By default the download streams straight into the shell's own directory, the same staging the
     * Installer screen uses for a file somebody picked. That is not a detail: `pm` is run by the
     * shell, so a package sitting in this app's own storage is one the shell cannot open - and the
     * installer checks a package by walking its archive before installing it, so the app's own
     * cache comes back as "an archive that could not be read" rather than as an install. The copy
     * is removed once the install is over, whoever it ends.
     */
    fun installApk(repo: ModuleRepo) {
        val release = repo.release ?: return
        if (installing != null) return
        installing = repo.fullName
        installOutcome = null

        scope.launch {
            val source = ExternalApkInstaller.catalogSource(release.apkUrl)
            val outcome = try {
                source.prepare(context) { consume -> ModuleCatalog.stream(release, consume) }
                if (source.dispatch()) return@launch
                source.install(AppInstall.Options())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppInstall.Outcome.Failed(e.message ?: context.getString(R.string.catalog_install_failed))
            } finally {
                source.release()
                installing = null
            }

            // What the install said, in its own words: a package the platform refused says why,
            // and that is the whole of what the person needs to know.
            installOutcome = when (outcome) {
                is AppInstall.Outcome.Done -> context.getString(R.string.catalog_apk_installed, repo.name)
                is AppInstall.Outcome.Failed -> outcome.message
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                // The search the module screens have: the title itself becomes the field when the
                // magnifier is pressed, rather than a field sitting in the list under it.
                if (searching) {
                    TextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().televisionTextInput(TextFieldDefaults.shape),
                        placeholder = { Text(stringResource(R.string.catalog_search)) },
                        singleLine = true,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent
                        )
                    )
                } else {
                    Text(stringResource(R.string.catalog_apps_title))
                }
            },
            windowInsets = watchTopAppBarInsets(),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                IconButton(onClick = { if (!refreshing) refreshRequest++ }) {
                    Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.device_refresh))
                }
                if (searching) {
                    IconButton(onClick = { searching = false; query = "" }) {
                        Icon(Icons.Filled.Close, contentDescription = null)
                    }
                } else {
                    IconButton(onClick = { searching = true }) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = stringResource(R.string.catalog_search)
                        )
                    }
                }
            }
        )

        if (refreshing || (repos == null && error == null)) {
            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
            item {
                // The site's three controls, one row: what each is set to is inside its menu, so
                // the buttons carry the name of the control and nothing else.
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        CatalogFilter(
                            label = stringResource(R.string.catalog_filter_sort),
                            text = { stringResource(it.label) },
                            options = CatalogSort.entries,
                            selected = sort,
                            onSelect = { sort = it }
                        )
                    }

                    item {
                        CatalogFilter(
                            label = stringResource(R.string.catalog_filter_category),
                            text = { it ?: stringResource(R.string.catalog_filter_all_categories) },
                            options = categoryOptions,
                            selected = category,
                            onSelect = { category = it }
                        )
                    }

                    item {
                        CatalogFilter(
                            label = stringResource(R.string.catalog_filter_release_date),
                            text = { stringResource(it.label) },
                            options = UpdatedWithin.entries,
                            selected = updatedWithin,
                            onSelect = {
                                updatedWithin = it
                                filterVersion++
                            }
                        )
                    }
                }
            }

            error?.let { message ->
                item {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            items(shown.size, key = { shown[it].fullName }) { index ->
                val repo = shown[index]
                val expanded = openRepo == repo.fullName
                var checked by remember(expanded) { mutableStateOf(false) }
                LaunchedEffect(repo.fullName, expanded) {
                    if (!expanded) {
                        if (listState.isScrollInProgress) {
                            snapshotFlow { listState.isScrollInProgress }.first { !it }
                        }
                        delay(300)
                        if (listState.isScrollInProgress) {
                            snapshotFlow { listState.isScrollInProgress }.first { !it }
                        }
                    }
                    ModuleCatalog.checkAppRelease(repo.fullName, explicit = expanded)
                    checked = true
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        // Invisible on the black theme without it: see Modifier.cardOutline.
                        .cardOutline(),
                    onClick = {
                        openRepo = if (openRepo == repo.fullName) null else repo.fullName
                    }
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Avatar(url = repo.avatarUrl)

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 14.dp)
                            ) {
                                Text(
                                    text = repo.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = repo.owner?.login.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }

                            Icon(
                                imageVector = if (openRepo == repo.fullName) {
                                    Icons.Filled.KeyboardArrowUp
                                } else {
                                    Icons.Filled.KeyboardArrowDown
                                },
                                contentDescription = null
                            )
                        }

                        if (repo.description.isNotEmpty()) {
                            Text(
                                text = repo.description,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 10.dp),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(
                            modifier = Modifier.padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Star,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(text = " ${repo.stars}", style = MaterialTheme.typography.labelMedium)
                            repo.language?.let { language ->
                                Text(text = "  -  $language", style = MaterialTheme.typography.labelMedium)
                            }
                            repo.releasedAt.take(10).takeIf { it.isNotEmpty() }?.let { updated ->
                                Text(text = "  -  $updated", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (openRepo == repo.fullName) {
                            // Prefer a compatible GitHub release. The directory still supplies the
                            // initial card without waiting for a separate GitHub request per item.
                            val release = repo.release
                            val apkUrl = release?.apkUrl?.takeIf { it.isNotBlank() }

                            Text(
                                text = stringResource(
                                    R.string.catalog_latest_release,
                                    release?.let { it.tag.ifEmpty { it.name } }
                                        ?.ifEmpty { stringResource(R.string.catalog_no_release) }
                                        ?: stringResource(R.string.catalog_no_release)
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 12.dp)
                            )

                            Text(
                                text = apkUrl?.substringAfterLast('/')
                                    ?: stringResource(R.string.catalog_no_apk),
                                style = MaterialTheme.typography.bodySmall
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (apkUrl != null) {
                                    PillButton(
                                        enabled = installing == null && checked,
                                        onClick = { installApk(repo) }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Download,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = stringResource(
                                                if (installing == repo.fullName) {
                                                    R.string.modules_catalog_installing
                                                } else {
                                                    R.string.modules_catalog_install
                                                }
                                            ),
                                            modifier = Modifier.padding(start = 8.dp)
                                        )
                                    }
                                }

                                PillButtonQuiet(onClick = {
                                    CustomTabsHelper.launchUrlOrCopy(context, repo.htmlUrl)
                                }) {
                                    Icon(
                                        imageVector = Icons.Outlined.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.catalog_view_github),
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            }

                        }
                    }
                }
            }
            }

            ScrollToTopButton(
                listState = listState,
                bottomPadding = 16.dp,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }
    }

    installOutcome?.let { message ->
        AppAlertDialog(
            onDismissRequest = { installOutcome = null },
            title = { Text(stringResource(R.string.catalog_apps_title)) },
            text = { Text(message) },
            confirmButton = {
                PillButton(onClick = { installOutcome = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}

private val catalogAvatarCacheLazy = lazy {
    object : LruCache<String, ImageBitmap>(MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.CATALOG_AVATARS)) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            MemoryCacheBudget.imageBitmapBytes(value)
    }
}

private val catalogAvatarCache: LruCache<String, ImageBitmap>
    get() = catalogAvatarCacheLazy.value

private val catalogAvatarFetches = Semaphore(6)
private const val MAX_CATALOG_AVATAR_BYTES = 2 * 1024 * 1024

internal fun clearCatalogAvatarCache() {
    if (catalogAvatarCacheLazy.isInitialized()) {
        catalogAvatarCacheLazy.value.evictAll()
    }
}

private fun decodeSampledAvatar(bytes: ByteArray, targetPx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val safeTarget = targetPx.coerceAtLeast(1)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= safeTarget && bounds.outHeight / (sample * 2) >= safeTarget) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.apply { prepareToDraw() }?.asImageBitmap()
}

/** A repository's avatar, fetched once and kept in a bounded memory cache. */
@Composable
private fun Avatar(url: String?) {
    var bitmap by remember(url) { mutableStateOf(url?.let { catalogAvatarCache.get(it) }) }

    LaunchedEffect(url) {
        if (url == null || bitmap != null) return@LaunchedEffect

        val decoded = withContext(Dispatchers.IO) {
            try {
                val bytes = catalogAvatarFetches.withPermit {
                    ModuleCatalog.download(url, MAX_CATALOG_AVATAR_BYTES)
                }
                decodeSampledAvatar(bytes, 128)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
        if (decoded != null) {
            catalogAvatarCache.put(url, decoded)
            bitmap = decoded
        }
    }

    val image = bitmap

    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = null,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Crop
        )
    } else {
        // A placeholder of the same size, so the row does not move when the image lands.
        Box(
            modifier = Modifier
                .size(44.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
        )
    }
}
