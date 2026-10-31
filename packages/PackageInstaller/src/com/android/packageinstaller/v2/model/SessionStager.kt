/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.packageinstaller.v2.model

import android.content.Context
import android.content.pm.PackageInstaller
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.android.packageinstaller.common.PackageBundleHelper
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SessionStager internal constructor(
    private val context: Context,
    private val uri: Uri,
    private val mimeType: String?,
    private val stagedSessionId: Int
) {

    companion object {
        private val LOG_TAG = SessionStager::class.java.simpleName
    }

    private val _progress = MutableLiveData(0)
    val progress: LiveData<Int>
        get() = _progress

    @Volatile
    var isRunning = false

    internal suspend fun execute(): SessionStagingResult = withContext(Dispatchers.IO) {
        isRunning = true
        val packageInstaller = context.packageManager.packageInstaller
        var obbPayload: StagedObbPayload? = null
        try {
            packageInstaller.openSession(stagedSessionId).use { session ->
                val stagingResult = if (
                    PackageArchiveStager.isArchiveUri(context, uri) &&
                        !PackageBundleHelper.isBundleMimeType(mimeType)
                ) {
                    stageArchive(session).also { obbPayload = it.obbPayload }
                } else {
                    val bundleResult = PackageBundleHelper.stageUriIntoSession(
                        context = context,
                        uri = uri,
                        mimeType = mimeType,
                        session = session,
                        cancelCheck = { isRunning },
                        progressCallback = { value -> _progress.postValue(value) },
                    )
                    val sessionInfo = if (bundleResult.success) {
                        packageInstaller.getSessionInfo(stagedSessionId)
                    } else {
                        null
                    }
                    val sessionReady = sessionInfo != null && sessionInfo.isActive &&
                        sessionInfo.resolvedBaseApkPath != null
                    SessionStagingResult(
                        staged = sessionReady,
                        hasObb = sessionReady && bundleResult.hasObb,
                        obbSizeBytes = if (sessionReady) bundleResult.obbSizeBytes else 0L,
                    )
                }
                if (!stagingResult.staged) {
                    obbPayload?.cleanup()
                    obbPayload = null
                }
                stagingResult
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Error staging package from content URI", e)
            obbPayload?.cleanup()
            SessionStagingResult(false)
        }
    }

    private suspend fun stageArchive(
        session: PackageInstaller.Session,
    ): SessionStagingResult {
        session.setStagingProgress(0f)
        val sizeBytes = getContentSizeBytes()
        publishProgress(if (sizeBytes > 0) 0 else -1)
        val archiveResult = context.contentResolver.openInputStream(uri).use { input ->
            if (input == null) {
                null
            } else {
                PackageArchiveStager(context).stage(input, session) { isRunning }
            }
        } ?: return SessionStagingResult(false)

        if (!archiveResult.staged || !isRunning) {
            archiveResult.obbPayload?.cleanup()
            return SessionStagingResult(false)
        }

        val sessionInfo = context.packageManager.packageInstaller.getSessionInfo(stagedSessionId)
        val sessionReady = sessionInfo != null && sessionInfo.isActive &&
            sessionInfo.resolvedBaseApkPath != null
        if (!sessionReady) archiveResult.obbPayload?.cleanup()
        return SessionStagingResult(
            staged = sessionReady,
            obbPayload = archiveResult.obbPayload.takeIf { sessionReady },
        )
    }

    fun cancel() {
        isRunning = false
    }

    private fun getContentSizeBytes(): Long {
        return try {
            context.contentResolver
                .openAssetFileDescriptor(uri, "r")
                .use { afd -> afd?.length ?: AssetFileDescriptor.UNKNOWN_LENGTH }
        } catch (e: IOException) {
            Log.w(LOG_TAG, "Failed to open asset file descriptor", e)
            AssetFileDescriptor.UNKNOWN_LENGTH
        }
    }

    private suspend fun publishProgress(progressValue: Int) = withContext(Dispatchers.Main) {
        _progress.value = progressValue
    }
}

internal data class SessionStagingResult(
    val staged: Boolean,
    val obbPayload: StagedObbPayload? = null,
    val hasObb: Boolean = false,
    val obbSizeBytes: Long = 0L,
)
