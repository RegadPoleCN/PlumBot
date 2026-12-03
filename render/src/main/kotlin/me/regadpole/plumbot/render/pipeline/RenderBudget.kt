// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render.pipeline

/**
 * 整次渲染的**时间预算**：入口处算出**绝对截止时间**，每个阶段只花**剩余**额度。
 *
 * `options.timeoutMs` 是整次渲染的预算，若逐阶段各计满一次（等页面池 → 导航 → 握手 →
 * READY → 截图），实际总耗时可达配置值的数倍，调用方设置的"超时"形同虚设，出图慢时还会
 * 一直占着渲染线程。独立成类是为了可单测（Playwright 驱动本身无法在本地运行）。
 *
 * 除了"还剩多少"之外，本类还负责**分账**：
 * - [mark] 记录各阶段完成时刻，[marksLine] 输出每段耗时，便于服主按日志调参；
 * - [stageBudgetMs] 给某个阶段划出**扣掉保底额度之后**的预算，避免前置阶段把截图额度吃光
 *   （截图不只写文件，Playwright 还会在内部等 `document.fonts.ready` 再编码 PNG）。
 */
internal class RenderBudget(
    timeoutMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val startedAt: Long = clock()

    private val deadline: Long = startedAt + timeoutMs.coerceAtLeast(1L)

    /** 阶段名 → 相对开始时刻的毫秒数（插入顺序即执行顺序）。 */
    private val marks: MutableMap<String, Long> = LinkedHashMap()

    /** 剩余额度（毫秒），**下限 1ms** —— 阶段拿到 0 会被 Playwright 当作"立即超时"并抛出难懂的异常。 */
    fun remainingMs(): Long = (deadline - clock()).coerceAtLeast(1L)

    /** 剩余额度（**毫秒**，类型取 Double 是为了直接喂给 Playwright 的超时参数，不是秒）。 */
    fun remaining(): Double = remainingMs().toDouble()

    /** 预算是否已耗尽（用于提前放弃而不是继续发起新阶段）。 */
    fun exhausted(): Boolean = clock() >= deadline

    /** 从渲染开始到现在已花掉的毫秒（不设下限，用于日志分账）。 */
    fun elapsedMs(): Long = clock() - startedAt

    /** 记录一个阶段的**完成**时刻，名字与调用顺序会体现在 [marksLine] 里。 */
    fun mark(name: String) {
        marks[name] = elapsedMs()
    }

    /**
     * 给某个阶段单独划出的预算：**剩余额度扣掉 [reserveMs] 保底**之后的毫秒数。
     *
     * 例：截图阶段调用 `stageBudgetMs(RESERVED_SHOT_MS)`，无论前面花了多少，总会给它留够
     * [reserveMs]；前置阶段（如等字体）则只能花到"剩余 - 保底"，不会把截图饿死到 1ms。
     * 返回值**下限 1ms**，与 [remainingMs] 一致（0 会被 Playwright 当作立即超时）。
     */
    fun stageBudgetMs(reserveMs: Long): Long =
        (remainingMs() - reserveMs).coerceAtLeast(1L)

    /** 分账日志："ready=412ms font=587ms settle=88ms"（每段是**相对上一段**的增量）。 */
    fun marksLine(): String {
        if (marks.isEmpty()) return ""
        val parts = ArrayList<String>(marks.size)
        var previous = 0L
        for ((name, at) in marks) {
            parts.add(name + "=" + (at - previous) + "ms")
            previous = at
        }
        return parts.joinToString(" ")
    }

    internal companion object {
        /**
         * 截图阶段的**保底**额度。
         *
         * 为什么需要：Playwright 的 `page.screenshot()` 会先等 `document.fonts.ready` 再等一帧
         * 再编码 PNG（900×292 的卡片实测需要数十到上百毫秒）。前置阶段把预算吃光时，截图只剩
         * 1ms，报出 `Timeout 1ms exceeded`——错误指向截图，真凶却是前面的字体等待。
         */
        const val RESERVED_SHOT_MS = 600L
    }
}
