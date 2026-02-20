package ai.opencode.ide.jetbrains

import ai.opencode.ide.jetbrains.util.PathUtil

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * A tiny HTTP server embedded in each project's plugin instance.
 * Listens for file-open requests and opens them in the correct IntelliJ project window.
 *
 * Port convention: OpenCode port + 10000 (e.g., OpenCode on 6428 -> FileServer on 16428)
 *
 * Usage from terminal:
 *   curl "http://localhost:16428/open?file=src/Main.kt&line=42"
 *
 * iTerm2 Semantic History (Run command):
 *   /usr/bin/curl -s "http://localhost:16428/open?file=\1&line=\2"
 */
class OpenCodeFileServer(
    private val project: Project,
    private val openCodePort: Int
) {
    private val logger = Logger.getInstance(OpenCodeFileServer::class.java)
    private var server: HttpServer? = null

    val port: Int get() = openCodePort + PORT_OFFSET

    fun start() {
        try {
            val listenPort = port
            val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", listenPort), 0)
            httpServer.executor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "OpenCode-FileServer-$listenPort").apply { isDaemon = true }
            }
            httpServer.createContext("/open") { exchange -> handleOpen(exchange) }
            httpServer.createContext("/status") { exchange -> handleStatus(exchange) }
            httpServer.start()
            server = httpServer
            logger.info("[OpenCode] FileServer started on port $listenPort for project '${project.name}' (OpenCode port $openCodePort)")
        } catch (e: Exception) {
            logger.warn("[OpenCode] Failed to start FileServer on port $port: ${e.message}")
        }
    }

    fun stop() {
        server?.let {
            it.stop(0)
            logger.info("[OpenCode] FileServer stopped (port $port)")
        }
        server = null
    }

    private fun handleOpen(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod != "GET") {
                sendResponse(exchange, 405, "Method not allowed")
                return
            }

            val params = parseQuery(exchange.requestURI)
            val filePath = params["file"]
            if (filePath.isNullOrBlank()) {
                sendResponse(exchange, 400, "Missing 'file' parameter")
                return
            }

            val line = params["line"]?.toIntOrNull()
            val endLine = params["endLine"]?.toIntOrNull() ?: line

            logger.info("[OpenCode] FileServer: open file='$filePath' line=$line project='${project.name}'")

            val result = resolveAndOpenFile(filePath, line, endLine)
            if (result != null) {
                sendResponse(exchange, 404, result)
            } else {
                sendResponse(exchange, 200, "OK")
            }
        } catch (e: Exception) {
            logger.error("[OpenCode] FileServer error", e)
            sendResponse(exchange, 500, "Internal error: ${e.message}")
        }
    }

    private fun handleStatus(exchange: HttpExchange) {
        val json = """{"project":"${project.name}","basePath":"${project.basePath}","openCodePort":$openCodePort,"fileServerPort":$port}"""
        exchange.responseHeaders.set("Content-Type", "application/json")
        sendResponse(exchange, 200, json)
    }

    /**
     * Resolves the file and schedules it to open in the editor.
     * If the path doesn't resolve directly, strips leading path segments
     * (e.g., "platform/src/Main.kt" -> "src/Main.kt") to handle cases where
     * OpenCode runs from a parent directory of the IntelliJ project root.
     * Returns null on success, or an error message string if resolution fails.
     */
    private fun resolveAndOpenFile(filePath: String, startLine: Int?, endLine: Int?): String? {
        val virtualFile = resolveFile(filePath)
        if (virtualFile == null) {
            val msg = "File not found: '$filePath' (basePath=${project.basePath})"
            logger.warn("[OpenCode] FileServer: $msg")
            return msg
        }

        val descriptor = if (startLine != null) {
            val targetLine = startLine.coerceAtLeast(1)
            OpenFileDescriptor(project, virtualFile, targetLine - 1, 0)
        } else {
            OpenFileDescriptor(project, virtualFile)
        }

        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater

            // Bring the correct project window to front
            val frame = WindowManager.getInstance().getFrame(project)
            if (frame != null) {
                frame.toFront()
                IdeFocusManager.getInstance(project).requestFocusInProject(
                    frame.mostRecentFocusOwner ?: frame, project
                )
            }

            val editor = FileEditorManager.getInstance(project).openTextEditor(descriptor, true)
            if (editor != null && startLine != null) {
                val document = editor.document
                val startIndex = (startLine - 1).coerceIn(0, document.lineCount - 1)
                val endIndex = (endLine ?: startLine).minus(1).coerceIn(startIndex, document.lineCount - 1)
                val startOffset = document.getLineStartOffset(startIndex)
                val endOffset = document.getLineEndOffset(endIndex)

                editor.selectionModel.setSelection(startOffset, endOffset)
                editor.caretModel.moveToOffset(startOffset)
                editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
        }
        return null // success
    }

    /**
     * Tries to resolve a file path against the project root.
     * If the direct path doesn't exist, progressively strips leading path segments
     * to handle the case where the path includes a parent directory prefix.
     * e.g., "platform/src/Main.kt" with basePath ending in "/platform"
     *       -> tries "platform/src/Main.kt" first, then "src/Main.kt"
     */
    private fun resolveFile(filePath: String): com.intellij.openapi.vfs.VirtualFile? {
        val fs = LocalFileSystem.getInstance()

        // Try the path as-is first
        val directPath = PathUtil.resolveProjectPath(project, filePath)
        if (directPath != null) {
            val vf = fs.refreshAndFindFileByPath(directPath)
            if (vf != null) return vf
        }

        // Strip leading segments one at a time
        var remaining = filePath
        while (remaining.contains("/")) {
            remaining = remaining.substringAfter("/")
            val resolved = PathUtil.resolveProjectPath(project, remaining) ?: continue
            val vf = fs.refreshAndFindFileByPath(resolved)
            if (vf != null) {
                logger.info("[OpenCode] FileServer: resolved '$filePath' -> '$remaining' (stripped prefix)")
                return vf
            }
        }

        return null
    }

    private fun parseQuery(uri: URI): Map<String, String> {
        val query = uri.rawQuery ?: return emptyMap()
        return query.split("&").mapNotNull { param ->
            val parts = param.split("=", limit = 2)
            if (parts.size == 2) {
                java.net.URLDecoder.decode(parts[0], "UTF-8") to java.net.URLDecoder.decode(parts[1], "UTF-8")
            } else null
        }.toMap()
    }

    private fun sendResponse(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        const val PORT_OFFSET = 10000
    }
}
