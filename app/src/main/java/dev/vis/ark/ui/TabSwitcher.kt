@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.vis.ark.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.offset
import dev.vis.ark.browser.Browser
import dev.vis.ark.browser.Tab
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.combinedClickable
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

@Composable
fun TabSwitcher(onClose: () -> Unit, onNewTab: (Boolean) -> Unit, onSettings: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    var privateMode by rememberSaveable { mutableStateOf(Browser.current?.private == true) }
    val grid = dev.vis.ark.data.Prefs.tabGrid
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val needle = query.trim()
    dev.vis.ark.data.Spaces.load()
    dev.vis.ark.data.TabGroups.load()
    var editing by remember { mutableStateOf<dev.vis.ark.data.Spaces.Space?>(null) }
    var creating by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf<Tab?>(null) }
    var groupingTab by remember { mutableStateOf<Tab?>(null) }
    var editingGroup by remember { mutableStateOf<dev.vis.ark.data.TabGroups.Group?>(null) }
    var openGroupId by rememberSaveable { mutableStateOf<Int?>(null) }
    val useGroups = dev.vis.ark.data.Prefs.tabGrouping && !privateMode
    val list = Browser.visibleTabs(privateMode).filter { !searching || needle.isEmpty() || it.title.contains(needle, true) || it.url.contains(needle, true) }
    if (openGroupId != null && (!useGroups || dev.vis.ark.data.TabGroups.byId(openGroupId!!) == null || list.none { it.groupId == openGroupId })) {
        openGroupId = null
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(cs.surface)
            .background(
                Brush.verticalGradient(
                    listOf(
                        if (privateMode) cs.tertiaryContainer else cs.primaryContainer.copy(alpha = 0.55f),
                        cs.surface,
                        if (privateMode) cs.tertiaryContainer.copy(alpha = 0.6f) else cs.secondaryContainer.copy(alpha = 0.5f),
                    )
                )
            )
            .clickable(interactionSource = null, indication = null) {}
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // Header: Tabs / Private toggle group
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.weight(1f)) {
                    val normalCount = Browser.tabs.count { !it.private }
                    val privCount = Browser.tabs.count { it.private }
                    ToggleButton(checked = !privateMode, onCheckedChange = { privateMode = false }, shapes = androidx.compose.material3.ButtonGroupDefaults.connectedLeadingButtonShapes()) {
                        Text("Tabs · $normalCount")
                    }
                    ToggleButton(checked = privateMode, onCheckedChange = { privateMode = true }, shapes = androidx.compose.material3.ButtonGroupDefaults.connectedTrailingButtonShapes()) {
                        Text("Private · $privCount")
                    }
                }
                // Reopen the tab closed last (the full list is in History).
                if (!privateMode && Browser.closed.isNotEmpty()) IconButton(onClick = { Browser.reopenLast(); onClose() }) { MIcon(Sym.History, "Reopen closed tab") }
                IconButton(onClick = { searching = !searching; if (!searching) query = "" }) { MIcon(if (searching) Sym.Close else Sym.Search, if (searching) "Stop searching tabs" else "Search tabs") }
                IconButton(onClick = onSettings) { MIcon(Sym.Settings, "Settings") }
            }
            if (searching) {
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                androidx.compose.material3.OutlinedTextField(
                    query, { query = it }, placeholder = { Text("Search open tabs") }, singleLine = true, shape = CircleShape,
                    leadingIcon = { MIcon(Sym.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp).focusRequester(focus),
                )
            }

            if (!privateMode) SpacesRow(onCreate = { creating = true }, onEdit = { editing = it })

            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val activeGroup = openGroupId?.let { dev.vis.ark.data.TabGroups.byId(it) }
                if (activeGroup != null && useGroups && !searching) {
                    val groupTabs = list.filter { it.groupId == activeGroup.id }
                    val gColor = androidx.compose.ui.graphics.Color(activeGroup.color)
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                                .clip(RoundedCornerShape(20.dp)).background(gColor.copy(alpha = 0.2f))
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { openGroupId = null }) { MIcon(Sym.ArrowBack, "Back to tabs") }
                            Box(Modifier.size(12.dp).clip(CircleShape).background(gColor))
                            Spacer(Modifier.width(10.dp))
                            Text("${activeGroup.name} · ${groupTabs.size}", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton(onClick = { editingGroup = activeGroup }) { MIcon(Sym.Edit, "Edit group") }
                            IconButton(onClick = {
                                val nt = Browser.newTab("about:blank", private = false)
                                nt.groupId = activeGroup.id
                                Browser.save()
                                onClose()
                            }) { MIcon(Sym.Add, "New tab in group") }
                        }
                        LazyVerticalGrid(
                            GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            items(groupTabs, key = { it.id }) { t ->
                                TabCard(
                                    t, compact = true,
                                    onOpen = { Browser.select(t); onClose() },
                                    onCloseTab = { Browser.close(t) },
                                    onSpace = { moving = t },
                                    onGroup = { groupingTab = t },
                                )
                            }
                        }
                    }
                } else if (list.isEmpty()) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(140.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(cs.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) { MIcon(Sym.Add, null, Modifier.size(56.dp), tint = cs.onPrimaryContainer) }
                        Spacer(Modifier.height(20.dp))
                        val nothingFound = searching && needle.isNotEmpty()
                        Text(if (nothingFound) "No tab matches" else if (privateMode) "No private tabs" else "No open tabs", style = MaterialTheme.typography.headlineSmall)
                        Text(if (nothingFound) "Try a word from its title or address" else "Tap + to start browsing", color = cs.onSurfaceVariant)
                    }
                } else if (grid || searching) {
                    if (useGroups && !searching) {
                        val entries = buildList<Any> {
                            val seen = HashSet<Int>()
                            for (t in list) {
                                val g = if (t.groupId != 0) dev.vis.ark.data.TabGroups.byId(t.groupId) else null
                                if (g != null) {
                                    if (seen.add(g.id)) add(g to list.filter { it.groupId == g.id })
                                } else {
                                    add(t)
                                }
                            }
                        }
                        val itemBounds = remember { androidx.compose.runtime.mutableStateMapOf<String, Rect>() }
                        var draggingTabId by remember { mutableStateOf<Long?>(null) }
                        var dragOffset by remember { mutableStateOf(Offset.Zero) }
                        var hoverKey by remember { mutableStateOf<String?>(null) }
                        val haptic = LocalHapticFeedback.current

                        LazyVerticalGrid(
                            GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(entries, key = { item ->
                                when (item) {
                                    is Tab -> "t_${item.id}"
                                    else -> "g_${((item as Pair<*, *>).first as dev.vis.ark.data.TabGroups.Group).id}"
                                }
                            }) { item ->
                                if (item is Tab) {
                                    val key = "t_${item.id}"
                                    val isDragging = draggingTabId == item.id
                                    val isHover = hoverKey == key
                                    Box(
                                        Modifier
                                            .zIndex(if (isDragging) 20f else if (isHover) 5f else 0f)
                                            .onGloballyPositioned { coords ->
                                                if (!isDragging) itemBounds[key] = coords.boundsInRoot()
                                            }
                                            .graphicsLayer {
                                                if (isDragging) {
                                                    translationX = dragOffset.x
                                                    translationY = dragOffset.y
                                                    scaleX = 1.05f
                                                    scaleY = 1.05f
                                                    alpha = 0.92f
                                                } else if (isHover) {
                                                    scaleX = 1.04f
                                                    scaleY = 1.04f
                                                }
                                            }
                                    ) {
                                        TabCard(
                                            item, compact = true,
                                            onOpen = { Browser.select(item); onClose() },
                                            onCloseTab = { Browser.close(item) },
                                            onSpace = { moving = item },
                                            onGroup = { groupingTab = item },
                                            isDropTarget = isHover,
                                            onDragStart = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                draggingTabId = item.id
                                                dragOffset = Offset.Zero
                                                hoverKey = null
                                            },
                                            onDragDelta = { delta ->
                                                dragOffset += delta
                                                val origin = itemBounds[key]
                                                if (origin != null) {
                                                    val center = origin.center + dragOffset
                                                    hoverKey = itemBounds.entries.firstOrNull { (k, rect) ->
                                                        k != key && rect.contains(center)
                                                    }?.key
                                                }
                                            },
                                            onDragEnd = {
                                                val target = hoverKey
                                                if (target != null) {
                                                    if (target.startsWith("t_")) {
                                                        val targetId = target.removePrefix("t_").toLongOrNull()
                                                        val targetTab = list.firstOrNull { it.id == targetId }
                                                        if (targetTab != null && targetTab.id != item.id) {
                                                            Browser.groupTabs(item, targetTab)
                                                        }
                                                    } else if (target.startsWith("g_")) {
                                                        val gid = target.removePrefix("g_").toIntOrNull()
                                                        if (gid != null && dev.vis.ark.data.TabGroups.byId(gid) != null) {
                                                            val old = item.groupId
                                                            item.groupId = gid
                                                            if (old != 0 && old != gid) dev.vis.ark.data.TabGroups.removeIfEmpty(old)
                                                            Browser.save()
                                                        }
                                                    }
                                                }
                                                draggingTabId = null
                                                dragOffset = Offset.Zero
                                                hoverKey = null
                                            },
                                            onDragCancel = {
                                                draggingTabId = null
                                                dragOffset = Offset.Zero
                                                hoverKey = null
                                            },
                                        )
                                    }
                                } else {
                                    @Suppress("UNCHECKED_CAST")
                                    val pair = item as Pair<dev.vis.ark.data.TabGroups.Group, List<Tab>>
                                    val key = "g_${pair.first.id}"
                                    val isHover = hoverKey == key
                                    Box(
                                        Modifier
                                            .zIndex(if (isHover) 5f else 0f)
                                            .onGloballyPositioned { coords -> itemBounds[key] = coords.boundsInRoot() }
                                            .graphicsLayer {
                                                if (isHover) { scaleX = 1.04f; scaleY = 1.04f }
                                            }
                                    ) {
                                        TabGroupCard(
                                            group = pair.first,
                                            tabs = pair.second,
                                            isDropTarget = isHover,
                                            onOpenGroup = { openGroupId = pair.first.id },
                                            onEditGroup = { editingGroup = pair.first },
                                            onCloseGroup = { Browser.closeGroup(pair.first.id) },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(list, key = { it.id }) { t ->
                                TabCard(t, compact = true, onOpen = { Browser.select(t); onClose() }, onCloseTab = { Browser.close(t) }, onSpace = { moving = t }, onGroup = if (useGroups) {{ groupingTab = t }} else null)
                            }
                        }
                    }
                } else {
                    val start = list.indexOfFirst { it.id == Browser.currentId }.coerceAtLeast(0)
                    val pager = rememberPagerState(initialPage = start) { list.size }
                    HorizontalPager(
                        state = pager,
                        contentPadding = PaddingValues(horizontal = 64.dp),
                        pageSpacing = 14.dp,
                        modifier = Modifier.fillMaxSize(),
                        key = { list[it].id },
                    ) { page ->
                        val t = list[page]
                        Box(
                            // The swipe position is read in the layer, not in composition: swiping only redraws the
                            // cards instead of recomposing every one of them on every frame.
                            Modifier.fillMaxSize().graphicsLayer {
                                val offset = ((pager.currentPage - page) + pager.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
                                val s = 1f - 0.08f * offset
                                scaleX = s; scaleY = s; alpha = 1f - 0.35f * offset
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            TabCard(t, compact = false, onOpen = { Browser.select(t); onClose() }, onCloseTab = { Browser.close(t) }, onSpace = { moving = t }, onGroup = if (useGroups) {{ groupingTab = t }} else null)
                        }
                    }
                }
            }

            // Bottom bar: view mode · new tab · clear all (Arc's switcher layout)
            Row(
                Modifier.fillMaxWidth().height(84.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    IconButton(onClick = { dev.vis.ark.data.Prefs.tabGrid = !grid }, modifier = Modifier.size(56.dp)) {
                        MIcon(if (grid) Sym.ViewCarousel else Sym.GridView, if (grid) "Card view" else "Grid view", Modifier.size(28.dp))
                    }
                }
                Surface(onClick = { onNewTab(privateMode) }, shape = CircleShape, color = cs.surfaceContainerHighest, modifier = Modifier.width(118.dp).height(58.dp)) {
                    Box(contentAlignment = Alignment.Center) { MIcon(Sym.Add, "New tab", Modifier.size(30.dp)) }
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    androidx.compose.material3.TextButton(
                        enabled = list.isNotEmpty(),
                        onClick = {
                            Browser.closeAll(privateMode)
                        },
                    ) { Text("Clear", style = MaterialTheme.typography.titleMedium) }
                }
            }
        }
    }
    if (creating) SpaceDialog(null) { creating = false }
    editing?.let { sp -> SpaceDialog(sp) { editing = null } }
    moving?.let { t -> MoveToSpaceDialog(t) { moving = null } }
    groupingTab?.let { t -> TabGroupDialog(t) { groupingTab = null } }
    editingGroup?.let { g -> EditTabGroupDialog(g) { editingGroup = null } }
}

/** "All" plus each space, and + while there's room for another. Hold a space to edit it. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SpacesRow(onCreate: () -> Unit, onEdit: (dev.vis.ark.data.Spaces.Space) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val spaces = dev.vis.ark.data.Spaces.list
    androidx.compose.foundation.lazy.LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 16.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        if (spaces.isNotEmpty()) item {
            val sel = dev.vis.ark.data.Prefs.space == 0
            Surface(onClick = { dev.vis.ark.data.Prefs.space = 0 }, shape = CircleShape, color = if (sel) cs.inverseSurface else cs.surfaceContainerHigh) {
                Text("All", color = if (sel) cs.inverseOnSurface else cs.onSurface, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
        rowItems(spaces, key = { it.id }) { sp ->
            val sel = dev.vis.ark.data.Prefs.space == sp.id
            val c = androidx.compose.ui.graphics.Color(sp.color)
            val on = if (c.luminance() > 0.5f) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White
            Row(
                Modifier.clip(CircleShape).background(if (sel) c else c.copy(alpha = 0.22f))
                    .combinedClickable(onClick = { dev.vis.ark.data.Prefs.space = sp.id }, onLongClick = { onEdit(sp) }, onLongClickLabel = "Edit space")
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (sp.emoji.isNotBlank()) { Text(sp.emoji); Spacer(Modifier.width(6.dp)) }
                Text(sp.name, color = if (sel) on else cs.onSurface, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (spaces.size < dev.vis.ark.data.Spaces.MAX) item {
            Surface(onClick = onCreate, shape = CircleShape, color = cs.surfaceContainerHigh) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    MIcon(Sym.Add, null, Modifier.size(18.dp))
                    if (spaces.isEmpty()) { Spacer(Modifier.width(6.dp)); Text("New space", style = MaterialTheme.typography.labelLarge) }
                }
            }
        }
    }
}

private val SPACE_COLORS = listOf(0xFF8E3F63, 0xFF3F6FD8, 0xFF00897B, 0xFF43A047, 0xFFF9A825, 0xFFEF6C00, 0xFFE53935, 0xFF8E24AA).map { it.toInt() }

/** New space ([sp] null) or edit one: a name, an emoji from the phone's own keyboard, a colour. */
@Composable
private fun SpaceDialog(sp: dev.vis.ark.data.Spaces.Space?, onDone: () -> Unit) {
    var name by remember { mutableStateOf(sp?.name ?: "") }
    var emoji by remember { mutableStateOf(sp?.emoji ?: "") }
    var color by remember { mutableStateOf(sp?.color ?: SPACE_COLORS[(dev.vis.ark.data.Spaces.list.size + 1) % SPACE_COLORS.size]) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (sp == null) "New space" else "Edit space") },
        text = {
            Column {
                androidx.compose.material3.OutlinedTextField(name, { name = it.take(24) }, singleLine = true, shape = RoundedCornerShape(16.dp), label = { Text("Name") }, placeholder = { Text("Work, Shopping, Trip…") }, modifier = Modifier.fillMaxWidth())
                androidx.compose.material3.OutlinedTextField(
                    emoji, { v -> emoji = v.trim().let { t -> java.text.BreakIterator.getCharacterInstance().let { b -> b.setText(t); val end = b.next(); if (end > 0) t.substring(0, end) else "" } } },
                    singleLine = true, shape = RoundedCornerShape(16.dp), label = { Text("Emoji (optional)") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 14.dp)) {
                    rowItems(SPACE_COLORS) { c ->
                        Box(
                            Modifier.size(36.dp).clip(if (c == color) MaterialShapes.Cookie9Sided.toShape() else CircleShape).background(androidx.compose.ui.graphics.Color(c))
                                .clickable { color = c },
                            contentAlignment = Alignment.Center,
                        ) { if (c == color) MIcon(Sym.Check, "Selected", Modifier.size(18.dp), tint = androidx.compose.ui.graphics.Color.White) }
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(enabled = name.isNotBlank(), onClick = {
                if (sp == null) dev.vis.ark.data.Spaces.add(name, color, emoji)?.let { dev.vis.ark.data.Prefs.space = it.id }
                else dev.vis.ark.data.Spaces.update(sp.copy(name = name.trim(), color = color, emoji = emoji))
                onDone()
            }) { Text(if (sp == null) "Create" else "Save") }
        },
        dismissButton = {
            if (sp != null) androidx.compose.material3.TextButton(onClick = { dev.vis.ark.data.Spaces.delete(sp.id); onDone() }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            else androidx.compose.material3.TextButton(onClick = onDone) { Text("Cancel") }
        },
    )
}

@Composable
private fun MoveToSpaceDialog(t: Tab, onDone: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Move to space") },
        text = {
            Column {
                (listOf<dev.vis.ark.data.Spaces.Space?>(null) + dev.vis.ark.data.Spaces.list).forEach { sp ->
                    Row(
                        Modifier.fillMaxWidth().clip(CircleShape).clickable { t.space = sp?.id ?: 0; Browser.save(); onDone() }.padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(14.dp).clip(CircleShape).background(sp?.let { androidx.compose.ui.graphics.Color(it.color) } ?: MaterialTheme.colorScheme.outlineVariant))
                        Spacer(Modifier.width(12.dp))
                        Text((sp?.emoji?.let { "$it " } ?: "") + (sp?.name ?: "No space"), Modifier.weight(1f))
                        if ((sp?.id ?: 0) == t.space) MIcon(Sym.Check, "Current")
                    }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TabGroupCard(
    group: dev.vis.ark.data.TabGroups.Group,
    tabs: List<Tab>,
    isDropTarget: Boolean = false,
    onOpenGroup: () -> Unit,
    onEditGroup: () -> Unit,
    onCloseGroup: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val gColor = androidx.compose.ui.graphics.Color(group.color)
    val hasActive = tabs.any { it.id == Browser.currentId }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(bottom = 0.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(14.dp).clip(CircleShape).background(gColor))
            Spacer(Modifier.width(8.dp))
            Text(
                "${group.name} (${tabs.size})",
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onCloseGroup, modifier = Modifier.size(48.dp)) {
                MIcon(Sym.Close, "Close group", Modifier.size(20.dp), tint = cs.onSurfaceVariant)
            }
        }
        val shape = RoundedCornerShape(rd(24.dp))
        Surface(
            shape = shape,
            color = cs.surfaceContainerHigh,
            border = androidx.compose.foundation.BorderStroke(
                if (isDropTarget || hasActive) 3.5.dp else 1.5.dp,
                if (isDropTarget) cs.primary else if (hasActive) cs.primary else gColor.copy(alpha = 0.7f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
                .clip(shape)
                .combinedClickable(onClick = onOpenGroup, onLongClick = onEditGroup, onLongClickLabel = "Edit group"),
        ) {
            Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val preview = tabs.take(4)
                for (row in 0..1) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (col in 0..1) {
                            val idx = row * 2 + col
                            val tab = preview.getOrNull(idx)
                            Box(
                                Modifier.weight(1f).fillMaxSize().clip(RoundedCornerShape(12.dp)).background(cs.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (tab != null) {
                                    if (idx == 3 && tabs.size > 4) {
                                        Text("+${tabs.size - 3}", style = MaterialTheme.typography.titleMedium, color = gColor)
                                    } else {
                                        var thumb by remember(tab.id) { mutableStateOf(dev.vis.ark.data.SessionStore.cachedThumb(tab.id)) }
                                        androidx.compose.runtime.LaunchedEffect(tab.id, tab.thumbVersion) {
                                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.vis.ark.data.SessionStore.loadThumb(tab.id) }?.let { thumb = it }
                                        }
                                        val shown = thumb
                                        if (shown != null) Image(shown, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                                        else Favicon(tab.favicon, tab.host, 28.dp, container = cs.primaryContainer)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabGroupDialog(t: Tab, onDone: () -> Unit) {
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var color by remember { mutableStateOf(dev.vis.ark.data.TabGroups.COLORS[dev.vis.ark.data.TabGroups.list.size % dev.vis.ark.data.TabGroups.COLORS.size]) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (creating) "New tab group" else "Group tab") },
        text = {
            Column {
                if (creating) {
                    androidx.compose.material3.OutlinedTextField(
                        name, { name = it.take(24) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                        label = { Text("Group name") }, placeholder = { Text("Anime, Reading, Work…") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 14.dp)) {
                        rowItems(dev.vis.ark.data.TabGroups.COLORS) { c ->
                            Box(
                                Modifier.size(34.dp).clip(if (c == color) MaterialShapes.Cookie9Sided.toShape() else CircleShape)
                                    .background(androidx.compose.ui.graphics.Color(c)).clickable { color = c },
                                contentAlignment = Alignment.Center,
                            ) { if (c == color) MIcon(Sym.Check, "Selected", Modifier.size(16.dp), tint = androidx.compose.ui.graphics.Color.White) }
                        }
                    }
                } else {
                    if (t.groupId != 0) {
                        Row(
                            Modifier.fillMaxWidth().clip(CircleShape).clickable {
                                val old = t.groupId
                                t.groupId = 0
                                dev.vis.ark.data.TabGroups.removeIfEmpty(old)
                                Browser.save()
                                onDone()
                            }.padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MIcon(Sym.Close, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(12.dp))
                            Text("Remove from group", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    dev.vis.ark.data.TabGroups.list.forEach { g ->
                        val count = Browser.tabs.count { !it.private && it.groupId == g.id }
                        Row(
                            Modifier.fillMaxWidth().clip(CircleShape).clickable {
                                val old = t.groupId
                                t.groupId = g.id
                                if (old != 0 && old != g.id) dev.vis.ark.data.TabGroups.removeIfEmpty(old)
                                Browser.save()
                                onDone()
                            }.padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(14.dp).clip(CircleShape).background(androidx.compose.ui.graphics.Color(g.color)))
                            Spacer(Modifier.width(12.dp))
                            Text("${g.name} ($count)", Modifier.weight(1f))
                            if (g.id == t.groupId) MIcon(Sym.Check, "Current")
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(CircleShape).clickable { creating = true }.padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MIcon(Sym.Add, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text("Create new group", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = {
            if (creating) {
                androidx.compose.material3.TextButton(onClick = {
                    val old = t.groupId
                    val g = dev.vis.ark.data.TabGroups.add(name.ifBlank { t.host.ifBlank { "Group" } }, color)
                    t.groupId = g.id
                    if (old != 0) dev.vis.ark.data.TabGroups.removeIfEmpty(old)
                    Browser.save()
                    onDone()
                }) { Text("Create") }
            } else {
                androidx.compose.material3.TextButton(onClick = onDone) { Text("Close") }
            }
        },
        dismissButton = if (creating) {
            { androidx.compose.material3.TextButton(onClick = { creating = false }) { Text("Back") } }
        } else null,
    )
}

@Composable
private fun EditTabGroupDialog(g: dev.vis.ark.data.TabGroups.Group, onDone: () -> Unit) {
    var name by remember { mutableStateOf(g.name) }
    var color by remember { mutableStateOf(g.color) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Edit tab group") },
        text = {
            Column {
                androidx.compose.material3.OutlinedTextField(
                    name, { name = it.take(24) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    label = { Text("Name") }, modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 14.dp)) {
                    rowItems(dev.vis.ark.data.TabGroups.COLORS) { c ->
                        Box(
                            Modifier.size(34.dp).clip(if (c == color) MaterialShapes.Cookie9Sided.toShape() else CircleShape)
                                .background(androidx.compose.ui.graphics.Color(c)).clickable { color = c },
                            contentAlignment = Alignment.Center,
                        ) { if (c == color) MIcon(Sym.Check, "Selected", Modifier.size(16.dp), tint = androidx.compose.ui.graphics.Color.White) }
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(enabled = name.isNotBlank(), onClick = {
                dev.vis.ark.data.TabGroups.update(g.copy(name = name.trim(), color = color))
                onDone()
            }) { Text("Save") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = { dev.vis.ark.data.TabGroups.ungroup(g.id); onDone() }) {
                Text("Ungroup", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TabCard(
    t: Tab,
    compact: Boolean,
    onOpen: () -> Unit,
    onCloseTab: () -> Unit,
    onSpace: () -> Unit = {},
    onGroup: (() -> Unit)? = null,
    isDropTarget: Boolean = false,
    onDragStart: (() -> Unit)? = null,
    onDragDelta: ((Offset) -> Unit)? = null,
    onDragEnd: (() -> Unit)? = null,
    onDragCancel: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val drag = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    val swipeCloseModifier = if (!compact) {
        Modifier
            .offset { IntOffset(0, drag.value.roundToInt()) }
            .graphicsLayer { alpha = 1f - (-drag.value / 900f).coerceIn(0f, 0.8f) }
            .pointerInput(t.id) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        scope.launch {
                            if (drag.value < -260f) { drag.animateTo(-2200f, motion.fastSpatialSpec()); onCloseTab() }
                            else drag.animateTo(0f, motion.defaultSpatialSpec())
                        }
                    },
                ) { change, dy -> change.consume(); scope.launch { drag.snapTo((drag.value + dy).coerceAtMost(40f)) } }
            }
    } else Modifier
    Column(
        swipeCloseModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = if (compact) 0.dp else 12.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Favicon(t.favicon, t.host, if (compact) 22.dp else 30.dp, container = cs.surfaceContainerHigh)
            Spacer(Modifier.width(10.dp))
            Text(
                t.displayTitle, style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleLarge,
                color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            // Its space (tap to move it); only once there are spaces, never on private tabs.
            if (!t.private && dev.vis.ark.data.Spaces.list.isNotEmpty()) {
                val sp = dev.vis.ark.data.Spaces.byId(t.space)
                Box(
                    Modifier.size(if (compact) 32.dp else 40.dp).clip(CircleShape).clickable(onClickLabel = "Move to space", onClick = onSpace),
                    contentAlignment = Alignment.Center,
                ) {
                    if (sp == null) MIcon(Sym.Workspaces, "No space", Modifier.size(if (compact) 16.dp else 20.dp), tint = cs.onSurfaceVariant)
                    else if (sp.emoji.isNotBlank()) Text(sp.emoji)
                    else Box(Modifier.size(12.dp).clip(CircleShape).background(androidx.compose.ui.graphics.Color(sp.color)))
                }
            }
            if (!t.private && onGroup != null) {
                val grp = dev.vis.ark.data.TabGroups.byId(t.groupId)
                Box(
                    Modifier.size(if (compact) 30.dp else 38.dp).clip(CircleShape).clickable(onClickLabel = "Group tab", onClick = onGroup),
                    contentAlignment = Alignment.Center,
                ) {
                    if (grp == null) MIcon(Sym.FolderOpen, "Group tab", Modifier.size(if (compact) 16.dp else 20.dp), tint = cs.onSurfaceVariant)
                    else Box(Modifier.size(12.dp).clip(CircleShape).background(androidx.compose.ui.graphics.Color(grp.color)))
                }
            }
            // A sleeping tab: its page isn't loaded, it comes back when you open it.
            if (t.asleep) MIcon(Sym.Bedtime, "Asleep", Modifier.padding(horizontal = 4.dp).size(if (compact) 15.dp else 18.dp), tint = cs.onSurfaceVariant)
            if (compact) IconButton(onClick = onCloseTab, modifier = Modifier.size(48.dp)) { MIcon(Sym.Close, "Close tab", Modifier.size(20.dp), tint = cs.onSurfaceVariant) }
        }
        val shape = RoundedCornerShape(rd(if (compact) 24.dp else 40.dp))
        val interactionModifier = if (onDragStart != null && onDragDelta != null && onDragEnd != null) {
            Modifier
                .clickable(onClick = onOpen)
                .pointerInput(t.id) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { onDragStart() },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { (onDragCancel ?: onDragEnd)() },
                        onDrag = { change, amount ->
                            change.consume()
                            onDragDelta(amount)
                        },
                    )
                }
        } else {
            Modifier.combinedClickable(onClick = onOpen, onLongClick = onGroup, onLongClickLabel = "Group tab")
        }
        Surface(
            shape = shape, color = cs.surfaceContainerHigh,
            border = when {
                isDropTarget -> androidx.compose.foundation.BorderStroke(3.5.dp, cs.primary)
                t.id == Browser.currentId -> androidx.compose.foundation.BorderStroke(3.dp, cs.primary)
                else -> null
            },
            modifier = Modifier.fillMaxWidth().aspectRatio(if (compact) 0.72f else 0.6f).clip(shape)
                .then(interactionModifier)
                .semantics {
                    contentDescription = "Open " + t.displayTitle
                    customActions = listOf(androidx.compose.ui.semantics.CustomAccessibilityAction("Close tab") { onCloseTab(); true })
                },
        ) {
            // Previews live on disk and are read in when a card comes into view; only a handful stay decoded.
            val version = t.thumbVersion
            var thumb by remember(t.id) { mutableStateOf(dev.vis.ark.data.SessionStore.cachedThumb(t.id)) }
            androidx.compose.runtime.LaunchedEffect(t.id, version) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.vis.ark.data.SessionStore.loadThumb(t.id) }?.let { thumb = it }
            }
            val shown = thumb
            if (shown != null) Image(shown, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            else Box(contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Favicon(t.favicon, t.host, if (compact) 56.dp else 88.dp, shape = MaterialShapes.Cookie9Sided.toShape(), container = cs.primaryContainer)
                    Spacer(Modifier.height(14.dp))
                    Text(t.host, color = cs.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
