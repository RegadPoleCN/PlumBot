// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.velocity

import com.google.inject.Inject
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyReloadEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.Dependency
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.plugin.PluginManager
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.ProxyServer
import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.adapter.milky.MilkyFactory
import me.regadpole.plumbot.adapter.milky.MilkyLibraryLoader
import me.regadpole.plumbot.adapter.qqofficial.QqOfficialFactory
import me.regadpole.plumbot.adapter.miraimc.MiraiMCFactory
import me.regadpole.plumbot.adapter.onebot.OneBotFactory
import me.regadpole.plumbot.api.PlumBotApiProvider
import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.internal.AdapterTelemetry
import me.regadpole.plumbot.bot.BotEventDispatcher
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.bot.BotReloadResult
import me.regadpole.plumbot.bot.BotReloadService
import me.regadpole.plumbot.config.YamlConfigurator
import me.regadpole.plumbot.filter.FilterManagerHolder
import me.regadpole.plumbot.filter.FilterThesaurusManager
import me.regadpole.plumbot.internal.BuildConstants
import me.regadpole.plumbot.internal.createPlumBotApi
import me.regadpole.plumbot.server.GameEventBridge
import me.regadpole.plumbot.server.PlayerLoginService
import me.regadpole.plumbot.render.RenderProvider
import me.regadpole.plumbot.velocity.command.PlumBotVelocityCommand
import me.regadpole.plumbot.velocity.listener.VelocityMiraiMCListener
import me.regadpole.plumbot.velocity.listener.VelocityPluginListener
import me.regadpole.plumbot.velocity.listener.VelocityServerListener
import me.regadpole.plumbot.velocity.platform.*
import net.kyori.adventure.text.Component
import org.bstats.charts.SimplePie
import org.bstats.velocity.Metrics
import org.slf4j.Logger
import java.io.File
import java.nio.file.Path
import kotlin.io.path.pathString

