@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package moe.shizuku.manager.ui.screen

import android.content.Intent
import android.content.pm.PackageInfo
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.ScreenLockLandscape
import androidx.compose.material.icons.outlined.ScreenLockPortrait
import androidx.compose.material.icons.outlined.ScreenRotation
import moe.shizuku.manager.ui.component.AppAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.R
import moe.shizuku.manager.ktx.queryIntentActivitiesCompat
import moe.shizuku.manager.manage.InstalledPackages
import moe.shizuku.manager.manage.RotationMode
import moe.shizuku.manager.manage.RotationOverride
import moe.shizuku.manager.manage.firewallKey
import moe.shizuku.manager.service.HidingWatchService
import moe.shizuku.manager.ui.component.AppFilterChip
import moe.shizuku.manager.ui.component.AppIcon
import moe.shizuku.manager.ui.component.AppRowLine
import moe.shizuku.manager.ui.component.AppStatusChips
import moe.shizuku.manager.ui.component.CenteredMessage
import moe.shizuku.manager.ui.component.ChoiceRow
import moe.shizuku.manager.ui.component.ExpressiveSwitch
import moe.shizuku.manager.ui.component.PillButtonQuiet
import moe.shizuku.manager.ui.component.ScrollToTopButton
import moe.shizuku.manager.ui.component.SegmentedCard
import moe.shizuku.manager.ui.component.appLabel
import moe.shizuku.manager.ui.component.packageLine
import moe.shizuku.manager.ui.component.rowKey
import moe.shizuku.manager.ui.component.televisionTextInput
import moe.shizuku.manager.ui.component.WatchDialogPanel
import moe.shizuku.manager.ui.component.WatchSearchField
import moe.shizuku.manager.ui.theme.LocalWatch
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.utils.UserHandleCompat

private fun RotationMode.icon(): ImageVector = when (this) {
    RotationMode.OFF -> Icons.Outlined.Block
    RotationMode.AUTO -> Icons.Outlined.ScreenRotation
    RotationMode.PORTRAIT -> Icons.Outlined.ScreenLockPortrait
    RotationMode.LANDSCAPE -> Icons.Outlined.ScreenLockLandscape
}

