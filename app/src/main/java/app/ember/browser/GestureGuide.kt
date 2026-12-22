package app.ember.browser

/** Target element on [app.ember.browser.ui.Island] spotlighted by the Gesture Guide overlay. */
enum class GestureAnchor { PILL, CHEVRON, PLUS }

/** Canvas thumb animation path rendered over the spotlighted anchor. */
enum class GestureAnim {
    TAP,
    SWIPE_LR,
    SWIPE_DOWN,
    SWIPE_UP,
    HOLD,
    PLUS_HOLD,
    CHEVRON_SWIPE,
    SWIPE_UP_HOLD,
}

data class GestureStep(
    val id: String,
    val title: String,
    val desc: String,
    val anchor: GestureAnchor,
    val anim: GestureAnim,
    /** True for pre-v1.0 gestures auto-marked seen when an existing user upgrades. */
    val isBaseline: Boolean,
)

/**
 * Versioned, per-gesture onboarding catalog and pure-Kotlin state helpers.
 * Appending a new step with `isBaseline = false` automatically surfaces ONLY that step
 * once to existing users while keeping the full ordered tour for fresh installs and replays.
 */
object GestureGuide {
    val ALL_STEPS: List<GestureStep> = listOf(
        GestureStep(
            id = "tap_search",
            title = "Tap to search",
            desc = "Tap the pill to search, enter an address, or run > commands.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.TAP,
            isBaseline = true,
        ),
        GestureStep(
            id = "swipe_lr_tabs",
            title = "Swipe for tabs",
            desc = "Slide left or right across the pill to switch tabs in this Space.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.SWIPE_LR,
            isBaseline = true,
        ),
        GestureStep(
            id = "swipe_down_save",
            title = "Swipe down to save",
            desc = "Pull the pill down to save the current page to Read later.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.SWIPE_DOWN,
            isBaseline = true,
        ),
        GestureStep(
            id = "swipe_up_wallet",
            title = "Flick up for Wallet",
            desc = "Swipe up on the pill to open your stacked tab deck.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.SWIPE_UP,
            isBaseline = true,
        ),
        GestureStep(
            id = "hold_actions",
            title = "Hold for quick actions",
            desc = "Press and hold the pill for Reader, Find, Shield, and more.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.HOLD,
            isBaseline = true,
        ),
        GestureStep(
            id = "hold_plus_incognito",
            title = "Hold + for Incognito",
            desc = "Tap + for a new tab, or hold it for Incognito and QR scan.",
            anchor = GestureAnchor.PLUS,
            anim = GestureAnim.PLUS_HOLD,
            isBaseline = true,
        ),
        GestureStep(
            id = "chevron_back_fwd",
            title = "Back & Forward chevron",
            desc = "Tap or swipe left for Back; swipe right or hold for Forward.",
            anchor = GestureAnchor.CHEVRON,
            anim = GestureAnim.CHEVRON_SWIPE,
            isBaseline = false,
        ),
        GestureStep(
            id = "swipe_up_hold_space_fan",
            title = "Space fan",
            desc = "With 2+ Spaces, pull up & hold to move a tab or switch Spaces.",
            anchor = GestureAnchor.PILL,
            anim = GestureAnim.SWIPE_UP_HOLD,
            isBaseline = false,
        ),
    )

    val BASELINE_IDS: Set<String> = ALL_STEPS.asSequence()
        .filter { it.isBaseline }
        .map { it.id }
        .toSet()

    /**
     * One-time seeding:
     * - Existing upgraders have baseline gestures auto-marked seen so they only see new steps.
     * - Fresh installs start with an empty seen set and get the full tour.
     * - Once seeded (`wasSeeded = true`), never re-seed even if `currentSeen` is still empty.
     */
    fun seedIfNeeded(
        wasSeeded: Boolean,
        currentSeen: Set<String>,
        isExistingUser: Boolean,
    ): Pair<Boolean, Set<String>> {
        if (wasSeeded) return true to currentSeen.toSet()
        return if (isExistingUser) {
            true to (currentSeen + BASELINE_IDS)
        } else {
            true to currentSeen.toSet()
        }
    }

    /** Steps to show now (all steps when [replayAll] is true, else unseen steps in catalog order). */
    fun pendingSteps(
        seenIds: Set<String>,
        replayAll: Boolean = false,
        catalog: List<GestureStep> = ALL_STEPS,
    ): List<GestureStep> = if (replayAll) catalog else catalog.filter { it.id !in seenIds }

    /** Return a new set marking every ID in [stepIds] as seen. */
    fun markSeen(currentSeen: Set<String>, stepIds: Iterable<String>): Set<String> =
        HashSet<String>(currentSeen).apply { addAll(stepIds) }
}