@Plugin(
    id = "plumbot",
    name = BuildConstants.NAME,
    version = BuildConstants.VERSION,
    description = "Minecraft and QQ Bot cross-platform sync bridge",
    authors = ["RegadPole"],
    dependencies = [
        Dependency(id = "miraimc", optional = true)
    ]
)
class PlumBotVelocity @Inject constructor(
    val server: ProxyServer,
    val slf4jLogger: Logger,
    @DataDirectory override var dataDirectory: Path,
    val pluginManager: PluginManager,
    private val metricsFactory: Metrics.Factory
) : PlumBot, me.regadpole.plumbot.api.Plugin {

    override val name: String = BuildConstants.NAME
    override val version: String = BuildConstants.VERSION
    override var isEnabled: Boolean = false

    override lateinit var datasource: YamlConfigurator
    override lateinit var config: YamlConfigurator
    override var debugProvider = DebugProvider(this)

    private val dependencyLoader by lazy {
        VelocityDependencyLoader(this, slf4jLogger, dataDirectory, pluginManager) { if (::config.isInitialized) config else null }
    }

    private val platformScheduler by lazy { VelocityPlatformScheduler(this, server) }
    private val playerService by lazy { VelocityPlayerService(server) { config } }

    private val platformContext: VelocityPlatformContext by lazy {
        VelocityPlatformContext(
            server = server,
            slf4jLogger = slf4jLogger,
            debugProvider = debugProvider,
            dataDirectory = dataDirectory,
            configProvider = { config },
            datasourceProvider = { datasource },
            scheduler = platformScheduler,
            playerService = playerService
        )
    }

    override val platform: PlatformContext
        get() = platformContext

    val pluginListener by lazy { VelocityPluginListener(platformContext) }

    @Subscribe
    fun onProxyInitialization(event: ProxyInitializeEvent) {
        try {
            // 走 PlumBot.loadDependencies()：那里除了清单装载还负责把 Milky 运行期装载器接线
            loadDependencies()
            // 把 Libby 装载器交给渲染门户：engine=playwright 且真正出图时才按需下载 Playwright
            RenderProvider.registerLibraryLoader(dependencyLoader)
        } catch (e: Exception) {
            platformContext.log(LogLevel.ERROR, "[PlumBot] 依赖库加载失败: ${e.message}")
            return
        }

        try {
            loadConfig()
        } catch (e: Exception) {
            platformContext.log(LogLevel.ERROR, "[PlumBot] 基础配置加载失败: ${e.message}")
            return
        }

        val metrics = metricsFactory.make(this, 19428)
        // 适配器类别上报：仅类别名，不含任何标识信息
        registerAdapterChart(metrics)

        val botType = config.getString("bot", "type") ?: "onebot"
        val useMirai = botType.equals("miraimc", ignoreCase = true)
        val miraiAvailable = server.pluginManager.isLoaded("miraimc")

        BotProvider.clearFactories()
        if (useMirai && !miraiAvailable) {
            platformContext.log(
                LogLevel.ERROR,
                "[PlumBot] MiraiMC 插件未加载！若要使用 Mirai bot，请在 Velocity 代理端安装 MiraiMC。插件将保持未激活状态，安装 MiraiMC 并重启代理后恢复。"
            )
            // 这里只能"不启用"，不能拿 executorService.shutdown() 充当禁用：
            // 该线程池属于插件容器、每次代理运行只有一份，提前关掉会让后续任何
            // 依赖它的组件拿到已死的池。不注册工厂、不启用，插件保持惰性；
            // 资源回收交给 onProxyShutdown 的常规链路。
            return
        }
        // 工厂与监听器按「MiraiMC 是否已装」注册，而不是按「当前类型是不是 miraimc」：
        // 只有这样 /plumbot reload 才能在运行期把类型切到 miraimc，无需重启代理。
        // MiraiMC 未加载时不注册，避免加载 Mirai 类触发 NoClassDefFoundError。
        if (miraiAvailable) {
            BotProvider.registerFactory(MiraiMCFactory)
            server.eventManager.register(this, VelocityMiraiMCListener(this))
        }
        BotProvider.registerFactory(OneBotFactory)
        // Milky 与 OneBot 并列注册、单类型生效：bot.type 不是 milky 时工厂永远不会被
        // create()，也就不会触发 Saltify 的下载。两者的支持面互斥，不并行运行。
        BotProvider.registerFactory(MilkyFactory)
        BotProvider.registerFactory(QqOfficialFactory)

        val apiImpl = createPlumBotApi(this)
        PlumBotApiProvider.register(apiImpl)
        BotEventDispatcher.attachedPlugin = this

        enable()

        // 装配敏感词过滤系统并异步预热词库
        val filterManager = FilterThesaurusManager(platformContext)
        FilterManagerHolder.manager = filterManager
        // 异步预热词库：走插件自有 IO 作用域，不再占用平台调度线程
        filterManager.reloadAsync()

        val eventBridge = GameEventBridge(platform)
        val loginService = PlayerLoginService(platform)
        server.eventManager.register(this, VelocityServerListener(platform, eventBridge, loginService))

        val commandManager = server.commandManager
        val commandMeta = commandManager.metaBuilder("plumbot")
            .plugin(this)
            .build()
        commandManager.register(commandMeta, PlumBotVelocityCommand(this))

        isEnabled = true
        platformContext.log(LogLevel.DEBUG, "[PlumBot] PlumBot Velocity 代理端支持已成功加载！")
    }

    fun reloadPlugin() {
        loadConfig()
        debugProvider.reload()
        // 统一经门户刷新渲染配置（含字体），并把新主题管理器传播给各驱动
        applyRenderConfig()
        RenderProvider.getOrNull()?.reload()
        // 词库重载已在自有 IO 作用域派发，无需再借平台调度线程
        FilterManagerHolder.manager?.reloadAsync()
        platformContext.log(LogLevel.DEBUG, "[PlumBot] Configuration and resources reloaded.")
    }

    @Subscribe
    fun onProxyReload(event: ProxyReloadEvent) {
        reloadPlugin()
        // /velocity reload 会重读配置，Bot 连接必须跟着新配置走，否则要再敲一次 /plumbot reload。
        BotReloadService.reload(this) { result ->
            platformContext.log(
                if (result is BotReloadResult.Failed) LogLevel.WARN else LogLevel.INFO,
                "[PlumBot] /velocity reload Bot 重载结果: " + result
            )
        }
        platformContext.log(LogLevel.DEBUG, "[PlumBot] 响应 Velocity /velocity reload 指令，配置已同步重载。")
    }

    @Subscribe
    fun onProxyShutdown(event: ProxyShutdownEvent) {
        isEnabled = false
        disable()
        runCatching {
            for (type in BotProvider.availableAdapters().map { it.type }) {
                BotProvider.unregisterFactory(type)
            }
        }
        for (pluginContainer in server.pluginManager.plugins) {
            pluginListener.onPluginUnload(pluginContainer)
        }
        FilterManagerHolder.manager = null
        PlumBotApiProvider.unregister()
        BotEventDispatcher.attachedPlugin = null
        platformContext.log(LogLevel.DEBUG, "[PlumBot] PlumBot Velocity 代理端已停用！")
    }

    override fun log(level: LogLevel, log: String) {
        platformContext.log(level, log)
    }

    override fun sendMessage(message: Component) {
        platformContext.sendMessage(message)
    }

    override fun kickPlayer(name: String) {
        playerService.kickPlayer(name)
    }

    override fun listPlayers(): List<String> =
        playerService.listPlayers()

    override fun listPlayerString(): String =
        playerService.listPlayerString()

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
 * 注册 bStats「适配器类别」chart。
 *
 * 只上报类别名（onebot / miraimc / milky / unknown），不含任何标识信息。
 * 取值只有一个来源：当前已加载适配器的类型（`AdapterTelemetry.current()`），无配置回退分支。
 */
private fun registerAdapterChart(metrics: org.bstats.velocity.Metrics) {
    metrics.addCustomChart(SimplePie(AdapterTelemetry.CHART_ID) { AdapterTelemetry.current() })
}
