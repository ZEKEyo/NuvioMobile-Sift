package com.nuvio.app.features.sift

import com.nuvio.app.features.addons.httpGetText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Nuvio Sift Phone ↔ TV Local LAN Companion Client (zero cloud servers).
 *
 * Connects to `SiftCompanionServer` on the Android TV box (default port 8787),
 * polls live Now Playing status while connected, and sends playback & D-pad commands.
 */
object SiftTvCompanionClient {

    const val DEFAULT_PORT = 8787
    private const val SAVED_DEVICES_KEY = "sift_tv_companion_devices_v1"
    private const val ACTIVE_DEVICE_KEY = "sift_tv_companion_active_v1"

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Serializable
    data class SavedTvDevice(
        val address: String,
        val name: String = "Nuvio TV",
    )

    @Serializable
    data class TvCompanionStatus(
        val ok: Boolean = true,
        val deviceName: String = "Nuvio TV",
        val ip: String = "",
        val port: Int = DEFAULT_PORT,
        val active: Boolean = false,
        val title: String = "",
        val subtitle: String = "",
        val isPlaying: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val playbackSpeed: Double = 1.0,
        val hasNextEpisode: Boolean = false,
    )

    enum class SheetMode {
        NONE,
        DEVICE_PICKER,
        NOW_PLAYING,
        TV_REMOTE,
    }

    data class CompanionUiState(
        val connectedAddress: String? = null,
        val status: TvCompanionStatus? = null,
        val savedDevices: List<SavedTvDevice> = emptyList(),
        val isConnecting: Boolean = false,
        val errorMessage: String? = null,
        val sheetMode: SheetMode = SheetMode.NONE,
    ) {
        val isConnected: Boolean get() = connectedAddress != null && status != null
    }

    private val _uiState = MutableStateFlow(CompanionUiState())
    val uiState: StateFlow<CompanionUiState> = _uiState.asStateFlow()

    private var pollJob: Job? = null
    private var initialized = false

    fun initialize() {
        if (initialized) return
        initialized = true
        val saved = loadSavedDevices()
        val lastActive = SiftPreferencesRepository.readString(ACTIVE_DEVICE_KEY)?.trim().orEmpty()
        _uiState.value = _uiState.value.copy(savedDevices = saved)
        if (lastActive.isNotBlank()) {
            connect(lastActive, openSheetOnSuccess = false)
        }
    }

    fun openDevicePicker() {
        initialize()
        _uiState.value = _uiState.value.copy(sheetMode = SheetMode.DEVICE_PICKER, errorMessage = null)
    }

    fun openNowPlaying() {
        initialize()
        val mode = if (_uiState.value.isConnected) SheetMode.NOW_PLAYING else SheetMode.DEVICE_PICKER
        _uiState.value = _uiState.value.copy(sheetMode = mode, errorMessage = null)
    }

    fun openTvRemote() {
        initialize()
        val mode = if (_uiState.value.isConnected) SheetMode.TV_REMOTE else SheetMode.DEVICE_PICKER
        _uiState.value = _uiState.value.copy(sheetMode = mode, errorMessage = null)
    }

    fun dismissSheet() {
        _uiState.value = _uiState.value.copy(sheetMode = SheetMode.NONE)
    }

    fun normalizeAddress(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .trim()
        if (cleaned.isBlank()) return ""
        return if (':' in cleaned) cleaned else "$cleaned:$DEFAULT_PORT"
    }

    fun connect(rawAddress: String, openSheetOnSuccess: Boolean = true) {
        val addr = normalizeAddress(rawAddress)
        if (addr.isBlank()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Enter a valid TV IP address (e.g. 192.168.1.42)")
            return
        }
        pollJob?.cancel()
        _uiState.value = _uiState.value.copy(isConnecting = true, errorMessage = null)
        scope.launch {
            val status = fetchStatus(addr)
            if (status == null) {
                _uiState.value = _uiState.value.copy(
                    isConnecting = false,
                    errorMessage = "Couldn't reach Nuvio TV at $addr. Make sure both devices are on the same Wi-Fi.",
                )
                return@launch
            }
            val updatedDevices = saveDevice(SavedTvDevice(address = addr, name = status.deviceName))
            runCatching { SiftPreferencesRepository.writeString(ACTIVE_DEVICE_KEY, addr) }
            _uiState.value = _uiState.value.copy(
                connectedAddress = addr,
                status = status,
                savedDevices = updatedDevices,
                isConnecting = false,
                errorMessage = null,
                sheetMode = if (openSheetOnSuccess) SheetMode.NOW_PLAYING else _uiState.value.sheetMode,
            )
            startPolling(addr)
        }
    }

    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        runCatching { SiftPreferencesRepository.writeString(ACTIVE_DEVICE_KEY, "") }
        _uiState.value = _uiState.value.copy(
            connectedAddress = null,
            status = null,
            isConnecting = false,
            errorMessage = null,
            sheetMode = SheetMode.NONE,
        )
    }

    fun removeSavedDevice(address: String) {
        val updated = _uiState.value.savedDevices.filterNot { it.address == address }
        persistSavedDevices(updated)
        if (_uiState.value.connectedAddress == address) {
            disconnect()
        }
        _uiState.value = _uiState.value.copy(savedDevices = updated)
    }

    fun sendCommand(action: String, value: Long = 0L) {
        val addr = _uiState.value.connectedAddress ?: return
        scope.launch {
            val url = "http://$addr/control?action=$action&value=$value"
            val body = runCatching { httpGetText(url) }.getOrNull() ?: return@launch
            val parsed = parseStatusJson(body) ?: return@launch
            _uiState.value = _uiState.value.copy(status = parsed)
        }
    }

    private fun startPolling(addr: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var consecutiveFailures = 0
            while (isActive && _uiState.value.connectedAddress == addr) {
                delay(1_500L)
                val status = fetchStatus(addr)
                if (status != null) {
                    consecutiveFailures = 0
                    _uiState.value = _uiState.value.copy(status = status, errorMessage = null)
                } else {
                    consecutiveFailures++
                    if (consecutiveFailures >= 8) {
                        _uiState.value = _uiState.value.copy(
                            errorMessage = "TV unreachable at $addr",
                        )
                    }
                }
            }
        }
    }

    private suspend fun fetchStatus(addr: String): TvCompanionStatus? {
        val body = runCatching { httpGetText("http://$addr/status") }.getOrNull() ?: return null
        return parseStatusJson(body)
    }

    internal fun parseStatusJson(raw: String): TvCompanionStatus? =
        runCatching { json.decodeFromString<TvCompanionStatus>(raw) }.getOrNull()

    private fun loadSavedDevices(): List<SavedTvDevice> {
        val raw = SiftPreferencesRepository.readString(SAVED_DEVICES_KEY).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SavedTvDevice>>(raw) }.getOrDefault(emptyList())
    }

    private fun saveDevice(device: SavedTvDevice): List<SavedTvDevice> {
        val updated = (listOf(device) + loadSavedDevices().filterNot { it.address == device.address }).take(6)
        persistSavedDevices(updated)
        return updated
    }

    private fun persistSavedDevices(devices: List<SavedTvDevice>) {
        runCatching { SiftPreferencesRepository.writeString(SAVED_DEVICES_KEY, json.encodeToString(devices)) }
    }
}
