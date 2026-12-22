package com.thunderstream.desktop.platform

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.win32.StdCallLibrary
import com.thunderstream.desktop.data.defaultAppDataDir
import java.awt.Desktop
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
import javax.swing.UIManager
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
            val key = "Software\\Classes\\magnet\\shell\\open\\command"
            if (!Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, key)) return false
            val cmd = Advapi32Util.registryGetStringValue(WinReg.HKEY_CURRENT_USER, key, "")
            if (exe != null) cmd.contains(exe.absolutePath, ignoreCase = true)
            else cmd.contains("ThunderStream.exe", ignoreCase = true)
        }.getOrDefault(false)
    }

    fun register(): Result<String> = runCatching {
        val exe = detectCurrentExecutable()
            ?: throw IllegalStateException("请运行打包后的 ThunderStream.exe 再启用浏览器协议接管（开发预览模式不支持直接写入 exe 路径）。")
        val exePath = exe.absolutePath
        for (scheme in SCHEMES) {
            val rootKey = "Software\\Classes\\$scheme"
            val iconKey = "$rootKey\\DefaultIcon"
            val cmdKey = "$rootKey\\shell\\open\\command"

            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, rootKey)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, rootKey, "", "URL:$scheme Protocol (ThunderStream)")
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, rootKey, "URL Protocol", "")

            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, iconKey)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, iconKey, "", "\"$exePath\",0")

            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, cmdKey)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, cmdKey, "", "\"$exePath\" \"%1\"")
        }
        "已成功关联 magnet://、ed2k://、thunder:// 浏览器协议！"
    }

    fun unregister(): Result<String> = runCatching {
        for (scheme in SCHEMES) {
            val rootKey = "Software\\Classes\\$scheme"
            runCatching {
                if (Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, rootKey)) {
                    deleteKeyRecursively(rootKey)
                }
            }
        }
        "已取消 magnet://、ed2k://、thunder:// 浏览器协议关联。"
    }

    private fun deleteKeyRecursively(keyPath: String) {
        val subKeys = runCatching {
            Advapi32Util.registryGetKeys(WinReg.HKEY_CURRENT_USER, keyPath)
        }.getOrDefault(emptyArray())
        for (sub in subKeys) {
            deleteKeyRecursively("$keyPath\\$sub")
        }
        Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, keyPath)
    }
}

private interface NativeShell32Select : StdCallLibrary {
    fun ILCreateFromPathW(pszPath: WString): Pointer?
    fun ILFree(pidl: Pointer?)
    fun SHOpenFolderAndSelectItems(pidlFolder: Pointer, cidl: Int, apidl: Pointer?, dwFlags: Int): Int

    companion object {
        val INSTANCE: NativeShell32Select by lazy {
            Native.load("shell32", NativeShell32Select::class.java)
        }
    }
}

object WindowsSystemActions {
    /**
     * Accurately opens Windows Explorer and selects [target] via native Win32 SHOpenFolderAndSelectItems
     * (handles spaces, parentheses, commas, and CJK paths cleanly without explorer.exe quoting bugs).
     */
    fun openInExplorer(target: File) {
        thread(name = "ThunderStream-Explorer", isDaemon = true) {
            runCatching {
                val canonical = runCatching { target.canonicalFile }.getOrDefault(target.absoluteFile)
                if (canonical.exists() && canonical.isFile) {
                    val hrInit = Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_APARTMENTTHREADED)
                    try {
                        val pidl = NativeShell32Select.INSTANCE.ILCreateFromPathW(WString(canonical.path))
                        if (pidl != null) {
                            try {
                                val hr = NativeShell32Select.INSTANCE.SHOpenFolderAndSelectItems(pidl, 0, null, 0)
                                if (hr == 0) return@thread
                            } finally {
                                NativeShell32Select.INSTANCE.ILFree(pidl)
                            }
                        }
                    } finally {
                        if (hrInit.toInt() == 0 || hrInit.toInt() == 1) {
                            Ole32.INSTANCE.CoUninitialize()
                        }
                    }
                    // Fallback: open parent folder cleanly
                    canonical.parentFile?.takeIf { it.exists() }?.let { Desktop.getDesktop().open(it) }
                } else {
                    val dir = when {
                        canonical.exists() && canonical.isDirectory -> canonical
                        canonical.parentFile?.exists() == true -> canonical.parentFile
                        else -> return@thread
                    }
                    Desktop.getDesktop().open(dir)
                }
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
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
        val chooser = JFileChooser(initialDir.takeIf { it.exists() }).apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        val result = chooser.showOpenDialog(null)
        return if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }
}
