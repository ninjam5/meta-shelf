package dev.questshelf.privileged

import java.io.Closeable
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import kotlin.concurrent.thread

/**
 * A small stand-in for the headset's adbd, for tests on the PC: it speaks enough of the ADB
 * protocol (connect, RSA key authentication, shell v2) for the real `dadb` client in
 * [DadbLinkOpener] to connect, be asked to approve its key, and run commands.
 *
 * Keys are checked for real: a signature is accepted only if it verifies against a public key
 * in [trustedKeys], like adbd after the user ticked "Always allow".
 */
class FakeAdbd(
    /** What to do with a key that is not trusted yet (the "Allow USB debugging?" prompt). */
    @Volatile var onNewKey: NewKey = NewKey.Approve(rememberIt = true),
    /** Answers to shell commands, by exact text. */
    private val answer: (String) -> ShellResult = { ShellResult(0, "") },
) : Closeable {

    sealed interface NewKey {
        /** The user taps Allow after [delayMs]; with [rememberIt] ("Always allow") the key is trusted from then on. */
        data class Approve(val rememberIt: Boolean, val delayMs: Long = 0) : NewKey

        /** The user does not allow it. */
        data object Reject : NewKey

        /** Nobody answers: the connection just waits. */
        data object NoAnswer : NewKey
    }

    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    /** Public keys (the text adbd keeps in adb_keys) the "user" allowed with Always allow. */
    val trustedKeys: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Every shell command received, in order. */
    val commands: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** How many times a new key was offered for approval. */
    @Volatile
    var prompts = 0
        private set

    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())

    init {
        thread(isDaemon = true, name = "fake-adbd") {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                sockets += socket
                thread(isDaemon = true, name = "fake-adbd-connection") {
                    try {
                        socket.use { serve(it.getInputStream(), it.getOutputStream()) }
                    } catch (e: Exception) {
                        // The client went away; nothing to do in a test double.
                    }
                }
            }
        }
    }

    override fun close() {
        server.close()
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
    }

    private class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun serve(input: InputStream, output: OutputStream) {
        val data = DataInputStream(input)
        val first = read(data)
        check(first.command == CNXN) { "expected CNXN" }

        val token = ByteArray(20).also { SecureRandom().nextBytes(it) }
        write(output, AUTH, AUTH_TOKEN, 0, token)
        val signed = read(data)
        check(signed.command == AUTH && signed.arg0 == AUTH_SIGNATURE) { "expected a signature" }

        if (synchronized(trustedKeys) { trustedKeys.none { verifies(it, token, signed.payload) } }) {
            // Unknown key: ask for the public key, then it is up to the "user".
            write(output, AUTH, AUTH_TOKEN, 0, token)
            val offered = read(data)
            check(offered.command == AUTH && offered.arg0 == AUTH_RSA_PUBLIC) { "expected a public key" }
            val key = String(offered.payload).trimEnd('\u0000')
            prompts++
            when (val decision = onNewKey) {
                is NewKey.Approve -> {
                    Thread.sleep(decision.delayMs)
                    if (decision.rememberIt) trustedKeys += key
                }
                NewKey.Reject -> {
                    write(output, AUTH, AUTH_TOKEN, 0, token)
                    return
                }
                NewKey.NoAnswer -> {
                    while (true) read(data)
                }
            }
        }
        write(output, CNXN, 0x01000000, 1024 * 1024, "device::ro.product.name=fake;features=shell_v2,cmd".toByteArray())

        var nextId = 100
        while (true) {
            val message = read(data)
            if (message.command != OPEN) continue // OKAY and CLSE from the client need no answer here.
            val destination = String(message.payload).trimEnd('\u0000')
            val localId = message.arg0
            val remoteId = nextId++
            write(output, OKAY, remoteId, localId, null)
            val command = destination.removePrefix("shell,v2,raw:")
            commands += command
            val result = answer(command)
            if (result.output.isNotEmpty()) write(output, WRTE, remoteId, localId, shellPacket(1, result.output.toByteArray()))
            write(output, WRTE, remoteId, localId, shellPacket(3, byteArrayOf(result.exitCode.toByte())))
            write(output, CLSE, remoteId, localId, null)
        }
    }

    /** Whether [signature] is [token] signed with the private half of [publicKey] (adb's own format). */
    private fun verifies(publicKey: String, token: ByteArray, signature: ByteArray): Boolean {
        val raw = Base64.getDecoder().decode(publicKey.substringBefore(' '))
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val words = buffer.int
        buffer.int // n0inv
        val modulusLe = ByteArray(words * 4).also { buffer.get(it) }
        buffer.position(buffer.position() + words * 4) // rr
        val exponent = BigInteger.valueOf(buffer.int.toLong())
        val modulus = BigInteger(1, modulusLe.reversedArray())
        val expected = BigInteger(1, SHA1_PADDING + token)
        return BigInteger(1, signature).modPow(exponent, modulus) == expected
    }

    private fun shellPacket(id: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(id.toByte()).putInt(payload.size).put(payload).array()

    private fun read(input: DataInputStream): Message {
        val header = ByteArray(24)
        input.readFully(header)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val arg0 = b.int
        val arg1 = b.int
        val length = b.int
        val payload = ByteArray(length).also { input.readFully(it) }
        return Message(command, arg0, arg1, payload)
    }

    @Synchronized
    private fun write(output: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray?) {
        val body = payload ?: ByteArray(0)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(body.size)
            .putInt(body.sumOf { it.toInt() and 0xff }).putInt(command xor -1)
        output.write(header.array())
        output.write(body)
        output.flush()
    }

    private companion object {
        const val AUTH = 0x48545541
        const val CNXN = 0x4e584e43
        const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f
        const val CLSE = 0x45534c43
        const val WRTE = 0x45545257
        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSA_PUBLIC = 3

        /** PKCS#1 v1.5 padding for a 2048-bit key around a SHA-1 DigestInfo, as adbd checks it. */
        val SHA1_PADDING: ByteArray = byteArrayOf(0x00, 0x01) +
            ByteArray(218) { 0xff.toByte() } +
            byteArrayOf(0x00) +
            byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
    }
}
