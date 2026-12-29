package app.sxcu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import android.text.format.Formatter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!model.hasHandledLaunchIntent) {
            model.hasHandledLaunchIntent = true
            if (savedInstanceState == null) model.receive(intent)
            else if (intent.action in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) model.shareWasCleared()
        }
        setContent {
            val dark = model.themeMode.dark(isSystemInDarkTheme())
            LaunchedEffect(dark) {
                val style = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else expressiveLightColorScheme()
            val black = dark && model.oled
            val theme = if (black) colors.copy(background = Color.Black, surface = Color.Black,
                surfaceContainerLowest = Color.Black, surfaceContainerLow = Color.Black,
                surfaceContainer = Color(0xff101010), surfaceContainerHigh = Color(0xff161616),
                surfaceContainerHighest = Color(0xff202020), surfaceDim = Color.Black, surfaceBright = Color(0xff202020))
                else colors
            CompositionLocalProvider(LocalOled provides black) {
                MaterialExpressiveTheme(colorScheme = theme, motionScheme = MotionScheme.expressive()) {
                    UploaderApp(model, ::copyLink, ::shareLink) { link, close -> QrScreen(link, window, close) }
                }
            }
            val pending = model.pendingEffect
            LaunchedEffect(pending) {
                if (pending != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    if (model.pendingEffect == pending) {
                        model.consumeEffect()
                        if (pending.copy) copyLink(pending.link)
                        if (pending.share) shareLink(pending.link)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        model.receive(intent)
    }

    private fun copyLink(link: String) {
        val content = ClipData.newPlainText("Upload URL", link)
        content.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(content)
    }
    private fun shareLink(link: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null))
    }
}

private val LocalOled = staticCompositionLocalOf { false }
private enum class Screen { HOME, PROFILES, SETTINGS, RESULT, QR }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UploaderApp(
    vm: AppModel, copy: (String) -> Unit, share: (String) -> Unit,
    showQr: @Composable (String, () -> Unit) -> Unit,
) {
    var replaceId by rememberSaveable { mutableStateOf<String?>(null) }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.import(uri, replaceId)
        replaceId = null
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), vm::pick)
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) exportId?.let { vm.export(it, uri) }
        exportId = null
    }
    var export by remember { mutableStateOf<ProfileRecord?>(null) }
    var rename by remember { mutableStateOf<ProfileRecord?>(null) }
    var delete by remember { mutableStateOf<ProfileRecord?>(null) }
    val results = vm.results
    val qrLink = vm.qr?.let { id -> results.firstOrNull { it.id == id }?.link?.url }
    val screen = when {
        qrLink != null -> Screen.QR
        results.isNotEmpty() -> Screen.RESULT
        vm.managing -> Screen.PROFILES
        vm.settings -> Screen.SETTINGS
        else -> Screen.HOME
    }
    fun goBack() {
        when (screen) {
            Screen.QR -> vm.qr = null
            Screen.RESULT -> if (!vm.busy) vm.dismissResult()
            Screen.PROFILES -> if (!vm.busy) vm.managing = false
            Screen.SETTINGS -> vm.settings = false
            Screen.HOME -> Unit
        }
    }
    BackHandler(screen != Screen.HOME && vm.prompt == null) { goBack() }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notice = vm.notice
    LaunchedEffect(notice) {
        if (notice != null) { messages.showSnackbar(notice); vm.clearNotice() }
    }
    val copyAction: (String) -> Unit = { value ->
        copy(value)
        if (Build.VERSION.SDK_INT < 33) scope.launch { messages.showSnackbar("URL copied") }
    }
    if (screen == Screen.QR && qrLink != null) {
        showQr(qrLink) { vm.qr = null }
    } else {
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(
                    title = { Text(when (screen) { Screen.PROFILES -> "SXCU profiles"; Screen.RESULT -> "Upload"; Screen.SETTINGS -> "Appearance"; else -> "SXCU" }) },
                    navigationIcon = { if (screen != Screen.HOME) ActionIcon(R.drawable.ic_back, "Back", ::goBack, !vm.busy) },
                    actions = { if (screen == Screen.HOME) {
                        TextButton(onClick = { vm.managing = true }, enabled = !vm.busy) { Text("Manage SXCU") }
                        ActionIcon(R.drawable.ic_appearance, "Appearance", { vm.settings = true }, !vm.busy)
                    } },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { inset ->
            Column(Modifier.fillMaxSize().padding(inset)) {
                if (vm.busy) {
                    if (screen != Screen.RESULT) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = vm::stop) { Text("Cancel") }
                    }
                }
                vm.error?.let { message ->
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                            Text(message, style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = vm::clearError) { Text("Dismiss") }
                        }
                    }
                }
                Crossfade(screen, label = "screen") { scene ->
                    when (scene) {
                        Screen.HOME -> Home(vm, { pickFile.launch(arrayOf("*/*")) })
                        Screen.PROFILES -> Profiles(vm, {
                            replaceId = it
                            importFile.launch(arrayOf("*/*"))
                        }, { delete = it }, { rename = it }, { export = it })
                        Screen.SETTINGS -> Appearance(vm)
                        Screen.RESULT -> ResultsScreen(vm, results, copyAction, share)
                        Screen.QR -> Unit
                    }
                }
            }
        }
    }
    delete?.let { record ->
        AlertDialog(onDismissRequest = { delete = null }, title = { Text("Delete SXCU?") },
            text = { Text("${record.profile.name} will be removed from the app.") },
            confirmButton = { TextButton(onClick = { delete = null; vm.delete(record.id) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("Cancel") } })
    }
    rename?.let { record ->
        var name by remember(record.id) { mutableStateOf(record.profile.name) }
        AlertDialog(onDismissRequest = { rename = null }, title = { Text("Rename SXCU") },
            text = { OutlinedTextField(name, { if (it.length <= 100) name = it }, singleLine = true, label = { Text("Name") }) },
            confirmButton = { TextButton(onClick = { rename = null; vm.rename(record.id, name) }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton(onClick = { rename = null }) { Text("Cancel") } })
    }
    export?.let { record ->
        AlertDialog(onDismissRequest = { export = null }, title = { Text("Export SXCU?") },
            text = { Text("This saves the entire profile unencrypted, including any API keys or other credentials it contains.") },
            confirmButton = { TextButton(onClick = {
                exportId = record.id
                export = null
                val base = record.profile.name.filterNot { it in "\\/:*?\"<>|" || it.isISOControl() }.trim().take(100).ifBlank { "Uploader" }
                exportFile.launch("$base.sxcu")
            }) { Text("Choose location") } },
            dismissButton = { TextButton(onClick = { export = null }) { Text("Cancel") } })
    }
    // Key prompt-specific input so consecutive prompts cannot inherit one another's text.
    vm.prompt?.let { request -> key(request.id) {
        PromptDialog(request, { vm.respond(request.id, it) }, { vm.cancelBatch(request.id) })
    } }
}

@Composable
private fun ScrollPage(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 568.dp).fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Home(vm: AppModel, pick: () -> Unit) = ScrollPage {
    Section("Destinations") {
        if (vm.profilesLoaded && vm.profiles.isEmpty()) {
            FilledTonalButton(onClick = { vm.managing = true }, enabled = !vm.busy) { Text("Import SXCU") }
        } else {
            Destination.entries.forEach { kind -> DestinationPicker(vm, kind) }
        }
    }
    Section("After upload tasks") {
        TaskSwitch("Shorten URL", vm.tasks.shorten, !vm.busy) { vm.changeTasks(vm.tasks.copy(shorten = it)) }
        TaskSwitch("Copy URL", vm.tasks.copy, !vm.busy) { vm.changeTasks(vm.tasks.copy(copy = it)) }
        TaskSwitch("Open share menu", vm.tasks.followUp == FollowUp.SHARE, !vm.busy) {
            vm.changeTasks(vm.tasks.copy(followUp = if (it) FollowUp.SHARE else FollowUp.NONE))
        }
        TaskSwitch("Show QR code", vm.tasks.followUp == FollowUp.QR, !vm.busy) {
            vm.changeTasks(vm.tasks.copy(followUp = if (it) FollowUp.QR else FollowUp.NONE))
        }
    }
    val anchor = remember { BringIntoViewRequester() }
    Column(Modifier.bringIntoViewRequester(anchor)) {
        Section(if (vm.shareInput) "Shared to SXCU" else "Send something") {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                InputTab.entries.forEachIndexed { index, mode ->
                    SegmentedButton(selected = vm.tab == mode, onClick = { vm.tab = mode },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = InputTab.entries.size), enabled = !vm.busy) { Text(mode.title) }
                }
            }
            when (vm.tab) {
                InputTab.FILE -> {
                    FilledTonalButton(onClick = pick, enabled = !vm.busy) {
                        Text(if (vm.picked.isEmpty()) "Choose files" else "Change files")
                    }
                    vm.picked.take(4).forEach { file -> Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    if (vm.picked.size > 4) Text("+${vm.picked.size - 4} files")
                    if (vm.picked.any { it.mime?.startsWith("image/") == true }) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf(Destination.IMAGE, Destination.FILE).forEachIndexed { i, option ->
                                SegmentedButton(selected = vm.documentKind == option, onClick = { vm.documentKind = option },
                                    shape = SegmentedButtonDefaults.itemShape(index = i, count = 2), enabled = !vm.busy) {
                                    Text(if (option == Destination.IMAGE) "Images separately" else "All as files")
                                }
                            }
                        }
                    }
                }
                InputTab.TEXT -> {
                    OutlinedTextField(vm.text, { if (it.length <= 1_048_576) vm.text = it }, Modifier.fillMaxWidth(),
                        enabled = !vm.busy, label = { Text("Text to upload") }, minLines = 3, maxLines = 6)
                }
                InputTab.URL -> {
                    OutlinedTextField(vm.url, { if (it.length <= 16_384) vm.url = it }, Modifier.fillMaxWidth(),
                        enabled = !vm.busy, label = { Text("URL to shorten") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                }
            }
            val kinds = vm.inputDestinations()
            kinds.forEach { kind ->
                val target = vm.selected(kind)?.profile
                if (target != null) Text("${if (kinds.size == 1) "To" else kind.title} ${target.name} · ${target.originLabel}",
                    style = MaterialTheme.typography.bodyMedium)
                else Text("Choose a destination for ${kind.title.lowercase()}.", style = MaterialTheme.typography.bodyMedium)
            }
            val shortener = vm.selected(Destination.SHORTEN)?.profile
            if (vm.tasks.shorten && vm.tab != InputTab.URL && shortener != null) {
                Text("Result URLs go to ${shortener.originLabel}", style = MaterialTheme.typography.bodyMedium)
            }
            val ready = when (vm.tab) { InputTab.FILE -> vm.picked.isNotEmpty(); InputTab.TEXT -> vm.text.isNotEmpty(); InputTab.URL -> vm.url.isNotBlank() }
            Button(onClick = vm::submit, enabled = ready && kinds.all { vm.selected(it) != null } && !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (vm.tab == InputTab.URL) "Shorten URL" else "Upload")
            }
        }
    }
    LaunchedEffect(vm.jumpToInput) { if (vm.shareInput) { withFrameNanos { }; anchor.bringIntoView() } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Appearance(vm: AppModel) = ScrollPage {
    Section("Theme") {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            ThemeMode.entries.forEachIndexed { i, mode ->
                SegmentedButton(selected = vm.themeMode == mode, onClick = { vm.changeTheme(mode) },
                    shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size)) { Text(mode.label) }
            }
        }
        TaskSwitch("OLED black in dark mode", vm.oled, true) { vm.changeTheme(vm.themeMode, it) }
    }
}

