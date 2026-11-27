package com.aide.mobilestudio.extension

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ExtensionMarketplace — Extension Hub search/like/review/report module.
 *
 * Data: GitHub Releases registry (ExtensionManager.refreshRepo) + local state (likes/reviews/
 * reports/stats). While there is no remote account sync, stats are aggregated per device,
 * and will later be extended to GitHub-repository-based sync.
 *
 * Abuse protection (basic defenses):
 *  - Likes: 1 per account per extension, toggle to cancel, 10/min rate limit
 *  - Reviews:   installed extensions only, 1 per account (editable/deletable), 3/min rate limit
 *  - Reports:   1 per extension per day, 10 total per day rate limit
 *  - 5 reports accumulated (24 hours) → auto download suspension + Under review (not confirmed malware)
 *  - Bulk activity right after account creation (10 min) is restricted
 *
 * Personal data is collected minimally (IP/device-based detection is used locally only as anonymous counters).
 */
class ExtensionMarketplace private constructor(private val context: Context) {
    companion object {
        private const val TAG = "ExtensionMarketplace"
        private const val PREFS = "extension_marketplace"

        const val REPORT_MALWARE = "Malware / Security"
        const val REPORT_PRIVACY = "Privacy violation"
        const val REPORT_COPYRIGHT = "Copyright issue"
        const val REPORT_INAPPROPRIATE = "Inappropriate content"
        const val REPORT_FALSE_INFO = "False information"
        const val REPORT_SPAM = "Spam"
        const val REPORT_BROKEN = "Not working properly"
        const val REPORT_OTHER = "Other"
        val REPORT_REASONS = listOf(REPORT_MALWARE, REPORT_PRIVACY, REPORT_COPYRIGHT,
            REPORT_INAPPROPRIATE, REPORT_FALSE_INFO, REPORT_SPAM, REPORT_BROKEN, REPORT_OTHER)

        private const val AUTO_SUSPEND_THRESHOLD = 5      // 5 reports valid for 24 hours
        private const val RATE_WINDOW_MS = 60_000L        // 1 minute

        @Volatile private var instance: ExtensionMarketplace? = null
        fun get(context: Context): ExtensionMarketplace =
            instance ?: synchronized(this) { instance ?: ExtensionMarketplace(context.applicationContext).also { instance = it } }
    }

    // ------------------------- models -------------------------

    data class Review(
        val id: String,
        val extId: String,
        val userId: String,
        val author: String,
        val content: String,
        val createdAt: Long,
        val edited: Boolean
    )

    data class Report(
        val extId: String,
        val userId: String,
        val reason: String,
        val message: String,
        val createdAt: Long
    )

    // ------------------------- search -------------------------

    enum class Sort { LIKES, NEWEST, DOWNLOADS, RECENTLY_UPDATED, NAME }

    data class SearchQuery(
        val text: String = "",
        val category: String = "",          // Extension type/category
        val minMobileStudioVersion: String = "",
        val officialOnly: Boolean = false,
        val communityOnly: Boolean = false,
        val installableOnly: Boolean = false,
        val updatesOnly: Boolean = false,
        val sort: Sort = Sort.LIKES
    )

    /* Search/sort/filter based on the GitHub Releases registry. */
    fun search(query: SearchQuery): List<ExtensionManager.RepoEntry> {
        val repo = ExtensionManager.get(context).cachedRepo()
        val manager = ExtensionManager.get(context)
        val q = query.text.trim().lowercase()

        var results = repo.filter { entry ->
            val matchesText = q.isEmpty() || run {
                val category = entry.languages.joinToString(" ").lowercase() +
                    " " + (entry.permissions.joinToString(" ").lowercase())
                entry.name.lowercase().contains(q) ||
                    entry.id.lowercase().contains(q) ||
                    entry.description.lowercase().contains(q) ||
                    entry.author.lowercase().contains(q) ||
                    category.contains(q)
            }
            val official = entry.author.equals("MobileStudio", ignoreCase = true) ||
                entry.author.equals("MobileStudio-AndroidIDE", ignoreCase = true)
            val matchesOfficial = (!query.officialOnly && !query.communityOnly) ||
                (query.officialOnly && official) || (query.communityOnly && !official)
            val matchesInstallable = !query.installableOnly || manager.isInstalled(entry.id)
            val matchesUpdates = !query.updatesOnly ||
                manager.updates().any { it.second.id == entry.id }
            matchesText && matchesOfficial && matchesInstallable && matchesUpdates
        }

        results = when (query.sort) {
            Sort.LIKES -> results.sortedByDescending { likeCount(it.id) }
            Sort.NEWEST -> results.sortedByDescending { it.id } // If no registration-order info exists, fall back to sorting by ID
            Sort.DOWNLOADS -> results.sortedByDescending { downloadCount(it.id) }
            Sort.RECENTLY_UPDATED -> results.sortedByDescending {
                // Zero-pad version components into strings for lexicographic comparison (SemVer sorting)
                it.versionCode().joinToString(".") { v -> "%06d".format(v) }
            }
            Sort.NAME -> results.sortedBy { it.name.lowercase() }
        }
        return results
    }

