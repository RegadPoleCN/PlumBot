// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.hytale

import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.adapter.milky.MilkyFactory
import me.regadpole.plumbot.adapter.milky.MilkyLibraryLoader
import me.regadpole.plumbot.adapter.qqofficial.QqOfficialFactory
import me.regadpole.plumbot.adapter.onebot.OneBotFactory
import me.regadpole.plumbot.api.PlumBotApiProvider
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.internal.AdapterTelemetry
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.config.YamlConfigurator
import me.regadpole.plumbot.filter.FilterManagerHolder
import me.regadpole.plumbot.filter.FilterThesaurusManager
import me.regadpole.plumbot.hytale.command.HytalePlumBotCommand
import me.regadpole.plumbot.hytale.listener.HytalePluginListener
import me.regadpole.plumbot.hytale.listener.HytaleServerListener
import me.regadpole.plumbot.hytale.platform.*
import me.regadpole.plumbot.internal.createPlumBotApi
import me.regadpole.plumbot.server.GameEventBridge
import me.regadpole.plumbot.server.PlayerLoginService
import me.regadpole.plumbot.hytale.avatar.HytaleAvatarResolver
import me.regadpole.plumbot.render.RenderProvider
import net.kyori.adventure.text.Component
import org.bstats.charts.SimplePie
import org.bstats.hytale.Metrics
import java.io.File
import java.nio.file.Path
import kotlin.io.path.pathString

class PlumBotHytale(init: JavaPluginInit) : JavaPlugin(init), PlumBot {

    val plumBotPlugin: me.regadpole.plumbot.api.Plugin by lazy { HytalePlugin(this) }

    private val metrics: Metrics by lazy { Metrics(this, 34424).also { registerAdapterChart(it) } }

    override lateinit var datasource: YamlConfigurator
    override lateinit var config: YamlConfigurator
    override var debugProvider = DebugProvider(this)

    @get:JvmName("getPlumBotDataDirectory")
    @set:JvmName("setPlumBotDataDirectory")
    override var dataDirectory: Path
        get() = super.getDataDirectory()
        set(_) {}

    private val dependencyLoader by lazy {
        HytaleDependencyLoader(this) { if (::config.isInitialized) config else null }
    }

    // 先构造唯一的平台日志实现：调度器在上下文之前就需要告警出口。
    private val platformLogger by lazy { HytalePlatformLogger(this, debugProvider) }

    // 调度器需要告警出口：拿不到世界 tick 线程时 runSync 会悄悄回退异步，必须留痕。
    private val platformScheduler by lazy { HytalePlatformScheduler(warn = { platformLogger.log(LogLevel.WARN, it) }) }
    private val playerService by lazy { HytalePlayerService { config } }

    private val platformContext: HytalePlatformContext by lazy {
        HytalePlatformContext(
            plugin = this,
            dataDirectory = dataDirectory,
            configProvider = { config },
            datasourceProvider = { datasource },
            scheduler = platformScheduler,
            playerService = playerService,
            platformLogger = platformLogger
        )
    }

    override val platform: PlatformContext get() = platformContext

    /** setup() 失败后置位：start() 据此跳过，避免在配置未加载的状态下二次爆炸。 */
    private var setupFailed = false

    override fun setup() {
        try {
            // 走 PlumBot.loadDependencies()：那里除了清单装载还负责把 Milky 运行期装载器接线
            loadDependencies()
            // 交给渲染门户：engine=playwright 且真正出图时才按需下载 Playwright
            RenderProvider.registerLibraryLoader(dependencyLoader)
            // 外观解析器：服主覆盖目录 + 平台日志出口
            HytaleAvatarResolver.overrideRoot = dataDirectory.resolve("assets/characters").toFile()
            HytaleAvatarResolver.logSink = platformLogger
            loadConfig()
            metrics
        } catch (t: Throwable) {
            // 与 Bukkit/Velocity 启动入口对齐：失败要留下 PlumBot 侧的可读错误，
            // 而不是把裸堆栈丢给宿主；跳过剩余初始化，让服务器继续运行。
            setupFailed = true
            platformLogger.error("[PlumBot] Hytale 平台初始化失败，插件已停用：${t.message ?: t.javaClass.simpleName}")
            if (debugProvider.isEnabled) {
                debugProvider.log("[PlumBot] 初始化失败堆栈：${t.stackTraceToString()}")
            }
        }
    }

