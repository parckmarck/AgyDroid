package io.evanescia.agydroid.core.runtime

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** A bridge session owns both its listener and all accepted connections. */
internal class LoopbackListener(private val server: ServerSocket) {
    private val clients = mutableSetOf<Socket>()
    val isClosed get() = server.isClosed

    fun start(name: String, handle: (Socket) -> Unit) {
        thread(isDaemon = true, name = "$name-accept") {
            while (!isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    close()
                    break
                }
                if (!synchronized(clients) { !isClosed && clients.size < 16 && clients.add(socket) }) {
                    runCatching { socket.close() }
                    continue
                }
                thread(isDaemon = true, name = "$name-client") {
                    try {
                        handle(socket)
                    } catch (_: IOException) {
                        // Disconnected or timed out while reading a request.
                    } catch (error: RuntimeException) {
                        // Never include raw HTTP input, tokens or URLs in the log.
                        android.util.Log.w(name, "Bridge request failed: ${error.javaClass.simpleName}")
                    } finally {
                        runCatching { socket.close() }
                        synchronized(clients) { clients.remove(socket) }
                    }
                }
            }
        }
    }

    fun close() {
        runCatching { server.close() }
        synchronized(clients) { clients.toList() }.forEach { runCatching { it.close() } }
    }
}
