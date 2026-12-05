// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bukkit.platform

import me.regadpole.plumbot.server.KickTexts
import me.regadpole.plumbot.api.platform.PlatformConfig
import me.regadpole.plumbot.api.platform.PlatformPlayerService
import me.regadpole.plumbot.utils.getComponentFromMiniMsg
import me.regadpole.plumbot.utils.getLegacyFromComponent
import org.bukkit.Server

private const val PLAYERS_PER_LINE = 5

/**
 * 从 Paper 系 `PlayerProfile` 里取出 `textures` 属性的值（base64 纹理属性）。
 *
 * ## 为什么不能用 `getProperties(String)`
 * `com.destroystokyo.paper.profile.PlayerProfile` 只声明了**无参**的 `getProperties()`
 * 返回 `Set<ProfileProperty>`；按名字取属性是 `getProperty(String)`，返回的是另一套
 * `com.mojang.authlib.properties.Property` 类型。此前按 `getProperties(String)` 反射，
 * `NoSuchMethodException` 被外层的 `runCatching` 静默吞掉，profile 级于是**永远**返回 null。
 *
 * 这里只依赖两个稳定约定：集合元素有 `getName()` / `getValue()`。按名字筛选，
 * 名字对不上时退回第一项（部分实现只回填一个属性）。
 *
 * @return base64 纹理属性；结构不符或没有属性时返回 null（漏斗自然进入下一级）
 */
internal fun textureValueFromProfile(profile: Any?): String? {
    if (profile == null) return null
    val properties = runCatching {
        profile.javaClass.getMethod("getProperties").invoke(profile)
    }.getOrNull() as? Collection<*> ?: return null

    val entries = properties.filterNotNull()
    if (entries.isEmpty()) return null

    fun valueOf(entry: Any): String? =
        runCatching { entry.javaClass.getMethod("getValue").invoke(entry) as? String }.getOrNull()

    val textures = entries.firstOrNull { entry ->
        runCatching {
            (entry.javaClass.getMethod("getName").invoke(entry) as? String)
                ?.equals("textures", ignoreCase = true) == true
        }.getOrDefault(false)
    }
    return valueOf(textures ?: entries.first())
        ?.takeIf { it.isNotBlank() }
}

class BukkitPlayerService(
    private val server: Server,
    private val configProvider: () -> PlatformConfig,
): PlatformPlayerService {
    override fun kickPlayer(name: String) {
        val kickMessage = getLegacyFromComponent(
            getComponentFromMiniMsg(KickTexts.kickServer(configProvider()))
        )
        server.getPlayer(name)?.kickPlayer(kickMessage)
    }

    override fun listPlayers(): List<String> {
        return server.onlinePlayers
            .map { it.name }
            .sorted()
            .toList()
    }

    override fun listPlayerString(): String {
        val playersPerLine = PLAYERS_PER_LINE
        var list = server.onlinePlayers.map { it.name }.sorted().toList()
        var result = ""
        while(list.size > playersPerLine) {
            result += list.slice(0..<playersPerLine).joinToString(postfix = "\n  ")
            list = list.drop(playersPerLine)
        }
        result += list.joinToString()
        result += "\n"
        return result
    }

    override fun getPlayerUuid(name: String): String? =
        server.getPlayer(name)?.uniqueId?.toString()

    /**
     * ① 皮肤插件（SkinsRestorer）的纹理属性 —— **纯反射，零硬依赖**。
     *
     * 目标 API（SkinsRestorer v15+）：
     * `SkinsRestorerProvider.get()` → `getPlayerStorage()` → `getSkinOfPlayer(UUID)` → `getValue()`。
     * 插件缺失或版本 API 不符时返回 null，漏斗自然进入下一级。
     */
    override fun skinTextureFromPlugin(playerName: String): String? = runCatching {
        val uuid = server.getPlayer(playerName)?.uniqueId ?: return null
        val api = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider")
            .getMethod("get")
            .invoke(null) ?: return null
        val storage = api.javaClass.getMethod("getPlayerStorage").invoke(api) ?: return null
        val optional = storage.javaClass
            .getMethod("getSkinOfPlayer", java.util.UUID::class.java)
            .invoke(storage, uuid) as? java.util.Optional<*> ?: return null
        val property = optional.orElse(null) ?: return null
        property.javaClass.getMethod("getValue").invoke(property) as? String
    }.getOrNull()

    /**
     * ② 内存 GameProfile 的纹理属性 —— **反射**调用 Paper 的 `getPlayerProfile()`。
     *
     * 本项目编译目标是 Spigot API（不含 `PlayerProfile`），因此只能用反射：
     * 在 Paper / Leaf 上可用，在纯 Spigot 上返回 null 并自动落到下一级。
     * 读取 profile 可能触发一次网络请求，调用方已在 `Dispatchers.IO` 中执行。
     */
    override fun skinTextureFromProfile(playerName: String): String? = runCatching {
        val player = server.getPlayer(playerName) ?: return null
        val profile = player.javaClass.getMethod("getPlayerProfile").invoke(player) ?: return null
        textureValueFromProfile(profile)
    }.getOrNull()

    /**
     * ③ 正版 UUID：仅当服务端处于在线模式时，玩家 UUID 才是 Mojang 签发的。
     *
     * 注意：BungeeCord/Velocity 前置 + 子服 `online-mode=false` 是常见架构，
     * 此时这里会返回 null —— 子服无法自行判断正版性，应由代理端承担该级。
     */
    override fun premiumUuid(playerName: String): String? = runCatching {
        if (!server.onlineMode) return null
        server.getPlayer(playerName)?.uniqueId?.toString()
    }.getOrNull()
}