@Composable
private fun oledBorder() = if (LocalOled.current) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null

@Composable
private fun DestinationPicker(vm: AppModel, kind: Destination) {
    val active = vm.selected(kind)
    val choices = vm.profiles.filter { it.profile.supports(kind) }.sortedByDescending { it.profile.preferred(kind) }
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(kind.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Box(Modifier.weight(1.25f), contentAlignment = Alignment.CenterEnd) {
            FilledTonalButton(onClick = { expanded = true }, enabled = !vm.busy && choices.isNotEmpty()) {
                Text(active?.profile?.name ?: "Not selected", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded, { expanded = false }) {
                DropdownMenuItem(text = { Text("Not selected") }, onClick = { vm.choose(kind, null); expanded = false })
                choices.forEach { record ->
                    DropdownMenuItem(text = {
                        Column { Text(record.profile.name); Text(record.profile.originLabel, style = MaterialTheme.typography.bodySmall) }
                    }, onClick = { vm.choose(kind, record.id); expanded = false })
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large, border = oledBorder(), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 4.dp))
            content()
        }
    }
}

@Composable
private fun TaskSwitch(label: String, value: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.bodyLarge)
        Switch(value, onCheckedChange = null, enabled = enabled)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Profiles(vm: AppModel, import: (String?) -> Unit, delete: (ProfileRecord) -> Unit,
    rename: (ProfileRecord) -> Unit, export: (ProfileRecord) -> Unit,
) = ScrollPage {
    Button(onClick = { import(null) }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy) { Text("Import SXCU") }
    if (vm.profiles.isEmpty()) Text("Only import SXCU files you trust.")
    vm.profiles.forEach { record ->
        Section(record.profile.name) {
            Text(record.profile.originLabel, style = MaterialTheme.typography.bodyMedium)
            Text(Destination.entries.filter(record.profile::preferred).ifEmpty {
                Destination.entries.filter(record.profile::supports)
            }.joinToString(" · ") { it.title }, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { import(record.id) }, enabled = !vm.busy) { Text("Replace") }
                TextButton(onClick = { rename(record) }, enabled = !vm.busy) { Text("Rename") }
                TextButton(onClick = { export(record) }, enabled = !vm.busy) { Text("Export") }
                TextButton(onClick = { delete(record) }, enabled = !vm.busy) { Text("Delete") }
            }
        }
    }
}

