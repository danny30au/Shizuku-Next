package moe.shizuku.manager.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.plus.PlusServiceCategory
import moe.shizuku.manager.plus.ShizukuPlusControl
import moe.shizuku.manager.ui.component.PillButtonQuiet
import moe.shizuku.manager.ui.component.ScrollToTopButton
import moe.shizuku.manager.ui.component.SegmentedCard
import moe.shizuku.manager.ui.component.SegmentedColumn
import moe.shizuku.manager.ui.component.SegmentedListItem
import moe.shizuku.manager.utils.ShizukuStateMachine

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShizukuPlusScreen(
    bottomPadding: Dp = 0.dp,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val serverState by ShizukuStateMachine.asFlow().collectAsState(initial = ShizukuStateMachine.get())
    val serverRunning = serverState == ShizukuStateMachine.State.RUNNING

    var masterEnabled by remember { mutableStateOf(ShizukuPlusControl.isMasterEnabled()) }
    var featureStates by remember { mutableStateOf(ShizukuPlusControl.snapshotFeatureStates()) }
    var serverPlusActive by remember { mutableStateOf<Boolean?>(null) }
    var recentLogs by remember { mutableStateOf<List<String>>(emptyList()) }

    fun refreshLiveState() {
        scope.launch {
            val (liveEnabled, logs) = withContext(Dispatchers.IO) {
                ShizukuPlusControl.queryServerPlusEnabled() to ShizukuPlusControl.fetchRecentLogs()
            }
            serverPlusActive = liveEnabled
            recentLogs = logs
        }
    }

    LaunchedEffect(serverRunning) {
        if (serverRunning) {
            refreshLiveState()
        } else {
            serverPlusActive = null
            recentLogs = emptyList()
        }
    }

    val enabledCount = featureStates.values.count { it }
    val totalCount = ShizukuPlusControl.services.size
    val statusSummary = when {
        !serverRunning -> if (masterEnabled) {
            "Saved ($enabledCount/$totalCount services) · applies when Shizuku starts"
        } else {
            "Disabled · applies when Shizuku starts"
        }
        serverPlusActive == true && masterEnabled ->
            "Active on running server · $enabledCount/$totalCount services enabled"
        !masterEnabled || serverPlusActive == false ->
            "Disabled on running server · standard Shizuku API unaffected"
        else -> "Checking server status..."
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Shizuku+ API") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                if (serverRunning) {
                    IconButton(onClick = { refreshLiveState() }) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh")
                    }
                }
            },
            windowInsets = watchTopAppBarInsets(),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = 12.dp,
                    end = 16.dp,
                    bottom = bottomPadding + 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                // Master toggle + bulk service controls
                item(key = "master") {
                    SegmentedColumn(modifier = Modifier.fillMaxWidth()) {
                        item {
                            SegmentedListItem(
                                centerSlots = true,
                                leadingContent = {
                                    Icon(
                                        imageVector = Icons.Outlined.Extension,
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                headlineContent = { Text("Enable Shizuku+ API") },
                                supportingContent = { Text(statusSummary) },
                                switchState = masterEnabled,
                                onSwitchChange = { checked ->
                                    masterEnabled = checked
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            ShizukuPlusControl.setMasterEnabled(checked)
                                        }
                                        if (serverRunning) refreshLiveState()
                                    }
                                },
                            )
                        }
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                PillButtonQuiet(
                                    onClick = {
                                        featureStates = ShizukuPlusControl.services.associate { it.key to true }
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                ShizukuPlusControl.setAllFeaturesEnabled(true)
                                            }
                                            if (serverRunning) refreshLiveState()
                                        }
                                    },
                                    enabled = masterEnabled && enabledCount < totalCount,
                                ) {
                                    Text("Enable all")
                                }
                                PillButtonQuiet(
                                    onClick = {
                                        featureStates = ShizukuPlusControl.services.associate { it.key to false }
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                ShizukuPlusControl.setAllFeaturesEnabled(false)
                                            }
                                            if (serverRunning) refreshLiveState()
                                        }
                                    },
                                    enabled = masterEnabled && enabledCount > 0,
                                ) {
                                    Text("Disable all")
                                }
                            }
                        }
                    }
                }

                // Per-service feature switches grouped by category
                PlusServiceCategory.entries.forEach { category ->
                    val itemsInCategory = ShizukuPlusControl.services.filter { it.category == category }
                    item(key = "header_${category.name}") {
                        Text(
                            text = category.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                        )
                    }
                    item(key = "group_${category.name}") {
                        SegmentedColumn(modifier = Modifier.fillMaxWidth()) {
                            itemsInCategory.forEach { service ->
                                val isOn = featureStates[service.key] ?: true
                                item {
                                    SegmentedListItem(
                                        centerSlots = true,
                                        headlineContent = { Text(service.title) },
                                        supportingContent = { Text(service.summary) },
                                        enabled = masterEnabled,
                                        switchState = isOn,
                                        switchEnabled = masterEnabled,
                                        onSwitchChange = { checked ->
                                            featureStates = featureStates + (service.key to checked)
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    ShizukuPlusControl.setFeatureEnabled(service.key, checked)
                                                }
                                                if (serverRunning) refreshLiveState()
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // Recent activity log card
                item(key = "logs_header") {
                    Text(
                        text = "Recent Plus Activity",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                    )
                }
                item(key = "logs_card") {
                    SegmentedCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.History,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = if (!serverRunning) {
                                        "Start Shizuku to view live Plus API calls"
                                    } else if (recentLogs.isEmpty()) {
                                        "No Shizuku+ calls recorded since server start"
                                    } else {
                                        "Showing latest ${recentLogs.size} events"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (recentLogs.isNotEmpty()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Spacer(modifier = Modifier.height(2.dp))
                                recentLogs.take(30).forEach { entry ->
                                    Text(
                                        text = entry,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ScrollToTopButton(
                listState = listState,
                bottomPadding = bottomPadding,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}
