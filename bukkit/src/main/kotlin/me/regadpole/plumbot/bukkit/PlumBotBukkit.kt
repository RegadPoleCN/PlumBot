// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.bukkit

import me.regadpole.plumbot.DebugProvider
import me.regadpole.plumbot.PlumBot
import me.regadpole.plumbot.adapter.milky.MilkyFactory
import me.regadpole.plumbot.adapter.milky.MilkyLibraryLoader
import me.regadpole.plumbot.adapter.qqofficial.QqOfficialFactory
import me.regadpole.plumbot.adapter.miraimc.MiraiMCFactory
import me.regadpole.plumbot.adapter.onebot.OneBotFactory
import me.regadpole.plumbot.api.PlumBotAPI
import me.regadpole.plumbot.api.platform.PlatformContext
import me.regadpole.plumbot.internal.AdapterTelemetry
import me.regadpole.plumbot.bot.BotProvider
import me.regadpole.plumbot.bukkit.listener.MiraiMCListener
import me.regadpole.plumbot.bukkit.listener.PluginListener
import me.regadpole.plumbot.bukkit.listener.ServerListener
import me.regadpole.plumbot.bukkit.platform.*
import me.regadpole.plumbot.config.YamlConfigurator
import me.regadpole.plumbot.database.DatabaseProvider
import me.regadpole.plumbot.internal.LogLevel
import me.regadpole.plumbot.render.RenderProvider
import net.kyori.adventure.text.Component
import org.bstats.charts.SimplePie
import org.bstats.bukkit.Metrics
import org.bukkit.Bukkit
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.java.JavaPlugin
import java.nio.file.Path
import kotlin.io.path.pathString

class PlumBotBukkit: JavaPlugin(), PlumBot{
    private val dependencyLoader: BukkitDependencyLoader by lazy {
        BukkitDependencyLoader(this, platformLogger) { if (::config.isInitialized) config else null }
    }
    private val platformLogger: BukkitPlatformLogger by lazy { BukkitPlatformLogger(logger, debugProvider) }
    private val platformScheduler: BukkitPlatformScheduler by lazy { BukkitPlatformScheduler(this) }
    private val playerService: BukkitPlayerService by lazy { BukkitPlayerService(server) { config } }
    private val platformMessenger: BukkitPlatformMessenger by lazy { BukkitPlatformMessenger(this) }
    private val platformContext: BukkitPlatformContext by lazy {
        BukkitPlatformContext(
            configProvider = { config },
            datasourceProvider = { datasource },
            dataDirectory = dataDirectory,
            logger = platformLogger,
            scheduler = platformScheduler,
            playerService = playerService,
            messenger = platformMessenger,
        )
    }

    override var dataDirectory: Path = dataFolder.toPath()
    override lateinit var datasource: YamlConfigurator
    override lateinit var config: YamlConfigurator
    override var debugProvider = DebugProvider(this)

    override val platform: PlatformContext
        get() = platformContext

