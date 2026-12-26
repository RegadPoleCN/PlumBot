// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.qqofficial

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class QqOfficialProactiveGuardTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private var now = time(2026, 12, 26, 12, 0, 0)

    private fun time(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, zone).toInstant().toEpochMilli()

    private fun guard(
        botQpm: Int = 30,
        relationQpm: Int = 20,
        groupDaily: Int = 1000,
        friendDaily: Int = 1000,
        quiet: Boolean = true,
        enabled: Boolean = true,
        atAllLimit: Int = 1
    ) = QqOfficialProactiveGuard(
        QqOfficialConfig(
            appId = "app", appSecret = "secret", sandbox = false, requestTimeoutMs = 15_000,
            proactiveGovernanceEnabled = enabled,
            proactiveQuietHoursEnabled = quiet,
            proactiveBotQpm = botQpm,
            proactivePerRelationshipQpm = relationQpm,
            proactivePerGroupDaily = groupDaily,
            proactivePerFriendDaily = friendDaily,
            atAllDailyLimit = atAllLimit
        ),
        nowMillis = { now }
    )

    @Test
    fun quietHoursBoundariesAreAsiaShanghai() {
        val cases = listOf(
            time(2026, 12, 26, 0, 0, 0) to true,
            time(2026, 12, 26, 5, 59, 59) to true,
            time(2026, 12, 26, 6, 0, 0) to false,
            time(2026, 12, 26, 23, 59, 59) to false,
            time(2026, 12, 26, 0, 0, 1) to true
        )
        for ((at, denied) in cases) {
            now = at
            val result = guard().checkGroup("g-$at")
            if (denied) assertEquals(QqOfficialProactiveDenyReason.QUIET_HOURS, result, "at $at")
            else assertNull(result, "at $at")
        }
    }

    @Test
    fun quietHoursCanBeDisabledAndGovernanceDisabledBypassesAll() {
        now = time(2026, 12, 26, 1, 0, 0)
        assertNull(guard(quiet = false, botQpm = 1).checkGroup("g"))
        assertEquals(QqOfficialProactiveDenyReason.QUIET_HOURS, guard().checkGroup("g"))
        val off = guard(enabled = false, botQpm = 0)
        off.setGroupAllowed("g", false)
        assertNull(off.checkGroup("g"))
        assertNull(off.checkGroup("g"))
    }

    @Test
    fun groupAndFriendAllowedFlagsAndEventsAreApplied() {
        val g = guard()
        g.onGroupBotProactiveMsgChange("g-1", false)
        assertEquals(QqOfficialProactiveDenyReason.GROUP_DISABLED, g.checkGroup("g-1"))
        g.onGroupBotProactiveMsgChange("g-1", true)
        assertNull(g.checkGroup("g-1"))

        g.onC2CMsgReject("u-1")
        assertEquals(QqOfficialProactiveDenyReason.USER_DISABLED, g.checkFriend("u-1"))
        g.onC2CMsgReceive("u-1")
        assertNull(g.checkFriend("u-1"))
    }

    @Test
    fun deniedAllowedFlagDoesNotConsumeQuota() {
        val g = guard(botQpm = 1)
        g.setGroupAllowed("g-1", false)
        assertEquals(QqOfficialProactiveDenyReason.GROUP_DISABLED, g.checkGroup("g-1"))
        g.setGroupAllowed("g-1", true)
        assertNull(g.checkGroup("g-1"))
        assertEquals(QqOfficialProactiveDenyReason.BOT_QPM, g.checkGroup("g-1"))
    }

    @Test
    fun botQpmIsSlidingWindowAndDenialsDoNotConsume() {
        val g = guard(botQpm = 2, relationQpm = 100, groupDaily = 1000)
        assertNull(g.checkGroup("g-1"))
        assertNull(g.checkGroup("g-2"))
        assertEquals(QqOfficialProactiveDenyReason.BOT_QPM, g.checkGroup("g-3"))
        assertEquals(QqOfficialProactiveDenyReason.BOT_QPM, g.checkGroup("g-3"))
        now += 60_000
        assertNull(g.checkGroup("g-3"))
    }

    @Test
    fun relationshipQpmIsPerConversation() {
        val g = guard(botQpm = 100, relationQpm = 2)
        assertNull(g.checkGroup("g-1"))
        assertNull(g.checkGroup("g-1"))
        assertEquals(QqOfficialProactiveDenyReason.RELATIONSHIP_QPM, g.checkGroup("g-1"))
        assertNull(g.checkGroup("g-2"))
    }

    @Test
    fun groupAndFriendDailyLimitsResetOnNextLocalDay() {
        val g = guard(botQpm = 100, relationQpm = 100, groupDaily = 2, friendDaily = 1)
        assertNull(g.checkGroup("g-1"))
        assertNull(g.checkGroup("g-1"))
        assertEquals(QqOfficialProactiveDenyReason.GROUP_DAILY, g.checkGroup("g-1"))
        assertNull(g.checkGroup("g-2"))
        assertNull(g.checkFriend("u-1"))
        assertEquals(QqOfficialProactiveDenyReason.FRIEND_DAILY, g.checkFriend("u-1"))
        now = time(2026, 12, 27, 12, 0, 0)
        assertNull(g.checkGroup("g-1"))
        assertNull(g.checkFriend("u-1"))
    }

    @Test
    fun atAllDailyLimitAndDayRollover() {
        val g = guard(atAllLimit = 1)
        assertNull(g.checkAtAll("g-1"))
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_LIMITED, g.checkAtAll("g-1"))
        assertNull(g.checkAtAll("g-2"))
        now = time(2026, 12, 27, 0, 0, 1)
        assertNull(g.checkAtAll("g-1"))
    }

    @Test
    fun atAllLimitZeroDisablesLocally() {
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_DISABLED, guard(atAllLimit = 0).checkAtAll("g-1"))
    }

    @Test
    fun atAllPermissionFromBotStateRequiresOwnerAdminOrAuthorization() {
        val g = guard()
        g.updateGroupFromBotState("g-member", "member", false)
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_FORBIDDEN, g.checkAtAll("g-member"))
        g.updateGroupFromBotState("g-admin", "admin", false)
        assertNull(g.checkAtAll("g-admin"))
        g.updateGroupFromBotState("g-owner", "owner", false)
        assertNull(g.checkAtAll("g-owner"))
        g.updateGroupFromBotState("g-auth", "member", true)
        assertNull(g.checkAtAll("g-auth"))
        // Unknown bot_state permits the local permission check; platform remains authoritative.
        assertNull(g.checkAtAll("g-unknown"))
    }

    @Test
    fun atAllRejectionDoesNotConsumePassiveLease() {
        val g = guard(atAllLimit = 1)
        g.setGroupAtAllAllowed("g-1", false)
        val window = QqOfficialPassiveWindow(clock = { now })
        window.remember("g-1", "m-1")
        val denied = assertNotNull(g.checkAtAll("g-1"))
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_FORBIDDEN, denied)
        val lease = assertNotNull(window.acquire("g-1", QqOfficialPassiveWindow.GROUP_MAX_REPLIES))
        assertEquals(1, lease.seq)
    }

    @Test
    fun errorDispositionsUpdateMarksAndQuietSignalRecordOnly() {
        val g = guard()
        assertEquals(true, g.applyErrorDisposition(QqOfficialErrorDisposition.PROACTIVE_GROUP_DISABLED, QqOfficialProactiveAudience.GROUP, "g-1"))
        assertEquals(QqOfficialProactiveDenyReason.GROUP_DISABLED, g.checkGroup("g-1"))
        assertEquals(true, g.applyErrorDisposition(QqOfficialErrorDisposition.CLEAR_RELATION, QqOfficialProactiveAudience.GROUP, "g-1"))
        assertNull(g.checkGroup("g-1"))

        g.applyErrorDisposition(QqOfficialErrorDisposition.PROACTIVE_USER_DISABLED, QqOfficialProactiveAudience.FRIEND, "u-1")
        assertEquals(QqOfficialProactiveDenyReason.USER_DISABLED, g.checkFriend("u-1"))
        g.applyErrorDisposition(QqOfficialErrorDisposition.CLEAR_RELATION, QqOfficialProactiveAudience.FRIEND, "u-1")
        assertNull(g.checkFriend("u-1"))

        g.applyErrorDisposition(QqOfficialErrorDisposition.PROACTIVE_QUIET_HOURS, QqOfficialProactiveAudience.GROUP, "g-2")
        assertEquals(now, g.lastQuietHoursSignalAtMillis)
        assertNull(g.checkGroup("g-2"))
        assertEquals(false, g.applyErrorDisposition(QqOfficialErrorDisposition.PERMANENT, QqOfficialProactiveAudience.GROUP, "g-2"))
    }

    @Test
    fun atAllLimitedErrorRecordsUsageForTheDay() {
        val g = guard(atAllLimit = 1)
        g.applyErrorDisposition(QqOfficialErrorDisposition.AT_ALL_LIMITED, QqOfficialProactiveAudience.GROUP, "g-1")
        assertEquals(QqOfficialProactiveDenyReason.AT_ALL_LIMITED, g.checkAtAll("g-1"))
    }

    @Test
    fun reasonDescriptionsAreStableAndNonBlank() {
        assertNotNull(QqOfficialProactiveDenyReason.QUIET_HOURS.description)
        assertEquals(10, QqOfficialProactiveDenyReason.entries.size)
        assertEquals("该群今日 @全体 次数已用尽", QqOfficialProactiveDenyReason.AT_ALL_LIMITED.description)
    }
}
