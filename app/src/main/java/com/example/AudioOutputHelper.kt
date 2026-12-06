package com.example

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

class AudioOutputHelper(private val context: Context) {

  private val audioManager: AudioManager =
    context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  private var routeMode: String = "auto" // "auto" | "headphones" | "speaker" | "dual"
  private var preferredDeviceId: Int = -1
  private var deviceCallback: AudioDeviceCallback? = null
  private var onChangedListener: ((String) -> Unit)? = null

  private var tts: TextToSpeech? = null
  private var ttsReady = false
  private var pendingSpeech: String? = null

  fun register(onDevicesChanged: (String) -> Unit) {
    onChangedListener = onDevicesChanged
    if (deviceCallback != null) return

    val cb = object : AudioDeviceCallback() {
      override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
        onChangedListener?.invoke(getSnapshotJson())
      }

      override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
        if (routeMode == "headphones" || routeMode == "dual") {
          val snapshot = buildSnapshotObject()
          if (!snapshot.optBoolean("hasHeadphonesConnected", false)) {
            applyRouteInternal("auto", -1)
          }
        }
        onChangedListener?.invoke(getSnapshotJson())
      }
    }
    deviceCallback = cb
    audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
  }

  fun unregister() {
    deviceCallback?.let {
      try {
        audioManager.unregisterAudioDeviceCallback(it)
      } catch (_: Exception) {
        // Ignorar si ya fue desregistrado
      }
    }
    deviceCallback = null
    onChangedListener = null
    try {
      audioManager.mode = AudioManager.MODE_NORMAL
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        audioManager.clearCommunicationDevice()
      } else {
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false
      }
    } catch (_: Exception) {
      // Ignorar al liberar
    }
    try {
      tts?.stop()
      tts?.shutdown()
    } catch (_: Exception) {
      // Ignorar al cerrar TTS
    }
    tts = null
    ttsReady = false
  }

  fun getSnapshotJson(): String = buildSnapshotObject().toString()

  fun setMediaVolumePercent(percent: Int): String {
    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val clamped = percent.coerceIn(0, 100)
    val target = kotlin.math.round((clamped / 100f) * maxVol).toInt().coerceIn(0, maxVol)
    try {
      audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
    } catch (e: SecurityException) {
      Log.w(TAG, "No permission to modify DND volume: ${e.message}")
    }
    return getSnapshotJson()
  }

  fun setAudioOutputRoute(mode: String, deviceId: Int = -1): String {
    applyRouteInternal(mode, deviceId)
    return getSnapshotJson()
  }

  private fun applyRouteInternal(mode: String, deviceId: Int) {
    val normalized = when (mode) {
      "headphones", "speaker", "dual", "auto" -> mode
      else -> "auto"
    }
    routeMode = normalized
    preferredDeviceId = deviceId

    try {
      when (normalized) {
        "speaker" -> {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val speakerDevice =
              audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
              } ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
              }
            if (speakerDevice != null) {
              audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
              audioManager.setCommunicationDevice(speakerDevice)
            }
          } else {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
          }
        }
        "headphones" -> {
          audioManager.mode = AudioManager.MODE_NORMAL
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
            if (deviceId > 0) {
              val target = audioManager.availableCommunicationDevices.firstOrNull { it.id == deviceId }
              if (target != null && isHeadphoneType(target.type)) {
                audioManager.setCommunicationDevice(target)
              }
            }
          } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
          }
        }
        "dual", "auto" -> {
          // Mantiene MODE_NORMAL para preservar calidad estéreo A2DP/USB mientras se coordina salida dual
          audioManager.mode = AudioManager.MODE_NORMAL
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
          } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Audio route update fallback ($normalized): ${e.message}")
    }
  }

  fun speakDeviceName(text: String, languageCode: String) {
    if (text.isBlank()) return
    val locale = when (languageCode) {
      "en" -> Locale.ENGLISH
      "pt" -> Locale("pt", "BR")
      "fr" -> Locale.FRENCH
      else -> Locale("es", "ES")
    }
    if (tts == null) {
      pendingSpeech = text
      tts = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          ttsReady = true
          tts?.language = locale
          pendingSpeech?.let { msg ->
            pendingSpeech = null
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "hownix_device_tts")
          }
        }
      }
    } else if (ttsReady) {
      tts?.language = locale
      tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "hownix_device_tts")
    } else {
      pendingSpeech = text
    }
  }

  fun openSystemOutputPanel() {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val panelIntent = Intent(Settings.Panel.ACTION_VOLUME).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(panelIntent)
        return
      }
    } catch (_: Exception) {
      // Fallback a ajustes de sonido
    }
    try {
      val soundIntent = Intent(Settings.ACTION_SOUND_SETTINGS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(soundIntent)
    } catch (_: Exception) {
      // Sin ajustes de sonido disponibles
    }
  }

  private fun buildSnapshotObject(): JSONObject {
    val rawDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val seenKeys = HashSet<String>()
    val deviceList = JSONArray()
    val headphoneNames = JSONArray()
    val phoneLabel = buildPhoneSpeakerName()
    var hasHeadphones = false

    for (device in rawDevices) {
      val category = categorizeDevice(device.type) ?: continue
      val resolvedName = resolveDeviceName(device, category, phoneLabel)
      val dedupeKey = "$category|${resolvedName.lowercase(Locale.ROOT)}"
      if (!seenKeys.add(dedupeKey)) continue

      val isHeadphone = category == "bluetooth" || category == "wired" || category == "usb"
      val isSpeaker = device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
      if (isHeadphone) {
        hasHeadphones = true
        headphoneNames.put(resolvedName)
      }

      val obj = JSONObject().apply {
        put("id", device.id)
        put("name", resolvedName)
        put("category", category)
        put("typeCode", device.type)
        put("isBuiltInSpeaker", isSpeaker)
        put("isHeadphones", isHeadphone)
        put(
          "isActive",
          when (routeMode) {
            "speaker" -> isSpeaker
            "dual" -> isSpeaker || isHeadphone
            "headphones" -> if (preferredDeviceId > 0) device.id == preferredDeviceId else isHeadphone
            else -> if (hasExternalPreferred(rawDevices)) isHeadphone else isSpeaker
          },
        )
      }
      deviceList.put(obj)
    }

    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val volPct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).toInt().coerceIn(0, 100)

    return JSONObject().apply {
      put("devices", deviceList)
      put("hasHeadphonesConnected", hasHeadphones)
      put("connectedHeadphoneNames", headphoneNames)
      put("phoneSpeakerName", phoneLabel)
      put("routeMode", routeMode)
      put("preferredDeviceId", preferredDeviceId)
      put("mediaVolume", curVol)
      put("mediaMaxVolume", maxVol)
      put("mediaVolumePercent", volPct)
      put("sdkInt", Build.VERSION.SDK_INT)
    }
  }

  private fun hasExternalPreferred(devices: Array<AudioDeviceInfo>): Boolean {
    return devices.any { categorizeDevice(it.type) in setOf("bluetooth", "wired", "usb") }
  }

  private fun isHeadphoneType(type: Int): Boolean {
    return categorizeDevice(type) in setOf("bluetooth", "wired", "usb")
  }

  private fun categorizeDevice(type: Int): String? {
    return when (type) {
      AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
      AudioDeviceInfo.TYPE_WIRED_HEADSET,
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      AudioDeviceInfo.TYPE_HEARING_AID -> "bluetooth"
      AudioDeviceInfo.TYPE_USB_DEVICE,
      AudioDeviceInfo.TYPE_USB_HEADSET,
      AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb"
      AudioDeviceInfo.TYPE_HDMI,
      AudioDeviceInfo.TYPE_HDMI_ARC,
      AudioDeviceInfo.TYPE_LINE_ANALOG,
      AudioDeviceInfo.TYPE_LINE_DIGITAL -> "external"
      else -> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
          (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
          "bluetooth"
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
          type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        ) {
          "bluetooth"
        } else {
          null
        }
      }
    }
  }

  private fun buildPhoneSpeakerName(): String {
    val model = Build.MODEL?.trim().orEmpty()
    return if (model.isNotBlank()) "Altavoz ($model)" else "Altavoz del celular"
  }

  private fun resolveDeviceName(
    device: AudioDeviceInfo,
    category: String,
    phoneLabel: String,
  ): String {
    if (device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
      return phoneLabel
    }
    val rawProduct = device.productName?.toString()?.trim().orEmpty()
    val isGenericModel = rawProduct.equals(Build.MODEL, ignoreCase = true)
    if (rawProduct.isNotBlank() && !isGenericModel) {
      return rawProduct
    }
    return when (category) {
      "bluetooth" -> "Audífonos Bluetooth"
      "wired" -> "Audífonos con cable"
      "usb" -> "Audífonos / Audio USB"
      "external" -> "Salida externa / HDMI"
      else -> phoneLabel
    }
  }

  companion object {
    private const val TAG = "AudioOutput"
  }
}
