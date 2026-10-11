package com.flexclash.android.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.launch
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.flexclash.android.core.ProfileImporter
import com.flexclash.android.ui.GlassBar
import com.flexclash.android.ui.components.InlineBadge
import com.flexclash.android.ui.glass.GlassSpec
import com.flexclash.android.ui.glass.GlassSurface

/** 本地配置档（订阅 / 本地配置）条目。 */
data class ProfileItem(
    val id: String,
    val name: String,
    val source: ProfileSource,
    val nodeCount: Int? = null,
    val updatedAt: String? = null,
    val active: Boolean = false,
)

enum class ProfileSource { SUBSCRIPTION, FILE }

/** 导入方式（ADR-026）。 */
enum class ImportMethod { URL, LOCAL_FILE, MANUAL }

/**
 * 配置档页（V2.1）。
 *
 * 三条导入通道 —— URL 订阅 / 本地文件 / 手写 YAML ——
 * **全部经[ProfileImporter] 的同一净化出口**，不允许任何旁路（ADR-026）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfilesScreen(
    hazeState: dev.chrisbanes.haze.HazeState,
    profiles: List<ProfileItem>,
    busy: Boolean,
    importState: ProfileImporter.ImportState,
    onImport: (name: String, url: String) -> Unit,
    onImportLocal: (name: String, uri: android.net.Uri) -> Unit,
    onImportManual: (name: String, yaml: String) -> Unit,
    onSelect: (ProfileItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var method by remember { mutableStateOf<ImportMethod?>(null) }

    // 本地文件选择器：SAF 返回 content:// URI（ADR-026）
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) onImportLocal("本地配置", uri)
    }

    Scaffold(
        modifier = modifier,
        topBar = { TopAppBar(title = { Text("代理节点") }) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { method = ImportMethod.URL },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("添加配置") },
                // ★ ADR-016：底栏改为覆盖式悬浮后，Scaffold 默认把 FAB 放在
                // 屏幕底部 —— 与悬浮底栏完全重叠且被其遮挡。这里抬到玻璃栏之上。
                modifier = Modifier.padding(bottom = GlassBar.contentBottomPadding),
            )
        },
    ) { padding ->
        if (profiles.isEmpty()) {
            EmptyProfiles(Modifier.padding(padding))
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(profiles, key = { it.id }) { item ->
                    ProfileCard(item = item, onClick = { onSelect(item) })
                }
            }
        }
    }

    // ── 导入方式选择（三入口）───────────────────────────────────────────
    when (method) {
        ImportMethod.URL -> ImportDialog(
            busy = busy,
            onDismiss = { if (!busy) method = null },
            onConfirm = { name, url ->
                method = null
                onImport(name, url)
            },
            onPickLocal = { method = null; filePicker.launch("*/*") },
            onPickManual = { method = ImportMethod.MANUAL },
        )

        ImportMethod.MANUAL -> ManualEditorDialog(
            busy = busy,
            onDismiss = { if (!busy) method = null },
            onSave = { name, yaml ->
                method = null
                onImportManual(name, yaml)
            },
        )

        null -> Unit
        else -> Unit
    }

    // ★ Loading 浮层**不在这里绘制** —— NavHost 在 hazeSourceOf 内部，
    // 而 FloatingGlassBar 在其外部（AppRoot 层），同层 zIndex 无法跨父容器生效。
    // 遮罩被底栏盖住的实测教训见 ADR-026。统一提到 AppRoot 顶层。
}

/** URL 订阅输入框（附另两个入口）。 */
@Composable
private fun ImportDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (name: String, url: String) -> Unit,
    onPickLocal: () -> Unit,
    onPickManual: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val valid = url.startsWith("http://") || url.startsWith("https://")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加配置") },
        text = {
            Column {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onPickLocal, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("本地文件")
                    }
                    OutlinedButton(onClick = onPickManual, modifier = Modifier.weight(1f)) {
                        Icon(
                            Icons.Outlined.EditNote,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("手写 YAML")
                    }
                }
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("备注名（可选）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("订阅链接") },
                    placeholder = { Text("https://example.com/subscribe?token=…") },
                    singleLine = true,
                    isError = url.isNotEmpty() && !valid,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim(), url.trim()) },
                enabled = valid && !busy,
            ) {
                Text("导入")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * 手写 YAML 编辑器。
 *
 * - `FontFamily.Monospace`：让缩进层级可辨（YAML 对空格极敏感）；
 * - `autoCorrect = false` + `capitalization = None`：自动纠错会把冒号、
 *   引号、半角符号改成全角，直接破坏配置。
 */
@Composable
private fun ManualEditorDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, yaml: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var yaml by remember { mutableStateOf(MANUAL_TEMPLATE) }
    // 复制走平台原生 ClipboardManager：Compose 的 LocalClipboard 只剩
    // setClipEntry（ClipEntry API），而 LocalClipboardManager 已被弃用，
    // 原生 API 在这三者里最稳定。
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val canSave = yaml.isNotBlank() && !busy

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手写配置") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("配置名（可选）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                TextField(
                    value = yaml,
                    onValueChange = { yaml = it },
                    label = { Text("YAML 内容") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 300.dp)
                        .verticalScroll(rememberScrollState()),
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    // ★ YAML 对空格与冒号极敏感：关闭自动纠错与首字母大写，
                    // 否则 IME 会把 `:` 变成全角、缩进被吃掉。
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    ),
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = {
                    scope.launch {
                        runCatching {
                            val cm = context.getSystemService(
                                android.content.Context.CLIPBOARD_SERVICE,
                            ) as android.content.ClipboardManager
                            cm.setPrimaryClip(
                                android.content.ClipData.newPlainText("yaml", yaml),
                            )
                        }
                    }
                }) {
                    Text("复制全部")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim(), yaml) }, enabled = canSave) {
                Text("保存并校验")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

private val MANUAL_TEMPLATE = """mixed-port: 7890
allow-lan: false
mode: rule
log-level: info

proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
"""

@Composable
private fun EmptyProfiles(modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.CloudDownload,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Text("还没有配置档", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "点击右下角「添加配置」：可导入订阅链接、选择本地 YAML 文件，或直接手写配置。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ProfileCard(item: ProfileItem, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (item.active) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (item.active) {
                    InlineBadge(
                        text = "使用中",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (item.source == ProfileSource.SUBSCRIPTION) "订阅" else "本地配置",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                item.nodeCount?.let {
                    Text(
                        text = " · $it 个节点",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item.updatedAt?.let {
                    Text(
                        text = " · $it",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 供首页/设置页复用的接入说明提示条。 */
@Composable
fun InfoBanner(text: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Outlined.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(10.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
