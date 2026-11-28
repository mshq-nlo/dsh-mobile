package dev.mshq.harness.providers

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Provider API keys, encrypted at rest.
 *
 * Why not `EncryptedSharedPreferences`: `androidx.security:security-crypto` is
 * not in this build's offline Gradle cache, and a new dependency cannot be
 * downloaded here. The fallback is the same primitive EncryptedSharedPreferences
 * uses underneath: an AES-256/GCM key generated inside the Android Keystore
 * (`KeyGenParameterSpec`, randomized IV) that never leaves it, with the
 * ciphertext stored Base64-encoded in a dedicated prefs file. See [SecretBox] for
 * the envelope format.
 *
 * Migration: the pre-2026 build stored keys as plaintext in the
 * `provider_secrets` prefs file. On first use every entry is re-encrypted into
 * [PREFS] and the legacy file is cleared, so an update does not lose keys and a
 * subsequent dump of the old file shows nothing. If the Keystore is unavailable
 * the legacy file is left in place (no data loss, readable as before) instead of
 * silently writing plaintext into the new store.
 */
internal object SecretPrefs {

    private const val TAG = "SecretPrefs"
    private const val PREFS = "provider_secrets_enc"
    private const val LEGACY_PREFS = "provider_secrets"

    /** `:` cannot appear in an env name, so it never collides with a secret. */
    internal const val MIGRATED_KEY = "hm:migrated-v1"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "harness-mobile-provider-secrets"

    @Volatile
    private var cachedKey: SecretKey? = null

    @Synchronized
    fun get(ctx: Context, env: String): String? {
        ensureMigrated(ctx)
        val stored = prefs(ctx).getString(env, null) ?: return null
        val key = keyOrNull() ?: return null
        val plain = SecretBox.open(key, stored)
        if (plain == null) {
            // Wrong key/tampered payload: report, never fall back to using the
            // stored bytes as if they were the secret.
            Log.w(TAG, "cannot decrypt secret for $env (keystore key changed?)")
        }
        return plain
    }

    @Synchronized
    fun put(ctx: Context, env: String, value: String?) {
        ensureMigrated(ctx)
        val edit = prefs(ctx).edit()
        if (value.isNullOrBlank()) {
            edit.remove(env).apply()
            return
        }
        val key = keyOrNull()
        if (key == null) {
            Log.e(TAG, "keystore unavailable: secret for $env not stored (refusing plaintext)")
            return
        }
        runCatching { SecretBox.seal(key, value) }
            .onSuccess { edit.putString(env, it).apply() }
            .onFailure { Log.e(TAG, "cannot encrypt secret for $env: ${it.javaClass.simpleName}") }
    }

    /**
     * Keys [clear] removes: every stored secret, but never the migration marker —
     * dropping it would make the next [get] re-import the (now empty) legacy file
     * and pretend the store had never been migrated.
     */
    internal fun secretKeysToClear(keys: Set<String>): Set<String> = keys - MIGRATED_KEY

    /**
     * Deletes every stored provider key: the encrypted entries and the
     * pre-migration plaintext file.
     *
     * This is a user-initiated action only. Signing out must not call it by itself;
     * provider keys are provider settings, not account state (the UI asks the user
     * first — see [ProviderStore.clearSecrets] for the call contract).
     */
    @Synchronized
    fun clear(ctx: Context) {
        val prefs = prefs(ctx)
        val removed = secretKeysToClear(prefs.all.keys)
        val edit = prefs.edit()
        for (key in removed) edit.remove(key)
        // Keep the marker so the empty store is not re-migrated on the next read.
        edit.putBoolean(MIGRATED_KEY, true).apply()
        ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        Log.i(TAG, "provider secrets cleared (${removed.size} encrypted entr(y/ies), legacy file cleared)")
    }

    /**
     * One-shot plaintext -> Keystore-blob migration. Idempotent and safe to call
     * from [get]/[put]; the marker is set only after every entry is encrypted, so
     * a partial migration retries on the next call instead of losing entries.
     */
    @Synchronized
    private fun ensureMigrated(ctx: Context) {
        val prefs = prefs(ctx)
        if (prefs.getBoolean(MIGRATED_KEY, false)) return
        val legacy = ctx.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val entries = LinkedHashMap<String, String>()
        for ((name, value) in legacy.all) {
            if (value is String && value.isNotBlank()) entries[name] = value
        }
        if (entries.isEmpty()) {
            prefs.edit().putBoolean(MIGRATED_KEY, true).apply()
            return
        }
        val key = keyOrNull()
        if (key == null) {
            Log.e(TAG, "keystore unavailable: keeping legacy plaintext store, migration postponed")
            return
        }
        val edit = prefs.edit()
        var migrated = 0
        for ((name, plain) in entries) {
            runCatching { SecretBox.seal(key, plain) }
                .onSuccess {
                    edit.putString(name, it)
                    migrated += 1
                }
                .onFailure { Log.e(TAG, "cannot migrate secret for $name: ${it.javaClass.simpleName}") }
        }
        edit.apply()
        if (migrated == entries.size) {
            legacy.edit().clear().apply()
            prefs.edit().putBoolean(MIGRATED_KEY, true).apply()
            Log.i(TAG, "migrated $migrated provider secret(s) out of plaintext prefs")
        } else {
            Log.e(TAG, "partial migration ($migrated/${entries.size}); legacy entries kept, retry scheduled")
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keyOrNull(): SecretKey? {
        cachedKey?.let { return it }
        val key = runCatching {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            val existing = store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
            existing?.secretKey ?: generateKey()
        }.onFailure {
            Log.e(TAG, "keystore key unavailable: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
        if (key != null) cachedKey = key
        return key
    }

    private fun generateKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }
}