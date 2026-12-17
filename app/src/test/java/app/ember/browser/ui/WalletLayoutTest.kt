package app.ember.browser.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletLayoutTest {
    @Test
    fun shortDeckRestsNearThumbAndGrowsUpwardWithoutJump() {
        val padTop = 10f
        val step = 54f
        val frontAnchor = 358f

        // 1 tab rests directly at frontAnchor with zero scroll
        assertEquals(frontAnchor, Wallet.restBaseTop(1, step, padTop, frontAnchor), 0.01f)
        assertEquals(0f, Wallet.stackMaxOffset(1, step, padTop, frontAnchor), 0.01f)

        // 3 tabs shift upward by 2 * step while last card stays at frontAnchor
        val base3 = Wallet.restBaseTop(3, step, padTop, frontAnchor)
        assertEquals(frontAnchor - 2 * step, base3, 0.01f)
        assertEquals(0f, Wallet.stackMaxOffset(3, step, padTop, frontAnchor), 0.01f)
        assertEquals(frontAnchor, base3 + 2 * step, 0.01f)

        // Large stack clamps baseTop at padTop and exposes scroll such that maxOffset lands last card at frontAnchor
        val count = 12
        val base12 = Wallet.restBaseTop(count, step, padTop, frontAnchor)
        val maxOff12 = Wallet.stackMaxOffset(count, step, padTop, frontAnchor)
        assertEquals(padTop, base12, 0.01f)
        assertTrue(maxOff12 > 0f)
        assertEquals(frontAnchor, base12 + (count - 1) * step - maxOff12, 0.01f)
    }
}
