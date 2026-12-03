// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot.render.theme

import java.io.File
import java.util.Base64

/**
 * 把服主配置的字体文件（ttf / otf / woff / woff2）注入浏览器页面，解决中文 / Emoji 的**豆腐块**问题。
 *
 * ## 为什么用注入而不是内嵌模板字体
 * 模板经 `vite-plugin-singlefile` 打包成**单文件**并在运行时下载，内嵌中文字体会让它从几十 KB
 * 涨到数 MB，每次首装都要多下一次。
 *
 * 而服主为 AWT 引擎**已经配置过** `render.font`，把同一个字体注入页面：不增加模板体积，
 * 且**两条渲染途径字形完全一致** —— 否则同一条消息走 awt 与走 playwright 会呈现不同的字。
 *
 * 注入方式是 `@font-face` + data URL，配合 `!important` 覆盖模板自身的 font-family。
 */
internal object RenderFontInjector {

    const val FONT_FAMILY = "PlumBotRenderFont"

    sealed interface Outcome {
        data class Css(val text: String) : Outcome

        /** 不注入的原因（会以 WARN 记录一次，便于服主排查）。 */
        data class Skipped(val reason: String) : Outcome
    }

    /**
     * 生成注入用的 CSS。
     * @param fontFile 服主配置的字体文件（与 AWT 引擎同一个来源）
     * @param maxBytes 体积上限，**≤0 表示不限制**（防几十 MB 的字体塞进每一页）
     */
    fun buildCss(fontFile: File?, maxBytes: Int): Outcome {
        if (fontFile == null) return Outcome.Skipped("未配置 render.font，浏览器将使用系统字体")
        if (!fontFile.isFile) return Outcome.Skipped("字体文件不存在：${fontFile.path}")

        val size = fontFile.length()
        if (maxBytes > 0 && size > maxBytes) {
            return Outcome.Skipped(
                "字体体积 ${size / 1024 / 1024}MB 超过上限 ${maxBytes / 1024 / 1024}MB，已跳过注入（可调大 render.playwright.font_max_bytes）"
            )
        }

        val bytes = runCatching { fontFile.readBytes() }.getOrNull()
            ?: return Outcome.Skipped("字体文件不可读：${fontFile.path}")
        if (bytes.isEmpty()) return Outcome.Skipped("字体文件为空：${fontFile.path}")

        val format = fontFormat(fontFile.name)
        val base64 = Base64.getEncoder().encodeToString(bytes)

        val css = buildString {
            append("@font-face{font-family:'").append(FONT_FAMILY).append("';src:url(data:font/")
            append(format).append(";base64,").append(base64).append("') format('")
            append(cssFormat(format))
            // swap 而非 block：block 期内文字不可见（最长约 3s），截图抢在字体就绪前就是一张空白字卡；
            // swap 最坏是系统字体兜底，至少字是可读的。
            append("');font-display:swap;}")
            // 覆盖模板自身的字体栈；Tailwind 的 font-sans 会作用在具体元素上，故需要 !important
            append("html,body,#app,#render-target,*{font-family:'").append(FONT_FAMILY)
            append("',ui-sans-serif,system-ui,'Noto Sans CJK SC','Microsoft YaHei',sans-serif !important;}")
        }
        return Outcome.Css(css)
    }

    /** 字体样式节点的 id：预热脚本按它安装，放弃字体时按它摘除（摘除同时取消 pending 的字体加载）。 */
    const val STYLE_ID = "__plumbot_render_font__"

    /**
     * 页面内**安装**字体样式的函数表达式，配合 `page.evaluate(expression, css)` 使用。
     *
     * 与 [buildCss] 的 data URL 相比，这条路径把 CSS 作为**参数**传进页面（Playwright Java 1.49
     * 的 `addInitScript` 没有 arg 参数，见 [prewarmScript]），并带上 [STYLE_ID]，
     * 于是"放弃字体"时能精确摘掉这一节，而不是留下一个永远 pending 的 @font-face。
     */
    fun installFunction(): String = """
        (css) => {
          var FONT_STYLE_ID = __PLUMBOT_STYLE_ID__;
          if (!document.documentElement) return false;
          var old = document.getElementById(FONT_STYLE_ID);
          if (old) old.remove();
          var style = document.createElement('style');
          style.id = FONT_STYLE_ID;
          style.textContent = css;
          (document.head || document.documentElement).appendChild(style);
          return true;
        }
    """.trimIndent().replace("__PLUMBOT_STYLE_ID__", jsLiteral(STYLE_ID))

    /**
     * 页面内**摘除**字体样式的函数表达式。
     *
     * 为什么要摘：Playwright 的 `page.screenshot()` 无条件等 `document.fonts.ready`
     * （驱动内 `worker/../screenshotter` 的 `waiting for fonts to load...`），
     * 只要页面里还有 pending 的 @font-face，截图就照样阻塞 —— 光"不注入"并不能放弃字体。
     * 移除样式节点会让浏览器取消这次字体加载，`document.fonts` 随之回到 `loaded`。
     */
    fun removeFunction(): String = """
        () => {
          var style = document.getElementById(__PLUMBOT_STYLE_ID__);
          if (style) style.remove();
        }
    """.trimIndent().replace("__PLUMBOT_STYLE_ID__", jsLiteral(STYLE_ID))

