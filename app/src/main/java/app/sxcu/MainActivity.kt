package app.sxcu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (!model.hasHandledLaunchIntent) {
            model.hasHandledLaunchIntent = true
            if (savedInstanceState == null) model.receive(intent)
            else if (intent.action == Intent.ACTION_SEND) model.shareWasCleared()
        }
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else if (dark) darkColorScheme() else expressiveLightColorScheme()
            MaterialExpressiveTheme(colorScheme = colors, motionScheme = MotionScheme.expressive()) {
                UploaderApp(model, ::copyLink, ::shareLink) { link, close -> QrScreen(link, window, close) }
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

private enum class Screen { HOME, PROFILES, RESULT, QR }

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
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.pick(uri) }
    var delete by remember { mutableStateOf<ProfileRecord?>(null) }
    val result = vm.result
    val screen = when {
        vm.qr && result != null -> Screen.QR
        result != null -> Screen.RESULT
        vm.managing -> Screen.PROFILES
        else -> Screen.HOME
    }
    fun goBack() {
        when (screen) {
            Screen.QR -> vm.qr = false
            Screen.RESULT -> if (!vm.busy) vm.dismissResult()
            Screen.PROFILES -> if (!vm.busy) vm.managing = false
            Screen.HOME -> Unit
        }
    }
    BackHandler(screen != Screen.HOME && vm.prompt == null) { goBack() }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val copyAction: (String) -> Unit = { value ->
        copy(value)
        if (Build.VERSION.SDK_INT < 33) scope.launch { messages.showSnackbar("URL copied") }
    }
    if (screen == Screen.QR && result != null) {
        showQr(result.url) { vm.qr = false }
    } else {
        Scaffold(
            modifier = Modifier.imePadding(),
            topBar = {
                TopAppBar(
                    title = { Text(when (screen) { Screen.PROFILES -> "SXCU profiles"; Screen.RESULT -> "Result"; else -> "SXCU" }) },
                    navigationIcon = { if (screen != Screen.HOME) TextButton(onClick = ::goBack, enabled = !vm.busy) { Text("Back") } },
                    actions = { if (screen == Screen.HOME) TextButton(onClick = { vm.managing = true }, enabled = !vm.busy) { Text("Manage SXCU") } },
                )
            },
            snackbarHost = { SnackbarHost(messages) },
        ) { inset ->
            Column(Modifier.fillMaxSize().padding(inset)) {
                if (vm.busy) {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Working…", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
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
                        }) { delete = it }
                        Screen.RESULT -> if (result != null) ResultScreen(vm, result, copyAction, share)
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
    // Key prompt-specific input so consecutive prompts cannot inherit one another's text.
    vm.prompt?.let { request -> key(request) { PromptDialog(request, vm::respond) } }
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
            val kind = when (vm.tab) {
                InputTab.FILE -> {
                    FilledTonalButton(onClick = pick, enabled = !vm.busy) { Text(if (vm.picked == null) "Choose file" else "Change file") }
                    vm.picked?.let { file ->
                        Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (file.mime?.startsWith("image/") == true) {
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(Destination.IMAGE, Destination.FILE).forEachIndexed { i, option ->
                                    SegmentedButton(selected = vm.documentKind == option, onClick = { vm.documentKind = option },
                                        shape = SegmentedButtonDefaults.itemShape(index = i, count = 2), enabled = !vm.busy) {
                                        Text(if (option == Destination.IMAGE) "As image" else "As file")
                                    }
                                }
                            }
                        }
                    }
                    vm.documentKind
                }
                InputTab.TEXT -> {
                    OutlinedTextField(vm.text, { if (it.length <= 1_048_576) vm.text = it }, Modifier.fillMaxWidth(),
                        enabled = !vm.busy, label = { Text("Text to upload") }, minLines = 3, maxLines = 6)
                    Destination.TEXT
                }
                InputTab.URL -> {
                    OutlinedTextField(vm.url, { if (it.length <= 16_384) vm.url = it }, Modifier.fillMaxWidth(),
                        enabled = !vm.busy, label = { Text("URL to shorten") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    Destination.SHORTEN
                }
            }
            val target = vm.selected(kind)?.profile
            if (target != null) {
                Text("To ${target.name} · ${target.originLabel}", style = MaterialTheme.typography.bodyMedium)
                val shortener = vm.selected(Destination.SHORTEN)?.profile
                if (vm.tasks.shorten && kind != Destination.SHORTEN && shortener != null) {
                    Text("Result URL goes to ${shortener.name} · ${shortener.originLabel}", style = MaterialTheme.typography.bodyMedium)
                }
            }
            else Text("Choose a destination for ${kind.title.lowercase()}.", style = MaterialTheme.typography.bodyMedium)
            val ready = when (vm.tab) { InputTab.FILE -> vm.picked != null; InputTab.TEXT -> vm.text.isNotEmpty(); InputTab.URL -> vm.url.isNotBlank() }
            Button(onClick = vm::submit, enabled = ready && target != null && !vm.busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (vm.tab == InputTab.URL) "Shorten URL" else "Upload")
            }
        }
    }
    LaunchedEffect(vm.jumpToInput) { if (vm.shareInput) { withFrameNanos { }; anchor.bringIntoView() } }
}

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
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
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

