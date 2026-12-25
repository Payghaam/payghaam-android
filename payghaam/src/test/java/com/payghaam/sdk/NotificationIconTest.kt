package com.payghaam.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationIconTest {
    private val launcher = 1

    private fun pick(vararg metaData: Pair<String, Int>): Int {
        val set = metaData.toMap()
        return PayghaamNotifications.pickSmallIcon(launcher) { set[it] ?: 0 }
    }

    @Test
    fun `uses the icon the app names for Payghaam`() =
        assertEquals(
            2,
            pick(
                PayghaamNotifications.META_ICON to 2,
                PayghaamNotifications.META_ICON_FIREBASE to 3,
            ),
        )

    @Test
    fun `uses Firebase's default icon when that is the one set`() =
        assertEquals(3, pick(PayghaamNotifications.META_ICON_FIREBASE to 3))

    @Test
    fun `falls back to the launcher icon`() = assertEquals(launcher, pick())
}
