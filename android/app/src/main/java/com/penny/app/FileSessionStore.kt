package com.penny.app

import android.content.Context
import android.util.AtomicFile
import com.penny.app.core.SessionStore
import com.penny.app.core.StoredSession
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Backend slice B2: the signed-in session (JWT + uid/email/claims) in the
 * app's private `noBackupFilesDir`. The manifest has allowBackup="true", and
 * SharedPreferences would ride along in cloud backups, carrying a live token
 * to another device; this directory is never backed up. A missing or
 * corrupt file reads as signed out.
 */
class FileSessionStore(context: Context) : SessionStore {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "penny_session.json"))

    @Synchronized
    override fun read(): StoredSession? = try {
        Json.decodeFromString(StoredSession.serializer(), file.readFully().decodeToString())
    } catch (e: Exception) {
        null
    }

    @Synchronized
    override fun write(session: StoredSession?) {
        if (session == null) {
            file.delete()
            return
        }
        val out = file.startWrite()
        try {
            out.write(Json.encodeToString(StoredSession.serializer(), session).encodeToByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
        }
    }
}
