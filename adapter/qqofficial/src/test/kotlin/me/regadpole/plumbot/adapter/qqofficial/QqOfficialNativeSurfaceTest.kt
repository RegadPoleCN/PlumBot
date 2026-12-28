// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.adapter.qqofficial

import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.CommandId
import me.regadpole.plumbot.bot.ui.spi.NativeCommandProjection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QqOfficialNativeSurfaceTest {
    private fun projection(
        id: String,
        insertText: String,
        description: String = "desc",
        builtIn: Boolean = false,
        adminOnly: Boolean = false
    ) = NativeCommandProjection(
        commandId = CommandId(id),
        name = insertText,
        description = description,
        textPrompt = insertText + " [参数]",
        argumentsOptionName = null,
        insertText = insertText,
        adminOnly = adminOnly,
        builtIn = builtIn
    )

    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun surface(
        messages: QqOfficialMessageApi,
        config: QqOfficialConfig = apiConfig().copy(nativePanelsEnabled = true),
        warnings: MutableList<String> = mutableListOf(),
        debug: MutableList<String> = mutableListOf(),
        scope: CoroutineScope = scope()
    ) = QqOfficialNativeSurface(config, messages, scope, onWarning = { warnings += it }, onDebug = { debug += it })

    private fun JsonObject.panelItems(): List<JsonObject> =
        getAsJsonObject("panel").getAsJsonArray("items").map { it.asJsonObject }

    private fun apiFailure(code: Int): QqOfficialApiException = QqOfficialApiException(
        QqOfficialApiError(400, code, "failure", QqOfficialErrorClassifier.dispositionOfCode(code))
    )

    @Test
    fun constraintsAndDisplayWidthUseQqRules() {
        val surface = surface(FakeQqOfficialMessages())
        assertEquals(14, surface.constraints.maxNameLength)
        assertEquals(".*", surface.constraints.nameRegex)
        assertEquals(30, surface.constraints.maxDescriptionLength)
        assertFalse(surface.constraints.supportsArgumentsOption)
        assertEquals("", surface.constraints.argumentsOptionName)
        assertEquals(5, qqDisplayWidth("a中文"))
        assertEquals("a中", truncateQqDisplayWidth("a中文", 3))
        assertEquals("abc", truncateQqDisplayWidth("abc中", 3))
    }

    @Test
    fun disabledSwitchesLeaveNativeCommandsNullWithoutRequests() {
        val messages = FakeQqOfficialMessages()
        val adapter = QqOfficialAdapter(
            context = fakePlatformContext(),
            config = apiConfig(),
            messages = messages,
            gatewayLoop = FakeQqOfficialGatewayLoop()
        )
        assertNull(adapter.nativeCommands)
        assertTrue(messages.panelListCalls.isEmpty())
        assertTrue(messages.panelCreateCalls.isEmpty())
        assertTrue(messages.panelUpdateCalls.isEmpty())
        assertTrue(messages.menuPutCalls.isEmpty())

        val enabled = QqOfficialAdapter(
            context = fakePlatformContext(),
            config = apiConfig().copy(nativePanelsEnabled = true),
            messages = FakeQqOfficialMessages(),
            gatewayLoop = FakeQqOfficialGatewayLoop()
        )
        assertNotNull(enabled.nativeCommands)
    }

    @Test
    fun groupPanelContainsBuiltinsWhileC2cPanelOnlyContainsPlugins() {
        val messages = FakeQqOfficialMessages()
        surface(messages).sync(listOf(
            projection("builtin:help", "/help", "帮助", builtIn = true),
            projection("demo:go", "/go", "Go now", adminOnly = true),
            projection("demo:wide", "/这是一个非常长的名字"),
            projection("demo:space", "/go now")
        ))
        assertEquals(2, messages.panelCreateCalls.size)
        val group = messages.panelCreateCalls[0]
        assertEquals("group", group.get("scope").asString)
        assertEquals("all", group.get("target_type").asString)
        val groupPanel = group.getAsJsonObject("panel")
        assertEquals("plumbot:group", groupPanel.get("remark").asString)
        assertFalse(groupPanel.has("version"))
        val groupItems = messages.panelCreateCalls[0].panelItems()
        assertEquals(listOf("/help", "/go"), groupItems.map { it.get("name").asString })
        assertEquals(listOf(false, true), groupItems.map { it.get("only_admin").asBoolean })
        assertEquals("command", groupItems[0].get("type").asString)

        val c2c = messages.panelCreateCalls[1]
        assertEquals("c2c", c2c.get("scope").asString)
        assertEquals("plumbot:c2c", c2c.getAsJsonObject("panel").get("remark").asString)
        assertEquals(listOf("/go"), c2c.panelItems().map { it.get("name").asString })
        assertEquals(2, messages.panelListCalls.size)
    }

    @Test
    fun panelDescriptionsAreTrimmedFallenBackAndTruncatedByDisplayWidth() {
        val messages = FakeQqOfficialMessages()
        val longDescription = "abcdefghijklmnopqrstuvwxyz1234567890"
        surface(messages).sync(listOf(
            projection("demo:a", "/a", "   "),
            projection("demo:b", "/b", "  " + longDescription + "  ")
        ))
        val items = messages.panelCreateCalls.first().panelItems()
        assertEquals("/a", items[0].get("desc").asString)
        assertEquals(truncateQqDisplayWidth(longDescription, 30), items[1].get("desc").asString)
        assertEquals(30, qqDisplayWidth(items[1].get("desc").asString))
    }

    @Test
    fun existingOwnedPanelIsUpdatedWithCurrentVersionAfterPaging() {
        val messages = FakeQqOfficialMessages()
        messages.panelListResponses.addAll(listOf(
            json("""{"is_end":false,"next_cursor":"cursor-2","records":[{"panel_id":"other","version":1,"panel":{"remark":"someone-else"}}]}"""),
            json("""{"is_end":true,"records":[{"panel_id":"p-2","panel":{"remark":"plumbot:group","version":3}}]}"""),
            json("""{"is_end":true,"records":[]}""")
        ))
        surface(messages).sync(listOf(projection("demo:go", "/go")))
        assertEquals(
            listOf<Triple<String, String?, Int?>>(Triple("group", null, 50), Triple("group", "cursor-2", 50), Triple("c2c", null, 50)),
            messages.panelListCalls
        )
        val (panelId, body) = messages.panelUpdateCalls.single()
        assertEquals("p-2", panelId)
        assertEquals(3, body.getAsJsonObject("panel").get("version").asInt)
        assertEquals("plumbot:group", body.getAsJsonObject("panel").get("remark").asString)
        assertEquals(1, messages.panelCreateCalls.size)
    }

    @Test
    fun emptyDesiredSnapshotNeitherCreatesNorDeletesPanels() {
        val messages = FakeQqOfficialMessages()
        surface(messages, apiConfig().copy(nativePanelsEnabled = true, c2cMenuEnabled = true)).sync(emptyList())
        assertTrue(messages.panelListCalls.isEmpty())
        assertTrue(messages.panelCreateCalls.isEmpty())
        assertTrue(messages.panelUpdateCalls.isEmpty())
        assertTrue(messages.menuPutCalls.isEmpty())
    }

    @Test
    fun moreThanTwentyValidItemsAreTruncatedWithWarning() {
        val messages = FakeQqOfficialMessages()
        val warnings = mutableListOf<String>()
        val commands = (1..25).map { projection("demo:$it", "/n$it") }
        surface(messages, warnings = warnings).sync(commands)
        assertEquals(20, messages.panelCreateCalls.first().panelItems().size)
        assertTrue(warnings.any { it.contains("超过 20") })
    }

    @Test
    fun menuUsesSendMessageItemsAndDisplayWidthRule() {
        val messages = FakeQqOfficialMessages()
        val warnings = mutableListOf<String>()
        val debug = mutableListOf<String>()
        surface(
            messages, apiConfig().copy(c2cMenuEnabled = true), warnings = warnings, debug = debug
        ).sync(listOf(
            projection("builtin:help", "/help", builtIn = true),
            projection("demo:go", "/go"),
            projection("demo:cn", "/查询"),
            projection("demo:wide", "/ａｂｃｄｅ"),
            projection("demo:space", "/go now")
        ))
        val menu = messages.menuPutCalls.single().getAsJsonObject("menu").getAsJsonArray("items").map { it.asJsonObject }
        assertEquals(listOf("/go", "/查询"), menu.map { it.get("name").asString })
        assertEquals(listOf("send_message", "send_message"), menu.map { it.get("type").asString })
        assertEquals(listOf("/go", "/查询"), menu.map { it.get("send_message").asString })
        assertEquals(2, debug.size)
        assertTrue(messages.panelListCalls.isEmpty())
    }

    @Test
    fun menuCapsAtTenItemsAndNeverPutsAnEmptyMenu() {
        val messages = FakeQqOfficialMessages()
        val warnings = mutableListOf<String>()
        val commands = (1..12).map { projection("demo:$it", "/m$it") }
        surface(messages, apiConfig().copy(c2cMenuEnabled = true), warnings = warnings).sync(commands)
        assertEquals(10, messages.menuPutCalls.single().getAsJsonObject("menu").getAsJsonArray("items").size())
        assertTrue(warnings.any { it.contains("超过 10") })

        val emptyMessages = FakeQqOfficialMessages()
        surface(emptyMessages, apiConfig().copy(c2cMenuEnabled = true)).sync(listOf(
            projection("builtin:help", "/help", builtIn = true),
            projection("demo:wide", "/ａｂｃｄｅ")
        ))
        assertTrue(emptyMessages.menuPutCalls.isEmpty())
    }

    @Test
    fun quotaErrorStopsCurrentSyncButNextSyncRetriesFullReconciliation() {
        val messages = FakeQqOfficialMessages()
        val warnings = mutableListOf<String>()
        messages.panelListFailures.add(apiFailure(40030013))
        val s = surface(messages, warnings = warnings)
        s.sync(listOf(projection("demo:go", "/go")))
        assertTrue(messages.panelCreateCalls.isEmpty())
        assertTrue(warnings.any { it.contains("40030013") })

        s.sync(listOf(projection("demo:go", "/go")))
        assertEquals(2, messages.panelCreateCalls.size)
    }

    @Test
    fun otherFailuresWarnAndKeepDesiredSnapshotForTheNextSync() {
        val messages = FakeQqOfficialMessages()
        val warnings = mutableListOf<String>()
        messages.panelListFailures.add(apiFailure(50000000))
        val s = surface(messages, warnings = warnings)
        val commands = listOf(projection("demo:go", "/go"))
        s.sync(commands)
        assertTrue(messages.panelCreateCalls.isEmpty())
        assertTrue(warnings.any { it.contains("原生指令面板同步失败") })

        s.sync(commands)
        assertEquals(2, messages.panelCreateCalls.size)
    }

    private class GatedMessages(private val base: FakeQqOfficialMessages) : QqOfficialMessageApi by base {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var gate = true
        override suspend fun listPanels(scope: String, cursor: String?, limit: Int?): JsonObject? {
            if (gate) {
                gate = false
                entered.complete(Unit)
                release.await()
            }
            return base.listPanels(scope, cursor, limit)
        }
    }

    @Test
    fun syncCoalescesLatestSnapshotWhileWorkerIsRunning() = runBlocking {
        val base = FakeQqOfficialMessages()
        val messages = GatedMessages(base)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val s = QqOfficialNativeSurface(apiConfig().copy(nativePanelsEnabled = true), messages, scope)
            s.sync(listOf(projection("demo:old", "/old")))
            withTimeout(3000) { messages.entered.await() }
            s.sync(listOf(projection("demo:new", "/new")))
            messages.release.complete(Unit)
            withTimeout(3000) { while (base.panelCreateCalls.size < 4) delay(10) }
            val names = base.panelCreateCalls.map { it.panelItems().single().get("name").asString }
            assertEquals(listOf("/old", "/old", "/new", "/new"), names)
            assertEquals(4, base.panelListCalls.size)
        } finally {
            scope.cancel()
        }
    }
}