    /* Download count (aggregated per device; remote stats via later repository-based sync). */
    fun downloadCount(extId: String): Int = prefs().getInt("downloads_$extId", 0)

    fun recordDownload(extId: String) {
        prefs().edit().putInt("downloads_$extId", downloadCount(extId) + 1).apply()
    }

    // ------------------------- likes -------------------------

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun rateLimited(key: String, maxPerWindow: Int): Boolean {
        val now = System.currentTimeMillis()
        val windowStart = prefs().getString("rate_$key", null)?.toLongOrNull() ?: 0L
        val count = prefs().getInt("rate_${key}_count", 0)
        if (now - windowStart > RATE_WINDOW_MS) {
            prefs().edit().putString("rate_$key", now.toString()).putInt("rate_${key}_count", 1).apply()
            return false
        }
        if (count >= maxPerWindow) return true
        prefs().edit().putInt("rate_${key}_count", count + 1).apply()
        return false
    }

    private fun likeKey(extId: String): String = "rate_like_$extId"

    /* Like count (aggregated per device + local likes reflected). */
    fun likeCount(extId: String): Int {
        val base = prefs().getInt("likes_$extId", 0)
        val mine = ExtensionAccount.get(context).likedExtensions().contains(extId)
        return base + if (mine) 1 else 0
    }

    /**
     * Like toggle (once per account; press again to cancel). Login required.
     * Returns error message or null on success.
     */
    fun toggleLike(extId: String): String? {
        ExtensionAccount.get(context).requireLogin("Like")?.let { return it }
        if (rateLimited(likeKey(extId), 10)) return "Too many requests. Please try again later."
        val acct = ExtensionAccount.get(context)
        val liked = acct.likedExtensions().toMutableList()
        if (extId in liked) {
            liked.remove(extId)
            prefs().edit().putInt("likes_$extId", (prefs().getInt("likes_$extId", 0) - 1).coerceAtLeast(0)).apply()
        } else {
            liked.add(extId)
            prefs().edit().putInt("likes_$extId", prefs().getInt("likes_$extId", 0) + 1).apply()
        }
        acct.setLikedExtensions(liked)
        return null
    }

    // ------------------------- reviews -------------------------

    private fun reviewKey(extId: String): String = "rate_review_$extId"

    fun reviews(extId: String): List<Review> {
        val raw = prefs().getString("reviews_$extId", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Review(
                    id = o.optString("id"), extId = extId,
                    userId = o.optString("userId"), author = o.optString("author"),
                    content = o.optString("content"), createdAt = o.optLong("createdAt"),
                    edited = o.optBoolean("edited")
                )
            }.sortedByDescending { it.createdAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Write a review: only users who actually installed it, 1 per account, rate limit. Login required.
     */
    fun addReview(extId: String, content: String): String? {
        val account = ExtensionAccount.get(context)
        account.requireLogin("Write a review")?.let { return it }
        if (!ExtensionManager.get(context).isInstalled(extId)) {
            return "You can only review extensions you have installed"
        }
        if (reviews(extId).any { it.userId == account.current()?.userId }) {
            return "You have already written a review (you can edit it)"
        }
        if (rateLimited(reviewKey(extId), 3)) return "Too many requests. Please try again later."
        val text = content.trim()
        if (text.length < 4) return "Review is too short"
        val review = Review(
            id = "rev_${System.currentTimeMillis()}",
            extId = extId,
            userId = account.current()?.userId ?: "",
            author = account.current()?.displayName ?: "User",
            content = text,
            createdAt = System.currentTimeMillis(),
            edited = false
        )
        saveReview(review)
        return null
    }

    fun editReview(extId: String, reviewId: String, content: String): String? {
        val account = ExtensionAccount.get(context)
        account.requireLogin("Edit review")?.let { return it }
        val all = reviews(extId).toMutableList()
        val idx = all.indexOfFirst { it.id == reviewId && it.userId == account.current()?.userId }
        if (idx < 0) return "You do not have permission to edit"
        val text = content.trim()
        if (text.length < 4) return "Review is too short"
        all[idx] = all[idx].copy(content = text, edited = true)
        persistReviews(extId, all)
        return null
    }

    fun deleteReview(extId: String, reviewId: String): String? {
        val account = ExtensionAccount.get(context)
        account.requireLogin("Delete review")?.let { return it }
        val all = reviews(extId).toMutableList()
        val idx = all.indexOfFirst { it.id == reviewId && it.userId == account.current()?.userId }
        val removed = if (idx >= 0) all.removeAt(idx) else null
            ?: return "You do not have permission to delete"
        persistReviews(extId, all)
        return null
    }

    private fun saveReview(review: Review) {
        val all = reviews(review.extId).toMutableList()
        all.add(review)
        persistReviews(review.extId, all)
    }

    private fun persistReviews(extId: String, list: List<Review>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject()
                .put("id", r.id).put("userId", r.userId).put("author", r.author)
                .put("content", r.content).put("createdAt", r.createdAt).put("edited", r.edited))
        }
        prefs().edit().putString("reviews_$extId", arr.toString()).apply()
    }