@Composable
private fun Profiles(vm: AppModel, import: (String?) -> Unit, delete: (ProfileRecord) -> Unit) = ScrollPage {
    Button(onClick = { import(null) }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy) { Text("Import SXCU") }
    if (vm.profiles.isEmpty()) Text("Only import SXCU files you trust.")
    vm.profiles.forEach { record ->
        Section(record.profile.name) {
            Text(record.profile.originLabel, style = MaterialTheme.typography.bodyMedium)
            Text(Destination.entries.filter(record.profile::preferred).ifEmpty {
                Destination.entries.filter(record.profile::supports)
            }.joinToString(" · ") { it.title }, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { import(record.id) }, enabled = !vm.busy) { Text("Replace file") }
                TextButton(onClick = { delete(record) }, enabled = !vm.busy) { Text("Delete") }
            }
        }
    }
}

@Composable
private fun ResultScreen(vm: AppModel, result: ResultLink, copy: (String) -> Unit, share: (String) -> Unit) = ScrollPage {
    Section(if (result.shortened) "Shortened URL" else "Upload URL") {
        SelectionContainer { Text(result.url, style = MaterialTheme.typography.titleMedium) }
        result.warning?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
    Button(onClick = { copy(result.url) }, modifier = Modifier.fillMaxWidth(), enabled = !vm.busy) { Text("Copy URL") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        FilledTonalButton(onClick = { share(result.url) }, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("Share") }
        FilledTonalButton(onClick = { vm.qr = true }, enabled = !vm.busy, modifier = Modifier.weight(1f)) { Text("QR code") }
    }
    OutlinedButton(onClick = vm::shortenResult, enabled = !vm.busy && !result.shortened && vm.selected(Destination.SHORTEN) != null,
        modifier = Modifier.fillMaxWidth()) { Text("Replace with shortened URL") }
    val shortener = vm.selected(Destination.SHORTEN)?.profile
    if (!result.shortened && shortener != null) {
        Text("Shortening sends this URL to ${shortener.originLabel}", style = MaterialTheme.typography.bodySmall)
    }
    TextButton(onClick = vm::dismissResult, enabled = !vm.busy, modifier = Modifier.fillMaxWidth()) { Text("Done") }
}

@Composable
private fun PromptDialog(prompt: Prompt, respond: (String?) -> Unit) {
    when (prompt) {
        is Prompt.Choose -> AlertDialog(onDismissRequest = { respond(null) }, title = { Text("Choose a value") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { prompt.options.forEach { option ->
                TextButton(onClick = { respond(option) }, modifier = Modifier.fillMaxWidth()) { Text(option) }
            } } }, confirmButton = { TextButton(onClick = { respond(null) }) { Text("Cancel") } })
        is Prompt.Input -> {
            var value by remember(prompt) { mutableStateOf(prompt.initial) }
            AlertDialog(onDismissRequest = { respond(null) }, title = { Text(prompt.title.take(200)) },
                text = { OutlinedTextField(value, { if (it.length <= 16384) value = it }, label = { Text("Value") }) },
                confirmButton = { TextButton(onClick = { respond(value) }) { Text("Continue") } },
                dismissButton = { TextButton(onClick = { respond(null) }) { Text("Cancel") } })
        }
        is Prompt.Output -> AlertDialog(onDismissRequest = { respond("") }, title = { Text(prompt.title.take(200)) },
            text = { SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { Text(prompt.message.take(8192)) } },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Close") } })
        is Prompt.Change -> AlertDialog(onDismissRequest = { respond(null) }, title = { Text("Change destination?") },
            text = { Text("${prompt.from} → ${prompt.to}") },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = { respond(null) }) { Text("Cancel") } })
        is Prompt.Endpoint -> AlertDialog(onDismissRequest = { respond(null) },
            title = { Text(if (prompt.insecure) "Send over unencrypted HTTP?" else "Confirm upload destination") },
            text = { Text("Send to ${prompt.origin}?" + if (prompt.insecure) " Anyone on the network may be able to read this request." else "") },
            confirmButton = { TextButton(onClick = { respond("") }) { Text("Send") } },
            dismissButton = { TextButton(onClick = { respond(null) }) { Text("Cancel") } })
    }
}
