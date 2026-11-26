/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import io.github.rwpp.app.UpdateDownloadSession
import io.github.rwpp.net.Net
import io.github.rwpp.net.browser.*
import io.github.rwpp.widget.LocalDialogInteractive
import kotlinx.coroutines.*
import org.koin.compose.koinInject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class BrowserKernelEnvironment(val requirement: BrowserKernelRequirement, val root: File, val legacyDirectory: File? = null)
@Composable internal expect fun rememberBrowserKernelEnvironment(): BrowserKernelEnvironment
internal expect val browserKernelDownloadRequired: Boolean

/** Native runtimes bind to one verified directory for the lifetime of the process. */
internal object BrowserKernelRuntime {
    data class Binding(val directory: File, val requirement: BrowserKernelRequirement?)
    private val verified = ConcurrentHashMap<String, Binding>()
    fun directory(id: String): File? = verified[id]?.directory
    fun binding(id: String): Binding? = verified[id]
    fun bind(id: String, directory: File) { verified.putIfAbsent(id, Binding(directory, null)) }
    @Synchronized fun bindVerified(id: String, requirement: BrowserKernelRequirement, directory: File, manager: BrowserKernelManager): Binding {
        verified[id]?.let { return it }
        manager.activate(requirement)
        return Binding(directory, requirement).also { verified[id] = it }
    }
}

internal data class BrowserKernelDiscovery(val update: BrowserKernelUpdate, val source: BrowserKernelSource)

