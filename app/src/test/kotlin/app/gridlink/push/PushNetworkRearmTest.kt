package app.gridlink.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The network coming back re-arms push at once instead of leaving every login to the end of its
 * wait. The arm itself is executed; its wiring in [PushService], which the JVM cannot instantiate,
 * is pinned by its source text, whole statements with their arguments. Not covered: which
 * connectivity changes the watcher reports, and that a re-arm on a device gets its sockets back.
 */
class PushNetworkRearmTest {

    @Test fun `the network arm opens a new generation`() {
        assertEquals(8, networkArm(generation = 7).gen)
        assertEquals(1, networkArm(generation = 0).gen)
    }

    @Test fun `the network arm is never user-initiated, so the gap's mail is announced`() {
        assertEquals(false, networkArm(generation = 7).userInitiated)
    }

    @Test fun `the network arm line names the generation it opens`() {
        assertEquals(
            "Push re-armed for every login by the network coming back (generation 8)",
            PushReconnect.networkArmLine(8),
        )
    }

    @Test fun `the watcher starts once the service is in the foreground, and only then`() {
        val create = statementsOf("override fun onCreate() {")
        assertEquals(
            listOf(
                "} catch (e: RuntimeException) {",
                "Log.w(TAG, \"startForeground refused; fallback poll carries delivery\", e)",
                "stopSelf()",
                "return",
                "}",
                "connectivity = ConnectivityWatcher(this) { main.post { onNetworkBack() } }",
                "connectivity?.start()",
            ),
            create.dropWhile { !it.startsWith("} catch (e: RuntimeException)") },
        )
    }

    @Test fun `the watcher stops with the service`() {
        val destroy = statementsOf("override fun onDestroy() {")
        assertEquals(
            "a watcher left registered keeps arming a destroyed service",
            listOf("connectivity?.stop()"),
            destroy.filter { "connectivity" in it },
        )
    }

    @Test fun `the network arm runs on the main thread, as the start command's does`() {
        assertEquals(
            listOf("private val main = Handler(Looper.getMainLooper())"),
            code().filter { "Handler(" in it },
        )
        assertEquals(
            listOf(
                "if (instance !== this) return",
                "val arm = networkArm(generation)",
                "generation = arm.gen",
                "Log.i(TAG, PushReconnect.networkArmLine(arm.gen))",
                "scope.launch { reconnectAll(arm.gen, arm.userInitiated) }",
            ),
            statementsOf("private fun onNetworkBack() {"),
        )
        assertEquals(
            "generation is written by the start command and the network arm, both on the main thread",
            listOf("private var generation = 0", "generation = arm.gen", "val gen = ++generation"),
            code().filter { Regex("""(\+\+generation|generation = )""").containsMatchIn(it) },
        )
    }

    @Test fun `the watcher's connectivity verdict decides nothing in the service`() {
        assertEquals(
            emptyList<String>(),
            code().filter { Regex("""\b(online|reportSuccess|reportFailure)\b""").containsMatchIn(it) },
        )
        assertEquals(
            listOf("connectivity = ConnectivityWatcher(this) { main.post { onNetworkBack() } }"),
            code().filter { "ConnectivityWatcher(" in it },
        )
    }

    private fun statementsOf(signature: String): List<String> {
        val lines = source().lines()
        val start = lines.indexOfFirst { it.trim() == signature }
        assertTrue("signature not found in PushService: $signature", start >= 0)
        val body = lines.drop(start + 1).takeWhile { it != "    }" }
        assertTrue("function $signature is not closed at member indentation", body.size < lines.size - start - 1)
        return body.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") }
    }

    private fun code(): List<String> =
        source().lines().map { it.trim() }
            .filterNot { it.isEmpty() || it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    private fun source(): String =
        File(repoRoot, "app/src/main/kotlin/app/gridlink/push/PushService.kt").readText()

    private companion object {
        val repoRoot: File by lazy {
            generateSequence(File("").absoluteFile) { it.parentFile }
                .firstOrNull { File(it, "app/src/main/res/values/strings.xml").isFile }
                ?: error("cannot locate the checkout from ${File("").absolutePath}")
        }
    }
}