    override fun onEnable() {
        try {
            loadDependencies()
            // 把 Libby 装载器交给渲染门户：engine=playwright 且真正出图时才按需下载 Playwright
            RenderProvider.registerLibraryLoader(dependencyLoader)
        } catch (e: Exception) {
            platformLogger.log(LogLevel.ERROR, "[PlumBot] 依赖加载失败: ${e.message}")
            Bukkit.getPluginManager().disablePlugin(this)
            return
        }

        try {
            datasource = YamlConfigurator.createConfig(dataDirectory, "datasource.yml", platformLogger)
                ?: error("Failed to load datasource.yml")
            config = YamlConfigurator.createConfig(dataDirectory, "config.yml", platformLogger)
                ?: error("Failed to load config.yml")
        } catch (e: Exception) {
            platformLogger.log(LogLevel.ERROR, "[PlumBot] 基础配置加载失败: ${e.message}")
            Bukkit.getPluginManager().disablePlugin(this)
            return
        }

        val metrics = Metrics(this, 19427)
        registerAdapterChart(metrics)

        val botType = config.getString("bot", "type") ?: "onebot"
        val useMirai = botType.equals("miraimc", ignoreCase = true)
        val miraiAvailable = Bukkit.getPluginManager().isPluginEnabled("MiraiMC")

        BotProvider.clearFactories()
        if (useMirai && !miraiAvailable) {
            platformLogger.log(LogLevel.ERROR, "MiraiMC is not enabled! Please install MiraiMC to use Mirai bot.")
            Bukkit.getPluginManager().disablePlugin(this)
            return
        }
        // 工厂与监听器按「MiraiMC 是否已装」注册，而不是按「当前类型是不是 miraimc」：
        // 只有这样 /plumbot reload 才能在运行期把类型切到 miraimc，无需重启服务器。
        // MiraiMC 未装时不注册，避免加载 Mirai 类触发 NoClassDefFoundError。
        if (miraiAvailable) {
            BotProvider.registerFactory(MiraiMCFactory)
        }
        BotProvider.registerFactory(OneBotFactory)
        // Milky 与 OneBot 并列注册、单类型生效：bot.type 不是 milky 时工厂永远不会被
        // create()，也就不会触发 Saltify 的下载。两者的支持面互斥，不并行运行。
        BotProvider.registerFactory(MilkyFactory)
        BotProvider.registerFactory(QqOfficialFactory)


        val apiImpl = me.regadpole.plumbot.internal.createPlumBotApi(this)
        me.regadpole.plumbot.api.PlumBotApiProvider.register(apiImpl)
        me.regadpole.plumbot.bot.BotEventDispatcher.attachedPlugin = this

        server.servicesManager.register(BotProvider::class.java, BotProvider, this, ServicePriority.Normal)
        server.servicesManager.register(DatabaseProvider::class.java, DatabaseProvider, this, ServicePriority.Normal)
        server.servicesManager.register(PlumBotAPI::class.java, apiImpl, this, ServicePriority.Normal)

        enable()

        // 异步预热回显链路：首次派发曾在主线程单 tick 花掉 72ms；只预热一次，失败仅影响首帧耗时。
        runCatching {
            platformScheduler.runAsync { runCatching { platformContext.warmUpEcho() } }
        }

        val filterThesaurus = me.regadpole.plumbot.filter.FilterThesaurusManager(platformContext)
        me.regadpole.plumbot.filter.FilterManagerHolder.manager = filterThesaurus
        // 异步预热词库：走插件自有 IO 作用域，不再占用平台调度线程
        filterThesaurus.reloadAsync()

        server.pluginManager.registerEvents(ServerListener(this), this)
        server.pluginManager.registerEvents(PluginListener(platformLogger), this)
        if (miraiAvailable) {
            server.pluginManager.registerEvents(MiraiMCListener(this), this)
        }

        val mainCommand = me.regadpole.plumbot.bukkit.command.PlumBotCommand(this)
        getCommand("plumbot")?.apply {
            executor = mainCommand
            tabCompleter = mainCommand
        }

        platformLogger.debug("PlumBot has been enabled!")
    }

    fun reloadPlugin() {
        loadConfig()
        debugProvider.reload()
        // 统一经门户刷新渲染配置（含字体），并把新主题管理器传播给各驱动
        applyRenderConfig()
        RenderProvider.getOrNull()?.reload()
        // 词库重载已在自有 IO 作用域派发，无需再借平台调度线程
        me.regadpole.plumbot.filter.FilterManagerHolder.manager?.reloadAsync()
        platformLogger.debug("[PlumBot] Configuration and resources reloaded.")
    }

    override fun onDisable() {
        disable()
        runCatching { platformContext.shutdownEcho() }
        // 清空注册表，避免 /reload 后残留外部 adapter。
        runCatching {
            for (type in BotProvider.availableAdapters().map { it.type }) {
                BotProvider.unregisterFactory(type)
            }
        }
        me.regadpole.plumbot.filter.FilterManagerHolder.manager = null
        me.regadpole.plumbot.api.PlumBotApiProvider.unregister()
        me.regadpole.plumbot.bot.BotEventDispatcher.attachedPlugin = null
        platformLogger.debug("PlumBot has been disabled!")
    }

    override fun log(level: LogLevel, log: String) {
        platformLogger.log(level, log)
    }

    override fun sendMessage(message: Component) {
        platformMessenger.sendMessage(message)
    }

    override fun kickPlayer(name: String) {
        playerService.kickPlayer(name)
    }

    override fun listPlayers(): List<String> {
        return playerService.listPlayers()
    }

    override fun listPlayerString(): String {
        return playerService.listPlayerString()
    }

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
private fun registerAdapterChart(metrics: org.bstats.bukkit.Metrics) {
    metrics.addCustomChart(SimplePie(AdapterTelemetry.CHART_ID) { AdapterTelemetry.current() })
}
