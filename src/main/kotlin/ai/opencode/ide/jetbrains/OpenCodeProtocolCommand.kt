package ai.opencode.ide.jetbrains

import ai.opencode.ide.jetbrains.util.PathUtil

import com.intellij.openapi.application.JBProtocolCommand
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager

/**
 * Handles jetbrains://opencode/open URLs for opening files in the correct project window.
 *
 * URL format:
 *   jetbrains://opencode/open?file=<path>&port=<port>[&line=<line>][&endLine=<endLine>]
 *
 * Parameters:
 *   - file:    File path (relative to project root, or absolute). URL-encoded.
 *   - port:    The OpenCode server port, used to identify which project to target.
 *   - line:    (Optional) Line number to navigate to (1-indexed).
 *   - endLine: (Optional) End line for range selection (1-indexed).
 *
 * The handler finds the IntelliJ project whose OpenCodeService is connected to the given port,
 * then opens the file in that project's editor and brings the window to the front.
 *
 * iTerm2 Semantic History configuration:
 *   Set "Run command" to:
 *     open "jetbrains://opencode/open?file=\1&port=YOUR_PORT&line=\2"
 */
class OpenCodeProtocolCommand : JBProtocolCommand("opencode") {

    private val logger = Logger.getInstance(OpenCodeProtocolCommand::class.java)

    override suspend fun execute(target: String?, parameters: Map<String, String>, fragment: String?): String? {
        logger.info("[OpenCode] Protocol command received: target=$target, params=$parameters")

        if (target != "open") {
            logger.warn("[OpenCode] Unknown protocol target: $target")
            return "Unknown command: $target"
        }

        val filePath = parameters["file"]
        if (filePath.isNullOrBlank()) {
            logger.warn("[OpenCode] Missing 'file' parameter")
            return "Missing 'file' parameter"
        }

        val portStr = parameters["port"]
        val port = portStr?.toIntOrNull()
        if (port == null) {
            logger.warn("[OpenCode] Missing or invalid 'port' parameter: $portStr")
            return "Missing or invalid 'port' parameter"
        }

        val line = parameters["line"]?.toIntOrNull()
        val endLine = parameters["endLine"]?.toIntOrNull() ?: line

        // Find the project connected to this port
        val project = findProjectByPort(port)
        if (project == null) {
            logger.warn("[OpenCode] No project connected to port $port")
            return "No project connected to OpenCode on port $port"
        }

        logger.info("[OpenCode] Opening file '$filePath' in project '${project.name}' (port $port), line=$line")

        openFileInProject(project, filePath, line, endLine)
        return null
    }

    private fun findProjectByPort(port: Int): Project? {
        val openProjects = ProjectManager.getInstance().openProjects
        for (project in openProjects) {
            if (project.isDisposed) continue
            try {
                val service = project.getService(OpenCodeService::class.java) ?: continue
                if (service.getConnectedPort() == port) {
                    return project
                }
            } catch (e: Exception) {
                logger.debug("[OpenCode] Error checking project ${project.name}: ${e.message}")
            }
        }
        return null
    }

    private fun openFileInProject(project: Project, filePath: String, startLine: Int?, endLine: Int?) {
        val resolvedPath = PathUtil.resolveProjectPath(project, filePath)
        if (resolvedPath == null) {
            logger.warn("[OpenCode] Could not resolve path: $filePath")
            return
        }

        val virtualFile = LocalFileSystem.getInstance().findFileByPath(resolvedPath)
        if (virtualFile == null) {
            logger.warn("[OpenCode] File not found: $resolvedPath")
            return
        }

        val descriptor = if (startLine != null) {
            val targetLine = startLine.coerceAtLeast(1)
            OpenFileDescriptor(project, virtualFile, targetLine - 1, 0)
        } else {
            OpenFileDescriptor(project, virtualFile)
        }

        ApplicationManager.getApplication().invokeLater {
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
    }
}
