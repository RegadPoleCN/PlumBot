// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

@file:OptIn(ExperimentalApi::class)

package me.regadpole.plumbot.internal.ui

import me.regadpole.plumbot.api.ExperimentalApi
import me.regadpole.plumbot.api.bot.ui.ActorRef
import me.regadpole.plumbot.api.bot.ui.UiCapabilities
import me.regadpole.plumbot.api.bot.ui.UiLimits

internal fun testCapabilities(
    limits: UiLimits = UiLimits(),
    title: Boolean = true,
    text: Boolean = true,
    fields: Boolean = true,
    images: Boolean = true,
    divider: Boolean = true,
    linkButtons: Boolean = true,
    submitButtons: Boolean = true,
    runCommandButtons: Boolean = true,
    edit: Boolean = false,
    delete: Boolean = false,
    ephemeral: Boolean = false
): UiCapabilities = UiCapabilities(
    title = title, text = text, fields = fields, images = images, divider = divider,
    linkButtons = linkButtons, submitButtons = submitButtons, runCommandButtons = runCommandButtons,
    limits = limits, edit = edit, delete = delete, ephemeral = ephemeral
)

internal fun testRequester(): ActorRef = object : ActorRef {}
