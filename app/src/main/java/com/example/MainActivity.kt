package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.MyApplicationTheme
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {

  private data class DocumentEntry(
    val uri: Uri,
    val name: String,
    val mimeType: String,
  )

  private enum class PendingDriveOp {
    NONE,
    SAVE,
    RESTORE,
  }

  private val docRegistry = ConcurrentHashMap<String, DocumentEntry>()
  private val httpClient by lazy { OkHttpClient() }
  private val credentialManager by lazy { CredentialManager.create(this) }

  private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
  private var webViewRef: WebView? = null
  private val isDarkAppearance = mutableStateOf(false)

  private var pendingExportJson: String? = null
  private var pendingDriveOp: PendingDriveOp = PendingDriveOp.NONE
  private var pendingDriveSaveJson: String? = null
  private var cachedDriveAccessToken: String? = null

  private lateinit var pickVisualMediaLauncher: ActivityResultLauncher<PickVisualMediaRequest>
  private lateinit var openMultipleDocsLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var openSingleDocLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var openFolderTreeLauncher: ActivityResultLauncher<Uri?>

  private lateinit var pickLogoDocLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var pickLogoGalleryLauncher: ActivityResultLauncher<PickVisualMediaRequest>
  private lateinit var pickProfileDocLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var exportAccountLauncher: ActivityResultLauncher<String>
  private lateinit var importAccountLauncher: ActivityResultLauncher<Array<String>>
  private lateinit var notificationPermLauncher: ActivityResultLauncher<String>
  private lateinit var driveAuthLauncher: ActivityResultLauncher<IntentSenderRequest>
  private lateinit var inAppUpdateLauncher: ActivityResultLauncher<IntentSenderRequest>

  private val audioOutputHelper by lazy { AudioOutputHelper(this) }
  private val appUpdateHelper by lazy { AppUpdateHelper(this) }

  private val playbackActionReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      val jsAction = when (intent?.action) {
        ACTION_MEDIA_PREV -> "prev"
        ACTION_MEDIA_TOGGLE -> "toggle"
        ACTION_MEDIA_NEXT -> "next"
        else -> return
      }
      dispatchJs("window.__onNotificationMediaAction(${JSONObject.quote(jsAction)});")
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    isDarkAppearance.value = isSystemNightMode()
    createPlaybackNotificationChannel()
    registerMediaActionReceiver()
    registerPickers()
    audioOutputHelper.register { snapshotJson ->
      dispatchJs("window.__onAudioOutputDevicesChanged(${JSONObject.quote(snapshotJson)});")
    }
    appUpdateHelper.register(inAppUpdateLauncher) { stateObj ->
      dispatchJs("window.__onAppUpdateState(${JSONObject.quote(stateObj.toString())});")
    }

    setContent {
      val darkTheme = isDarkAppearance.value
      MyApplicationTheme(darkTheme = darkTheme, dynamicColor = false) {
        val view = LocalView.current
        SideEffect {
          val window = (view.context as? ComponentActivity)?.window ?: return@SideEffect
          WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
          WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = !darkTheme
        }

        MusicPlayerWebHost(
          modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
          onWebViewCreated = { wv -> webViewRef = wv },
          onWebViewDestroyed = { webViewRef = null },
          createWebViewClient = { createLocalAssetWebViewClient() },
          createWebChromeClient = { createMediaFileChromeClient() },
          jsBridge = AndroidMediaBridge(),
        )
      }
    }
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    dispatchJs("window.__onSystemColorSchemeChanged(${isSystemNightMode(newConfig)});")
  }

  override fun onResume() {
    super.onResume()
    appUpdateHelper.onResumeCheck()
    dispatchJs("window.__onSystemColorSchemeChanged(${isSystemNightMode()});")
    dispatchJs("window.__onAudioOutputDevicesChanged(${JSONObject.quote(audioOutputHelper.getSnapshotJson())});")
  }

  private fun isSystemNightMode(config: Configuration = resources.configuration): Boolean {
    return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
  }

  override fun onDestroy() {
    audioOutputHelper.unregister()
    appUpdateHelper.unregister()
    try {
      unregisterReceiver(playbackActionReceiver)
    } catch (_: IllegalArgumentException) {
      // Ya fue desregistrado
    }
    super.onDestroy()
  }

  private fun registerMediaActionReceiver() {
    val filter = IntentFilter().apply {
      addAction(ACTION_MEDIA_PREV)
      addAction(ACTION_MEDIA_TOGGLE)
      addAction(ACTION_MEDIA_NEXT)
    }
    ContextCompat.registerReceiver(
      this,
      playbackActionReceiver,
      filter,
      ContextCompat.RECEIVER_NOT_EXPORTED,
    )
  }

  private fun createPlaybackNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java)
      val playbackChannel = NotificationChannel(
        NOTIFICATION_CHANNEL_ID,
        getString(R.string.notification_channel_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = getString(R.string.notification_channel_desc)
        setShowBadge(false)
      }
      nm?.createNotificationChannel(playbackChannel)

      val infoChannel = NotificationChannel(
        INFO_NOTIFICATION_CHANNEL_ID,
        "Avisos de Hownix",
        NotificationManager.IMPORTANCE_DEFAULT,
      ).apply {
        description = "Notificaciones y recordatorios de Hownix"
      }
      nm?.createNotificationChannel(infoChannel)
    }
  }

  private fun registerPickers() {
    pickVisualMediaLauncher =
      registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        deliverFileChooserResult(if (uri != null) arrayOf(uri) else null)
      }

    openMultipleDocsLauncher =
      registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        deliverFileChooserResult(if (uris.isNotEmpty()) uris.toTypedArray() else null)
      }

    openSingleDocLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        deliverFileChooserResult(if (uri != null) arrayOf(uri) else null)
      }

    openFolderTreeLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
          try {
            contentResolver.takePersistableUriPermission(
              treeUri,
              Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
          } catch (_: SecurityException) {
            // El acceso temporal sigue disponible durante la sesión actual
          }
          scanAndDispatchFolderTracks(treeUri)
        }
      }

    pickLogoDocLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          convertImageUriToDataUrl(uri, maxDim = 256) { dataUrl ->
            val arg = if (dataUrl != null) JSONObject.quote(dataUrl) else "null"
            dispatchJs("window.__onAndroidLogoSelected($arg);")
          }
        }
      }

    pickLogoGalleryLauncher =
      registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
          convertImageUriToDataUrl(uri, maxDim = 256) { dataUrl ->
            val arg = if (dataUrl != null) JSONObject.quote(dataUrl) else "null"
            dispatchJs("window.__onAndroidLogoSelected($arg);")
          }
        }
      }

    pickProfileDocLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          convertImageUriToDataUrl(uri, maxDim = 200) { dataUrl ->
            val arg = if (dataUrl != null) JSONObject.quote(dataUrl) else "null"
            dispatchJs("window.__onAndroidProfilePhotoSelected($arg);")
          }
        }
      }

    exportAccountLauncher =
      registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val json = pendingExportJson
        pendingExportJson = null
        if (uri == null) {
          val res = JSONObject().put("success", false).put("cancelled", true)
          dispatchJs("window.__onAndroidExportAccountResult(${JSONObject.quote(res.toString())});")
          return@registerForActivityResult
        }
        if (json == null) {
          val res = JSONObject().put("success", false).put("error", "No hay datos para exportar.")
          dispatchJs("window.__onAndroidExportAccountResult(${JSONObject.quote(res.toString())});")
          return@registerForActivityResult
        }
        lifecycleScope.launch(Dispatchers.IO) {
          val resultObj = JSONObject()
          try {
            contentResolver.openOutputStream(uri)?.use { out ->
              out.write(json.toByteArray(Charsets.UTF_8))
              out.flush()
            } ?: error("No se pudo abrir el archivo de destino")
            resultObj.put("success", true)
          } catch (e: Exception) {
            resultObj.put("success", false)
            resultObj.put("error", e.localizedMessage ?: "Error al guardar el archivo")
          }
          dispatchJs("window.__onAndroidExportAccountResult(${JSONObject.quote(resultObj.toString())});")
        }
      }

    importAccountLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
          try {
            val content = contentResolver.openInputStream(uri)?.use { stream ->
              stream.readBytes().toString(Charsets.UTF_8)
            }.orEmpty()
            if (content.isNotBlank()) {
              dispatchJs("window.__onAndroidImportAccount(${JSONObject.quote(content)});")
            }
          } catch (_: Exception) {
            val emptyErr = JSONObject().toString()
            dispatchJs("window.__onAndroidImportAccount(${JSONObject.quote(emptyErr)});")
          }
        }
      }

    notificationPermLauncher =
      registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val status = if (granted) "granted" else "denied"
        dispatchJs("window.__onNotificationPermissionResult(${JSONObject.quote(status)});")
      }

    driveAuthLauncher =
      registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val op = pendingDriveOp
        val payload = pendingDriveSaveJson
        pendingDriveOp = PendingDriveOp.NONE
        pendingDriveSaveJson = null

        if (result.resultCode != RESULT_OK || result.data == null) {
          notifyDriveOpError(op, "Se canceló la autorización de Google Drive.")
          return@registerForActivityResult
        }

        try {
          val authResult = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(result.data)
          val token = authResult.accessToken
          if (token.isNullOrBlank()) {
            notifyDriveOpError(op, "No se recibió token de acceso de Google Drive.")
            return@registerForActivityResult
          }
          cachedDriveAccessToken = token
          executeDriveOperation(op, token, payload, allowTokenRetry = false)
        } catch (e: ApiException) {
          Log.e(TAG_AUTH, "Google Drive intent authorization failed (code=${e.statusCode}): ${e.message}", e)
          notifyDriveOpError(op, mapDriveApiErrorMessage(e))
        } catch (e: Exception) {
          Log.e(TAG_AUTH, "Google Drive intent authorization error: ${e.message}", e)
          notifyDriveOpError(op, e.localizedMessage ?: "Error al autorizar Google Drive.")
        }
      }

    inAppUpdateLauncher =
      registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val statusObj = JSONObject(appUpdateHelper.getVersionSnapshotJson()).apply {
          if (result.resultCode == RESULT_OK) {
            put("status", "in_progress")
          } else {
            put("status", "canceled")
            put("updateAvailable", true)
          }
        }
        dispatchJs("window.__onAppUpdateState(${JSONObject.quote(statusObj.toString())});")
      }
  }

  private fun notifyDriveOpError(op: PendingDriveOp, message: String) {
    val errJson = JSONObject().put("success", false).put("error", message).toString()
    when (op) {
      PendingDriveOp.SAVE -> dispatchJs("window.__onDriveSaveResult(${JSONObject.quote(errJson)});")
      PendingDriveOp.RESTORE -> dispatchJs("window.__onDriveRestoreResult(${JSONObject.quote(errJson)});")
      PendingDriveOp.NONE -> Unit
    }
  }

  private fun dispatchJs(script: String) {
    runOnUiThread {
      webViewRef?.evaluateJavascript(script, null)
    }
  }

  private fun convertImageUriToDataUrl(
    uri: Uri,
    maxDim: Int,
    callback: (String?) -> Unit,
  ) {
    lifecycleScope.launch(Dispatchers.IO) {
      val dataUrl = try {
        val mime = (contentResolver.getType(uri) ?: "").lowercase()
        val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (rawBytes == null || rawBytes.isEmpty()) {
          null
        } else if (mime.contains("svg") || rawBytes.decodeToString().trimStart().startsWith("<svg")) {
          val encoded = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
          "data:image/svg+xml;base64,$encoded"
        } else {
          val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
          if (decoded == null) {
            null
          } else {
            val scaled = scaleBitmapCenterFit(decoded, maxDim)
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 92, baos)
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            val encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            "data:image/png;base64,$encoded"
          }
        }
      } catch (_: Exception) {
        null
      }
      withContext(Dispatchers.Main) {
        callback(dataUrl)
      }
    }
  }

  private fun scaleBitmapCenterFit(source: Bitmap, maxDim: Int): Bitmap {
    val w = source.width
    val h = source.height
    if (w <= maxDim && h <= maxDim) return source
    val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
    val nw = (w * scale).toInt().coerceAtLeast(1)
    val nh = (h * scale).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(source, nw, nh, true)
  }

  private fun startGoogleSignIn() {
    lifecycleScope.launch {
      val clientId = try {
        getString(R.string.default_web_client_id).trim()
      } catch (e: Exception) {
        Log.e(TAG_AUTH, "Missing default_web_client_id from google-services.json", e)
        ""
      }
      if (clientId.isBlank()) {
        val res = JSONObject()
          .put("success", false)
          .put("error", "Falta configurar el cliente OAuth de Google (google-services.json).")
        dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
        return@launch
      }

      try {
        val option = GetSignInWithGoogleOption.Builder(clientId).build()
        val request = GetCredentialRequest.Builder()
          .addCredentialOption(option)
          .build()

        val result = credentialManager.getCredential(
          context = this@MainActivity,
          request = request,
        )

        val cred = result.credential
        if (cred is CustomCredential &&
          cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
          val googleCred = GoogleIdTokenCredential.createFrom(cred.data)
          val photoDataUrl = fetchImageAsDataUrl(googleCred.profilePictureUri?.toString())
          val res = JSONObject().apply {
            put("success", true)
            put("email", googleCred.id)
            put("name", googleCred.displayName ?: "")
            if (!photoDataUrl.isNullOrBlank()) {
              put("photoDataUrl", photoDataUrl)
            }
          }
          dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
        } else {
          Log.w(TAG_AUTH, "Unexpected Google credential type: ${cred.type}")
          val res = JSONObject()
            .put("success", false)
            .put("error", "Tipo de credencial de Google no compatible.")
          dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
        }
      } catch (e: GetCredentialCancellationException) {
        Log.w(TAG_AUTH, "Google Sign-In cancelled or dismissed: ${e.message}", e)
        val res = JSONObject()
          .put("success", false)
          .put("error", "Inicio de sesión con Google cancelado.")
        dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
      } catch (e: NoCredentialException) {
        Log.w(TAG_AUTH, "No Google credential found on device: ${e.message}", e)
        val res = JSONObject()
          .put("success", false)
          .put(
            "error",
            "No hay cuentas de Google disponibles en este dispositivo. Inicia sesión en Ajustes o edita tu perfil y exporta manualmente.",
          )
        dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
      } catch (e: GetCredentialException) {
        Log.e(TAG_AUTH, "Google Sign-In failed (${e.type}): ${e.errorMessage}", e)
        val res = JSONObject()
          .put("success", false)
          .put(
            "error",
            e.errorMessage?.toString()
              ?: "No se pudo vincular la cuenta de Google (${e.type}).",
          )
        dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
      } catch (e: Exception) {
        Log.e(TAG_AUTH, "Unexpected error during Google Sign-In: ${e.message}", e)
        val res = JSONObject()
          .put("success", false)
          .put("error", e.localizedMessage ?: "Error al conectar cuenta de Google.")
        dispatchJs("window.__onGoogleAccountConnected(${JSONObject.quote(res.toString())});")
      }
    }
  }

  private suspend fun fetchImageAsDataUrl(imageUrl: String?): String? {
    if (imageUrl.isNullOrBlank()) return null
    return withContext(Dispatchers.IO) {
      try {
        val req = Request.Builder().url(imageUrl).build()
        httpClient.newCall(req).execute().use { resp ->
          if (!resp.isSuccessful) return@withContext null
          val bytes = resp.body?.bytes() ?: return@withContext null
          val mime = resp.header("Content-Type")?.substringBefore(';')?.trim() ?: "image/jpeg"
          "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        }
      } catch (_: Exception) {
        null
      }
    }
  }

  private fun startDriveOperation(op: PendingDriveOp, payloadJson: String? = null) {
    val cached = cachedDriveAccessToken
    if (!cached.isNullOrBlank()) {
      executeDriveOperation(op, cached, payloadJson, allowTokenRetry = true)
      return
    }

    val scopes = listOf(
      Scope(DRIVE_FILE_SCOPE),
      Scope(USERINFO_PROFILE_SCOPE),
      Scope(USERINFO_EMAIL_SCOPE),
    )
    val authRequest = AuthorizationRequest.builder()
      .setRequestedScopes(scopes)
      .build()

    pendingDriveOp = op
    pendingDriveSaveJson = payloadJson

    Identity.getAuthorizationClient(this)
      .authorize(authRequest)
      .addOnSuccessListener { authResult ->
        if (authResult.hasResolution()) {
          val pendingIntent = authResult.pendingIntent
          if (pendingIntent != null) {
            driveAuthLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
          } else {
            pendingDriveOp = PendingDriveOp.NONE
            pendingDriveSaveJson = null
            notifyDriveOpError(op, "No se pudo abrir el diálogo de permisos de Google Drive.")
          }
        } else {
          val token = authResult.accessToken
          pendingDriveOp = PendingDriveOp.NONE
          pendingDriveSaveJson = null
          if (!token.isNullOrBlank()) {
            cachedDriveAccessToken = token
            executeDriveOperation(op, token, payloadJson, allowTokenRetry = false)
          } else {
            notifyDriveOpError(op, "No se obtuvo autorización para Google Drive.")
          }
        }
      }
      .addOnFailureListener { e ->
        pendingDriveOp = PendingDriveOp.NONE
        pendingDriveSaveJson = null
        val message = if (e is ApiException) {
          Log.e(TAG_AUTH, "Google Drive authorization failed (code=${e.statusCode}): ${e.message}", e)
          mapDriveApiErrorMessage(e)
        } else {
          Log.e(TAG_AUTH, "Google Drive authorization failed: ${e.message}", e)
          e.localizedMessage ?: "No se pudo conectar con Google Drive en este dispositivo."
        }
        notifyDriveOpError(op, message)
      }
  }

  private fun mapDriveApiErrorMessage(e: ApiException): String {
    return when (e.statusCode) {
      CommonStatusCodes.DEVELOPER_ERROR ->
        "La verificación OAuth del dispositivo rechazó la solicitud (código 10). Verifica la cuenta de Google del dispositivo o usa Exportar cuenta."
      CommonStatusCodes.CANCELED ->
        "Se canceló la autorización de Google Drive."
      CommonStatusCodes.NETWORK_ERROR ->
        "Sin conexión para autorizar Google Drive."
      CommonStatusCodes.SIGN_IN_REQUIRED ->
        "Inicia sesión con tu cuenta de Google en este dispositivo para usar Google Drive."
      else ->
        e.localizedMessage ?: "No se pudo conectar con Google Drive (código ${e.statusCode})."
    }
  }

  private fun executeDriveOperation(
    op: PendingDriveOp,
    accessToken: String,
    payloadJson: String?,
    allowTokenRetry: Boolean = false,
  ) {
    lifecycleScope.launch(Dispatchers.IO) {
      when (op) {
        PendingDriveOp.SAVE -> {
          val content = payloadJson ?: "{}"
          val res = saveBackupToDriveHttp(accessToken, content)
          if (allowTokenRetry && res.optInt("httpStatus", 0) == 401) {
            withContext(Dispatchers.Main) { startDriveOperation(op, payloadJson) }
            return@launch
          }
          dispatchJs("window.__onDriveSaveResult(${JSONObject.quote(res.toString())});")
        }
        PendingDriveOp.RESTORE -> {
          val res = restoreBackupFromDriveHttp(accessToken)
          if (allowTokenRetry && res.optInt("httpStatus", 0) == 401) {
            withContext(Dispatchers.Main) { startDriveOperation(op, null) }
            return@launch
          }
          dispatchJs("window.__onDriveRestoreResult(${JSONObject.quote(res.toString())});")
        }
        PendingDriveOp.NONE -> Unit
      }
    }
  }

  private data class DriveQueryResult(
    val id: String?,
    val httpStatus: Int,
  )

  private fun escapeDriveQueryValue(value: String): String {
    return value.replace("\\", "\\\\").replace("'", "\\'")
  }

  private fun findDriveFolderId(accessToken: String, folderName: String): DriveQueryResult {
    val escaped = escapeDriveQueryValue(folderName)
    val query = URLEncoder.encode(
      "name = '$escaped' and mimeType = 'application/vnd.google-apps.folder' and trashed = false",
      "UTF-8",
    )
    val url =
      "https://www.googleapis.com/drive/v3/files?q=$query&spaces=drive&fields=files(id,name)&pageSize=1"
    val req = Request.Builder()
      .url(url)
      .addHeader("Authorization", "Bearer $accessToken")
      .get()
      .build()

    httpClient.newCall(req).execute().use { resp ->
      if (resp.code == 401) {
        cachedDriveAccessToken = null
        return DriveQueryResult(null, 401)
      }
      if (!resp.isSuccessful) return DriveQueryResult(null, resp.code)
      val bodyStr = resp.body?.string() ?: return DriveQueryResult(null, resp.code)
      val files = JSONObject(bodyStr).optJSONArray("files") ?: return DriveQueryResult(null, resp.code)
      if (files.length() == 0) return DriveQueryResult(null, resp.code)
      val id = files.getJSONObject(0).optString("id", "").takeIf { it.isNotBlank() }
      return DriveQueryResult(id, resp.code)
    }
  }

  private fun findOrCreateDriveFolderId(accessToken: String, folderName: String): DriveQueryResult {
    val existing = findDriveFolderId(accessToken, folderName)
    if (existing.id != null || existing.httpStatus == 401 || existing.httpStatus !in 200..299) {
      return existing
    }

    val metadata = JSONObject()
      .put("name", folderName)
      .put("mimeType", "application/vnd.google-apps.folder")
      .toString()
    val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    val createReq = Request.Builder()
      .url("https://www.googleapis.com/drive/v3/files?fields=id,name")
      .addHeader("Authorization", "Bearer $accessToken")
      .post(metadata.toRequestBody(jsonMediaType))
      .build()

    httpClient.newCall(createReq).execute().use { resp ->
      if (resp.code == 401) {
        cachedDriveAccessToken = null
        return DriveQueryResult(null, 401)
      }
      if (!resp.isSuccessful) return DriveQueryResult(null, resp.code)
      val obj = JSONObject(resp.body?.string() ?: "{}")
      val createdId = obj.optString("id", "").takeIf { it.isNotBlank() }
      return DriveQueryResult(createdId, resp.code)
    }
  }

  private fun findDriveBackupFileId(accessToken: String, folderId: String?): DriveQueryResult {
    val nameClause =
      "(name = '${escapeDriveQueryValue(DRIVE_BACKUP_FILENAME)}' or name = '${escapeDriveQueryValue(DRIVE_LEGACY_BACKUP_FILENAME)}')"
    val parentClause = if (!folderId.isNullOrBlank()) "'$folderId' in parents and " else ""
    val query = URLEncoder.encode(
      "$parentClause$nameClause and trashed = false",
      "UTF-8",
    )
    val url =
      "https://www.googleapis.com/drive/v3/files?q=$query&spaces=drive&orderBy=modifiedTime desc&fields=files(id,name,modifiedTime)&pageSize=1"
    val req = Request.Builder()
      .url(url)
      .addHeader("Authorization", "Bearer $accessToken")
      .get()
      .build()

    httpClient.newCall(req).execute().use { resp ->
      if (resp.code == 401) {
        cachedDriveAccessToken = null
        return DriveQueryResult(null, 401)
      }
      if (!resp.isSuccessful) return DriveQueryResult(null, resp.code)
      val bodyStr = resp.body?.string() ?: return DriveQueryResult(null, resp.code)
      val files = JSONObject(bodyStr).optJSONArray("files") ?: return DriveQueryResult(null, resp.code)
      if (files.length() == 0) return DriveQueryResult(null, resp.code)
      val id = files.getJSONObject(0).optString("id", "").takeIf { it.isNotBlank() }
      return DriveQueryResult(id, resp.code)
    }
  }

  private fun saveBackupToDriveHttp(accessToken: String, payloadJson: String): JSONObject {
    return try {
      val folderRes = findOrCreateDriveFolderId(accessToken, DRIVE_BACKUP_FOLDER)
      val folderId = folderRes.id
      if (folderId == null) {
        return JSONObject()
          .put("success", false)
          .put("httpStatus", folderRes.httpStatus)
          .put(
            "error",
            if (folderRes.httpStatus == 401) {
              "Sesión de Google Drive expirada. Reintentando..."
            } else {
              "No se pudo crear o abrir la carpeta '$DRIVE_BACKUP_FOLDER' en Google Drive (HTTP ${folderRes.httpStatus})."
            },
          )
      }

      val existingRes = findDriveBackupFileId(accessToken, folderId)
      if (existingRes.httpStatus == 401) {
        return JSONObject()
          .put("success", false)
          .put("httpStatus", 401)
          .put("error", "Sesión de Google Drive expirada.")
      }
      val existingId = existingRes.id

      val jsonMediaType = "application/json; charset=utf-8".toMediaType()
      val req = if (existingId != null) {
        Request.Builder()
          .url("https://www.googleapis.com/upload/drive/v3/files/$existingId?uploadType=media")
          .addHeader("Authorization", "Bearer $accessToken")
          .patch(payloadJson.toRequestBody(jsonMediaType))
          .build()
      } else {
        val metadata = JSONObject()
          .put("name", DRIVE_BACKUP_FILENAME)
          .put("mimeType", "application/json")
          .put("parents", JSONArray().put(folderId))
          .toString()
        val multipart = MultipartBody.Builder()
          .setType("multipart/related".toMediaType())
          .addPart(metadata.toRequestBody(jsonMediaType))
          .addPart(payloadJson.toRequestBody(jsonMediaType))
          .build()
        Request.Builder()
          .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
          .addHeader("Authorization", "Bearer $accessToken")
          .post(multipart)
          .build()
      }

      httpClient.newCall(req).execute().use { resp ->
        if (resp.code == 401) cachedDriveAccessToken = null
        if (!resp.isSuccessful) {
          return JSONObject()
            .put("success", false)
            .put("httpStatus", resp.code)
            .put("error", "Google Drive respondió HTTP ${resp.code}.")
        }
        val respObj = JSONObject(resp.body?.string() ?: "{}")
        val timestamp = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())
        JSONObject()
          .put("success", true)
          .put("fileId", respObj.optString("id", existingId ?: ""))
          .put("folderName", DRIVE_BACKUP_FOLDER)
          .put("fileName", DRIVE_BACKUP_FILENAME)
          .put("savedAt", timestamp)
      }
    } catch (e: Exception) {
      JSONObject()
        .put("success", false)
        .put("error", e.localizedMessage ?: "Error al guardar respaldo en Google Drive.")
    }
  }

  private fun restoreBackupFromDriveHttp(accessToken: String): JSONObject {
    return try {
      val folderRes = findDriveFolderId(accessToken, DRIVE_BACKUP_FOLDER)
      if (folderRes.httpStatus == 401) {
        return JSONObject().put("success", false).put("httpStatus", 401).put("error", "Sesión expirada.")
      }
      var fileRes = if (folderRes.id != null) findDriveBackupFileId(accessToken, folderRes.id) else DriveQueryResult(null, 200)
      if (fileRes.id == null && fileRes.httpStatus != 401) {
        fileRes = findDriveBackupFileId(accessToken, null)
      }
      if (fileRes.httpStatus == 401) {
        return JSONObject().put("success", false).put("httpStatus", 401).put("error", "Sesión expirada.")
      }
      val fileId = fileRes.id
        ?: return JSONObject()
          .put("success", false)
          .put("error", "No se encontró respaldo en la carpeta '$DRIVE_BACKUP_FOLDER' de tu Google Drive.")

      val req = Request.Builder()
        .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
        .addHeader("Authorization", "Bearer $accessToken")
        .get()
        .build()

      httpClient.newCall(req).execute().use { resp ->
        if (resp.code == 401) cachedDriveAccessToken = null
        if (!resp.isSuccessful) {
          return JSONObject()
            .put("success", false)
            .put("httpStatus", resp.code)
            .put("error", "No se pudo descargar el respaldo (HTTP ${resp.code}).")
        }
        val content = resp.body?.string().orEmpty()
        if (content.isBlank()) {
          return JSONObject()
            .put("success", false)
            .put("error", "El archivo de respaldo en Google Drive está vacío.")
        }
        JSONObject()
          .put("success", true)
          .put("folderName", DRIVE_BACKUP_FOLDER)
          .put("payloadJson", content)
      }
    } catch (e: Exception) {
      JSONObject()
        .put("success", false)
        .put("error", e.localizedMessage ?: "Error al restaurar desde Google Drive.")
    }
  }

  private fun hasNotificationPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  private fun showOrUpdatePlaybackNotification(
    title: String,
    artist: String,
    format: String,
    isPlaying: Boolean,
  ) {
    if (!hasNotificationPermission()) return

    val launchIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val contentPendingIntent = PendingIntent.getActivity(
      this,
      100,
      launchIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val prevIntent = PendingIntent.getBroadcast(
      this,
      101,
      Intent(ACTION_MEDIA_PREV).setPackage(packageName),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val toggleIntent = PendingIntent.getBroadcast(
      this,
      102,
      Intent(ACTION_MEDIA_TOGGLE).setPackage(packageName),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
    val nextIntent = PendingIntent.getBroadcast(
      this,
      103,
      Intent(ACTION_MEDIA_NEXT).setPackage(packageName),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val toggleLabel = if (isPlaying) "Pausar" else "Reproducir"
    val stateLabel = if (isPlaying) "Reproduciendo" else "En pausa"

    val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title.ifBlank { getString(R.string.app_name) })
      .setContentText("$stateLabel · $artist ($format)")
      .setContentIntent(contentPendingIntent)
      .setOngoing(isPlaying)
      .setOnlyAlertOnce(true)
      .setSilent(true)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .addAction(android.R.drawable.ic_media_previous, "Anterior", prevIntent)
      .addAction(
        if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
        toggleLabel,
        toggleIntent,
      )
      .addAction(android.R.drawable.ic_media_next, "Siguiente", nextIntent)
      .build()

    val nm = getSystemService(NotificationManager::class.java)
    nm?.notify(PLAYBACK_NOTIFICATION_ID, notification)
  }

  private fun cancelPlaybackNotificationInternal() {
    val nm = getSystemService(NotificationManager::class.java)
    nm?.cancel(PLAYBACK_NOTIFICATION_ID)
  }

  private fun showInfoNotificationInternal(title: String, message: String) {
    if (!hasNotificationPermission()) return

    val launchIntent = Intent(this, MainActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val contentPendingIntent = PendingIntent.getActivity(
      this,
      104,
      launchIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val notification = NotificationCompat.Builder(this, INFO_NOTIFICATION_CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title.ifBlank { getString(R.string.app_name) })
      .setContentText(message)
      .setStyle(NotificationCompat.BigTextStyle().bigText(message))
      .setContentIntent(contentPendingIntent)
      .setAutoCancel(true)
      .setPriority(NotificationCompat.PRIORITY_DEFAULT)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .build()

    val nm = getSystemService(NotificationManager::class.java)
    nm?.notify(INFO_NOTIFICATION_ID, notification)
  }

  private fun deliverFileChooserResult(uris: Array<Uri>?) {
    pendingFileCallback?.onReceiveValue(uris)
    pendingFileCallback = null
  }

  private fun createMediaFileChromeClient(): WebChromeClient {
    return object : WebChromeClient() {
      override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
      ): Boolean {
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = filePathCallback

        val acceptTypes = fileChooserParams?.acceptTypes.orEmpty().joinToString(",").lowercase()
        val isImageRequest = acceptTypes.contains("image/") || acceptTypes.contains(".png") ||
          acceptTypes.contains(".jpg") || acceptTypes.contains(".webp") || acceptTypes.contains(".svg")
        val isJsonRequest = acceptTypes.contains("json")

        return try {
          when {
            isImageRequest -> openSingleDocLauncher.launch(arrayOf("image/*"))
            isJsonRequest -> openSingleDocLauncher.launch(arrayOf("application/json", "text/plain"))
            else -> {
              val mimeFilters = arrayOf("audio/*", "video/mp4", "application/ogg")
              if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                openMultipleDocsLauncher.launch(mimeFilters)
              } else {
                openSingleDocLauncher.launch(mimeFilters)
              }
            }
          }
          true
        } catch (_: Exception) {
          deliverFileChooserResult(null)
          false
        }
      }
    }
  }

  private fun createLocalAssetWebViewClient(): WebViewClient {
    return object : WebViewClient() {
      override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?,
      ): WebResourceResponse? {
        val url = request?.url ?: return null
        if (url.host != APP_HOST) return null

        val path = url.path.orEmpty()
        if (path.isEmpty() || path == "/" || path == "/index.html") {
          return try {
            val stream = assets.open("index.html")
            WebResourceResponse("text/html", "UTF-8", stream)
          } catch (_: Exception) {
            null
          }
        }

        if (path.startsWith("/doc/")) {
          if (request.method.equals("OPTIONS", ignoreCase = true)) {
            return WebResourceResponse(
              "text/plain",
              "UTF-8",
              204,
              "No Content",
              mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                "Access-Control-Allow-Headers" to "Range, Content-Type",
                "Access-Control-Max-Age" to "86400",
              ),
              ByteArrayInputStream(ByteArray(0)),
            )
          }
          val docId = path.removePrefix("/doc/")
          val entry = docRegistry[docId] ?: return null
          return serveDocumentUri(entry, request)
        }

        return null
      }
    }
  }

  private fun queryDocumentSize(uri: Uri): Long {
    return try {
      contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
          if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
        } else {
          -1L
        }
      } ?: -1L
    } catch (_: Exception) {
      -1L
    }
  }

  private fun serveDocumentUri(
    entry: DocumentEntry,
    request: WebResourceRequest,
  ): WebResourceResponse? {
    val rangeHeader =
      request.requestHeaders.entries
        .firstOrNull { it.key.equals("Range", ignoreCase = true) }
        ?.value

    val commonHeaders =
      mutableMapOf(
        "Content-Type" to entry.mimeType,
        "Accept-Ranges" to "bytes",
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type",
        "Cache-Control" to "no-store",
      )

    return try {
      var afd = try {
        contentResolver.openAssetFileDescriptor(entry.uri, "r")
      } catch (_: Exception) {
        null
      }
      var totalLength = afd?.length ?: -1L
      if (totalLength <= 0L) {
        val queriedSize = queryDocumentSize(entry.uri)
        if (queriedSize > 0L) totalLength = queriedSize
      }

      if (request.method.equals("HEAD", ignoreCase = true)) {
        afd?.close()
        if (totalLength > 0L) {
          commonHeaders["Content-Length"] = totalLength.toString()
        }
        return WebResourceResponse(
          entry.mimeType,
          null,
          200,
          "OK",
          commonHeaders,
          ByteArrayInputStream(ByteArray(0)),
        )
      }

      if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLength > 0L) {
        val rangeSpec = rangeHeader.removePrefix("bytes=").trim()
        val parts = rangeSpec.split("-")
        val start = parts.getOrNull(0)?.toLongOrNull()?.coerceIn(0L, totalLength - 1L) ?: 0L
        val parsedEnd = parts.getOrNull(1)?.toLongOrNull()
        val end = (parsedEnd ?: (totalLength - 1L)).coerceIn(start, totalLength - 1L)
        val contentLength = end - start + 1L

        val boundedStream: InputStream = run {
          var positionedStream: InputStream? = null
          if (afd != null && afd.startOffset >= 0L) {
            try {
              val fis = FileInputStream(afd.fileDescriptor)
              fis.channel.position(afd.startOffset + start)
              positionedStream = BoundedInputStream(fis, contentLength, extraCloseable = afd)
            } catch (_: Exception) {
              positionedStream = null
            }
          }
          if (positionedStream != null) {
            positionedStream
          } else {
            afd?.close()
            afd = null
            val rawStream = contentResolver.openInputStream(entry.uri) ?: return null
            skipFully(rawStream, start)
            BoundedInputStream(rawStream, contentLength)
          }
        }

        commonHeaders["Content-Range"] = "bytes $start-$end/$totalLength"
        commonHeaders["Content-Length"] = contentLength.toString()

        WebResourceResponse(
          entry.mimeType,
          null,
          206,
          "Partial Content",
          commonHeaders,
          boundedStream,
        )
      } else {
        val fullStream: InputStream = if (afd != null) {
          try {
            if (afd.startOffset >= 0L) {
              val fis = FileInputStream(afd.fileDescriptor)
              if (afd.startOffset > 0L) fis.channel.position(afd.startOffset)
              BoundedInputStream(fis, if (totalLength > 0L) totalLength else Long.MAX_VALUE, extraCloseable = afd)
            } else {
              afd.createInputStream()
            }
          } catch (_: Exception) {
            afd?.close()
            contentResolver.openInputStream(entry.uri) ?: return null
          }
        } else {
          contentResolver.openInputStream(entry.uri) ?: return null
        }

        if (totalLength > 0L) {
          commonHeaders["Content-Length"] = totalLength.toString()
        }
        WebResourceResponse(
          entry.mimeType,
          null,
          200,
          "OK",
          commonHeaders,
          fullStream,
        )
      }
    } catch (e: Exception) {
      Log.e(TAG_AUTH, "Error serving folder media ${entry.name}: ${e.message}", e)
      null
    }
  }

  private fun skipFully(stream: InputStream, bytesToSkip: Long) {
    var remaining = bytesToSkip
    val discardBuffer = ByteArray(8192)
    while (remaining > 0L) {
      val skipped = stream.skip(remaining)
      if (skipped > 0L) {
        remaining -= skipped
      } else {
        val read = stream.read(discardBuffer, 0, minOf(discardBuffer.size.toLong(), remaining).toInt())
        if (read <= 0) break
        remaining -= read
      }
    }
  }

  private fun scanAndDispatchFolderTracks(treeUri: Uri) {
    Thread {
      val collected = mutableListOf<JSONObject>()
      val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
      collectFolderTracks(treeUri, rootDocId, "Carpeta seleccionada", depth = 0, results = collected)

      collected.sortWith(
        compareBy<JSONObject>(
          { it.optString("folder", "").lowercase(Locale.getDefault()) },
          { it.optString("name", "").lowercase(Locale.getDefault()) },
        )
      )
      val results = JSONArray()
      collected.forEach { results.put(it) }

      val jsonPayload = results.toString()
      val jsCall = "window.__onAndroidFolderTracks(${JSONObject.quote(jsonPayload)});"
      dispatchJs(jsCall)
    }.start()
  }

  private fun collectFolderTracks(
    treeUri: Uri,
    parentDocId: String,
    folderLabel: String,
    depth: Int,
    results: MutableList<JSONObject>,
  ) {
    if (depth > 4) return
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
    val projection = arrayOf(
      DocumentsContract.Document.COLUMN_DOCUMENT_ID,
      DocumentsContract.Document.COLUMN_DISPLAY_NAME,
      DocumentsContract.Document.COLUMN_MIME_TYPE,
    )

    try {
      contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
        val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        if (idIdx < 0) return
        val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

        while (cursor.moveToNext()) {
          val docId = cursor.getString(idIdx) ?: continue
          val name = if (nameIdx >= 0) (cursor.getString(nameIdx) ?: "Archivo") else docId.substringAfterLast('/')
          val mime = if (mimeIdx >= 0) (cursor.getString(mimeIdx) ?: "") else ""

          if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
            collectFolderTracks(treeUri, docId, name, depth + 1, results)
          } else if (isSupportedMedia(name, mime)) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val resolvedMime = resolveMimeType(name, mime)
            val key = UUID.randomUUID().toString()
            docRegistry[key] = DocumentEntry(docUri, name, resolvedMime)

            val item = JSONObject().apply {
              put("name", name)
              put("mimeType", resolvedMime)
              put("folder", folderLabel)
              put("url", "https://$APP_HOST/doc/$key")
            }
            results.add(item)
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG_AUTH, "Skipping inaccessible folder $folderLabel: ${e.message}")
    }
  }

  private fun isSupportedMedia(name: String, mime: String): Boolean {
    val lowerMime = mime.lowercase()
    if (lowerMime.startsWith("audio/") || lowerMime == "video/mp4" || lowerMime == "application/mp4") {
      return true
    }
    val lowerName = name.lowercase()
    return SUPPORTED_EXTENSIONS.any { lowerName.endsWith(".$it") }
  }

  private fun resolveMimeType(name: String, mime: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    val canonicalByExt = when (ext) {
      "mp4" -> "video/mp4"
      "m4a" -> "audio/mp4"
      "mp3" -> "audio/mpeg"
      "wav" -> "audio/wav"
      "ogg" -> "audio/ogg"
      "flac" -> "audio/flac"
      "aac" -> "audio/aac"
      "opus" -> "audio/opus"
      "webm" -> "audio/webm"
      else -> null
    }
    if (canonicalByExt != null) return canonicalByExt
    val cleanMime = mime.trim().lowercase()
    if (cleanMime.isNotBlank() && cleanMime != "application/octet-stream" && cleanMime != "audio/*") {
      return cleanMime
    }
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "audio/mpeg"
  }

  inner class AndroidMediaBridge {
    @JavascriptInterface
    fun openFolderPicker() {
      runOnUiThread {
        try {
          openFolderTreeLauncher.launch(null)
        } catch (_: Exception) {
          // Ignorar si no hay selector de carpetas disponible
        }
      }
    }

    @JavascriptInterface
    fun pickLogoImage() {
      runOnUiThread {
        try {
          pickLogoDocLauncher.launch(arrayOf("image/*"))
        } catch (_: Exception) {
          dispatchJs("window.__onAndroidLogoSelected(null);")
        }
      }
    }

    @JavascriptInterface
    fun pickLogoFromGallery() {
      runOnUiThread {
        try {
          pickLogoGalleryLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
          )
        } catch (_: Exception) {
          pickLogoImage()
        }
      }
    }

    @JavascriptInterface
    fun pickProfilePhoto() {
      runOnUiThread {
        try {
          pickProfileDocLauncher.launch(arrayOf("image/*"))
        } catch (_: Exception) {
          // Ignorar si no hay selector disponible
        }
      }
    }

    @JavascriptInterface
    fun connectGoogleAccount() {
      runOnUiThread { startGoogleSignIn() }
    }

    @JavascriptInterface
    fun disconnectGoogleAccount() {
      cachedDriveAccessToken = null
      lifecycleScope.launch {
        try {
          credentialManager.clearCredentialState(ClearCredentialStateRequest())
        } catch (_: Exception) {
          // Ignorar si no había sesión en Credential Manager
        }
      }
    }

    @JavascriptInterface
    fun saveBackupToDrive(payloadJson: String) {
      runOnUiThread { startDriveOperation(PendingDriveOp.SAVE, payloadJson) }
    }

    @JavascriptInterface
    fun restoreBackupFromDrive() {
      runOnUiThread { startDriveOperation(PendingDriveOp.RESTORE, null) }
    }

    @JavascriptInterface
    fun exportAccountFile(payloadJson: String) {
      runOnUiThread {
        pendingExportJson = payloadJson
        try {
          exportAccountLauncher.launch("hownix-cuenta.json")
        } catch (e: Exception) {
          pendingExportJson = null
          val res = JSONObject()
            .put("success", false)
            .put("error", e.localizedMessage ?: "No se pudo abrir el diálogo de exportación.")
          dispatchJs("window.__onAndroidExportAccountResult(${JSONObject.quote(res.toString())});")
        }
      }
    }

    @JavascriptInterface
    fun importAccountFile() {
      runOnUiThread {
        try {
          importAccountLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        } catch (_: Exception) {
          // Ignorar si no hay selector disponible
        }
      }
    }

    @JavascriptInterface
    fun getNotificationPermissionStatus(): String {
      return if (hasNotificationPermission()) "granted" else "pending"
    }

    @JavascriptInterface
    fun requestNotificationPermission() {
      runOnUiThread {
        if (hasNotificationPermission()) {
          dispatchJs("window.__onNotificationPermissionResult(\"granted\");")
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
          dispatchJs("window.__onNotificationPermissionResult(\"granted\");")
        }
      }
    }

    @JavascriptInterface
    fun updatePlaybackNotification(title: String, artist: String, format: String, isPlaying: Boolean) {
      runOnUiThread { showOrUpdatePlaybackNotification(title, artist, format, isPlaying) }
    }

    @JavascriptInterface
    fun showInfoNotification(title: String, message: String) {
      runOnUiThread { showInfoNotificationInternal(title, message) }
    }

    @JavascriptInterface
    fun cancelPlaybackNotification() {
      runOnUiThread { cancelPlaybackNotificationInternal() }
    }

    @JavascriptInterface
    fun isSystemDarkMode(): Boolean {
      return isSystemNightMode()
    }

    @JavascriptInterface
    fun onAppearanceChanged(themeId: String, colorMode: String) {
      runOnUiThread {
        isDarkAppearance.value = when (colorMode) {
          "dark" -> true
          "light" -> false
          else -> isSystemNightMode()
        }
      }
    }

    @JavascriptInterface
    fun onThemeChanged(themeId: String) {
      runOnUiThread {
        isDarkAppearance.value = (themeId == "liquid-glass")
      }
    }

    @JavascriptInterface
    fun getAudioOutputSnapshot(): String {
      return audioOutputHelper.getSnapshotJson()
    }

    @JavascriptInterface
    fun setSystemMediaVolumePercent(percent: Int): String {
      return audioOutputHelper.setMediaVolumePercent(percent)
    }

    @JavascriptInterface
    fun setAudioOutputRoute(mode: String, deviceId: Int): String {
      return audioOutputHelper.setAudioOutputRoute(mode, deviceId)
    }

    @JavascriptInterface
    fun speakAudioDeviceName(text: String, languageCode: String) {
      runOnUiThread {
        audioOutputHelper.speakDeviceName(text, languageCode)
      }
    }

    @JavascriptInterface
    fun openSystemAudioPanel() {
      runOnUiThread {
        audioOutputHelper.openSystemOutputPanel()
      }
    }

    @JavascriptInterface
    fun getAppVersionInfo(): String {
      return appUpdateHelper.getVersionSnapshotJson()
    }

    @JavascriptInterface
    fun checkForAppUpdates() {
      runOnUiThread {
        appUpdateHelper.checkForUpdates()
      }
    }

    @JavascriptInterface
    fun startAppUpdate(preferImmediate: Boolean) {
      runOnUiThread {
        appUpdateHelper.startUpdate(preferImmediate)
      }
    }

    @JavascriptInterface
    fun completeAppUpdate() {
      runOnUiThread {
        appUpdateHelper.completeUpdate()
      }
    }

    @JavascriptInterface
    fun openPlayStoreUpdates() {
      runOnUiThread {
        appUpdateHelper.openPlayStore()
      }
    }
  }

  private class BoundedInputStream(
    private val source: InputStream,
    private var remaining: Long,
    private val extraCloseable: Closeable? = null,
  ) : FilterInputStream(source) {
    override fun read(): Int {
      if (remaining <= 0L) return -1
      val result = super.read()
      if (result >= 0) remaining--
      return result
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (remaining <= 0L) return -1
      val toRead = minOf(len.toLong(), remaining).toInt()
      val count = super.read(b, off, toRead)
      if (count > 0) remaining -= count
      return count
    }

    override fun close() {
      try {
        source.close()
      } finally {
        try {
          extraCloseable?.close()
        } catch (_: Exception) {
          // Ignorar error al cerrar descriptor
        }
      }
    }
  }

  companion object {
    private const val TAG_AUTH = "Auth"
    private const val APP_HOST = "appassets.local"
    private const val APP_ENTRY_URL = "https://appassets.local/index.html"
    private const val DRIVE_BACKUP_FOLDER = "Saves music's"
    private const val DRIVE_BACKUP_FILENAME = "hownix-respaldo.json"
    private const val DRIVE_LEGACY_BACKUP_FILENAME = "reproductor-musica-respaldo.json"
    private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val USERINFO_PROFILE_SCOPE = "https://www.googleapis.com/auth/userinfo.profile"
    private const val USERINFO_EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"
    private const val NOTIFICATION_CHANNEL_ID = "music_playback_channel"
    private const val INFO_NOTIFICATION_CHANNEL_ID = "hownix_alerts_channel"
    private const val PLAYBACK_NOTIFICATION_ID = 4101
    private const val INFO_NOTIFICATION_ID = 4102
    private const val ACTION_MEDIA_PREV = "com.example.musicplayer.ACTION_PREV"
    private const val ACTION_MEDIA_TOGGLE = "com.example.musicplayer.ACTION_TOGGLE"
    private const val ACTION_MEDIA_NEXT = "com.example.musicplayer.ACTION_NEXT"
    private val SUPPORTED_EXTENSIONS =
      listOf("mp3", "mp4", "m4a", "wav", "ogg", "flac", "aac", "opus", "webm")
  }

  @SuppressLint("SetJavaScriptEnabled")
  @Composable
  private fun MusicPlayerWebHost(
    modifier: Modifier = Modifier,
    onWebViewCreated: (WebView) -> Unit,
    onWebViewDestroyed: () -> Unit,
    createWebViewClient: () -> WebViewClient,
    createWebChromeClient: () -> WebChromeClient,
    jsBridge: AndroidMediaBridge,
  ) {
    val activeWebView = remember { mutableStateOf<WebView?>(null) }

    BackHandler(enabled = activeWebView.value?.canGoBack() == true) {
      activeWebView.value?.goBack()
    }

    DisposableEffect(Unit) {
      onDispose {
        activeWebView.value?.destroy()
        onWebViewDestroyed()
      }
    }

    Box(modifier = modifier) {
      AndroidView(
        modifier = Modifier
          .fillMaxSize()
          .testTag("music_player_webview"),
        factory = { context ->
          WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
              ViewGroup.LayoutParams.MATCH_PARENT,
              ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
              javaScriptEnabled = true
              domStorageEnabled = true
              mediaPlaybackRequiresUserGesture = false
              allowFileAccess = true
              allowContentAccess = true
              useWideViewPort = true
              loadWithOverviewMode = true
              setSupportZoom(false)
              mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            webViewClient = createWebViewClient()
            webChromeClient = createWebChromeClient()
            addJavascriptInterface(jsBridge, "AndroidMediaBridge")
            loadUrl(APP_ENTRY_URL)
            activeWebView.value = this
            onWebViewCreated(this)
          }
        },
      )
    }
  }
}
