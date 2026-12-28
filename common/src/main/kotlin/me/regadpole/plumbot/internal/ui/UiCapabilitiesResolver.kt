// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits

/**
 * Computes the effective capability snapshot for one send.
 *
 * Effective = adapter declaration ∩ configured upper bound ∩ target-scene upper bound ∩ core
 * hard limits ∩ grant-store availability. The resolver is stateless: every call returns a new
 * immutable snapshot and never caches across sends.
 */
internal object UiCapabilitiesResolver {
    fun resolve(
        adapterCapabilities: UiCapabilities,
        configuredCapabilities: UiCapabilities? = null,
        targetCapabilities: UiCapabilities? = null,
        configuredLimits: UiLimits? = null,
        grantStoreAvailable: Boolean = true
    ): UiCapabilities {
        val combined = listOfNotNull(adapterCapabilities, configuredCapabilities, targetCapabilities)
        var limits = UiLimits()
        for (c in combined) limits = limits.tightenedBy(c.limits)
        if (configuredLimits != null) limits = limits.tightenedBy(configuredLimits)

        var result = UiCapabilities(
            title = combined.all { it.title },
            text = combined.all { it.text },
            fields = combined.all { it.fields },
            images = combined.all { it.images },
            divider = combined.all { it.divider },
            linkButtons = combined.all { it.linkButtons },
            submitButtons = combined.all { it.submitButtons },
            runCommandButtons = combined.all { it.runCommandButtons },
            limits = limits,
            edit = combined.all { it.edit },
            delete = combined.all { it.delete },
            ephemeral = combined.all { it.ephemeral }
        )
        if (!grantStoreAvailable) result = result.copy(submitButtons = false, runCommandButtons = false)
        return result
    }
}

/** Returns the per-field minimum of two limit sets, clamped to non-negative values. */
internal fun UiLimits.tightenedBy(other: UiLimits): UiLimits = UiLimits(
    maxTitleLength = minOf(maxTitleLength, other.maxTitleLength).coerceAtLeast(0),
    maxTextLength = minOf(maxTextLength, other.maxTextLength).coerceAtLeast(0),
    maxFields = minOf(maxFields, other.maxFields).coerceAtLeast(0),
    maxFieldNameLength = minOf(maxFieldNameLength, other.maxFieldNameLength).coerceAtLeast(0),
    maxFieldValueLength = minOf(maxFieldValueLength, other.maxFieldValueLength).coerceAtLeast(0),
    maxImagesPerMessage = minOf(maxImagesPerMessage, other.maxImagesPerMessage).coerceAtLeast(0),
    maxImageBytes = minOf(maxImageBytes, other.maxImageBytes).coerceAtLeast(0L),
    maxActionsPerRow = minOf(maxActionsPerRow, other.maxActionsPerRow).coerceAtLeast(0),
    maxActionsPerMessage = minOf(maxActionsPerMessage, other.maxActionsPerMessage).coerceAtLeast(0),
    maxButtonLabelLength = minOf(maxButtonLabelLength, other.maxButtonLabelLength).coerceAtLeast(0),
    maxUrlLength = minOf(maxUrlLength, other.maxUrlLength).coerceAtLeast(0),
    maxPayloadBytes = minOf(maxPayloadBytes, other.maxPayloadBytes).coerceAtLeast(0)
)
