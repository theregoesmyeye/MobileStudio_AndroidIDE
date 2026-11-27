package com.aide.mobilestudio.extension

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ExtensionAccount — Extension Hub account/login module.
 *
 * Uses Gmail login (Google Sign-In). The OAuth Web Client ID is read from
 * [clientId] (extension_hub_client_id in strings.xml, or the default).
 * On devices without Play Services, [isGoogleSignInAvailable] is
 * false, so it falls back to a local profile with no login and public features only.
 *
 * Account data (stored locally, kept to a minimum):
 *   userId, displayName, photoUrl, email (private by default), joinedAt, lastLogin,
 *   myExtensions[], likedExtensions[], installedExtensions[]
 *
 * No login needed: search / view details / download & install
 * Login needed:   upload / like / review / report / My Extensions
 */
class ExtensionAccount private constructor(private val context: Context) {
    companion object {
        private const val TAG = "ExtensionAccount"
        private const val PREFS = "extension_account"

        /* OAuth Web Client ID — set via extension_hub_client_id in strings.xml. */
        fun clientId(context: Context): String = runCatching {
            val id = context.resources.getIdentifier("extension_hub_client_id", "string", context.packageName)
            if (id != 0) context.getString(id) else ""
        }.getOrDefault("")

        fun isGoogleSignInAvailable(context: Context): Boolean = runCatching {
            GoogleSignIn.getClient(context, GoogleSignInOptions.DEFAULT_SIGN_IN)
            true
        }.getOrDefault(false)

        @Volatile private var instance: ExtensionAccount? = null
        fun get(context: Context): ExtensionAccount =
            instance ?: synchronized(this) { instance ?: ExtensionAccount(context.applicationContext).also { instance = it } }
    }

    data class Profile(
        val userId: String,
        val displayName: String,
        val photoUrl: String,
        val email: String,
        val joinedAt: Long,
        val lastLogin: Long
    ) {
        /* Email is not shown to other users by default. */
        fun publicJson(): JSONObject = JSONObject()
            .put("userId", userId)
            .put("displayName", displayName)
            .put("photoUrl", photoUrl)
    }

    private var googleClient: GoogleSignInClient? = null

    // ------------------------- session -------------------------

    /* The logged-in profile, or null. Updates lastLogin. */
    fun current(): Profile? {
        val p = loadProfile() ?: return null
        if (System.currentTimeMillis() - p.lastLogin > 30L * 24 * 3600 * 1000) return null // 30-day session
        touchLastLogin(p.userId)
        return p
    }

    fun isLoggedIn(): Boolean = current() != null

    /* Guard for features that need login (upload/like/review/report/My Extensions). */
    fun requireLogin(action: String): String? =
        if (isLoggedIn()) null else "Gmail sign-in is required to $action"

    fun googleSignInClient(): GoogleSignInClient {
        if (googleClient == null) {
            val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                .requestEmail()
            // If a Web Client ID is set, also request an id token (for server-side verification)
            clientId(context).takeIf { it.isNotBlank() }?.let { builder.requestIdToken(it) }
            googleClient = GoogleSignIn.getClient(context, builder.build())
        }
        return googleClient!!
    }

    /* Handles the Google Sign-In result — called from onActivityResult. */
    fun handleSignInResult(data: Intent?): Profile? {
        return try {
            val acct = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
            saveFromGoogle(acct)
        } catch (e: ApiException) {
            Log.w(TAG, "Gmail sign-in failed: ${e.statusCode}")
            null
        }
    }

    private fun saveFromGoogle(acct: GoogleSignInAccount): Profile {
        val now = System.currentTimeMillis()
        val existing = loadProfile()
        val profile = Profile(
            userId = acct.id ?: acct.email?.hashCode()?.toString() ?: "user_$now",
            displayName = acct.displayName ?: acct.email?.substringBefore('@') ?: "User",
            photoUrl = acct.photoUrl?.toString() ?: "",
            email = acct.email ?: "",
            joinedAt = existing?.joinedAt ?: now,
            lastLogin = now
        )
        saveProfile(profile)
        return profile
    }

    fun signOut() {
        runCatching { googleClient?.signOut() }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    // ------------------------- profile storage -------------------------

    private fun loadProfile(): Profile? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("profile", null) ?: return null
        return try {
            val o = JSONObject(raw)
            Profile(
                userId = o.optString("userId"),
                displayName = o.optString("displayName"),
                photoUrl = o.optString("photoUrl"),
                email = o.optString("email"),
                joinedAt = o.optLong("joinedAt"),
                lastLogin = o.optLong("lastLogin")
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun saveProfile(p: Profile) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("profile", JSONObject()
                .put("userId", p.userId)
                .put("displayName", p.displayName)
                .put("photoUrl", p.photoUrl)
                .put("email", p.email)
                .put("joinedAt", p.joinedAt)
                .put("lastLogin", p.lastLogin)
                .toString())
            .apply()
    }

    private fun touchLastLogin(userId: String) {
        val p = loadProfile() ?: return
        if (p.userId != userId) return
        saveProfile(p.copy(lastLogin = System.currentTimeMillis()))
    }

    // ------------------------- account lists -------------------------

    private fun setOf_(key: String): MutableSet<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun putSet(key: String, v: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(key, v).apply()
    }

    /* List of extensions the developer created (extension ids). */
    fun myExtensions(): List<String> = setOf_("my_extensions").toList()

    fun addMyExtension(id: String) { val s = setOf_("my_extensions"); s.add(id); putSet("my_extensions", s) }

    /* List of liked extensions. */
    fun likedExtensions(): List<String> = setOf_("liked_extensions").toList()

    fun setLikedExtensions(liked: List<String>) { putSet("liked_extensions", liked.toSet()) }

    /* List of installed extensions (based on ExtensionManager state). */
    fun installedExtensions(): List<String> =
        ExtensionManager.get(context).installed().map { it.manifest.id }

    // ------------------------- statistics -------------------------

    /* Local account stats summary (public data only). */
    fun accountSummary(): JSONObject {
        val p = current()
        return JSONObject()
            .put("loggedIn", p != null)
            .put("displayName", p?.displayName ?: "")
            .put("myExtensions", myExtensions().size)
            .put("likedExtensions", likedExtensions().size)
            .put("installedExtensions", installedExtensions().size)
    }
}
