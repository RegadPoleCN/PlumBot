// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.config

import me.regadpole.plumbot.api.platform.PlatformLogger
import org.spongepowered.configurate.ConfigurationNode
import org.spongepowered.configurate.loader.AbstractConfigurationLoader
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.nio.file.Path

class YamlConfigurator(
    config: ConfigurationNode,
    logger: PlatformLogger? = null,
) : AbstractConfigurator<YamlConfigurator>(config, logger) {

    override fun createConfigurator(node: ConfigurationNode): YamlConfigurator {
        return YamlConfigurator(node, logger)
    }

    override fun loaderBuilder(): AbstractConfigurationLoader.Builder<*, *> {
        return YamlConfigurationLoader.builder()
    }

    companion object {
        @JvmStatic
        fun createConfig(folder: Path, fileName: String, logger: PlatformLogger? = null): YamlConfigurator? {
            return createConfig(folder, fileName, ::YamlConfigurator, YamlConfigurationLoader::builder, logger)
        }
    }
}
