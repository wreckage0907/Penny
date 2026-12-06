package com.penny.app.core

/**
 * v2.1 profile-screen decisions: the dirty-form back guard (S05), the
 * delete-account impact summary (S02), and CSV export (frame 14 row).
 * All pure; all new behaviour by the redesign.
 */
object ProfileExtras {

    /** A staged photo change (frame 15): none / replaced / removed. */
    sealed interface PhotoStage {
        data object Unchanged : PhotoStage
        data class Replaced(val url: String) : PhotoStage
        data object Removed : PhotoStage
    }

    data class ProfileDraft(
        val fullName: String,
        val email: String,
        val phone: String,
        val photo: PhotoStage = PhotoStage.Unchanged,
    )

    /** "Unsaved changes" (frame 15 navbar side): any edit vs the saved doc. */
    fun isDirty(original: ProfileDraft, draft: ProfileDraft): Boolean = original != draft

    /** Field-level validation before Save; first failure wins (top field first). */
    sealed interface SaveIssue {
        data object NameRequired : SaveIssue
        data object EmailRequired : SaveIssue
        data object EmailInvalid : SaveIssue
    }

    fun validate(draft: ProfileDraft): SaveIssue? = when {
        draft.fullName.isBlank() -> SaveIssue.NameRequired
        draft.email.isBlank() -> SaveIssue.EmailRequired
        !FakeAuthService.isValidEmail(draft.email) -> SaveIssue.EmailInvalid
        else -> null
    }

    /**
     * The S02 bullet list: exact, user-scoped numbers instead of a vague
     * warning. `unitCount` is finished learning units.
     */
    fun deleteImpact(
        transactionCount: Int,
        monthLabel: String,
        coins: Int,
        streakDays: Int,
        badgeCount: Int,
        unitCount: Int,
        hasPhoto: Boolean,
        aiThreadCount: Int,
    ): List<String> = buildList {
        add("$transactionCount $monthLabel ${Plurals.noun(transactionCount, "transaction")} and all other finance data")
        add("Course progress, streaks, badges, and ${Plurals.of(coins, "coin")}")
        if (hasPhoto) add("Profile details and photo") else add("Profile details")
        if (aiThreadCount > 0) add("Penny AI threads")
        if (unitCount == 0 && streakDays == 0 && badgeCount == 0) {
            // Nothing learning-shaped exists yet; keep the list honest.
            removeAt(1)
        }
    }

    /** One CSV row per expense, header first (frame 14 "Export CSV · 18 rows"). */
    fun csv(rows: List<CsvExpense>): String = buildString {
        appendLine("Date,Category,Merchant,Payment,Amount")
        rows.forEach { row ->
            appendLine(
                listOf(
                    row.date, row.category, row.merchant, row.payment, amountColumn(row.amount),
                ).joinToString(",") { escape(it) },
            )
        }
    }

    /** CSV money: plain number, two decimals, no currency or grouping. */
    internal fun amountColumn(amount: Double): String =
        java.math.BigDecimal(amount).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    data class CsvExpense(
        val date: String,
        val category: String,
        val merchant: String,
        val payment: String,
        val amount: Double,
    )

    /** RFC-4180-ish: quote when a comma, quote or newline appears. */
    internal fun escape(field: String): String =
        if (field.any { it == ',' || it == '"' || it == '\n' }) "\"${field.replace("\"", "\"\"")}\"" else field

    // ── B5: saving Edit Profile, failures included ───────────────────────────

    /** The result of "Save Changes". */
    sealed interface SaveOutcome {
        data object Saved : SaveOutcome
        /** Stay on the form (still dirty) and show [message]; Save can be retried. */
        data class Failed(val message: String) : SaveOutcome
    }

    const val DETAILS_NOT_SAVED = "Could not save your changes. Check your connection and try again."
    const val PHOTO_NOT_SAVED = "Your details were saved, but the photo was not. Try saving again."

    /**
     * "Save Changes" on the v2.1 form: the profile, then the claims' full
     * name (best effort, as before), the local name, and the staged photo.
     * Backend slice B5: a failure no longer escapes into the screen (an
     * exception used to crash it) or passes for success (a refused update
     * used to show "Saved"); it is a [SaveOutcome.Failed]. Cancellation
     * still propagates.
     */
    suspend fun save(
        auth: AuthService,
        directory: UserDirectory,
        prefs: UserPrefs,
        images: ProfileImages,
        username: String,
        draft: ProfileDraft,
    ): SaveOutcome {
        val name = draft.fullName.trim()
        val first = name.substringBefore(' ')
        val last = name.substringAfter(' ', "")
        val details = attempt { directory.updateUser(username, first, last, draft.email.trim(), draft.phone.trim()) }
        if (!details) return SaveOutcome.Failed(DETAILS_NOT_SAVED)
        val uid = (auth.state.value as? AuthState.SignedIn)?.user?.uid
        if (uid != null) attempt { directory.updateCustomClaims(uid, username, name) }
        prefs.saveFullName(name)
        val photo = when (val stage = draft.photo) {
            is PhotoStage.Replaced -> attempt { images.upload(username, stage.url) }
            PhotoStage.Removed -> attempt { images.delete(username) }
            PhotoStage.Unchanged -> true
        }
        return if (photo) SaveOutcome.Saved else SaveOutcome.Failed(PHOTO_NOT_SAVED)
    }

    /** [call]'s answer, or false when it throws (cancellation excepted). */
    private suspend fun attempt(call: suspend () -> Boolean): Boolean =
        try {
            call()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
}