/**
 * One rotation mode per app.
 *
 * Auto is the compat change from issue #210. It makes an app that requests landscape follow the
 * system rotation, but an app targeting Android 16 can keep its own request, which is why the two
 * forced modes exist. Those hold the display in portrait or landscape for as long as the app is
 * in front and put it back when the app leaves.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RotationScreen(bottomPadding: Dp, onBack: () -> Unit) {
    val context = LocalContext.current
    val pm = context.packageManager

    var apps by remember { mutableStateOf<List<PackageInfo>>(emptyList()) }
    var modes by remember { mutableStateOf<Map<String, RotationMode>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var showOnlyConfigured by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<PackageInfo?>(null) }
    var version by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(ShizukuStateMachine.isRunning()) }
    var gateOn by remember { mutableStateOf(RotationOverride.isEnabled()) }
    // The order this list was last left in. Defaults to A-Z with configured apps on top.
    val sort = rememberAppSort("ROTATION")
    val scope = rememberCoroutineScope()

    LaunchedEffect(version) {
        loading = true
        val (loadedApps, loadedGate, loadedModes) = withContext(Dispatchers.IO) {
            val all = InstalledPackages.all(context, 0)
            // Every user's launcher entries, not just this user's: a work copy has its own
            // entry behind its own user, and the package name alone would let the personal
            // copy stand in for it.
            val launchable = InstalledPackages.launchableKeys()
            val filtered = if (launchable != null) {
                all.filter { it.firewallKey() in launchable }
            } else {
                val launcherPkgs = runCatching {
                    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    pm.queryIntentActivitiesCompat(intent).mapTo(HashSet()) { it.activityInfo.packageName }
                }.getOrNull()
                if (launcherPkgs != null) {
                    all.filter { it.packageName in launcherPkgs }
                } else {
                    all.filter {
                        runCatching { pm.getLaunchIntentForPackage(it.packageName) != null }
                            .getOrDefault(false)
                    }
                }
            }
            // Pre-warm label cache off the main thread so sorting and row rendering hit RAM.
            filtered.forEach { appLabel(pm, it) }
            Triple(filtered, RotationOverride.isEnabled(), RotationOverride.modes())
        }
        apps = loadedApps
        gateOn = loadedGate
        modes = loadedModes
        running = ShizukuStateMachine.isRunning()
        loading = false
    }

    fun choose(app: PackageInfo, mode: RotationMode) {
        picking = null
        if (!running || !gateOn) return
        val userId = UserHandleCompat.getUserId(app.applicationInfo?.uid ?: 0)
        scope.launch {
            val (changed, updatedModes) = withContext(Dispatchers.IO) {
                val ok = runCatching { RotationOverride.setMode(userId, app.packageName, mode) }
                    .getOrDefault(false)
                // Starting or stopping the watch is what makes a forced mode live. A mode saved
                // without this would look applied and do nothing until the next service pass.
                HidingWatchService.refresh(context)
                ok to RotationOverride.modes()
            }
            modes = updatedModes
            if (!changed) {
                Diag.warn(AppConstants.TAG, "rotation: ${app.packageName} would not change")
                Toast.makeText(context, R.string.app_action_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Flips the whole feature. The modes stay on the list while it is off; only this switch
     * decides whether the watch and the compat overrides are allowed to run.
     */
    fun setGate(checked: Boolean) {
        if (!running) return
        gateOn = checked
        scope.launch {
            val (ok, updatedModes, updatedGate) = withContext(Dispatchers.IO) {
                val applied = runCatching { RotationOverride.setEnabled(checked) }.getOrDefault(false)
                HidingWatchService.refresh(context)
                Triple(applied, RotationOverride.modes(), RotationOverride.isEnabled())
            }
            modes = updatedModes
            gateOn = updatedGate
            if (!ok) {
                Diag.warn(AppConstants.TAG, "rotation: could not switch the feature $checked")
                Toast.makeText(context, R.string.app_action_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val baseSorted = remember(apps, query, sort.order) {
        val trimmed = query.trim()
        val searched = if (trimmed.isBlank()) {
            apps
        } else {
            apps.filter {
                appLabel(pm, it).contains(trimmed, ignoreCase = true) ||
                    it.packageName.contains(trimmed, ignoreCase = true)
            }
        }
        searched.sortedForDisplay(sort.order) { appLabel(pm, it) }
    }

    val shown = remember(baseSorted, modes, showOnlyConfigured, sort.keepInPlace) {
        if (showOnlyConfigured) {
            baseSorted.filter { it.firewallKey() in modes }
        } else if (sort.keepInPlace) {
            baseSorted
        } else {
            val (configuredApps, otherApps) = baseSorted.partition { it.firewallKey() in modes }
            if (configuredApps.isEmpty()) {
                otherApps
            } else if (otherApps.isEmpty()) {
                configuredApps
            } else {
                ArrayList<PackageInfo>(baseSorted.size).apply {
                    addAll(configuredApps)
                    addAll(otherApps)
                }
            }
        }
    }

    picking?.let { app ->
        val current = modes[app.firewallKey()] ?: RotationMode.OFF
        if (LocalWatch.current) {
            WatchDialogPanel(
                title = stringResource(R.string.rotation_mode_title),
                onDismiss = { picking = null }
            ) {
                Text(appLabel(pm, app), style = MaterialTheme.typography.titleSmall)
                RotationMode.entries.forEach { option ->
                    ChoiceRow(
                        selected = current == option,
                        label = stringResource(option.labelRes),
                        supporting = stringResource(option.noteRes),
                        onClick = { choose(app, option) }
                    )
                }
            }
        } else {
            AppAlertDialog(
                onDismissRequest = { picking = null },
                title = { Text(stringResource(R.string.rotation_mode_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            appLabel(pm, app),
                            style = MaterialTheme.typography.titleSmall
                        )
                        RotationMode.entries.forEach { option ->
                            ChoiceRow(
                                selected = current == option,
                                label = stringResource(option.labelRes),
                                supporting = stringResource(option.noteRes),
                                onClick = { choose(app, option) }
                            )
                        }
                    }
                },
                confirmButton = {
                    PillButtonQuiet(onClick = { picking = null }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(
                        stringResource(R.string.tab_rotation),
                        style = if (LocalWatch.current) {
                            MaterialTheme.typography.titleSmall
                        } else {
                            MaterialTheme.typography.titleLarge
                        },
                        maxLines = if (LocalWatch.current) 1 else Int.MAX_VALUE,
                        overflow = if (LocalWatch.current) TextOverflow.Ellipsis else TextOverflow.Clip
                    )
                    Text(
                        text = if (!gateOn) {
                            stringResource(R.string.rotation_gate_off, modes.size)
                        } else {
                            stringResource(R.string.rotation_count, modes.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            windowInsets = watchTopAppBarInsets(),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                if (!LocalWatch.current) {
                    AppSortMenu(
                        sortOrder = sort.order,
                        onSortOrderChange = { sort.order = it },
                        keepInPlace = sort.keepInPlace,
                        onKeepInPlaceChange = { sort.keepInPlace = it }
                    )
                }
                ExpressiveSwitch(
                    checked = gateOn,
                    onCheckedChange = { checked -> setGate(checked) },
                    enabled = running,
                    modifier = Modifier.padding(end = 16.dp)
                )
            }
        )

        if (!LocalWatch.current) {
            Text(
                text = stringResource(R.string.rotation_note),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        val configuredCount = remember(apps, modes) { apps.count { it.firewallKey() in modes } }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .gateDimmed(gateOn)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppFilterChip(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.apps_filter_all),
                count = apps.size,
                selected = !showOnlyConfigured,
                enabled = gateOn,
                onClick = { showOnlyConfigured = false }
            )
            AppFilterChip(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.rotation_filter_configured),
                count = configuredCount,
                selected = showOnlyConfigured,
                enabled = gateOn,
                onClick = { showOnlyConfigured = true }
            )
            if (LocalWatch.current) {
                IconButton(onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) query = ""
                }) {
                    Icon(
                        if (searchOpen) Icons.Filled.Close else Icons.Filled.Search,
                        contentDescription = stringResource(R.string.app_management_search_hint)
                    )
                }
            }
        }

        if (!LocalWatch.current || searchOpen) {
            if (LocalWatch.current) {
                WatchSearchField(
                    query = query,
                    hint = stringResource(R.string.app_management_search_hint),
                    enabled = gateOn,
                    onQuery = { query = it }
                )
            } else {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .gateDimmed(gateOn)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .televisionTextInput(MaterialTheme.shapes.extraLarge),
                    enabled = gateOn,
                    placeholder = { Text(stringResource(R.string.app_management_search_hint)) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = stringResource(android.R.string.cancel)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        focusedBorderColor = MaterialTheme.colorScheme.primary
                    )
                )
            }
        }

        Box(modifier = Modifier.fillMaxWidth().weight(1f).gateDimmed(gateOn)) {
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = 4.dp,
                    end = 16.dp,
                    bottom = bottomPadding
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(shown, key = { it.rowKey() }) { pi ->
                    val mode = modes[pi.firewallKey()] ?: RotationMode.OFF
                    SegmentedCard {
                        ListItem(
                            onClick = { picking = pi },
                            enabled = running && gateOn,
                            leadingContent = { AppIcon(pi) },
                            supportingContent = {
                                AppRowLine(pi.packageLine()) {
                                    AppStatusChips(pi, hidden = false)
                                }
                            },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = mode.icon(),
                                        contentDescription = stringResource(mode.labelRes),
                                        tint = if (mode == RotationMode.OFF) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        }
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        Icons.Filled.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                        ) {
                            Text(appLabel(pm, pi))
                        }
                    }
                }
            }

            if (loading || shown.isEmpty()) {
                if (loading) {
                    CenteredMessage { LoadingIndicator() }
                } else {
                    CenteredMessage {
                        when {
                            !running -> Text(
                                text = stringResource(R.string.rotation_needs_shizuku),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )

                            query.isNotBlank() -> Text(
                                text = stringResource(R.string.apps_no_match),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )

                            showOnlyConfigured -> Text(
                                text = stringResource(R.string.rotation_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )

                            else -> Text(
                                text = stringResource(R.string.apps_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            ScrollToTopButton(
                listState = listState,
                bottomPadding = bottomPadding,
                modifier = Modifier.align(Alignment.BottomEnd)
            )
        }
    }
}
