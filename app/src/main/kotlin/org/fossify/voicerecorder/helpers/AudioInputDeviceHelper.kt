package org.fossify.voicerecorder.helpers

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.RadioGroupDialog
import org.fossify.commons.models.RadioItem
import org.fossify.voicerecorder.R
import org.fossify.voicerecorder.extensions.config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class MicSourceOption(
    val key: String,
    val label: String,
    val device: AudioDeviceInfo? = null,
    val isBluetooth: Boolean = false
)

data class PreparedInputRouting(
    val preferredDevice: AudioDeviceInfo? = null,
    val audioSourceOverride: Int? = null
)

object AudioInputDeviceHelper {

    private const val PREFIX_DEV = "dev:"
    private const val PREFIX_BT_PROFILE = "bt_profile:"
    private const val PREFIX_MODE = "mode:"

    @Volatile
    private var didActivateBluetoothSco = false

    @Volatile
    private var didSetCommunicationDevice = false

    @Volatile
    private var didChangeAudioMode = false

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isKeyBluetooth(key: String): Boolean {
        if (key.startsWith(PREFIX_BT_PROFILE)) return true
        if (key.startsWith(PREFIX_DEV)) {
            val type = key.substringAfter(PREFIX_DEV).substringBefore(':').toIntOrNull()
            return type != null && isBluetoothInputType(type)
        }
        return false
    }

