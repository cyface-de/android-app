/*
 * Copyright 2024 Cyface GmbH
 *
 * This file is part of the Cyface App for Android.
 *
 * The Cyface App for Android is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The Cyface App for Android is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with the Cyface App for Android. If not, see <http://www.gnu.org/licenses/>.
 */
package de.cyface.app.digural.upload

import android.content.Context
import android.util.Log
import com.thegrizzlylabs.sardineandroid.Sardine
import com.thegrizzlylabs.sardineandroid.impl.OkHttpSardine
import com.thegrizzlylabs.sardineandroid.impl.SardineException
import de.cyface.app.digural.MainActivity.Companion.TAG
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import de.cyface.camera_service.foreground.AnnotationsWriter
import de.cyface.camera_service.foreground.NoAnnotationsFound
import de.cyface.model.Json
import de.cyface.model.Json.JsonObject
import de.cyface.persistence.dao.AttachmentDao
import de.cyface.persistence.repository.MeasurementRepository
import de.cyface.synchronization.NoLocationData
import de.cyface.synchronization.SyncAdapter.Companion.fileNamePrefix
import de.cyface.uploader.Result
import de.cyface.uploader.UploadProgressListener
import de.cyface.uploader.Uploader
import de.cyface.uploader.exception.AccountNotActivated
import de.cyface.uploader.exception.BadRequestException
import de.cyface.uploader.exception.ConflictException
import de.cyface.uploader.exception.EntityNotParsableException
import de.cyface.uploader.exception.ForbiddenException
import de.cyface.uploader.exception.InternalServerErrorException
import de.cyface.uploader.exception.NetworkUnavailableException
import de.cyface.uploader.exception.ServerUnavailableException
import de.cyface.uploader.exception.SynchronisationException
import de.cyface.uploader.exception.SynchronizationInterruptedException
import de.cyface.uploader.exception.TooManyRequestsException
import de.cyface.uploader.exception.UnauthorizedException
import de.cyface.uploader.exception.UnexpectedResponseCode
import de.cyface.uploader.exception.UploadFailed
import de.cyface.uploader.exception.UploadSessionExpired
import de.cyface.uploader.model.Attachment
import de.cyface.uploader.model.Measurement
import de.cyface.uploader.model.Uploadable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException

/**
 * Implementation of the [Uploader].
 *
 * To use this interface just call [WebdavUploader.uploadMeasurement] or [WebdavUploader.uploadAttachment].
 *
 * @author Armin Schnabel
 * @property apiEndpoint An API endpoint running a Webdav data collector service, like `https://some.url/api/v3`
 * @property baseFolder The folder below the user's WebDAV root to upload
 * into, e.g. `digural-upload` or `a/b`. Missing folders are created.
 */
