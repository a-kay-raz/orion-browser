package app.ember.browser.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import app.ember.browser.R

/** Spring presets: the island's "bouncy but quick" feel. */
object Spring {
    const val STIFF = 520f
    const val SOFT = 300f
    const val BOUNCY = 0.68f
    const val SMOOTH = 0.85f

    fun <T : View> prop(name: String, get: (T) -> Float, set: (T, Float) -> Unit) = object : FloatPropertyCompat<T>(name) {
        override fun getValue(v: T) = get(v)
        override fun setValue(v: T, value: Float) = set(v, value)
    }

    val TX: DynamicAnimation.ViewProperty = DynamicAnimation.TRANSLATION_X
    val TY: DynamicAnimation.ViewProperty = DynamicAnimation.TRANSLATION_Y
    val SCALE_X: DynamicAnimation.ViewProperty = DynamicAnimation.SCALE_X
    val SCALE_Y: DynamicAnimation.ViewProperty = DynamicAnimation.SCALE_Y
    val ALPHA: DynamicAnimation.ViewProperty = DynamicAnimation.ALPHA
    val ROT_X: DynamicAnimation.ViewProperty = DynamicAnimation.ROTATION_X
    val ROT: DynamicAnimation.ViewProperty = DynamicAnimation.ROTATION
}

private class SpringSlot(val anim: SpringAnimation) {
    var onEnd: (() -> Unit)? = null
}

/**
 * Animate a property with a spring. Re-targets a running spring smoothly (keeps velocity),
 * so rapid gestures never jump.
 */
fun <T : View> T.spring(
    prop: FloatPropertyCompat<in T>,
    to: Float,
    stiffness: Float = Spring.STIFF,
    damping: Float = Spring.BOUNCY,
    from: Float? = null,
    velocity: Float? = null,
    end: (() -> Unit)? = null,
) {
    if (!app.ember.browser.data.Prefs.flag("motion") || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
        cancelSpring(prop)
        prop.setValue(this, to)
        if (end != null) post { end() }
        return
    }
    @Suppress("UNCHECKED_CAST")
    val map = (getTag(R.id.springs) as? HashMap<Any, SpringSlot>) ?: HashMap<Any, SpringSlot>().also { setTag(R.id.springs, it) }
    val slot = map.getOrPut(prop) {
        val a = SpringAnimation(this, prop)
        val s = SpringSlot(a)
        a.addEndListener { _, canceled, _, _ ->
            if (!canceled) { val cb = s.onEnd; s.onEnd = null; cb?.invoke() }
        }
        s
    }
    val a = slot.anim
    if (a.spring == null) a.spring = SpringForce(to)
    a.spring.setStiffness(stiffness).setDampingRatio(damping)
    if (from != null) { a.cancel(); a.setStartValue(from) }
    if (velocity != null) a.setStartVelocity(velocity)
    slot.onEnd = end
    a.animateToFinalPosition(to)
}

fun View.cancelSpring(prop: FloatPropertyCompat<*>) {
    @Suppress("UNCHECKED_CAST")
    val map = getTag(R.id.springs) as? HashMap<Any, SpringSlot> ?: return
    val slot = map[prop] ?: return
    slot.onEnd = null
    slot.anim.cancel()
}

fun View.stopSprings() {
    @Suppress("UNCHECKED_CAST")
    val map = getTag(R.id.springs) as? HashMap<Any, SpringSlot> ?: return
    map.values.forEach { it.onEnd = null; it.anim.cancel() }
    setTag(R.id.springs, null)
}

/** Small, consistent haptic vocabulary. Respects the system "touch feedback" setting. */
object Haptics {
    private fun View.feedback(kind: Int) = app.ember.browser.data.Prefs.flag("haptics") && performHapticFeedback(kind)
    fun tick(v: View) = v.feedback(HapticFeedbackConstants.CLOCK_TICK)
    fun tap(v: View) = v.feedback(HapticFeedbackConstants.KEYBOARD_TAP)
    fun open(v: View) = v.feedback(HapticFeedbackConstants.CONTEXT_CLICK)
    fun long(v: View) = v.feedback(HapticFeedbackConstants.LONG_PRESS)
    fun confirm(v: View) = v.feedback(
        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
    )
    fun reject(v: View) = v.feedback(
        if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
    )
    fun threshold(v: View) = v.feedback(
        if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CLOCK_TICK
    )
}
