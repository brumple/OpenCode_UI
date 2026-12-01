package ai.opencode.ide.jetbrains

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.jcef.JBCefBrowserBase
import io.netty.handler.codec.http.QueryStringDecoder
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest

/**
 * Makes open links (OpenCodeOpenFileHandler.PATH) work when clicked inside the IDE's own JCEF previews, e.g. the
 * SVG image viewer. Those previews refuse to navigate to other pages, so the request never reaches the built-in
 * server; here the click is caught before navigation, the file is opened directly and the navigation cancelled,
 * so the preview stays as it was.
 *
 * The viewer's browser is a private field (no API), found by type; if a future IDE changes that, the hook is just
 * skipped and links still work from an external browser.
 */
class OpenLinkPreviewHook(private val project: Project) : FileEditorManagerListener {

    override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
        source.getEditors(file).forEach(::hook)
    }

    override fun selectionChanged(event: FileEditorManagerEvent) {
        event.newEditor?.let(::hook)
    }

    private fun hook(editor: FileEditor) {
        val editors = if (editor is TextEditorWithPreview) listOf(editor, editor.previewEditor) else listOf(editor)
        for (e in editors) {
            if (e.getUserData(HOOKED) == true) continue
            val browser = findBrowser(e) ?: continue
            val handler = object : CefRequestHandlerAdapter() {
                override fun onBeforeBrowse(b: CefBrowser?, frame: CefFrame?, request: CefRequest?,
                                            userGesture: Boolean, isRedirect: Boolean): Boolean {
                    val url = request?.url ?: return false
                    val decoder = QueryStringDecoder(url)
                    if (!decoder.path().endsWith(OpenCodeOpenFileHandler.PATH)) return false
                    val error = OpenCodeOpenFileHandler.openLink(OpenCodeOpenFileHandler.params(decoder), project)
                    if (error != null) LOG.warn("[OpenCode] open link in preview: $error ($url)")
                    return true // cancel the navigation; the preview stays
                }
            }
            val client = browser.jbCefClient
            client.addRequestHandler(handler, browser.cefBrowser)
            e.putUserData(HOOKED, true)
            Disposer.register(e) { runCatching { client.removeRequestHandler(handler, browser.cefBrowser) } }
            LOG.info("[OpenCode] open links hooked into ${e.javaClass.simpleName} for ${e.file?.name}")
        }
    }

    private fun findBrowser(editor: FileEditor): JBCefBrowserBase? {
        var c: Class<*>? = editor.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (JBCefBrowserBase::class.java.isAssignableFrom(f.type)) {
                    return runCatching { f.isAccessible = true; f.get(editor) as? JBCefBrowserBase }.getOrNull()
                }
            }
            c = c.superclass
        }
        return null
    }

    companion object {
        private val LOG = Logger.getInstance(OpenLinkPreviewHook::class.java)
        private val HOOKED = Key.create<Boolean>("opencode.openLinkHooked")
    }
}