    override fun start() {
        if (setupFailed) {
            platformLogger.error("[PlumBot] 初始化阶段已失败，跳过启动。")
            return
        }
        BotProvider.clearFactories()
        BotProvider.registerFactory(OneBotFactory)
        // Milky 与 OneBot 并列注册、单类型生效：bot.type 不是 milky 时工厂永远不会被
        // create()，也就不会触发 Saltify 的下载。两者的支持面互斥，不并行运行。
        BotProvider.registerFactory(MilkyFactory)
        BotProvider.registerFactory(QqOfficialFactory)

        val apiImpl = createPlumBotApi(this)
        PlumBotApiProvider.register(apiImpl)
        BotEventDispatcher.attachedPlugin = this

        enable()

        val filterThesaurus = FilterThesaurusManager(platformContext)
        FilterManagerHolder.manager = filterThesaurus
        // 异步预热词库：走插件自有 IO 作用域，不再占用平台调度线程
        filterThesaurus.reloadAsync()

        // 事件网桥：最前置的白名单鉴权 + 就绪后进服广播
        val eventBridge = GameEventBridge(platform)
        val loginService = PlayerLoginService(platform)
        HytaleServerListener(this, eventRegistry, eventBridge, loginService).register()

        commandRegistry.registerCommand(HytalePlumBotCommand(this))
    }

    fun reloadPlugin() {
        loadConfig()
        debugProvider.reload()
        // 统一经门户刷新渲染配置（含字体），并把新主题管理器传播给各驱动
        applyRenderConfig()
        RenderProvider.getOrNull()?.reload()
        // 词库重载已在自有 IO 作用域派发，无需再借平台调度线程
        FilterManagerHolder.manager?.reloadAsync()
        platformLogger.debug("[PlumBot] 配置文件、字体资源与敏感词库已成功重载！")
    }

    override fun shutdown() {
        disable()
        platformScheduler.shutdown()
        runCatching {
            val hytalePluginListener = HytalePluginListener()
            for (p in com.hypixel.hytale.server.core.plugin.PluginManager.get().plugins) {
                hytalePluginListener.onPluginUnload(p)
            }
        }
        FilterManagerHolder.manager = null
        PlumBotApiProvider.unregister()
        BotEventDispatcher.attachedPlugin = null
    }

    override fun log(level: LogLevel, log: String) = platformContext.log(level, log)
    override fun sendMessage(message: Component) = platformContext.sendMessage(message)
    override fun kickPlayer(name: String) = playerService.kickPlayer(name)
    override fun listPlayers(): List<String> = playerService.listPlayers()
    override fun listPlayerString(): String = playerService.listPlayerString()
    override fun loadDependencies() {
        dependencyLoader.loadDependencies()
        // Milky 的运行时（Saltify + Ktor + kotlinx，26 条）不进产物，由工厂在首次建连时
        // 按需拉取。这里只把装载器接线：不配置 bot.type=milky 就永远不会触发下载。
        MilkyLibraryLoader.register(
            loader = { dependencyLoader.ensureMilky() },
            failure = { dependencyLoader.lastMilkyFailure() }
        )
    }
}

/**
 * 注册 bStats「适配器类别」chart：只上报类别名（onebot / miraimc / milky / unknown），
 * 不含任何标识信息；配置未就绪时回退到当前已加载适配器的类型。
 */
private fun registerAdapterChart(metrics: org.bstats.hytale.Metrics) {
    metrics.addCustomChart(SimplePie(AdapterTelemetry.CHART_ID) { AdapterTelemetry.current() })
}
