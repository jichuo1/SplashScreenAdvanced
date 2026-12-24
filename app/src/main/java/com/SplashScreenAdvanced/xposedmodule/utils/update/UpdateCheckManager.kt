package com.SplashScreenAdvanced.xposedmodule.utils.update

import android.content.Context
import androidx.core.content.edit
import com.SplashScreenAdvanced.xposedmodule.BuildConfig
import com.SplashScreenAdvanced.xposedmodule.utils.update.GitHubReleaseChecker.UpdateChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 更新检查运行时协调器（仅模块应用进程，串行请求 + 6h 节流 + 切换渠道过期丢弃）。 */
object UpdateCheckManager {
    private const val PREF_FILE = "github_release_updates"
    private const val KEY_LAST_SUCCESS_PREFIX = "last_successful_check_ms_"
    private const val AUTO_CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val AUTO_CHECK_DWELL_MS = 10_000L

    sealed interface UpdateCheckState {
        data object Idle : UpdateCheckState
        data class Checking(val manual: Boolean) : UpdateCheckState
        data class NewVersion(val release: GitHubReleaseChecker.ReleaseInfo, val channel: UpdateChannel) : UpdateCheckState
        data object Latest : UpdateCheckState
        data object Failed : UpdateCheckState
    }

    data class Request(val channel: UpdateChannel, val manual: Boolean)

    private val _state = MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val state: StateFlow<UpdateCheckState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val coordinator = UpdateCheckCoordinator()
    private var autoCheckClaimed = false
    private var manualObserverWaiting = false
    private var channelProvider: (() -> UpdateChannel)? = null

    fun bindChannelProvider(provider: () -> UpdateChannel) { channelProvider = provider }

    fun maybeAutoCheck(context: Context, enabled: () -> Boolean, channelProvider: () -> UpdateChannel) {
        bindChannelProvider(channelProvider)
        if (autoCheckClaimed || coordinator.isBusy()) return
        autoCheckClaimed = true
        val appContext = context.applicationContext
        scope.launch {
            delay(AUTO_CHECK_DWELL_MS)
            if (!enabled()) return@launch
            val channel = channelProvider()
            val last = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_SUCCESS_PREFIX + channel.storageValue, 0L)
            if (System.currentTimeMillis() - last < AUTO_CHECK_INTERVAL_MS) return@launch
            check(appContext, channelProvider, manual = false)
        }
    }

    fun checkNow(context: Context, channelProvider: () -> UpdateChannel) {
        bindChannelProvider(channelProvider)
        check(context.applicationContext, channelProvider, manual = true)
    }

    private fun check(context: Context, channelProvider: () -> UpdateChannel, manual: Boolean) {
        val request = coordinator.submit(Request(channelProvider(), manual))
        if (request == null) { if (manual) manualObserverWaiting = true; return }
        execute(context, request, channelProvider)
    }

    private fun execute(context: Context, request: Request, channelProvider: () -> UpdateChannel) {
        scope.launch {
            _state.value = UpdateCheckState.Checking(request.manual)
            val outcome = runCatching { withContext(Dispatchers.IO) { GitHubReleaseChecker.fetchLatestRelease(request.channel) } }
            val completion = coordinator.complete(request.channel, channelProvider())
            if (completion.shouldDeliverResult) {
                val deliverManual = request.manual || manualObserverWaiting
                manualObserverWaiting = false
                outcome.fold(
                    onSuccess = { release ->
                        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit {
                            putLong(KEY_LAST_SUCCESS_PREFIX + request.channel.storageValue, System.currentTimeMillis())
                        }
                        _state.value = when {
                            GitHubReleaseChecker.isNewerVersion(release.tagName, BuildConfig.VERSION_NAME) ->
                                UpdateCheckState.NewVersion(release, request.channel)
                            deliverManual -> UpdateCheckState.Latest
                            else -> UpdateCheckState.Idle
                        }
                    },
                    onFailure = { _state.value = if (deliverManual) UpdateCheckState.Failed else UpdateCheckState.Idle },
                )
            } else if (completion.nextRequest == null) {
                manualObserverWaiting = false
                _state.value = UpdateCheckState.Idle
            }
            completion.nextRequest?.let { execute(context, it, channelProvider) }
        }
    }

    fun dismiss() { _state.value = UpdateCheckState.Idle }
    fun isChecking(): Boolean = _state.value is UpdateCheckState.Checking
}

internal class UpdateCheckCoordinator {
    data class Completion(val shouldDeliverResult: Boolean, val nextRequest: UpdateCheckManager.Request?)

    private var activeRequest: UpdateCheckManager.Request? = null
    private var pendingRequest: UpdateCheckManager.Request? = null

    @Synchronized fun isBusy(): Boolean = activeRequest != null || pendingRequest != null

    @Synchronized
    fun submit(request: UpdateCheckManager.Request): UpdateCheckManager.Request? {
        if (activeRequest == null) { activeRequest = request; return request }
        if (request.manual) pendingRequest = if (activeRequest?.channel == request.channel) null else request
        return null
    }

    @Synchronized
    fun complete(completedChannel: UpdateChannel, selectedChannel: UpdateChannel): Completion {
        val completedCurrent = activeRequest?.channel == completedChannel
        val shouldDeliver = completedCurrent && completedChannel == selectedChannel
        if (completedCurrent) activeRequest = null
        var next: UpdateCheckManager.Request? = null
        if (activeRequest == null) {
            val pending = pendingRequest; pendingRequest = null
            if (pending?.channel == selectedChannel) { activeRequest = pending; next = pending }
        }
        return Completion(shouldDeliver, next)
    }
}
