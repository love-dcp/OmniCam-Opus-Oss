package local.jiege.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.itos.coui.dialog.CouiDialogAction
import com.itos.coui.dialog.CouiDialogActionStyle
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.dialog.Dialog
import com.itos.coui.dialog.InputDialog
import com.itos.coui.dialog.LoadingDialog
import com.itos.coui.theme.CouiColor
import com.itos.coui.theme.CouiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.jiege.settings.LogLutStore
import local.jiege.settings.LogStyle
import local.jiege.settings.MasterStyle
import local.jiege.settings.ModuleSettings

/** Top-bar action of the LOG page: + imports .cube files into the log shown. */
internal class LogLookActions {
    var importTrigger by mutableIntStateOf(0)
}

/** Sub-page for the LOG engine: ARRI LOG (LogC3 / LogC4), Apple LOG (Apple Log / Apple Log 2), D LOG; built-in and imported LUTs. */
@Composable
internal fun LogLookScreen(
    contentPadding: PaddingValues,
    nestedScroll: NestedScrollConnection,
    overscrollEffect: OverscrollEffect,
    listState: LazyListState = rememberLazyListState(),
    store: SettingsStore,
    actions: LogLookActions,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val selections = remember(store) { MasterStyle.IntLookup { key -> store.getInt(key) } }
    val luts = remember(context) { LogLutStore(MasterFilters.directory(context)) }

    var activeLook by remember { mutableIntStateOf(store.getInt(ModuleSettings.MASTER_LOOK)) }
    var family by remember { mutableIntStateOf(store.getInt(LogStyle.FAMILY)) }
    var arri by remember { mutableIntStateOf(store.getInt(LogStyle.ARRI_LOG)) }
    var apple by remember { mutableIntStateOf(store.getInt(LogStyle.APPLE_LOG)) }
    var level by remember { mutableIntStateOf(store.getInt(LogStyle.LEVEL)) }
    var revision by remember { mutableIntStateOf(0) }
    val base = remember(family, arri, apple) { LogStyle.base(selections) }
    var pick by remember(base) { mutableIntStateOf(store.getInt(LogStyle.pickKey(base))) }
    val imported = remember(base) { mutableStateListOf<LogLutStore.Item>() }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var lastBusyMessage by remember { mutableStateOf("正在处理…") }
    busyMessage?.let { lastBusyMessage = it }
    val active = activeLook == LogStyle.INDEX

    suspend fun reload() {
        val fresh = withContext(Dispatchers.IO) { runCatching { luts.items(base) }.getOrDefault(emptyList()) }
        imported.clear()
        imported.addAll(fresh)
    }
    LaunchedEffect(base) { reload() }

    fun activate() {
        if (activeLook == LogStyle.INDEX) return
        activeLook = LogStyle.INDEX
        store.setInt(ModuleSettings.MASTER_LOOK, LogStyle.INDEX)
        revision++
    }

    fun choose(next: Int) {
        activate()
        pick = next
        store.setInt(LogStyle.pickKey(base), next)
        revision++
    }

    fun run(message: String, work: () -> String) {
        if (busyMessage != null) return
        busyMessage = message
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { work().also { AppRestart.stopCamera() } } }
            busyMessage = null
            reload()
            Toast.makeText(context, result.getOrElse { "操作失败：${it.message ?: it.javaClass.simpleName}" }, Toast.LENGTH_SHORT).show()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val target = base
        run("正在导入 LUT…") {
            val prints = runCatching { context.assets.open("log_fingerprints.bin").use { it.readBytes() } }.getOrNull()
            val failed = mutableListOf<String>()
            var done = 0
            for (uri in uris) {
                val name = displayName(context, uri)
                try {
                    context.contentResolver.openInputStream(uri)!!.use { luts.importCube(target, name, it, prints) }
                    done++
                } catch (error: Throwable) {
                    failed += "$name（${error.message ?: error.javaClass.simpleName}）"
                }
            }
            buildString {
                append("已导入 $done 个 LUT")
                if (failed.isNotEmpty()) append("；${failed.size} 个失败：${failed.joinToString("、")}")
            }
        }
    }
    LaunchedEffect(actions.importTrigger) {
        if (actions.importTrigger > 0) {
            actions.importTrigger = 0
            if (busyMessage == null) importLauncher.launch(arrayOf("*/*"))
        }
    }

    var pendingRename by remember { mutableStateOf<LogLutStore.Item?>(null) }
    var renameVisible by remember { mutableStateOf(false) }
    var renameSession by remember { mutableIntStateOf(0) }
    var renameValue by remember { mutableStateOf(TextFieldValue("")) }
    var pendingDelete by remember { mutableStateOf<LogLutStore.Item?>(null) }
    var deleteVisible by remember { mutableStateOf(false) }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().nestedScroll(nestedScroll),
        contentPadding = contentPadding,
        overscrollEffect = overscrollEffect,
    ) {
        if (!active) {
            item(key = "activate_hint") {
                InactiveCategoryBanner(label = "当前大师引擎未选中 LOG", onActivate = { activate() })
            }
        }
        item(key = "log_family") {
            UiGroup(title = "LOG") {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    CouiSegmentedBar(
                        labels = LogStyle.FAMILY_LABELS.toList(),
                        selectedIndex = family,
                        onSelected = { idx ->
                            activate()
                            family = idx
                            store.setInt(LogStyle.FAMILY, idx)
                            revision++
                        },
                    )
                }
                if (family != 2) {
                    UiDivider()
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        val isArri = family == 0
                        CouiSegmentedBar(
                            labels = (if (isArri) LogStyle.ARRI_LABELS else LogStyle.APPLE_LABELS).toList(),
                            selectedIndex = if (isArri) arri else apple,
                            onSelected = { idx ->
                                activate()
                                if (isArri) {
                                    arri = idx
                                    store.setInt(LogStyle.ARRI_LOG, idx)
                                } else {
                                    apple = idx
                                    store.setInt(LogStyle.APPLE_LOG, idx)
                                }
                                revision++
                            },
                        )
                    }
                }
            }
        }
        item(key = "log_level") {
            UiGroup(title = "亮度", footer = LogStyle.LEVEL_SUMMARY) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    CouiSegmentedBar(
                        labels = LogStyle.LEVEL_LABELS.toList(),
                        selectedIndex = level,
                        onSelected = { idx ->
                            activate()
                            level = idx
                            store.setInt(LogStyle.LEVEL, idx)
                            revision++
                        },
                    )
                }
            }
        }
        val choice = LogStyle.pickLabels(base)
        uiGroupRows(
            key = "log_luts_$base",
            title = "LUT",
            footer = if (base.startsWith("arri")) {
                "点右上角 + 导入 .cube（可多选）。ARRI Look Library 的 Log→Log 风格自动识别，其余按 Log→Rec.709 处理。"
            } else {
                "点右上角 + 导入 .cube（可多选），按 Log→Rec.709 处理。"
            },
            count = choice.size + imported.size,
        ) { idx ->
            if (idx < choice.size) {
                CouiRadioRow(
                    title = choice[idx],
                    summary = if (idx == 0) LogStyle.baseSummary(base) else null,
                    selected = active && pick == idx,
                    onClick = { choose(idx) },
                )
            } else {
                val item = imported.getOrNull(idx - choice.size) ?: return@uiGroupRows
                CouiRadioRow(
                    title = item.title,
                    summary = if (item.mode == 1) "导入 · Log→Log" else "导入",
                    selected = active && pick == -item.id,
                    onClick = { choose(-item.id) },
                    trailingExtra = {
                        LutRowAction(EditIcon, "重命名", null, busyMessage == null) {
                            pendingRename = item
                            renameValue = TextFieldValue(item.title, TextRange(item.title.length))
                            renameSession++
                            renameVisible = true
                        }
                        LutRowAction(DeleteIcon, "删除", true, busyMessage == null) {
                            pendingDelete = item
                            deleteVisible = true
                        }
                    },
                )
            }
        }
        item(key = "log_exposure") {
            val lookId = remember(revision, base, pick) { MasterStylesLookId(selections) }
            ExposureCompensationGroup(store = store, styleIndex = LogStyle.INDEX, lookId = lookId, revision = revision, onInteract = { activate() })
        }
        item(key = "log_white_point") {
            WhitePointOffsetGroup(store = store, styleIndex = LogStyle.INDEX, revision = revision, onInteract = { activate() })
        }
        item(key = "log_optical_vignette") {
            OpticalVignetteEngineGroup(store = store, styleIndex = LogStyle.INDEX, onInteract = { activate() })
        }
        item(key = "bottom_space") { Spacer(Modifier.height(16.dp)) }
    }

    val dark = CouiTheme.isDark
    val scheme = CouiTheme.colorScheme
    val (material, backdrop) = rememberOmniDialogMaterial(dark)

    pendingRename?.let { item ->
        key(renameSession) {
            val maxLen = 32
            val sanitized = renameValue.text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
            val tooLong = renameValue.text.length > maxLen
            InputDialog(
                value = renameValue,
                onValueChange = { renameValue = it },
                onDismissRequest = { renameVisible = false },
                title = "重命名 LUT",
                placeholder = "输入 LUT 名称",
                clearContentDescription = "清空",
                counter = "${renameValue.text.length}/$maxLen",
                counterIsError = tooLong,
                dark = dark,
                accent = scheme.accent,
                material = material,
                backdrop = backdrop,
                visible = renameVisible,
                confirmAction = CouiDialogAction(
                    text = "保存",
                    enabled = sanitized.isNotEmpty() && !tooLong,
                    style = CouiDialogActionStyle.Primary,
                    colors = CouiDialogDefaults.primaryActionColors(scheme.accent),
                    onClick = {
                        renameVisible = false
                        if (sanitized != item.title) run("正在保存…") { luts.rename(item.id, sanitized); "已重命名" }
                    },
                ),
                dismissAction = CouiDialogAction(text = "取消", onClick = { renameVisible = false }),
            )
        }
    }

    pendingDelete?.let { item ->
        Dialog(
            onDismissRequest = { deleteVisible = false },
            title = "删除导入的 LUT",
            message = "删除“${item.title}”？",
            dark = dark,
            material = material,
            backdrop = backdrop,
            visible = deleteVisible,
            dismissAction = CouiDialogAction(text = "取消", onClick = { deleteVisible = false }),
            confirmAction = CouiDialogAction(
                text = "删除",
                style = CouiDialogActionStyle.Primary,
                colors = CouiDialogDefaults.primaryActionColors(CouiDialogDefaults.colors(dark).destructive),
                onClick = {
                    deleteVisible = false
                    if (pick == -item.id) choose(0)
                    run("正在删除…") { luts.delete(item.id); "已删除" }
                },
            ),
        )
    }

    LoadingDialog(visible = busyMessage != null, message = lastBusyMessage, dark = dark, material = material, backdrop = backdrop)
}

private fun MasterStylesLookId(selections: MasterStyle.IntLookup): String =
    local.jiege.settings.MasterStyles.byIndex(LogStyle.INDEX).lookId(selections)

@Composable
private fun LutRowAction(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, destructive: Boolean?, enabled: Boolean, onClick: () -> Unit) {
    val scheme = CouiTheme.colorScheme
    val dark = CouiTheme.isDark
    Box(
        modifier = Modifier.size(34.dp).clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        UiIcon(
            imageVector = icon,
            tint = if (destructive == true) (if (dark) CouiColor.Night.RED else CouiColor.Day.RED) else scheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
            contentDescription = description,
        )
    }
    Spacer(Modifier.width(2.dp))
}
