package com.thunderstream.desktop.platform

import com.thunderstream.desktop.data.defaultAppDataDir
import java.awt.FileDialog
import java.awt.Frame
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.swing.JFileChooser
import kotlin.concurrent.thread

/**
 * Single-instance loopback IPC so clicking magnet://, ed2k://, or thunder:// in Chrome/Edge
 * forwards the link straight into the running ThunderStream window instead of opening duplicates.
 */
class SingleInstanceBridge(private val onLinkReceived: (String) -> Unit) {
    private val portFile = File(defaultAppDataDir(), "ipc.port")
    private var serverSocket: ServerSocket? = null

    fun tryForwardToExistingInstance(args: Array<String>): Boolean {
        if (!portFile.exists()) return false
        val port = portFile.readText().trim().toIntOrNull() ?: return false
        return runCatching {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 1500
                PrintWriter(socket.getOutputStream().bufferedWriter(Charsets.UTF_8), true).use { writer ->
                    val payload = args.firstOrNull { it.isNotBlank() } ?: "__ACTIVATE__"
                    writer.println(payload)
                }
            }
            true
        }.getOrDefault(false)
    }

    fun startServer() {
        runCatching {
            val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
            serverSocket = server
            portFile.writeText(server.localPort.toString(), Charsets.UTF_8)
            thread(name = "ThunderStream-IPC", isDaemon = true) {
                while (!server.isClosed) {
                    runCatching {
                        server.accept().use { client ->
                            client.soTimeout = 2000
                            val line = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                                .readLine()
                                ?.trim()
                            if (!line.isNullOrBlank()) {
                                onLinkReceived(line)
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        runCatching { portFile.delete() }
    }
}

/**
 * Registers magnet://, ed2k://, and thunder:// URL schemes under HKCU\Software\Classes
 * (per-user registry, zero UAC administrator elevation needed!).
 */
object WindowsProtocolRegistrar {
    private val SCHEMES = listOf("magnet", "ed2k", "thunder")

    fun detectCurrentExecutable(): File? {
        val processCmd = ProcessHandle.current().info().command().orElse(null)
            ?.let { File(it) }
            ?: return null
        return if (processCmd.name.equals("ThunderStream.exe", ignoreCase = true) && processCmd.exists()) {
            processCmd
        } else {
            null
        }
    }

    fun isRegistered(): Boolean {
        val exe = detectCurrentExecutable()
        return runCatching {
            val proc = ProcessBuilder("reg", "query", "HKCU\\Software\\Classes\\magnet\\shell\\open\\command", "/ve")
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            if (exe != null) out.contains(exe.absolutePath, ignoreCase = true)
            else out.contains("ThunderStream.exe", ignoreCase = true)
        }.getOrDefault(false)
    }

    fun register(): Result<String> = runCatching {
        val exe = detectCurrentExecutable()
            ?: throw IllegalStateException("请运行打包后的 ThunderStream.exe 再启用浏览器协议接管（开发预览模式不支持直接写入 exe 路径）。")
        val exePath = exe.absolutePath
        for (scheme in SCHEMES) {
            val rootKey = "HKCU\\Software\\Classes\\$scheme"
            runReg("add", rootKey, "/ve", "/d", "URL:$scheme Protocol (ThunderStream)", "/f")
            runReg("add", rootKey, "/v", "URL Protocol", "/d", "", "/f")
            runReg("add", "$rootKey\\DefaultIcon", "/ve", "/d", "\"$exePath\",0", "/f")
            runReg("add", "$rootKey\\shell\\open\\command", "/ve", "/d", "\"$exePath\" \"%1\"", "/f")
        }
        "已成功关联 magnet://、ed2k://、thunder:// 浏览器协议！"
    }

    fun unregister(): Result<String> = runCatching {
        for (scheme in SCHEMES) {
            runCatching { runReg("delete", "HKCU\\Software\\Classes\\$scheme", "/f") }
        }
        "已取消 magnet://、ed2k://、thunder:// 浏览器协议关联。"
    }

    private fun runReg(vararg args: String) {
        val proc = ProcessBuilder("reg", *args).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) throw IllegalStateException("reg ${args.joinToString(" ")} 失败: $output")
    }
}

object WindowsSystemActions {
    fun openInExplorer(target: File) {
        runCatching {
            if (target.isFile) {
                ProcessBuilder("explorer.exe", "/select,${target.absolutePath}").start()
            } else {
                val dir = if (target.exists()) target else target.parentFile ?: return
                ProcessBuilder("explorer.exe", dir.absolutePath).start()
            }
        }
    }

    fun chooseFile(title: String, extensions: Set<String>): File? {
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        if (extensions.isNotEmpty()) {
            dialog.file = extensions.joinToString(";") { "*.$it" }
            dialog.setFilenameFilter { _, name ->
                val ext = name.substringAfterLast('.', "").lowercase()
                ext in extensions
            }
        }
        dialog.isVisible = true
        val dir = dialog.directory
        val file = dialog.file
        dialog.dispose()
        return if (dir != null && file != null) File(dir, file) else null
    }

    fun chooseDirectory(title: String, initialDir: File): File? {
        val chooser = JFileChooser(initialDir.takeIf { it.exists() }).apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        val result = chooser.showOpenDialog(null)
        return if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }
}