    fun getSelectableOptions(context: Context): List<MicSourceOption> {
        val options = ArrayList<MicSourceOption>()
        options.add(
            MicSourceOption(
                key = PREFERRED_MIC_AUTO,
                label = context.getString(R.string.mic_source_auto),
                device = null
            )
        )

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val inputDevices = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.toList().orEmpty()

        val builtInMics = inputDevices.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val frontBuiltIn = pickFrontBuiltInMic(builtInMics)
        val rearBuiltIn = pickRearBuiltInMic(builtInMics, frontBuiltIn)

        options.add(
            MicSourceOption(
                key = PREFERRED_MIC_BUILTIN,
                label = context.getString(R.string.mic_source_builtin),
                device = frontBuiltIn
            )
        )

        options.add(
            MicSourceOption(
                key = PREFERRED_MIC_REAR,
                label = context.getString(R.string.mic_source_rear),
                device = rearBuiltIn
            )
        )

        val seenKeys = hashSetOf(PREFERRED_MIC_AUTO, PREFERRED_MIC_BUILTIN, PREFERRED_MIC_REAR)
        val seenBtNames = HashSet<String>()

        for (device in inputDevices) {
            if (!isExternalOrExtraHardwareMic(device, frontBuiltIn, rearBuiltIn)) continue
            val key = buildDeviceKey(device)
            if (!seenKeys.add(key)) continue
            val isBt = isBluetoothInputType(device.type)
            if (isBt) {
                device.productName?.toString()?.trim()?.lowercase()?.takeIf { it.isNotBlank() }?.let {
                    seenBtNames.add(it)
                }
            }
            options.add(
                MicSourceOption(
                    key = key,
                    label = formatDeviceLabel(context, device),
                    device = device,
                    isBluetooth = isBt
                )
            )
        }

        // Some Android OEMs keep Bluetooth headset out of GET_DEVICES_INPUTS until SCO activates;
        // surface connected HFP/Headset devices here too so the user can still choose Bluetooth.
        for (btName in queryConnectedBluetoothHeadsetNames(context)) {
            if (seenBtNames.contains(btName.lowercase())) continue
            val key = "$PREFIX_BT_PROFILE$btName"
            if (!seenKeys.add(key)) continue
            options.add(
                MicSourceOption(
                    key = key,
                    label = context.getString(R.string.mic_source_bluetooth_format, btName),
                    device = inputDevices.firstOrNull { isBluetoothInputType(it.type) },
                    isBluetooth = true
                )
            )
        }

        // Direct AudioSource modes (similar to hardware/raw mic modes)
        options.add(
            MicSourceOption(
                key = "$PREFIX_MODE${MediaRecorder.AudioSource.VOICE_RECOGNITION}",
                label = context.getString(R.string.mic_source_direct_audio)
            )
        )
        options.add(
            MicSourceOption(
                key = "$PREFIX_MODE${MediaRecorder.AudioSource.DEFAULT}",
                label = context.getString(R.string.mic_source_device_default)
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            options.add(
                MicSourceOption(
                    key = "$PREFIX_MODE${MediaRecorder.AudioSource.UNPROCESSED}",
                    label = context.getString(R.string.mic_source_raw)
                )
            )
        }
        options.add(
            MicSourceOption(
                key = "$PREFIX_MODE${MediaRecorder.AudioSource.VOICE_COMMUNICATION}",
                label = context.getString(R.string.mic_source_voice_comm)
            )
        )

        return options
    }

    fun getCurrentMicDisplayLabel(context: Context): String {
        val key = context.config.preferredMicKey
        val options = getSelectableOptions(context)
        options.firstOrNull { it.key == key }?.let { return it.label }

        if (key.startsWith(PREFIX_DEV)) {
            val type = key.substringAfter(PREFIX_DEV).substringBefore(':').toIntOrNull()
            if (type != null) {
                options.firstOrNull { it.device?.type == type }?.let { return it.label }
            }
            return context.getString(R.string.mic_source_disconnected)
        }
        if (key.startsWith(PREFIX_BT_PROFILE)) {
            return context.getString(R.string.mic_source_disconnected)
        }
        return context.getString(R.string.mic_source_auto)
    }

    fun getShortMicLabel(context: Context): String {
        return getCurrentMicDisplayLabel(context)
    }

    fun resolvePreferredDevice(context: Context): AudioDeviceInfo? {
        val key = context.config.preferredMicKey
        if (key == PREFERRED_MIC_AUTO || key.startsWith(PREFIX_MODE)) return null

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        val builtIns = inputs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val front = pickFrontBuiltInMic(builtIns)

        if (key == PREFERRED_MIC_BUILTIN) {
            return front
        }

        if (key == PREFERRED_MIC_REAR) {
            return pickRearBuiltInMic(builtIns, front) ?: front
        }

        if (key.startsWith(PREFIX_BT_PROFILE)) {
            val wantedName = key.removePrefix(PREFIX_BT_PROFILE).trim()
            return inputs.firstOrNull {
                isBluetoothInputType(it.type) &&
                    it.productName?.toString()?.trim().equals(wantedName, ignoreCase = true)
            } ?: inputs.firstOrNull { isBluetoothInputType(it.type) }
        }

        if (key.startsWith(PREFIX_DEV)) {
            inputs.firstOrNull { buildDeviceKey(it) == key }?.let { return it }
            // Backward compatibility with previous "dev:type:addrOrName" keys without device.id
            val afterType = key.substringAfter(PREFIX_DEV).substringAfter(':', "")
            val wantedType = key.substringAfter(PREFIX_DEV).substringBefore(':').toIntOrNull()
            if (wantedType != null) {
                if (afterType.isNotBlank()) {
                    inputs.firstOrNull { dev ->
                        dev.type == wantedType &&
                            (deviceAddress(dev).equals(afterType, ignoreCase = true) ||
                                dev.productName?.toString()?.trim().equals(afterType, ignoreCase = true))
                    }?.let { return it }
                }
                inputs.firstOrNull { it.type == wantedType }?.let { return it }
            }
            return front
        }

        return null
    }

    @Suppress("DEPRECATION")
    fun prepareInputRouting(context: Context): PreparedInputRouting {
        val key = context.config.preferredMicKey
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return PreparedInputRouting()

        try {
            if (key.startsWith(PREFIX_MODE)) {
                clearBluetoothRoutingIfNeeded(audioManager)
                val source = key.removePrefix(PREFIX_MODE).toIntOrNull()
                return PreparedInputRouting(preferredDevice = null, audioSourceOverride = source)
            }

            if (key == PREFERRED_MIC_BUILTIN) {
                clearBluetoothRoutingIfNeeded(audioManager, forceResetMode = true)
                val front = resolvePreferredDevice(context)
                return PreparedInputRouting(
                    preferredDevice = front,
                    audioSourceOverride = MediaRecorder.AudioSource.MIC
                )
            }

            if (key == PREFERRED_MIC_REAR) {
                clearBluetoothRoutingIfNeeded(audioManager, forceResetMode = true)
                val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
                val builtIns = inputs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                val front = pickFrontBuiltInMic(builtIns)
                val rear = pickRearBuiltInMic(builtIns, front)
                return if (rear != null) {
                    PreparedInputRouting(preferredDevice = rear, audioSourceOverride = null)
                } else {
                    PreparedInputRouting(
                        preferredDevice = front,
                        audioSourceOverride = MediaRecorder.AudioSource.CAMCORDER
                    )
                }
            }

            val initialTarget = resolvePreferredDevice(context)
            val wantsBluetooth = isKeyBluetooth(key) ||
                (initialTarget != null && isBluetoothInputType(initialTarget.type))

            if (wantsBluetooth) {
                val activatedBtDevice = activateBluetoothRouting(context, audioManager, initialTarget)
                return PreparedInputRouting(
                    preferredDevice = activatedBtDevice ?: initialTarget,
                    audioSourceOverride = MediaRecorder.AudioSource.VOICE_COMMUNICATION
                )
            }

            if (key != PREFERRED_MIC_AUTO) {
                clearBluetoothRoutingIfNeeded(audioManager, forceResetMode = true)
                return PreparedInputRouting(preferredDevice = initialTarget, audioSourceOverride = null)
            }

            clearBluetoothRoutingIfNeeded(audioManager)
        } catch (e: Exception) {
            DiagnosticLogger.logError(
                context,
                "AudioInputRouting",
                "Error preparando el enrutamiento del micrófono ($key)",
                e
            )
        }
        return PreparedInputRouting(preferredDevice = resolvePreferredDevice(context), audioSourceOverride = null)
    }

    @Suppress("DEPRECATION")
    private fun activateBluetoothRouting(
        context: Context,
        audioManager: AudioManager,
        preferredInput: AudioDeviceInfo?
    ): AudioDeviceInfo? {
        if (!hasBluetoothConnectPermission(context)) {
            DiagnosticLogger.logWarning(
                context,
                "AudioInputRouting",
                "Falta permiso BLUETOOTH_CONNECT para enrutar audio Bluetooth"
            )
        }

        if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            didChangeAudioMode = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = audioManager.availableCommunicationDevices
            val targetComm = selectMatchingBtCommunicationDevice(commDevices, preferredInput)
            if (targetComm != null) {
                val ok = audioManager.setCommunicationDevice(targetComm)
                didSetCommunicationDevice = ok
                if (ok) {
                    val deadline = System.currentTimeMillis() + 700L
                    while (System.currentTimeMillis() < deadline) {
                        val active = audioManager.communicationDevice
                        if (active != null && isBluetoothInputType(active.type)) {
                            break
                        }
                        try {
                            Thread.sleep(25L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } else {
                // Fallback to legacy SCO if OEM didn't surface a BT comm device on API 31+
                startLegacyBluetoothScoAndWait(context, audioManager)
            }
        } else {
            startLegacyBluetoothScoAndWait(context, audioManager)
        }

        // Re-query input devices after BT communication link is active
        val updatedInputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        return updatedInputs.firstOrNull {
            preferredInput != null && it.id == preferredInput.id
        } ?: updatedInputs.firstOrNull { isBluetoothInputType(it.type) } ?: preferredInput
    }

    @Suppress("DEPRECATION")
    private fun startLegacyBluetoothScoAndWait(context: Context, audioManager: AudioManager) {
        if (audioManager.isBluetoothScoOn) {
            didActivateBluetoothSco = true
            return
        }
        val latch = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                )
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED ||
                    state == AudioManager.SCO_AUDIO_STATE_ERROR
                ) {
                    latch.countDown()
                }
            }
        }
        val appCtx = context.applicationContext
        val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        var registered = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
            registered = true
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
            didActivateBluetoothSco = true
            latch.await(1800L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            if (registered) {
                try {
                    appCtx.unregisterReceiver(receiver)
                } catch (_: Exception) {
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun clearBluetoothRoutingIfNeeded(
        audioManager: AudioManager,
        forceResetMode: Boolean = false
    ) {
        if ((didSetCommunicationDevice || forceResetMode) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (_: Exception) {
            }
            didSetCommunicationDevice = false
        }
        if (didActivateBluetoothSco || (forceResetMode && audioManager.isBluetoothScoOn)) {
            try {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            } catch (_: Exception) {
            }
            didActivateBluetoothSco = false
        }
        if (didChangeAudioMode || (forceResetMode && audioManager.mode == AudioManager.MODE_IN_COMMUNICATION)) {
            try {
                audioManager.mode = AudioManager.MODE_NORMAL
            } catch (_: Exception) {
            }
            didChangeAudioMode = false
        }
    }

    fun releaseInputRouting(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            clearBluetoothRoutingIfNeeded(audioManager, forceResetMode = didActivateBluetoothSco || didSetCommunicationDevice)
        } catch (e: Exception) {
            DiagnosticLogger.logError(
                context,
                "AudioInputRouting",
                "Error liberando el enrutamiento del micrófono",
                e
            )
        } finally {
            didSetCommunicationDevice = false
            didActivateBluetoothSco = false
            didChangeAudioMode = false
        }
    }

    fun showSelectMicDialog(
        activity: BaseSimpleActivity,
        onSelected: (String) -> Unit
    ) {
        val options = getSelectableOptions(activity).toMutableList()
        val currentKey = activity.config.preferredMicKey
        if (options.none { it.key == currentKey } && currentKey != PREFERRED_MIC_AUTO) {
            options.add(
                MicSourceOption(
                    key = currentKey,
                    label = activity.getString(R.string.mic_source_disconnected),
                    device = null,
                    isBluetooth = isKeyBluetooth(currentKey)
                )
            )
        }

        val items = options.mapIndexed { idx, opt ->
            RadioItem(idx, opt.label)
        } as ArrayList
        val checkedIdx = options.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)

        RadioGroupDialog(
            activity = activity,
            items = items,
            checkedItemId = checkedIdx,
            titleId = R.string.mic_input_source
        ) { selected ->
            val picked = options.getOrNull(selected as Int) ?: return@RadioGroupDialog
            activity.config.preferredMicKey = picked.key
            onSelected(picked.key)
        }
    }

    private fun selectMatchingBtCommunicationDevice(
        commDevices: List<AudioDeviceInfo>,
        preferredInput: AudioDeviceInfo?
    ): AudioDeviceInfo? {
        if (preferredInput != null) {
            commDevices.firstOrNull { it.id == preferredInput.id }?.let { return it }
            val prefAddr = deviceAddress(preferredInput)
            val prefName = preferredInput.productName?.toString()?.trim().orEmpty()
            commDevices.firstOrNull { dev ->
                isBluetoothInputType(dev.type) &&
                    ((prefAddr.isNotBlank() && deviceAddress(dev).equals(prefAddr, ignoreCase = true)) ||
                        (prefName.isNotBlank() && dev.productName?.toString()?.trim().equals(prefName, ignoreCase = true)))
            }?.let { return it }
        }
        return commDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: commDevices.firstOrNull {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
    }

    private fun pickFrontBuiltInMic(builtInMics: List<AudioDeviceInfo>): AudioDeviceInfo? {
        if (builtInMics.isEmpty()) return null
        return builtInMics.firstOrNull { dev ->
            val addr = deviceAddress(dev).lowercase()
            addr.contains("bottom") || addr.contains("front") || addr.contains("main")
        } ?: builtInMics.first()
    }

    private fun pickRearBuiltInMic(
        builtInMics: List<AudioDeviceInfo>,
        frontMic: AudioDeviceInfo?
    ): AudioDeviceInfo? {
        if (builtInMics.size < 2) return null
        return builtInMics.firstOrNull { dev ->
            dev.id != frontMic?.id && run {
                val addr = deviceAddress(dev).lowercase()
                addr.contains("back") || addr.contains("rear") || addr.contains("top")
            }
        } ?: builtInMics.firstOrNull { it.id != frontMic?.id }
    }

    private fun isExternalOrExtraHardwareMic(
        device: AudioDeviceInfo,
        frontBuiltIn: AudioDeviceInfo?,
        rearBuiltIn: AudioDeviceInfo?
    ): Boolean {
        val type = device.type
        if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
            return device.id != frontBuiltIn?.id && device.id != rearBuiltIn?.id
        }
        if (type == AudioDeviceInfo.TYPE_TELEPHONY ||
            type == AudioDeviceInfo.TYPE_FM_TUNER ||
            type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX ||
            type == AudioDeviceInfo.TYPE_UNKNOWN
        ) {
            return false
        }
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            type == AudioDeviceInfo.TYPE_AUX_LINE ||
            type == AudioDeviceInfo.TYPE_DOCK
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            type == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            return true
        }
        return false
    }

    private fun isBluetoothInputType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            return true
        }
        return false
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun queryConnectedBluetoothHeadsetNames(context: Context): List<String> {
        if (!hasBluetoothConnectPermission(context)) return emptyList()
        return try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: return emptyList()
            if (!adapter.isEnabled) return emptyList()
            val headsetConnected = adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
            if (!headsetConnected) return emptyList()
            adapter.bondedDevices.orEmpty()
                .mapNotNull { dev ->
                    val name = dev.name?.trim().orEmpty()
                    if (name.isNotBlank()) name else null
                }
                .distinct()
                .take(3)
        } catch (_: Exception) {
            emptyList()
        }
    }

    @SuppressLint("InlinedApi")
    private fun deviceAddress(device: AudioDeviceInfo): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            device.address.orEmpty().trim()
        } else {
            ""
        }
    }

    private fun buildDeviceKey(device: AudioDeviceInfo): String {
        val addr = deviceAddress(device)
        val cleanName = device.productName?.toString()?.trim().orEmpty()
        val idPart = addr.ifBlank { cleanName.ifBlank { device.id.toString() } }
        return "$PREFIX_DEV${device.type}:${device.id}:$idPart"
    }

    private fun formatDeviceLabel(context: Context, device: AudioDeviceInfo): String {
        val product = device.productName?.toString()?.trim().orEmpty()
            .ifBlank { Build.MODEL }
        val addrSuffix = deviceAddress(device).takeIf { it.isNotBlank() && device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        return when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> {
                val label = if (addrSuffix != null) "$product ($addrSuffix)" else product
                context.getString(R.string.mic_source_builtin_named, label)
            }

            AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                context.getString(R.string.mic_source_bluetooth_format, product)

            AudioDeviceInfo.TYPE_WIRED_HEADSET ->
                context.getString(R.string.mic_source_wired_format, product)

            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY ->
                context.getString(R.string.mic_source_usb_format, product)

            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_AUX_LINE ->
                context.getString(R.string.mic_source_line_format, product)

            else -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                ) {
                    context.getString(R.string.mic_source_bluetooth_format, product)
                } else {
                    context.getString(R.string.mic_source_external_format, product)
                }
            }
        }
    }
}