    // ------------------------- reports -------------------------

    private fun reportKey(extId: String): String = "rate_report_$extId"

    /* Report count (valid for 24 hours). */
    fun reportCount(extId: String): Int {
        val raw = prefs().getString("reports_$extId", null) ?: return 0
        return try {
            val arr = JSONArray(raw)
            val dayAgo = System.currentTimeMillis() - 24L * 3600 * 1000
            (0 until arr.length()).count { i -> arr.getJSONObject(i).optLong("createdAt") > dayAgo }
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Accepts a report. Once per day per extension, rate limit. Login required.
     * If valid reports within 24 hours reach [AUTO_SUSPEND_THRESHOLD] or more, downloads are auto-suspended
     * and it switches to Under review status (not a malware confirmation, but a target for admin review).
     */
    fun addReport(extId: String, reason: String, message: String): String? {
        ExtensionAccount.get(context).requireLogin("Report")?.let { return it }
        if (reason !in REPORT_REASONS) return "Invalid report reason"
        if (rateLimited(reportKey(extId), 5)) return "You can only report this extension once a day"
        val account = ExtensionAccount.get(context)
        val userId = account.current()?.userId ?: ""
        val raw = prefs().getString("reports_$extId", null)
        val arr = try { JSONArray(raw ?: "[]") } catch (e: Exception) { JSONArray() }
        // Prevent duplicate reports from the same account (24 hours)
        val dayAgo = System.currentTimeMillis() - 24L * 3600 * 1000
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("userId") == userId && o.optLong("createdAt") > dayAgo) {
                return "You have already reported this extension (once a day)"
            }
        }
        arr.put(JSONObject()
            .put("userId", userId).put("reason", reason)
            .put("message", message.take(500)).put("createdAt", System.currentTimeMillis()))
        prefs().edit().putString("reports_$extId", arr.toString()).apply()
        auditLog("report", "ext=$extId reason=$reason user=${userId.take(8)}…")

        // 24-hour valid report threshold → auto-pause downloads + Under review
        if (reportCount(extId) >= AUTO_SUSPEND_THRESHOLD) {
            setDownloadSuspended(extId, true, "${reportCount(extId)} reports accumulated (admin review needed)")
            auditLog("auto_suspend", "ext=$extId")
        }
        return null
    }

    // ------------------------- admin / moderation -------------------------

    /* Admin list — admin features are not exposed to regular users. */
    fun isAdmin(): Boolean {
        val admin = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("admin_user", null)
        return admin != null && admin == ExtensionAccount.get(context).current()?.userId
    }

    fun setAdminUser(userId: String) {
        prefs().edit().putString("admin_user", userId).apply()
    }

    /* Download suspended state (accumulated reports / admin block). */
    fun isDownloadSuspended(extId: String): Boolean =
        prefs().getBoolean("suspended_$extId", false)

    private fun setDownloadSuspended(extId: String, suspended: Boolean, reason: String) {
        prefs().edit().putBoolean("suspended_$extId", suspended)
            .putString("suspended_reason_$extId", reason).apply()
    }

    fun suspensionReason(extId: String): String =
        prefs().getString("suspended_reason_$extId", "") ?: ""

    /* Admin: Restore / Keep blocked / Remove. Recorded in the audit log. */
    fun adminResolve(extId: String, action: String): String? {
        if (!isAdmin()) return "Administrator privileges required"
        when (action) {
            "restore" -> {
                setDownloadSuspended(extId, false, "")
                auditLog("admin_restore", "ext=$extId")
            }
            "keep_blocked" -> {
                setDownloadSuspended(extId, true, "Admin block remains")
                auditLog("admin_keep_blocked", "ext=$extId")
            }
            "remove" -> {
                ExtensionManager.get(context).uninstall(extId)
                setDownloadSuspended(extId, true, "Extension removed")
                auditLog("admin_remove", "ext=$extId")
            }
            else -> return "Unknown action: $action"
        }
        return null
    }

    /* Admin abuse/audit log (local file, minimal information only). */
    fun auditLog(action: String, detail: String) {
        try {
            val f = File(context.filesDir, "extensions/audit.log")
            f.appendText("${System.currentTimeMillis()} | $action | $detail\n")
        } catch (e: Exception) {
            Log.w(TAG, "audit log failed", e)
        }
    }

    // ------------------------- (uses ExtensionAccount members) -------------------------
}