@Composable
internal fun BrowserKernelGate(
    active: Boolean,
    showNotice: Boolean = true,
    checkForUpdates: Boolean = true,
    onReady: (Boolean) -> Unit,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    if (!browserKernelDownloadRequired) {
        SideEffect { onReady(active) }
        Column(Modifier.fillMaxSize()) {
            header()
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
        return
    }
    val environment = rememberBrowserKernelEnvironment()
    val net = koinInject<Net>()
    val client = remember(net) { net.client.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(15, TimeUnit.MINUTES).build() }
    val source = remember(client) { GiteeBrowserKernelSource(client) }
    val metadataClient = remember(client) { client.newBuilder().callTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build() }
    BrowserKernelGateContent(environment, client, source, active, onReady, discover = { session ->
        val release = source.latest(session)
        BrowserKernelDiscovery(BrowserKernelUpdateResolver(metadataClient).resolve(environment.requirement, release, session), release.source())
    }, showNotice = showNotice, checkForUpdates = checkForUpdates, header = header, content = content)
}

@Composable
internal fun BrowserKernelGateContent(
    environment: BrowserKernelEnvironment,
    client: okhttp3.OkHttpClient,
    source: BrowserKernelSource,
    active: Boolean,
    onReady: (Boolean) -> Unit,
    discover: ((UpdateDownloadSession) -> BrowserKernelDiscovery)? = null,
    showNotice: Boolean = true,
    checkForUpdates: Boolean = true,
    header: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val manager = remember(environment, client) { BrowserKernelManager(environment.root, client) }
    var local by remember(environment) { mutableStateOf<BrowserKernelRequirement?>(null) }
    var checking by remember(environment) { mutableStateOf(true) }
    var running by remember(environment) { mutableStateOf(false) }
    var failure by remember(environment) { mutableStateOf<BrowserKernelException?>(null) }
    var restartNeeded by remember(environment) { mutableStateOf(false) }
    var clientUpdateRequired by remember(environment) { mutableStateOf(false) }
    var target by remember(environment) { mutableStateOf<BrowserKernelRequirement?>(null) }
    var downloadSource by remember(environment) { mutableStateOf(source) }
    var recheck by remember(environment) { mutableIntStateOf(0) }
    var checkedAttempt by remember(environment) { mutableIntStateOf(0) }
    var progress by remember(environment) { mutableStateOf<BrowserKernelProgress?>(null) }
    var statusDismissed by remember(environment) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var cancellation by remember(environment) { mutableStateOf<UpdateDownloadSession?>(null) }

    suspend fun enable(session: UpdateDownloadSession, requirement: BrowserKernelRequirement, directory: File = File(environment.root, requirement.id)) {
        session.checkActive()
        val binding = withContext(Dispatchers.IO) {
            BrowserKernelRuntime.bindVerified(environment.requirement.id, requirement, directory, manager)
        }
        session.checkActive()
        local = binding.requirement ?: environment.requirement
    }

    LaunchedEffect(environment, active, checkForUpdates, recheck) {
        cancellation?.cancel()
        cancellation = null
        running = false
        progress = null
        checking = false
        if (!active) return@LaunchedEffect

        val session = UpdateDownloadSession().also { cancellation = it }
        try {
            if (local == null) {
                checking = true
                val bound = BrowserKernelRuntime.binding(environment.requirement.id)
                if (bound != null) {
                    local = bound.requirement ?: environment.requirement
                } else {
                    val installed = withContext(Dispatchers.IO) {
                        manager.newestInstalled(environment.requirement) ?: environment.legacyDirectory?.let {
                            manager.adoptLegacy(environment.requirement, it)?.let { environment.requirement }
                        }
                    }
                    if (installed != null) enable(session, installed)
                }
            }
            if (!checkForUpdates && recheck == checkedAttempt && local != null) return@LaunchedEffect

            checkedAttempt = recheck
            checking = true
            statusDismissed = false
            failure = null
            restartNeeded = false
            target = null
            clientUpdateRequired = false
            val discovery = withContext(Dispatchers.IO) { discover?.invoke(session) }
            session.checkActive()
            clientUpdateRequired = discovery?.update?.newerClientRequired == true
            downloadSource = discovery?.source ?: source
            val remote = discovery?.update?.requirement
            val installed = local
            if (installed == null) {
                target = remote ?: if (discover == null) environment.requirement else throw BrowserKernelException.from(
                    java.io.IOException("Latest Release has no compatible browser component"), fallback = BrowserKernelFailureKind.VERIFICATION)
            } else if (remote != null) {
                val localVersion = requireNotNull(BrowserKernelVersion.parse(installed.manifest.componentVersion))
                val remoteVersion = requireNotNull(BrowserKernelVersion.parse(remote.manifest.componentVersion))
                if (remoteVersion == localVersion && remote.manifestSha256 != installed.manifestSha256) {
                    throw BrowserKernelException.from(java.io.IOException("Browser component changed without a version bump"),
                        fallback = BrowserKernelFailureKind.VERIFICATION)
                }
                if (remoteVersion > localVersion) {
                    restartNeeded = withContext(Dispatchers.IO) { manager.installed(remote) != null }
                    session.checkActive()
                    target = remote
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (!session.isCancelled) {
                failure = BrowserKernelException.from(error)
                org.slf4j.LoggerFactory.getLogger("browser-kernel").warn("Cannot prepare browser component", error)
            }
        } finally {
            if (cancellation === session) {
                checking = false
                cancellation = null
            }
        }
    }

    val browserReady = local != null
    SideEffect { onReady(active && browserReady) }
    val currentOnReady by rememberUpdatedState(onReady)
    DisposableEffect(environment) { onDispose { cancellation?.cancel(); currentOnReady(false) } }

    val downloadOrRetry: () -> Unit = action@{
        if (running) { cancellation?.cancel(); return@action }
        val requirement = target
        if (requirement == null) { recheck++; return@action }
        val releaseSource = downloadSource
        val session = UpdateDownloadSession().also { cancellation = it }
        running = true
        failure = null
        scope.launch {
            try {
                val installed = withContext(Dispatchers.IO) {
                    manager.install(requirement, releaseSource, session) { update ->
                        scope.launch { if (cancellation === session) progress = update }
                    }
                }
                session.checkActive()
                enable(session, requirement, installed)
                restartNeeded = local?.id != requirement.id
                if (!restartNeeded) target = null
            } catch (error: Exception) {
                if (!session.isCancelled && error !is CancellationException) {
                    org.slf4j.LoggerFactory.getLogger("browser-kernel").error("Cannot prepare browser kernel", error)
                    failure = BrowserKernelException.from(error)
                }
            } finally {
                if (cancellation === session) {
                    running = false
                    cancellation = null
                    progress = null
                }
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (browserReady && active && showNotice && LocalDialogInteractive.current && !statusDismissed) {
            BrowserKernelUpdateBar(checking, running, failure, restartNeeded, clientUpdateRequired,
                target, progress, downloadOrRetry, onDismiss = { statusDismissed = true })
        }
        header()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (browserReady) {
                content()
            } else if (active) {
                BrowserKernelPanel(visible = true, checking = checking, running = running, failure = failure,
                    restartNeeded = restartNeeded, clientUpdateRequired = clientUpdateRequired, local = null, target = target,
                    progress = progress, onContinue = null, onPrimaryAction = downloadOrRetry)
            }
        }
    }
}