class WebdavUploader(
    private val apiEndpoint: String,
    private val deviceId: String,
    private val login: String,
    password: String,
    private val attachmentDao: AttachmentDao?,
    private val measurementRepository: MeasurementRepository?,
    private val context: Context,
    private val baseFolder: String,
) : Uploader {

    /**
     * The URLs of [baseFolder] and its parent folders, outermost first.
     */
    private val baseDirectories =
        baseDirectories(apiEndpoint, login, baseFolder)

    /**
     * OkHttpClient tuned for image-heavy WebDAV uploads.
     *
     * Defaults for OkHttp are `connect=10s, read=10s, write=10s` which is too tight for a
     * multi-MB PUT over slow depot wifi - a single congested upload slot can throw
     * `SocketTimeoutException` and abort an attachment that would otherwise have finished.
     * The values here are a pragmatic upper bound:
     *
     * - `connectTimeout = 30s`: DNS + TCP + TLS handshake on slow links.
     * - `readTimeout = 60s`: time without any response bytes. Nextcloud can stall briefly on
     *   server-side MKCOL / PROPFIND lookups.
     * - `writeTimeout = 120s`: time without the body making progress. An attachment PUT of
     *   ~2 MB on 100 kbit/s of usable bandwidth needs ~160s to complete; this keeps slow
     *   but-progressing uploads alive without hiding a truly wedged socket forever.
     * - `retryOnConnectionFailure = true`: OkHttp default, kept explicit for clarity.
     *
     * Note: sardine-android 0.9's `setCredentials(user, pass, boolean)` does
     * `client.newBuilder().addInterceptor(PreemptiveAuthInterceptor(...)).build()` which
     * preserves everything else, so our timeouts survive the credentials rebuild.
     *
     * HTTP/2 is not currently usable against scadsai's Nextcloud (server ALPN advertises
     * only `http/1.1`). Left as-is; OkHttp will auto-upgrade if the server ever enables h2.
     */
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val sardine = OkHttpSardine(httpClient)

    /**
     * Serializes the `ensureDirectoriesExist` setup across parallel attachment uploads.
     * Without this lock, N parallel threads on a brand-new measurement all see the target
     * directory as missing, all issue MKCOL, and all but the first receive HTTP 405
     * "Method Not Allowed", aborting their uploads.
     */
    private val directorySetupLock = Any()

    /** `measurementId`s for which the attachment directory chain has been verified/created. */
    private val attachmentDirsReady = ConcurrentHashMap.newKeySet<Long>()

    /** `measurementId`s for which the measurement directory chain has been verified/created. */
    private val measurementDirsReady = ConcurrentHashMap.newKeySet<Long>()

    init {
        require(apiEndpoint.isNotEmpty())
        require(deviceId.isNotEmpty())
        require(login.isNotEmpty())
        require(password.isNotEmpty())
        // `isPreemptive = true`: send the Authorization header on the first request instead of
        // waiting for a 401 challenge. Halves the number of TCP round-trips during sync, which
        // dominates upload time on latency-bound wifi.
        sardine.setCredentials(login, password, true)
    }

    @Suppress("unused", "CyclomaticComplexMethod", "LongMethod") // Part of the API
    override fun uploadMeasurement(
        jwtToken: String,
        uploadable: Measurement,
        file: File,
        progressListener: UploadProgressListener
    ): Result {
        if (uploadable.timestamp() === null) {
            Log.i(TAG, "Skipping measurement upload without location: ${uploadable.identifier}")
            return Result.UPLOAD_SKIPPED
        }
        // Create here to support resume and as capturing.stop.finished is unreliable [LEIP-327]
        runBlocking(Dispatchers.IO) {
            try {
                AnnotationsWriter(
                    measurementId = uploadable.measurementId(),
                    attachmentDao = attachmentDao!!,
                    measurementRepository = measurementRepository!!,
                ).mergeJsonAndWriteToFile(context)
            } catch (e: NoAnnotationsFound) {
                Log.w(TAG, "Skip merging annotations.json, no annotations found", e)
            }
        }

        val endpoint = URL(imuDirectory(uploadable))
        val result = uploadFile(uploadable, file, MEASUREMENT_FILE_FILENAME, endpoint)
        if (result != Result.UPLOAD_FAILED) {
            progressListener.updatedProgress(1.0f) // the whole file is uploaded
        }
        return result
    }

    override fun uploadAttachment(
        jwtToken: String,
        uploadable: Attachment,
        file: File,
        fileName: String,
        progressListener: UploadProgressListener
    ): Result {
        if (uploadable.timestamp() === null) {
            Log.i(TAG, "Skipping attachment upload without location: ${uploadable.identifier}")
            return Result.UPLOAD_SKIPPED
        }
        val endpoint = attachmentsEndpoint(uploadable)
        val result = uploadFile(uploadable, file, fileName, endpoint)
        if (result != Result.UPLOAD_FAILED) {
            progressListener.updatedProgress(1.0f) // the whole file is uploaded
        }
        return result
    }

    override fun measurementsEndpoint(uploadable: Uploadable): URL {
        try {
            return URL(imuDirectory(uploadable))
        } catch (e: Exception) {
            throw UploadFailed(e)
        }
    }

    override fun attachmentsEndpoint(uploadable: Uploadable): URL {
        try {
            @Suppress("SpellCheckingInspection")
            // For Webdav we use another directory structure than in the Collector API, here we use:
            // /files/<login>/<baseFolder>/<YYYY>_<MM>_<DD>/
            //   <deviceId>_<measurementId>/imgs
            // But the API uses /measurements/<deviceId>/<measurementId>/attachments
            return URL(imagesDirectory(uploadable))
        } catch (e: Exception) {
            throw UploadFailed(e)
        }
    }

    override fun onUploadFinished(uploadable: Uploadable) {
        val completionFilePath = "${deviceMeasurementDirectory(uploadable)}/upload-completed"
        if (!sardine.exists(completionFilePath)) {
            sardine.put(completionFilePath, ByteArray(0))
        }
        Log.d(TAG, "created: $completionFilePath")
    }

    private fun imuDirectory(uploadable: Uploadable): String {
        return sensorDirectory(uploadable) + "/imu"
    }

    private fun sensorDirectory(uploadable: Uploadable): String {
        return deviceMeasurementDirectory(uploadable) + "/sensor"
    }

    private fun imagesDirectory(uploadable: Uploadable): String {
        @Suppress("SpellCheckingInspection")
        return deviceMeasurementDirectory(uploadable) + "/imgs"
    }

    private fun deviceMeasurementDirectory(uploadable: Uploadable): String {
        return dateDirectory(uploadable) + "/${deviceId}_${uploadable.measurementId()}"
    }

    private fun dateDirectory(uploadable: Uploadable): String {
        val timestamp = uploadable.timestamp()
        if (timestamp === null) {
            Log.i(TAG, "Skip attachment upload w/o location for measurement: $uploadable")
            throw NoLocationData("Skip upload as upload dir required date from missing location data")
        }
        val date = Instant.ofEpochMilli(timestamp)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .format(DateTimeFormatter.ofPattern("yyyy_MM_dd"))

        // The same user is used on all devices, so no user id is stored in the path.
        return "${baseDirectories.last()}/$date"
    }

    @Throws(UploadFailed::class)
    private fun uploadFile(
        uploadable: Uploadable,
        file: File,
        fileName: String,
        endpoint: URL,
    ): Result {
        return try {
            // TODO: the sardine library has PRs which support input streams but they are not merged
            // also, the connections are not closed, same with the PRs (not merged for 5+ years)
            //FileInputStream(file).use { fis ->
            //val bufferedInputStream = BufferedInputStream(fis)

            // Note: No client-side size cap. Sardine streams the file from disk via OkHttp's
            // request body, so multi-GB uploads don't buffer in memory. The 100 MB cap
            // previously here was copy-pasted from the Cyface Collector flow (DAT-730, where
            // chunks couldn't be merged server-side) and did not apply to WebDAV. It caused
            // silent data loss for recordings longer than ~11 hours.

            // ** attention ** It's normal to see the log info:
            // `Authenticating for response: Response{protocol=http/1.1, code=401, message=Unauthorized,`

            // Skip uploads without startLocation as this is needed for the upload folder name


            val isMeasurementUpload = fileName == MEASUREMENT_FILE_FILENAME
            ensureDirectoriesExist(isMeasurementUpload, uploadable)

            // File uploads
            val uploadDir = endpoint.toExternalForm()
            if (isMeasurementUpload) {
                // Meta file
                val metaDataUri = "$uploadDir/metadata.json"
                if (!sardine.exists(metaDataUri)) {
                    Log.d(TAG, "Upload meta data to $metaDataUri ...")
                    val metaDataMap = uploadable.toMap()
                    val metaDataJson = JsonObject.Builder()
                    metaDataMap.keys.forEach {
                        metaDataJson.add(Json.jsonKeyValue(it, metaDataMap.getValue(it)))
                    }
                    sardine.put(metaDataUri, metaDataJson.build().stringValue.toByteArray())
                }

                // Measurement file
                val measurementUri = "$uploadDir/$fileName"
                if (!sardine.exists(measurementUri)) {
                    Log.d(TAG, "Upload measurement: $fileName ...")
                    sardine.put(measurementUri, file, "application/octet-stream")
                }
            } else {
                // Attachment file
                //
                // Regarding `data.json` file: [LEIP-283]
                // All required information is already contained in other uploaded log files.
                // We anyhow do not have all information available which is required in the
                // `data.json`, e.g. `yaw/pitch/roll` or geometry of the image (this info is not
                // easily available during upload as the upload happens in multiple parts and the
                // geometry of the image are only in the image EXIF header, but during measurement
                // upload we only have the geometry of the track available. Thus, this would require
                // significant refactoring.
                // Thus, the whole `data.json` file should be created during post-processing.
                //
                // Regarding `${recId}_{l,m,r,p}.txt` files: [LEIP-282]
                // We currently create an `annotations.json` file in the COCO format which contains
                // all annotations of all images instead of one YOLO `txt` file per image.
                // - advantage: significant less upload request to next cloud (~50%)
                // - we can create the `txt` files per image in post-processing like other meta files
                // - all required information is available in the COCO `json file:
                //   rectId.txt = attachment-id → images.id
                //   recognized object → COCO-class-Id → convert to Digural class ID
                //   recognized bounding box → not normalized, but image width/height is available
                //   confidence-score → in COCO-JSON per object for each image
                //   image name → [timestamp].jpg (not required in the txt format as of now)
                // - as the `txt` files are created in post-processing, all log files can also be
                //   uploaded into `img` or another directory.

                val diguralFileName = fileName.removePrefix(
                    fileNamePrefix(uploadable.deviceId(), uploadable.measurementId())
                )
                val attachmentUri = "$uploadDir/$diguralFileName"
                // No pre-upload exists() check: a redundant HEAD per attachment doubles
                // round-trips in the hot path. Per-attachment idempotency is tracked in
                // AttachmentDao (SAVED -> SYNCED). Overwrite via PUT does not seem to be
                // allowed on the Digural WebDAV, so on 403 we check existence and treat as
                // successful to avoid an ever-growing list of retries on each sync cycle.
                Log.d(TAG, "Upload attachment: $diguralFileName ...")
                try {
                    sardine.put(attachmentUri, file, "application/octet-stream")
                } catch (e: SardineException) {
                    if (e.statusCode == 403 && sardine.exists(attachmentUri)) {
                        Log.i(TAG, "Attachment already exists on server, marking as synced: $diguralFileName")
                    } else {
                        throw e
                    }
                }
            }
            de.cyface.uploader.Result.UPLOAD_SUCCESSFUL
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            handleUploadException(e)
        }
    }

    /**
     * Check and create directories for upload if they don't exist.
     *
     * Thread-safe: parallel attachment uploads (see `ATTACHMENT_UPLOAD_PARALLELISM` in
     * SyncAdapter) would otherwise race on the WebDAV `MKCOL` call for a brand-new
     * measurement, with the losing threads receiving HTTP 405 "Method Not Allowed" and
     * failing the upload. We serialize on [directorySetupLock] and cache per-measurement
     * "directories ready" state so only the first attachment of a measurement pays the
     * setup cost.
     */
    private fun ensureDirectoriesExist(isMeasurementUpload: Boolean, uploadable: Uploadable) {
        val measurementId = uploadable.measurementId()
        val cache = if (isMeasurementUpload) measurementDirsReady else attachmentDirsReady
        if (measurementId in cache) return

        synchronized(directorySetupLock) {
            if (measurementId in cache) return

            val isAttachmentUpload = !isMeasurementUpload
            val imagesDir = imagesDirectory(uploadable)
            val imuDir = imuDirectory(uploadable)
            if (isAttachmentUpload && !sardine.exists(imagesDir)) {
                // Attachment Upload
                ensureDeviceMeasurementDirectoryExists(uploadable)
                Log.d(TAG, "Creating directory: $imagesDir")
                sardine.createDirectory(imagesDir)
            } else if (isMeasurementUpload && !sardine.exists(imuDir)) {
                // Measurement Upload
                ensureDeviceMeasurementDirectoryExists(uploadable)
                ensureDirectoryExists(sardine, sensorDirectory(uploadable))
                Log.d(TAG, "Creating directory: $imuDir")
                sardine.createDirectory(imuDir)
            }

            cache.add(measurementId)
        }
    }

    /**
     * Function to check and create measurement directory if it doesn't exist.
     *
     * This directory contains the measurement files and the attachments folder.
     */
    private fun ensureDeviceMeasurementDirectoryExists(uploadable: Uploadable) {
        if (!sardine.exists(deviceMeasurementDirectory(uploadable))) {
            baseDirectories.forEach { ensureDirectoryExists(sardine, it) }
            ensureDirectoryExists(sardine, dateDirectory(uploadable))
            ensureDirectoryExists(sardine, deviceMeasurementDirectory(uploadable))
        }
    }

    /**
     * Function to check and create directory if it doesn't exist
     */
    private fun ensureDirectoryExists(sardine: Sardine, directory: String) {
        if (!sardine.exists(directory)) {
            Log.d(TAG, "Creating directory: $directory")
            sardine.createDirectory(directory)
        }
    }


    /**
     * Handles exceptions thrown during upload.
     *
     * We wrap errors with [UploadFailed] so that the caller can handle this without crashing.
     * This way the SDK's `SyncPerformer` can determine if the sync should be repeated.
     */
    @Suppress("ComplexMethod")
    private fun handleUploadException(exception: Exception): Nothing {
        // TODO: This is the handler code from the Cyface Collector
        // We leave this for now until we see actual exceptions being thrown by webdav/sardine

        fun handleIOException(e: IOException): Nothing {
            Log.w(TAG, "Caught IOException: ${e.message}")
            // Unstable Wi-Fi connection [DAT-742]. transmission stream ended too early, likely because the sync
            // thread was interrupted (sync canceled). Try again later.
            if (e.message?.contains("unexpected end of stream") == true) {
                throw SynchronizationInterruptedException("Upload interrupted", e)
            }
            // IOException while reading the response. Try again later.
            throw UploadFailed(SynchronisationException(e))
        }

        fun handleSSLException(e: SSLException): Nothing {
            Log.w(TAG, "Caught SSLException: ${e.message}")
            // Thrown by OkHttp when the network is no longer available [DAT-740]. Try again later.
            if (e.message?.contains("I/O error during system call, Broken pipe") == true) {
                throw UploadFailed(NetworkUnavailableException("Network became unavailable during upload."))
            }
            throw UploadFailed(SynchronisationException(e))
        }

        when (exception) {
            // Crash unexpected errors hard
            is MalformedURLException -> error(exception)

            // Soft caught errors

            // Happened on emulator when endpoint is local network instead of 10.0.2.2 [DAT-727]
            // Server not reachable. Try again later.
            is SocketTimeoutException -> throw UploadFailed(ServerUnavailableException(exception))
            is SSLException -> handleSSLException(exception)
            is InterruptedIOException -> {
                Log.w(TAG, "Caught InterruptedIOException: ${exception.message}")
                // Request interrupted [DAT-741]. Try again later.
                if (exception.message?.contains("thread interrupted") == true) {
                    throw UploadFailed(
                        NetworkUnavailableException(
                            "Network interrupted during upload",
                            exception
                        )
                    )
                }
                // InterruptedIOException while reading the response. Try again later.
                throw UploadFailed(SynchronisationException(exception))
            }

            is IOException -> handleIOException(exception)
            // `HTTP_BAD_REQUEST` (400).
            is BadRequestException -> throw UploadFailed(exception)
            // `HTTP_UNAUTHORIZED` (401).
            is UnauthorizedException -> throw UploadFailed(exception)
            // `HTTP_FORBIDDEN` (403). Seems to happen when server is unavailable. Handle in caller.
            is ForbiddenException -> throw UploadFailed(exception)
            // `HTTP_CONFLICT` (409). Already uploaded. Handle in caller (e.g. mark as synced).
            is ConflictException -> throw UploadFailed(exception)
            // `HTTP_ENTITY_NOT_PROCESSABLE` (422).
            is EntityNotParsableException -> throw UploadFailed(exception)
            // `HTTP_INTERNAL_ERROR` (500).
            is InternalServerErrorException -> throw UploadFailed(exception)
            // `HTTP_TOO_MANY_REQUESTS` (429). Try again later.
            is TooManyRequestsException -> throw UploadFailed(exception)
            // IOException while reading the response. Try again later.
            is SynchronisationException -> throw UploadFailed(exception)
            // `HTTP_NOT_FOUND` (404). Try again.
            is UploadSessionExpired -> throw UploadFailed(exception)
            // Unexpected response code. Should be reported to the server admin.
            is UnexpectedResponseCode -> throw UploadFailed(exception)
            // `PRECONDITION_REQUIRED` (428). Shouldn't happen during upload, report to server admin.
            is AccountNotActivated -> throw UploadFailed(exception)
            // This is not yet thrown as a specific exception.
            // Network without internet connection. Try again later.
            // is HostUnresolvable -> throw LoginFailed(e)

            else -> throw UploadFailed(SynchronisationException(exception))
        }
    }

    companion object {
        @Suppress("SpellCheckingInspection")
        private const val MEASUREMENT_FILE_FILENAME = "measurement.ccyf"

        /**
         * The allowed folder names of the base folder, as they go into URLs
         * unencoded.
         */
        private val SEGMENT_PATTERN = Regex("[A-Za-z0-9._-]+")

        /**
         * Adds a trailing slash to the server URL or leaves an existing trailing slash untouched.
         *
         * @param url The url to format.
         * @return The server URL with a trailing slash.
         */
        fun returnUrlWithTrailingSlash(url: String): String {
            return if (url.endsWith("/")) {
                url
            } else {
                "$url/"
            }
        }

        /**
         * Returns the URLs of the base folder and of each parent folder below
         * the user's root, outermost first.
         *
         * @param apiEndpoint The WebDAV endpoint, e.g.
         * `https://some.url/remote.php/dav`.
         * @param login The user ID in the WebDAV path.
         * @param baseFolder The folder, e.g. `digural-upload` or `a/b`.
         * Leading, trailing and duplicate slashes and spaces around them
         * are ignored. Folder names may contain only `A-Z`, `a-z`, `0-9`,
         * `.`, `_` and `-`, and must not be `.` or `..`.
         * @return The folder URLs without trailing slash.
         */
        fun baseDirectories(
            apiEndpoint: String,
            login: String,
            baseFolder: String,
        ): List<String> {
            val segments = baseFolder.split("/")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            require(segments.isNotEmpty()) { "Empty WebDAV base folder" }
            segments.forEach {
                val valid = SEGMENT_PATTERN.matches(it) &&
                    it != "." && it != ".."
                require(valid) {
                    "Invalid WebDAV base folder name: $it"
                }
            }
            val userRoot =
                returnUrlWithTrailingSlash(apiEndpoint) + "files/$login"
            return segments.runningFold(userRoot) { parent, segment ->
                "$parent/$segment"
            }.drop(1)
        }
    }
}