@Composable
internal fun ActionIcon(icon: Int, label: String, action: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = action, enabled = enabled) {
        Icon(painterResource(icon), contentDescription = label)
    }
}

@Composable
private fun ResultIcon(icon: Int, label: String, action: () -> Unit, enabled: Boolean = true,
    glyphSize: Int = 17, insetX: Int = 0, insetY: Int = 0,
) {
    // Keep the 48dp target while shifting only the glyph. IconButton's circular clip cuts off
    // the outer edge of off-center glyphs, so use an unclipped hit target with its own ripple.
    Box(Modifier.size(48.dp).clickable(interactionSource = null, indication = ripple(radius = 20.dp),
        enabled = enabled, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
        val color = LocalContentColor.current
        Icon(painterResource(icon), contentDescription = label, tint = if (enabled) color else color.copy(alpha = 0.38f),
            modifier = Modifier.offset(insetX.dp, insetY.dp).size(glyphSize.dp))
    }
}

@Composable
private fun ResultsScreen(vm: AppModel, items: List<ResultItem>, copy: (String) -> Unit, share: (String) -> Unit) = ScrollPage {
    val context = LocalContext.current
    fun size(n: Long) = Formatter.formatShortFileSize(context, n)
    items.forEach { item -> key(item.id) {
        val link = item.link
        val running = item.phase
        Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, border = oledBorder(),
            color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(item.title, modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                        style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (running == null) {
                        if (link != null && !link.shortened && vm.selected(Destination.SHORTEN) != null) {
                            ResultIcon(R.drawable.ic_shorten, "Shorten URL", { vm.shortenResult(item.id) }, !vm.busy, glyphSize = 20, insetX = 9, insetY = 2)
                        }
                        ResultIcon(R.drawable.ic_trash, "Dismiss ${item.title}", { vm.dismissItem(item.id) }, !vm.busy, glyphSize = 20, insetY = 2)
                    }
                }
                if (running != null) {
                    val transfer = item.progress
                    val fraction = transfer?.fraction
                    Column(Modifier.fillMaxWidth().padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                        val metrics = if (transfer != null && transfer.hasBody) {
                            val sent = size(transfer.sent)
                            val total = transfer.total?.let { " / ${size(it)}" }.orEmpty()
                            val percent = fraction?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
                            val rate = if (transfer.waitingForReply) "" else " · ${size(transfer.bytesPerSecond)}/s"
                            " · $sent$total$rate$percent"
                        } else ""
                        Text("$running$metrics", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (link != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        var showUrl by remember(link.url) { mutableStateOf(false) }
                        Box(Modifier.weight(1f).heightIn(min = 48.dp)
                            .clickable(role = Role.Button, onClickLabel = "Show full URL") { showUrl = true }
                            .padding(start = 6.dp, end = 4.dp), contentAlignment = Alignment.CenterStart) {
                            Text(link.url, maxLines = 3, overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (showUrl) AlertDialog(onDismissRequest = { showUrl = false }, title = { Text("URL") },
                            text = { SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { Text(link.url) } },
                            confirmButton = { TextButton(onClick = { showUrl = false }) { Text("Close") } })
                        ResultIcon(R.drawable.ic_qr, "QR code", { vm.qr = item.id }, !vm.busy, glyphSize = 17, insetX = 14, insetY = -2)
                        ResultIcon(R.drawable.ic_share, "Share", { share(link.url) }, !vm.busy, glyphSize = 17, insetX = 7, insetY = -2)
                        ResultIcon(R.drawable.ic_copy, "Copy URL", { copy(link.url) }, glyphSize = 17, insetY = -2)
                    }
                    link.warning?.let { Text(it, modifier = Modifier.padding(horizontal = 6.dp), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall) }
                } else Text(item.failure ?: "No URL", modifier = Modifier.padding(6.dp), color = MaterialTheme.colorScheme.error)
            }
        }
    } }
}

@Composable
private fun PromptDialog(request: ActivePrompt, respond: (String?) -> Unit, cancelBatch: () -> Unit) {
    val prompt = request.prompt
    @Composable fun Body(content: @Composable ColumnScope.() -> Unit) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            request.item?.let { Text("${request.stage}: $it", style = MaterialTheme.typography.titleSmall) }
            content()
        }
    }
    @Composable fun Cancel() {
        Column(horizontalAlignment = Alignment.End) {
            TextButton(onClick = { respond(null) }) { Text(if (request.batch) "Skip item" else "Cancel") }
            if (request.batch) TextButton(onClick = cancelBatch) { Text("Cancel batch") }
        }
    }
    when (prompt) {
        is Prompt.Choose -> AlertDialog(onDismissRequest = { respond(null) }, title = { Text("Choose a value") },
            text = { Body { prompt.options.forEach { option ->
                TextButton(onClick = { respond(option) }, modifier = Modifier.fillMaxWidth()) { Text(option) }
            } } }, confirmButton = { Cancel() })
        is Prompt.Input -> {
            var value by remember(prompt) { mutableStateOf(prompt.initial) }
            AlertDialog(onDismissRequest = { respond(null) }, title = { Text(prompt.title.take(200)) },
                text = { Body { OutlinedTextField(value, { if (it.length <= 16384) value = it }, label = { Text("Value") }) } },
                confirmButton = { TextButton(onClick = { respond(value) }) { Text("Continue") } },
                dismissButton = { Cancel() })
        }
        is Prompt.Output -> AlertDialog(onDismissRequest = { respond("") }, title = { Text(prompt.title.take(200)) },
            text = { Body { SelectionContainer { Text(prompt.message.take(8192)) } } },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Close") } },
            dismissButton = { if (request.batch) Cancel() })
        is Prompt.Shorten -> AlertDialog(onDismissRequest = { respond(null) }, title = { Text("Shorten URL?") },
            text = { Body { Text("Send the full URL to ${prompt.origin}?" +
                if (prompt.sensitive) " It may contain credentials or grant access to a private file." else "") } },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Continue") } },
            dismissButton = { Cancel() })
        is Prompt.Change -> AlertDialog(onDismissRequest = { respond(null) }, title = { Text("Change destination?") },
            text = { Text("${prompt.from} → ${prompt.to}") },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Replace") } },
            dismissButton = { Cancel() })
        is Prompt.Endpoint -> AlertDialog(onDismissRequest = { respond(null) },
            title = { Text(if (prompt.insecure) "Send over unencrypted HTTP?" else "Confirm upload destination") },
            text = { Body { Text("Send to ${prompt.origin}?" + if (prompt.insecure) " Anyone on the network may be able to read this request." else "") } },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Send") } },
            dismissButton = { Cancel() })
    }
}
