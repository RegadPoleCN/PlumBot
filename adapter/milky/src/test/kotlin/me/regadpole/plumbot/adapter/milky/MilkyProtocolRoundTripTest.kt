// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.adapter.milky

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.ntqqrev.saltify.SaltifyApplication
import org.ntqqrev.saltify.getLoginInfo
import org.ntqqrev.saltify.sendGroupMessage
import org.ntqqrev.milky.OutgoingSegment
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 与"假协议端"的真实往返。
 *
 * 前面几个用例都只验证到"发不出去时会怎样"，没有一条证明**发得出去**。
 * 这里起一个 JDK 自带的 HttpServer 冒充 Milky 协议端，让 Saltify 真的走一遍
 * HTTP：引擎发现（ServiceLoader 找 CIO）、JSON 序列化、鉴权头、路径、响应解包。
 * 任何一环断掉，这个用例都会红。
 *
 * 同时也锁住两件事：请求路径确实是 /api/get_login_info 与 /api/send_group_message，
 * 以及 access_token 以 "Bearer " 前缀被放进 Authorization 头。
 */
class MilkyProtocolRoundTripTest {

    private lateinit var server: HttpServer
    private val requests = ConcurrentLinkedQueue<Pair<String, String>>()
    private var app: SaltifyApplication? = null

    private val port = 30000 + (ProcessHandle.current().pid() % 5000).toInt()

    @BeforeTest
    fun startFakeProtocolEnd() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            requests.add(path to (body + "|auth=" + auth))

            // Saltify 在 baseUrl 之后统一加 /api 前缀，路径以实际抓到为准
            val payload = when (path) {
                "/api/get_login_info" -> """{"uin":10086,"nickname":"冒烟机器人"}"""
                "/api/send_group_message" -> """{"message_seq":42,"time":1700000000}"""
                else -> """{"error":"unexpected path $path"}"""
            }
            val response = """{"status":"ok","retcode":0,"data":$payload}""".toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()

        app = SaltifyApplication {
            connection {
                baseUrl = "http://127.0.0.1:" + port
                accessToken = "smoke-token"
                apiRequestTimeout = 5_000L
            }
        }
    }

    @AfterTest
    fun stopFakeProtocolEnd() {
        runCatching { app?.close() }
        server.stop(0)
        requests.clear()
    }

    @Test
    fun loginInfoRoundTripsThroughRealHttp() {
        val info = runBlocking { app!!.getLoginInfo() }

        assertEquals(10086L, info.uin, "响应必须被解包成 GetLoginInfoOutput")
        assertEquals("冒烟机器人", info.nickname)
        assertTrue(requests.any { it.first == "/api/get_login_info" }, "实际请求：" + requests)
        assertTrue(
            requests.all { it.second.endsWith("|auth=Bearer smoke-token") },
            "access_token 必须进 Authorization 头，实际：" + requests
        )
    }

    @Test
    fun sendGroupMessageRoundTripsAndCarriesTextSegment() {
        val output = runBlocking {
            app!!.sendGroupMessage(1001L, listOf(OutgoingSegment.Text(OutgoingSegment.Text.Data("你好"))))
        }

        assertEquals(42L, output.messageSeq)
        val sent = assertNotNull(
            requests.firstOrNull { it.first == "/api/send_group_message" },
            "必须真的打到 /api/send_group_message，实际：" + requests
        )
        assertTrue(sent.second.contains("你好"), "请求体必须带出文本段，实际：" + sent.second)
        assertTrue(sent.second.contains("1001"), "请求体必须带出群号，实际：" + sent.second)
    }
}
