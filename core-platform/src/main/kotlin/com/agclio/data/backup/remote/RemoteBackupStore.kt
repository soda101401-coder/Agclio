package com.agclio.data.backup.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

enum class RemoteBackupProvider {
    S3,
    WEBDAV,
    GOOGLE_DRIVE,
}

data class RemoteBackupProfile(
    val provider: RemoteBackupProvider = RemoteBackupProvider.S3,
    val endpoint: String = "",
    val bucket: String = "",
    val region: String = "auto",
    val directory: String = "agclio-backups",
    val usernameOrAccessKey: String = "",
    val passwordOrSecretKey: String = "",
    val sessionToken: String = "",
    val pathStyle: Boolean = true,
) {
    fun isConfigured(): Boolean = when (provider) {
        RemoteBackupProvider.S3 ->
            endpoint.isNotBlank() && bucket.isNotBlank() &&
                usernameOrAccessKey.isNotBlank() && passwordOrSecretKey.isNotBlank()
        RemoteBackupProvider.WEBDAV ->
            endpoint.isNotBlank() && usernameOrAccessKey.isNotBlank() && passwordOrSecretKey.isNotBlank()
        RemoteBackupProvider.GOOGLE_DRIVE ->
            usernameOrAccessKey.isNotBlank() && sessionToken.isNotBlank()
    }

    fun toStorage(): BackupRemoteStorage = when (provider) {
        RemoteBackupProvider.S3 -> S3BackupStorage(
            S3BackupConfig(
                endpoint = endpoint,
                bucket = bucket,
                region = region.ifBlank { "auto" },
                prefix = directory,
                accessKey = usernameOrAccessKey,
                secretKey = passwordOrSecretKey,
                sessionToken = sessionToken.takeIf { it.isNotBlank() },
                pathStyle = pathStyle,
            )
        )
        RemoteBackupProvider.WEBDAV -> WebDavBackupStorage(
            WebDavBackupConfig(
                baseUrl = endpoint,
                directory = directory,
                username = usernameOrAccessKey,
                password = passwordOrSecretKey,
            )
        )
        RemoteBackupProvider.GOOGLE_DRIVE -> GoogleDriveBackupStorage(
            GoogleDriveBackupConfig(
                clientId = usernameOrAccessKey,
                clientSecret = passwordOrSecretKey,
                refreshToken = sessionToken,
                folderName = directory.ifBlank { "Agclio" },
            )
        )
    }
}

/**
 * AndroidKeyStore AES-256-GCM encrypted persistence for remote S3/WebDAV backup target
 * credentials (`noBackupFilesDir/remote-backup-profile.json`, `0600` atomic write).
 *
 * Intentionally NEVER stores the user's backup encryption passphrase.
 */
object RemoteBackupStore {
    private const val KEY_ALIAS = "agclio-remote-backup-v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val FILE_NAME = "remote-backup-profile.json"
    private const val AAD_LABEL = "agclio-remote-backup-profile-v1"

    @Synchronized
    fun load(context: Context): RemoteBackupProfile? {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        if (!file.exists()) return null
        return runCatching {
            val raw = JSONObject(file.readText(Charsets.UTF_8))
            val iv = Base64.decode(raw.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(raw.getString("ct"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            cipher.updateAAD(AAD_LABEL.toByteArray(Charsets.UTF_8))
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            decodeProfile(JSONObject(plain))
        }.getOrNull()
    }

    @Synchronized
    fun save(context: Context, profile: RemoteBackupProfile) {
        val plain = encodeProfile(profile).toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(AAD_LABEL.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plain)
        val envelope = JSONObject().apply {
            put("v", 1)
            put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        }
        val target = File(context.noBackupFilesDir, FILE_NAME)
        val tmp = File(context.noBackupFilesDir, "$FILE_NAME.tmp")
        tmp.writeText(envelope.toString(), Charsets.UTF_8)
        runCatching { Os.chmod(tmp.path, 0b110_000_000) }
        if (!tmp.renameTo(target)) {
            target.writeText(envelope.toString(), Charsets.UTF_8)
            tmp.delete()
        }
        runCatching { Os.chmod(target.path, 0b110_000_000) }
    }

    @Synchronized
    fun clear(context: Context) {
        File(context.noBackupFilesDir, FILE_NAME).delete()
    }

    fun uploadEncrypted(
        storage: BackupRemoteStorage,
        sourceArchive: File,
        remoteName: String,
        passphrase: CharArray,
        scratchDir: File,
    ): Result<String> = runCatching {
        RemoteBackupFiles.requireBasename(remoteName)
        scratchDir.mkdirs()
        val encrypted = File.createTempFile("upload-", ".agclbk", scratchDir)
        try {
            BackupCrypto.encryptFile(sourceArchive, encrypted, passphrase)
            val finalName = if (RemoteBackupFiles.expectsEncryption(remoteName)) remoteName else "$remoteName.agclbk"
            storage.upload(finalName, encrypted).getOrThrow()
            finalName
        } finally {
            encrypted.delete()
        }
    }

    fun downloadAndDecrypt(
        storage: BackupRemoteStorage,
        remoteName: String,
        targetArchive: File,
        passphrase: CharArray,
        scratchDir: File,
    ): Result<File> = runCatching {
        RemoteBackupFiles.requireBasename(remoteName)
        scratchDir.mkdirs()
        val downloaded = File.createTempFile("download-", ".agclbk", scratchDir)
        try {
            storage.download(remoteName, downloaded).getOrThrow()
            RemoteBackupFiles.publishNewFile(targetArchive) { staged ->
                if (RemoteBackupFiles.expectsEncryption(remoteName)) {
                    BackupCrypto.decryptFile(downloaded, staged, passphrase)
                } else downloaded.copyTo(staged, overwrite = true)
            }
        } finally {
            downloaded.delete()
        }
    }

    private fun encodeProfile(p: RemoteBackupProfile): JSONObject = JSONObject().apply {
        put("provider", p.provider.name)
        put("endpoint", p.endpoint)
        put("bucket", p.bucket)
        put("region", p.region)
        put("directory", p.directory)
        put("usernameOrAccessKey", p.usernameOrAccessKey)
        put("passwordOrSecretKey", p.passwordOrSecretKey)
        put("sessionToken", p.sessionToken)
        put("pathStyle", p.pathStyle)
    }

    private fun decodeProfile(o: JSONObject): RemoteBackupProfile = RemoteBackupProfile(
        provider = runCatching { RemoteBackupProvider.valueOf(o.optString("provider", "S3")) }
            .getOrDefault(RemoteBackupProvider.S3),
        endpoint = o.optString("endpoint"),
        bucket = o.optString("bucket"),
        region = o.optString("region", "auto"),
        directory = o.optString("directory", "agclio-backups"),
        usernameOrAccessKey = o.optString("usernameOrAccessKey"),
        passwordOrSecretKey = o.optString("passwordOrSecretKey"),
        sessionToken = o.optString("sessionToken"),
        pathStyle = o.optBoolean("pathStyle", true),
    )

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}
