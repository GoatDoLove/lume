package lume.probe

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.system.exitProcess

/**
 * Lista na saída padrão o que está na tela, como o `uiautomator dump`, em todas as janelas (de cima para
 * baixo) e sem esperar a tela ficar parada: com um cronômetro na barra de status ela nunca fica.
 * Não é um componente do app; roda como o usuário do adb:
 *
 * `CLASSPATH=<apk>:/system/framework/uiautomator.jar app_process /system/bin lume.probe.Eyes`
 */
object Eyes {
    @JvmStatic
    fun main(args: Array<String>) {
        // A classe é do próprio aparelho, a mesma que o comando `uiautomator` usa.
        val type = Class.forName("com.android.uiautomator.core.UiAutomationShellWrapper")
        val wrapper = type.getDeclaredConstructor().newInstance()
        type.getMethod("connect").invoke(wrapper)
        val ui = type.getMethod("getUiAutomation").invoke(wrapper) as UiAutomation
        ui.serviceInfo = ui.serviceInfo.apply {
            this.flags = this.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        // A lista de janelas chega um pouco depois de pedida.
        val end = SystemClock.uptimeMillis() + 3000
        var roots = emptyList<AccessibilityNodeInfo>()
        while (roots.isEmpty() && SystemClock.uptimeMillis() < end) {
            SystemClock.sleep(100)
            roots = ui.windows.mapNotNull { it.root }
        }
        if (roots.isEmpty()) roots = listOfNotNull(ui.rootInActiveWindow)
        val out = StringBuilder("<?xml version='1.0' encoding='UTF-8'?><hierarchy>\n")
        roots.forEach { write(it, out) }
        println(out.append("</hierarchy>"))
        System.out.flush()
        // Sem isto a thread do UiAutomation segura o processo.
        exitProcess(0)
    }

    private fun write(node: AccessibilityNodeInfo, out: StringBuilder) {
        if (!node.isVisibleToUser) return
        val r = Rect().also(node::getBoundsInScreen)
        out.append("<node")
        attribute(out, "text", node.text)
        attribute(out, "resource-id", node.viewIdResourceName)
        attribute(out, "class", node.className)
        attribute(out, "package", node.packageName)
        attribute(out, "content-desc", node.contentDescription)
        @Suppress("DEPRECATION") // isChecked virou `checked` só no Android 16.
        attribute(out, "checked", node.isChecked.toString())
        attribute(out, "checkable", node.isCheckable.toString())
        attribute(out, "clickable", node.isClickable.toString())
        attribute(out, "enabled", node.isEnabled.toString())
        attribute(out, "bounds", "[${r.left},${r.top}][${r.right},${r.bottom}]")
        out.append(">\n")
        for (i in 0 until node.childCount) node.getChild(i)?.let { write(it, out) }
        out.append("</node>\n")
    }

    private fun attribute(out: StringBuilder, name: String, value: CharSequence?) {
        out.append(' ').append(name).append("=\"")
        for (c in value ?: "") {
            when {
                c == '&' -> out.append("&amp;")
                c == '<' -> out.append("&lt;")
                c == '"' -> out.append("&quot;")
                c == '\n' -> out.append("&#10;")
                c < ' ' || c.isSurrogate() || c == '\uFFFE' || c == '\uFFFF' -> out.append('?')
                else -> out.append(c)
            }
        }
        out.append('"')
    }
}
