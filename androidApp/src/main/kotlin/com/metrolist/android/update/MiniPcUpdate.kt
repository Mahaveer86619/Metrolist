package com.metrolist.android.update

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.metrolist.android.BuildConfig
import com.metrolist.android.MainActivity
import com.metrolist.android.R
import com.metrolist.shared.network.sharedOkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Client for the self-hosted update service that rebases this fork onto new upstream releases and builds the APK. */
object MiniPcUpdate {
    data class Status(
        val currentTag: String?,
        val latestTag: String?,
        val latestName: String?,
        val notes: String,
        val updateAvailable: Boolean,
        val jobStatus: String?,
        val jobPhase: String?,
        val jobTag: String?,
        val jobReport: String?,
        val jobLogTail: List<String>,
        val buildTag: String?,
        val buildReport: String?,
        val buildSize: Long,
    ) {
        val running: Boolean get() = jobStatus == "running"
        val failed: Boolean get() = jobStatus == "failed" && jobTag == latestTag
        val ready: Boolean get() = buildTag != null && buildTag == latestTag
        val isNewerThanInstalled: Boolean get() = latestTag != null && latestTag != BuildConfig.UPSTREAM_TAG
        val visible: Boolean get() = isNewerThanInstalled && (updateAvailable || ready || running)
    }

    val enabled: Boolean get() = BuildConfig.MINIPC_UPDATE_URL.isNotBlank()

    private val client = sharedOkHttpClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(0, TimeUnit.MILLISECONDS).build()
    private val mutableStatus = MutableStateFlow<Status?>(null)
    private val mutableError = MutableStateFlow<String?>(null)
    private val mutableDownload = MutableStateFlow<Int?>(null)
    private val installMutex = Mutex()

    val status: StateFlow<Status?> = mutableStatus.asStateFlow()
    val error: StateFlow<String?> = mutableError.asStateFlow()

    /** 0..100 while the APK downloads, null otherwise. */
    val downloadProgress: StateFlow<Int?> = mutableDownload.asStateFlow()

    private fun request(
        path: String,
        post: Boolean = false,
    ) = Request
        .Builder()
        .url(BuildConfig.MINIPC_UPDATE_URL.trimEnd('/') + path)
        .header("Authorization", "Bearer ${BuildConfig.MINIPC_UPDATE_TOKEN}")
        .apply { if (post) post(ByteArray(0).toRequestBody()) }
        .build()

    suspend fun refresh(): Status? =
        withContext(Dispatchers.IO) {
            if (!enabled) return@withContext null
            runCatching {
                client.newCall(request("/api/status")).execute().use { response ->
                    check(response.isSuccessful) { "Update server returned ${response.code}" }
                    parse(JSONObject(checkNotNull(response.body).string()))
                }
            }.onSuccess {
                mutableStatus.value = it
                mutableError.value = null
            }.onFailure {
                mutableError.value = "Mini PC unreachable"
            }.getOrNull()
        }

    /** Asks the service to rebase and build. A 409 means a job is already running, which is fine. */
    suspend fun startUpdate() {
        withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(request("/api/update", post = true)).execute().use { response ->
                    check(response.isSuccessful || response.code == 409) { "Update server returned ${response.code}" }
                }
            }.onFailure { mutableError.value = "Could not start the update" }
        }
        refresh()
    }

    /** Downloads the built APK with the auth header and installs it through the app's PackageInstaller flow. */
    suspend fun downloadAndInstall(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            installMutex.withLock {
                val current = mutableStatus.value ?: return@withLock false
                val tag = current.buildTag ?: return@withLock false
                runCatching {
                    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                    dir.listFiles()?.forEach(File::delete)
                    val file = File(dir, "Metrolist-minipc.apk")
                    mutableDownload.value = 0
                    client.newCall(request("/apk/latest.apk")).execute().use { response ->
                        check(response.isSuccessful) { "Download returned ${response.code}" }
                        val body = checkNotNull(response.body)
                        val total = body.contentLength().takeIf { it > 0 } ?: current.buildSize
                        var done = 0L
                        body.byteStream().use { input ->
                            file.outputStream().buffered().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                    done += count
                                    if (total > 0) mutableDownload.value = ((done * 100) / total).toInt().coerceIn(0, 100)
                                }
                            }
                        }
                    }
                    val release =
                        GitHubRelease(
                            tagName = tag,
                            name = current.latestName,
                            body = current.notes,
                            htmlUrl = "",
                        )
                    check(AppUpdateManager.install(context, AppUpdateState.Downloaded(release, file))) { "Install failed" }
                    mutableError.value = null
                }.onFailure {
                    mutableError.value = "Download or install failed: ${it.message}"
                }.isSuccess.also { mutableDownload.value = null }
            }
        }

    /** Refreshes the status and posts an "update available / ready" notification once per tag and stage. */
    suspend fun poll(
        context: Context,
        notify: Boolean,
    ) {
        val s = refresh() ?: return
        if (!notify || !s.visible || s.running) return
        val stage = if (s.ready) "ready" else "available"
        val key = "${s.latestTag}:$stage"
        val prefs = context.getSharedPreferences("minipc_update", Context.MODE_PRIVATE)
        if (prefs.getString("notified", null) == key) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val intent =
            Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_UPDATES
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val pending =
            PendingIntent.getActivity(context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val name = s.latestName?.takeIf { it.isNotBlank() } ?: s.latestTag
        val notification =
            NotificationCompat
                .Builder(context, AppUpdateManager.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(if (s.ready) "Your Metrolist update is ready" else "Metrolist $name is available")
                .setContentText(if (s.ready) "Open Updates to install $name." else "Open Updates to build it on your mini PC.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        prefs.edit().putString("notified", key).apply()
    }

    private fun parse(j: JSONObject): Status {
        val latest = j.optJSONObject("latest")
        val job = j.optJSONObject("job")
        val build = j.optJSONObject("build")
        val log = job?.optJSONArray("log")
        return Status(
            currentTag = j.optJSONObject("current")?.optString("tag")?.takeIf { it.isNotBlank() && it != "null" },
            latestTag = latest?.optString("tag")?.takeIf { it.isNotBlank() },
            latestName = latest?.optString("name")?.takeIf { it.isNotBlank() },
            notes = latest?.optString("notes").orEmpty(),
            updateAvailable = j.optBoolean("updateAvailable"),
            jobStatus = job?.optString("status"),
            jobPhase = job?.optString("phase"),
            jobTag = job?.optString("tag"),
            jobReport = job?.optString("report")?.takeIf { it.isNotBlank() },
            jobLogTail = (0 until (log?.length() ?: 0)).map { log!!.optString(it) }.filter { it.isNotBlank() }.takeLast(8),
            buildTag = build?.optString("tag")?.takeIf { it.isNotBlank() },
            buildReport = build?.optString("report")?.takeIf { it.isNotBlank() },
            buildSize = build?.optLong("size") ?: 0L,
        )
    }

    private const val NOTIFICATION_ID = 1401
}