    /**
     * 页面内**就绪判定**的函数表达式。
     *
     * document.fonts.status === 'loaded' 只说明"没有 pending 加载"：一个已声明却从未被触发的
     * @font-face 同样是 loaded，只看它就会把"尚未加载"误判成"可用"，截图静默回退系统字体。
     * fonts.check() 才是"这个字族现在能不能用"。
     */
    fun readinessFunction(): String = """
        () => {
          if (!document.fonts) return true;
          if (document.fonts.status !== 'loaded') return false;
          try { return document.fonts.check(__PLUMBOT_FONT_PROBE__); } catch (e) { return true; }
        }
    """.trimIndent().replace("__PLUMBOT_FONT_PROBE__", jsLiteral("16px " + FONT_FAMILY))

    /**
     * 页面内**校验探针**：返回样式来源 / FontFaceSet 状态 / check() 结果，供 DEBUG 日志取证。
     *
     * 区分 prewarm / installed / missing：出问题时能直接看出这份字体是预热装上的，还是逐页注入的。
     */
    fun probeFunction(): String = """
        () => {
          var style = document.getElementById(__PLUMBOT_STYLE_ID__);
          var origin = style ? (style.getAttribute('data-prewarm') === '1' ? 'prewarm' : 'installed') : 'missing';
          var status = document.fonts ? document.fonts.status : 'n/a';
          var check = 'n/a';
          try { check = document.fonts ? String(document.fonts.check(__PLUMBOT_FONT_PROBE__)) : 'n/a'; } catch (e) { check = 'error'; }
          return 'style=' + origin + ' status=' + status + ' check=' + check;
        }
    """.trimIndent()
        .replace("__PLUMBOT_STYLE_ID__", jsLiteral(STYLE_ID))
        .replace("__PLUMBOT_FONT_PROBE__", jsLiteral("16px " + FONT_FAMILY))

    /**
     * **预热脚本**：在 `browserContext.addInitScript` 里注册，让字体加载与模板加载并行的 IIFE。
     *
     * ## 为什么要把 CSS 内联进源码
     * Playwright Java 1.49 没有 `addInitScript(script, arg)` 重载（驱动会把 arg 折进 source），
     * 只能拼一个完整的脚本文本。实测把 27.4MB 的 base64 CSS 这样拼进脚本，首次
     * `vm.runInNewContext` 约 368ms（同源串第二次只要 4ms，走 V8 compilation cache），
     * 相对"等模板加载完再注入再解码再等字体"省下的 1.5–2.5s 完全值得。
     *
     * ## 为什么用 IIFE + MutationObserver
     * init script 在文档**创建时**就执行，此时 `document.documentElement` 可能还不存在；
     * 先尝试一次，失败就等 DOM 出现（MutationObserver），并设置 1s 的兜底上限，
     * 避免脚本长期挂在观察器里。
     */
    fun prewarmScript(css: String): String = """
        (function () {
          var FONT_STYLE_ID = __PLUMBOT_STYLE_ID__;
          var FONT_CSS = __PLUMBOT_FONT_CSS__;
          function install() {
            if (!document.documentElement) return false;
            var old = document.getElementById(FONT_STYLE_ID);
            if (old) old.remove();
            var style = document.createElement('style');
            style.id = FONT_STYLE_ID;
            style.setAttribute('data-prewarm', '1');
            style.textContent = FONT_CSS;
            (document.head || document.documentElement).appendChild(style);
            return true;
          }
          try {
            if (install()) return;
            var observer = new MutationObserver(function () {
              if (install()) observer.disconnect();
            });
            observer.observe(document, { childList: true, subtree: true });
            setTimeout(function () { observer.disconnect(); }, 1000);
          } catch (e) {
          }
        })();
    """.trimIndent()
        .replace("__PLUMBOT_STYLE_ID__", jsLiteral(STYLE_ID))
        .replace("__PLUMBOT_FONT_CSS__", jsLiteral(css))

    /** 生成 JS 双引号字符串字面量（CSS/base64 是纯 ASCII，只需处理这几种字符）。 */
    private fun jsLiteral(text: String): String {
        val sb = StringBuilder(text.length + 2)
        sb.append('"')
        for (ch in text) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** CSS format() 描述符的取值，与 [fontFormat] 的 MIME 子类型是两套名字（otf -> opentype）。 */
    private fun cssFormat(format: String): String = when (format) {
        "otf" -> "opentype"
        "woff" -> "woff"
        "woff2" -> "woff2"
        else -> "truetype"
    }

    private fun fontFormat(fileName: String): String = when {
        fileName.endsWith(".otf", ignoreCase = true) -> "otf"
        fileName.endsWith(".woff2", ignoreCase = true) -> "woff2"
        fileName.endsWith(".woff", ignoreCase = true) -> "woff"
        else -> "ttf"
    }
}
