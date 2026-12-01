package ai.opencode.ide.jetbrains

import ai.opencode.ide.jetbrains.util.PathUtil

import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.QueryStringDecoder
import org.jetbrains.ide.HttpRequestHandler
import org.jetbrains.io.send

/**
 * Opens a file in an open project from a link, on the IDE's built-in web server (one per IDE instance, normally
 * port 63342, shared by all its project windows). Works without OpenCode, Toolbox or the JetBrains Daemon:
 *
 *   http://localhost:63342/opencode/open?project=<project name>&file=<path>[&line=N][&endLine=M]
 *
 *  - project: the project's name (title bar). Optional when only one project is open.
 *  - file:    relative to the project folder, or absolute; it must be inside the project folder.
 *  - line:    1-based; endLine selects a range.
 *
 * Answers with a tiny page that goes back in history, so the browser returns to the page that had the link (a
 * diagram, a doc). Errors come back
 * as an error page saying what was wrong. Opening a file is the only thing it does.
 */
class OpenCodeOpenFileHandler : HttpRequestHandler() {

    private val logger = Logger.getInstance(OpenCodeOpenFileHandler::class.java)

    override fun isSupported(request: FullHttpRequest): Boolean =
        request.method() == HttpMethod.GET && QueryStringDecoder(request.uri()).path() == PATH

    /** Links come from local pages (file:// or localhost), so there is no useful Origin; check the Host instead
     *  (only a request addressed to this machine, which also rules out DNS rebinding). */
    override fun isAccessible(request: HttpRequest): Boolean {
        val host = request.headers().get(HttpHeaderNames.HOST)?.substringBeforeLast(":")?.lowercase() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "[::1]"
    }

    override fun process(urlDecoder: QueryStringDecoder, request: FullHttpRequest, context: ChannelHandlerContext): Boolean {
        if (urlDecoder.path() != PATH) return false
        val params = params(urlDecoder)
        fun param(name: String) = params[name]
        logger.info("[OpenCode] open link request: ${request.uri()} (user-agent: ${request.headers().get(HttpHeaderNames.USER_AGENT)}, " +
            "referer: ${request.headers().get(HttpHeaderNames.REFERER)}, sec-fetch-dest: ${request.headers().get("sec-fetch-dest")})")

        val error = openLink(params)
        if (error == null) {
            // A small page that goes straight back: browsers show an error for a 204 answer to a link clicked in a
            // local (file://) page, and a new tab (no history) closes itself or stays on this message.
            val name = param("file")!!.substringAfterLast('/').replace("<", "&lt;")
            val html = """<!doctype html><meta charset="utf-8"><title>Opened in IDE</title>
                |<body style="font:14px sans-serif;color:#555">Opened $name in the IDE.
                |<script>if (history.length > 1) history.back(); else window.close();</script>""".trimMargin()
            val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.copiedBuffer(html, Charsets.UTF_8))
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=utf-8")
            response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store")
            response.send(context.channel(), request)
        } else {
            logger.warn("[OpenCode] open link: $error")
            HttpResponseStatus.NOT_FOUND.send(context.channel(), request, error)
        }
        return true
    }

    companion object {
        const val PATH = "/opencode/open"
        private val LOG = Logger.getInstance(OpenCodeOpenFileHandler::class.java)

        /** Parameters of an open link, accepting "amp;" keys (a link whose &amp; was not decoded). */
        fun params(decoder: QueryStringDecoder): Map<String, String> =
            decoder.parameters().entries.associate { (k, v) -> k.removePrefix("amp;") to (v.firstOrNull()?.trim() ?: "") }
                .filterValues { it.isNotEmpty() }

        /** Opens the file a link names. Returns null when it is being opened, or what was wrong. */
        fun openLink(p: Map<String, String>, fallback: Project? = null): String? =
            open(p["project"], p["file"], p["line"]?.toIntOrNull(), p["endLine"]?.toIntOrNull(), fallback)

        /** Returns null when the file is being opened, or what was wrong. */
        fun open(projectName: String?, filePath: String?, line: Int?, endLine: Int?, fallback: Project? = null): String? {
            if (filePath == null) return "Missing 'file' parameter"
            val open = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
            val project = findProject(open, projectName) ?: fallback?.takeIf { !it.isDisposed }
                ?: return if (projectName == null) "Several projects are open; add project=<name> (open: ${names(open)})"
                else "Project '$projectName' is not open in this IDE (open: ${names(open)})"
            val file = resolveInProject(project, filePath)
                ?: return "'$filePath' is not a file in project '${project.name}' (${project.basePath})"

            LOG.info("[OpenCode] open link: ${file.path} line=$line in '${project.name}'")
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                ProjectUtil.focusProjectWindow(project, true)
                val descriptor = if (line != null) OpenFileDescriptor(project, file, line.coerceAtLeast(1) - 1, 0)
                else OpenFileDescriptor(project, file)
                val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, true) ?: return@invokeLater
                if (line != null) {
                    val doc = editor.document
                    if (doc.lineCount == 0) return@invokeLater
                    val start = (line - 1).coerceIn(0, doc.lineCount - 1)
                    val end = ((endLine ?: line) - 1).coerceIn(start, doc.lineCount - 1)
                    if (endLine != null) editor.selectionModel.setSelection(doc.getLineStartOffset(start), doc.getLineEndOffset(end))
                    editor.caretModel.moveToOffset(doc.getLineStartOffset(start))
                    editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
                }
            }
            return null
        }

        fun names(projects: List<Project>) = projects.joinToString { it.name }.ifEmpty { "none" }


        fun findProject(open: List<Project>, name: String?): Project? =
            if (name == null) open.singleOrNull()
            else open.firstOrNull { it.name == name }
                ?: open.firstOrNull { it.basePath?.trimEnd('/')?.substringAfterLast('/') == name }

        /** The file, if it exists and is inside the project folder (no ../ or absolute paths elsewhere). */
        fun resolveInProject(project: Project, filePath: String): VirtualFile? {
            val base = project.basePath ?: return null
            val resolved = PathUtil.resolveProjectPath(project, filePath) ?: return null
            if (!isInside(PathUtil.toSystemIndependentPath(base), resolved)) return null
            val fs = LocalFileSystem.getInstance()
            return (fs.findFileByPath(resolved) ?: fs.refreshAndFindFileByPath(resolved))?.takeIf { !it.isDirectory }
        }

        fun isInside(base: String, path: String): Boolean {
            val b = base.trimEnd('/').lowercase()
            return path.lowercase().startsWith("$b/")
        }
    }
}
