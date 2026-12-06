package com.example

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import org.json.JSONObject

class AppUpdateHelper(private val activity: ComponentActivity) {

  private val appUpdateManager: AppUpdateManager by lazy {
    AppUpdateManagerFactory.create(activity)
  }

  private var cachedUpdateInfo: AppUpdateInfo? = null
  private var updateLauncher: ActivityResultLauncher<IntentSenderRequest>? = null
  private var onStateChanged: ((JSONObject) -> Unit)? = null
  private var listenerRegistered = false

  private val installStateListener = InstallStateUpdatedListener { state ->
    val statusCode = state.installStatus()
    val payload = baseVersionObject().apply {
      put("installStatus", statusCode)
      put("bytesDownloaded", state.bytesDownloaded())
      put("totalBytesToDownload", state.totalBytesToDownload())
      when (statusCode) {
        InstallStatus.DOWNLOADING -> put("status", "downloading")
        InstallStatus.DOWNLOADED -> {
          put("status", "downloaded")
          put("updateAvailable", true)
        }
        InstallStatus.INSTALLING -> put("status", "installing")
        InstallStatus.INSTALLED -> put("status", "up_to_date")
        InstallStatus.FAILED -> {
          put("status", "error")
          put("errorCode", state.installErrorCode())
        }
        InstallStatus.CANCELED -> put("status", "canceled")
        else -> put("status", "in_progress")
      }
    }
    onStateChanged?.invoke(payload)
  }

  fun register(
    launcher: ActivityResultLauncher<IntentSenderRequest>,
    listener: (JSONObject) -> Unit,
  ) {
    updateLauncher = launcher
    onStateChanged = listener
    if (!listenerRegistered) {
      appUpdateManager.registerListener(installStateListener)
      listenerRegistered = true
    }
  }

  fun unregister() {
    if (listenerRegistered) {
      try {
        appUpdateManager.unregisterListener(installStateListener)
      } catch (_: Exception) {
        // Ignorar si ya fue desregistrado
      }
      listenerRegistered = false
    }
    updateLauncher = null
    onStateChanged = null
  }

  fun onResumeCheck() {
    appUpdateManager.appUpdateInfo
      .addOnSuccessListener { info ->
        cachedUpdateInfo = info
        if (info.installStatus() == InstallStatus.DOWNLOADED) {
          onStateChanged?.invoke(buildInfoJson(info))
        } else if (
          info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS
        ) {
          val launcher = updateLauncher ?: return@addOnSuccessListener
          try {
            appUpdateManager.startUpdateFlowForResult(
              info,
              launcher,
              AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build(),
            )
          } catch (e: Exception) {
            Log.w(TAG, "Failed to resume in-progress update: ${e.message}")
          }
        }
      }
      .addOnFailureListener {
        // Play Store no disponible en este entorno (p. ej. instalación local o emulador sin Play)
      }
  }

  fun checkForUpdates() {
    appUpdateManager.appUpdateInfo
      .addOnSuccessListener { info ->
        cachedUpdateInfo = info
        onStateChanged?.invoke(buildInfoJson(info))
      }
      .addOnFailureListener { e ->
        Log.i(TAG, "AppUpdate check unavailable: ${e.message}")
        val payload = baseVersionObject().apply {
          put("status", "play_unavailable")
          put("updateAvailable", false)
          put("playStoreInstalled", isPlayStoreInstalled())
          put("detail", e.localizedMessage ?: "Google Play In-App Updates no disponible")
        }
        onStateChanged?.invoke(payload)
      }
  }

  fun startUpdate(preferImmediate: Boolean) {
    val launcher = updateLauncher
    if (launcher == null) {
      openPlayStore()
      return
    }
    val info = cachedUpdateInfo
    if (info != null && info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
      launchUpdateFlow(info, launcher, preferImmediate)
      return
    }
    appUpdateManager.appUpdateInfo
      .addOnSuccessListener { freshInfo ->
        cachedUpdateInfo = freshInfo
        if (freshInfo.installStatus() == InstallStatus.DOWNLOADED) {
          completeUpdate()
        } else if (freshInfo.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
          launchUpdateFlow(freshInfo, launcher, preferImmediate)
        } else {
          onStateChanged?.invoke(buildInfoJson(freshInfo))
        }
      }
      .addOnFailureListener {
        openPlayStore()
      }
  }

  private fun launchUpdateFlow(
    info: AppUpdateInfo,
    launcher: ActivityResultLauncher<IntentSenderRequest>,
    preferImmediate: Boolean,
  ) {
    val updateType = when {
      preferImmediate && info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) -> AppUpdateType.IMMEDIATE
      info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) -> AppUpdateType.FLEXIBLE
      info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) -> AppUpdateType.IMMEDIATE
      else -> {
        openPlayStore()
        return
      }
    }
    try {
      appUpdateManager.startUpdateFlowForResult(
        info,
        launcher,
        AppUpdateOptions.newBuilder(updateType).build(),
      )
    } catch (e: Exception) {
      Log.w(TAG, "Unable to start Play update flow: ${e.message}")
      openPlayStore()
    }
  }

  fun completeUpdate() {
    try {
      appUpdateManager.completeUpdate()
    } catch (e: Exception) {
      Log.w(TAG, "completeUpdate failed: ${e.message}")
    }
  }

  fun openPlayStore() {
    val pkg = activity.packageName
    val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
      activity.startActivity(marketIntent)
    } catch (_: Exception) {
      val webIntent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("https://play.google.com/store/apps/details?id=$pkg"),
      ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      try {
        activity.startActivity(webIntent)
      } catch (_: Exception) {
        // Sin navegador o tienda instalada
      }
    }
  }

  fun getVersionSnapshotJson(): String = baseVersionObject().toString()

  private fun baseVersionObject(): JSONObject {
    return JSONObject().apply {
      put("versionName", BuildConfig.VERSION_NAME)
      put("versionCode", BuildConfig.VERSION_CODE)
      put("packageName", activity.packageName)
      put("playStoreInstalled", isPlayStoreInstalled())
    }
  }

  private fun buildInfoJson(info: AppUpdateInfo): JSONObject {
    val availability = info.updateAvailability()
    val installStatus = info.installStatus()
    val status = when {
      installStatus == InstallStatus.DOWNLOADED -> "downloaded"
      installStatus == InstallStatus.DOWNLOADING -> "downloading"
      availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS -> "in_progress"
      availability == UpdateAvailability.UPDATE_AVAILABLE -> "update_available"
      availability == UpdateAvailability.UPDATE_NOT_AVAILABLE -> "up_to_date"
      else -> "unknown"
    }
    return baseVersionObject().apply {
      put("status", status)
      put("updateAvailable", availability == UpdateAvailability.UPDATE_AVAILABLE)
      put("availableVersionCode", info.availableVersionCode())
      put("updatePriority", info.updatePriority())
      put("stalenessDays", info.clientVersionStalenessDays() ?: -1)
      put("immediateAllowed", info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE))
      put("flexibleAllowed", info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE))
      put("installStatus", installStatus)
    }
  }

  private fun isPlayStoreInstalled(): Boolean {
    return try {
      activity.packageManager.getPackageInfo("com.android.vending", 0)
      true
    } catch (_: PackageManager.NameNotFoundException) {
      false
    } catch (_: Exception) {
      false
    }
  }

  companion object {
    private const val TAG = "AppUpdate"
  }
}
