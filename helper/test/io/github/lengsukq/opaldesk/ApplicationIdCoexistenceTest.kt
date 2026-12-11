package io.github.lengsukq.opaldesk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Locks every runtime identifier this fork changes to the installed applicationId
 * `com.chendx.opaldesk`, and keeps the Kotlin and Java [BridgeProtocol][io.github.lengsukq.opaldesk.protocol.BridgeProtocol]
 * copies byte-identical on the cross-process wire names.
 *
 * Why this test exists: the upstream release-signed `io.github.lengsukq.opaldesk` and this
 * debug-signed build must coexist on one device. They share a code namespace, a daemon class name
 * and a shell uid=2000, so anything still spelled with the upstream package — an abstract socket
 * name, an implicit broadcast action, a provider authority, a daemon directory — silently makes the
 * two builds fight over the same resource. Each identifier is duplicated across Gradle, the
 * manifest, a Kotlin constant and a Java constant, which is exactly the shape that drifts when only
 * one side is edited.
 */
class ApplicationIdCoexistenceTest {

    /** Walks up from the test working directory to the repo root (the dir holding settings.gradle.kts). */
    private val rootDir: File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "settings.gradle.kts").isFile && File(it, "helper/AndroidManifest.xml").isFile }
        ?: error("repo root (settings.gradle.kts + helper/AndroidManifest.xml) not found from ${File(".").absolutePath}")
    private val helperDir: File = File(rootDir, "helper")

    private fun read(relative: String): String = File(rootDir, relative).readText()

    @Test
    fun `applicationId is the fork package and namespace stays upstream`() {
        assertEquals("com.chendx.opaldesk", BuildConfig.APPLICATION_ID)
        val buildFile = read("helper/build.gradle.kts")
        assertTrue(
            "helper/build.gradle.kts must set the forked applicationId",
            buildFile.contains("applicationId = \"com.chendx.opaldesk\""),
        )
        assertTrue(
            "namespace is the code namespace and must NOT follow the applicationId",
            buildFile.contains("namespace = \"io.github.lengsukq.opaldesk\""),
        )
    }

    @Test
    fun `daemon helper package follows the applicationId`() {
        // The daemon resolves the helper, grants it runtime permissions and launches its activities
        // with BridgeBuildConfig.HELPER_PACKAGE; the value is generated from this Gradle property.
        val bridgeBuildFile = read("bridge/build.gradle.kts")
        assertTrue(bridgeBuildFile.contains("helperPackage.set(\"com.chendx.opaldesk\")"))
    }

    @Test
    fun `provider authority is forked in manifest and both protocol constants`() {
        val authority = "com.chendx.opaldesk.provider"
        assertEquals(authority, io.github.lengsukq.opaldesk.protocol.BridgeProtocol.PROVIDER_AUTHORITY)
        assertTrue(
            "Manifest BridgeProvider authority must match PROVIDER_AUTHORITY",
            read("helper/AndroidManifest.xml").contains("android:authorities=\"$authority\""),
        )
        val java = read("bridge/src/io/github/lengsukq/opaldesk/daemon/ipc/BridgeProtocol.java")
        assertTrue(
            "Java HELPER_PROVIDER_AUTHORITY must match the Kotlin constant",
            java.contains("HELPER_PROVIDER_AUTHORITY = \"$authority\";"),
        )
    }

    @Test
    fun `kotlin and java bridge protocol agree on every cross-process identifier`() {
        // These four strings cross a process boundary. The two BridgeProtocol files cannot import
        // each other (different modules), so parity is asserted from source text.
        val kotlin = read("helper/src/io/github/lengsukq/opaldesk/protocol/BridgeProtocol.kt")
        val java = read("bridge/src/io/github/lengsukq/opaldesk/daemon/ipc/BridgeProtocol.java")
        fun kotlinConstant(name: String): String =
            Regex("const val $name = \"([^\"]+)\"").find(kotlin)?.groupValues?.get(1)
                ?: error("Kotlin BridgeProtocol.$name not found")
        fun javaConstant(name: String): String =
            Regex("String $name = \"([^\"]+)\";").find(java)?.groupValues?.get(1)
                ?: error("Java BridgeProtocol.$name not found")

        val pairs = listOf(
            "BINDER_DESC" to kotlinConstant("BINDER_DESC"),
            "CTL_SOCKET_NAME" to kotlinConstant("CTL_SOCKET_NAME"),
            "ACTION_NEED_BINDER" to kotlinConstant("ACTION_NEED_BINDER"),
        )
        for ((name, kotlinValue) in pairs) {
            assertEquals("BridgeProtocol.$name differs between Kotlin and Java", kotlinValue, javaConstant(name))
        }
        assertEquals(
            "PROVIDER_AUTHORITY / HELPER_PROVIDER_AUTHORITY differ between Kotlin and Java",
            io.github.lengsukq.opaldesk.protocol.BridgeProtocol.PROVIDER_AUTHORITY,
            javaConstant("HELPER_PROVIDER_AUTHORITY"),
        )
    }

    @Test
    fun `no cross-process identifier still uses the upstream package`() {
        // Upstream and this build would otherwise bind the same abstract socket or handle the same
        // implicit broadcast. Nothing under these names may keep the upstream prefix.
        val upstream = "io.github.lengsukq.opaldesk"
        val offenders = mutableListOf<String>()
        fun check(label: String, value: String) {
            if (value.startsWith(upstream)) offenders += "$label=$value"
        }
        with(io.github.lengsukq.opaldesk.protocol.BridgeProtocol) {
            check("BINDER_DESC", BINDER_DESC)
            check("CTL_SOCKET_NAME", CTL_SOCKET_NAME)
            check("ACTION_NEED_BINDER", ACTION_NEED_BINDER)
            check("PROVIDER_AUTHORITY", PROVIDER_AUTHORITY)
        }
        check("ACTION_KEYMAP", io.github.lengsukq.opaldesk.ACTION_KEYMAP)
        check("ACTION_KEYMAP_SELFTEST", io.github.lengsukq.opaldesk.ACTION_KEYMAP_SELFTEST)
        check(
            "ACTION_REGION_SCREENSHOT",
            io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.ACTION_REGION_SCREENSHOT,
        )
        assertTrue("Forked identifiers still use the upstream prefix: $offenders", offenders.isEmpty())
    }

    @Test
    fun `daemon disk root is forked in daemon storage and every launcher script`() {
        // jar, logs, config and PID scratch all live under this root. If it matched the upstream
        // build, whichever version activated second would overwrite the other's jar and config.
        val root = "/data/local/tmp/opaldesk-cdx"
        val storage = read("bridge/src/io/github/lengsukq/opaldesk/daemon/util/DaemonStorage.java")
        assertTrue(storage.contains("public static final String ROOT = LEGACY_ROOT + \"/opaldesk\" + RUNTIME_SUFFIX;"))
        assertTrue(storage.contains("RUNTIME_SUFFIX = \"-cdx\""))

        val scripts = read("helper/src/io/github/lengsukq/opaldesk/adb/DaemonBootstrapScripts.kt")
        assertTrue(scripts.contains("const val STORAGE_ROOT = \"$root\""))
        val startScript = read("start_opaldesk.sh")
        assertTrue(startScript.contains("HELPER_PKG=\"com.chendx.opaldesk\""))
        assertTrue(startScript.contains("DAEMON_JAR=\"$root/bin/opaldesk.jar\""))

        // No launcher may still point a daemon artefact at the upstream root. Comments may cite the
        // upstream path to explain the guard, so only code lines are inspected.
        val upstreamRoot = Regex("/data/local/tmp/opaldesk/")
        fun codeLines(text: String): List<String> =
            text.lines().filterNot { it.trimStart().startsWith("#") || it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
        for (file in listOf("start_opaldesk.sh", "scripts/dev-deploy.sh", "scripts/adb-wireless-deploy.sh")) {
            val offending = codeLines(read(file)).filter { upstreamRoot.containsMatchIn(it) }
            assertTrue("$file still references the upstream daemon root: $offending", offending.isEmpty())
        }
        val scriptOffending = codeLines(scripts).filter { upstreamRoot.containsMatchIn(it) }
        assertTrue("DaemonBootstrapScripts still references the upstream daemon root: $scriptOffending", scriptOffending.isEmpty())
    }

    @Test
    fun `launcher alive and kill checks never match the upstream daemon by process name`() {
        // Both builds run the identical `app_process … OpalDeskDaemon` command line as uid=2000, so a
        // name-based pgrep/pkill sees and kills BOTH. Every alive/kill site must instead select by
        // this build's CLASSPATH in /proc/<pid>/environ (the only per-build marker in the process).
        val scripts = read("helper/src/io/github/lengsukq/opaldesk/adb/DaemonBootstrapScripts.kt")
        val startScript = read("start_opaldesk.sh")
        for ((label, text) in listOf("DaemonBootstrapScripts.kt" to scripts, "start_opaldesk.sh" to startScript)) {
            assertFalse(
                "$label must not pgrep/pkill by the shared OpalDeskDaemon process name",
                Regex("p(grep|kill)\\b[^\\n]*OpalDeskDaemon").containsMatchIn(text),
            )
            assertTrue(
                "$label must select this build's daemon by its CLASSPATH in /proc/<pid>/environ",
                text.contains("/proc/[0-9]*/environ") && text.contains("CLASSPATH="),
            )
        }
    }

    @Test
    fun `implicit broadcast actions are forked and declared by the manifest filter`() {
        // `am broadcast -a <action> -p <pkg>` is implicit: the upstream helper would also receive it
        // if the action string were shared.
        val manifest = read("helper/AndroidManifest.xml")
        for (action in listOf(
            io.github.lengsukq.opaldesk.ACTION_KEYMAP,
            io.github.lengsukq.opaldesk.ACTION_KEYMAP_SELFTEST,
        )) {
            assertTrue(action.startsWith("com.chendx.opaldesk."))
            assertTrue("Manifest must declare $action", manifest.contains("<action android:name=\"$action\" />"))
        }
    }

    @Test
    fun `shortcuts target the forked applicationId`() {
        val shortcuts = read("helper/res/xml/shortcuts.xml")
        val targets = Regex("android:targetPackage=\"([^\"]+)\"").findAll(shortcuts).map { it.groupValues[1] }.toList()
        assertTrue("shortcuts.xml must declare at least one shortcut", targets.isNotEmpty())
        assertEquals("Every shortcut must launch this build", emptyList<String>(), targets.filter { it != BuildConfig.APPLICATION_ID })
    }

    @Test
    fun `launcher label distinguishes this build from upstream in every locale`() {
        val appName = helperDir.resolve("res/values/strings.xml").readText()
        val appNameZh = helperDir.resolve("res/values-zh/strings.xml").readText()
        fun label(text: String): String =
            Regex("<string name=\"app_name\">([^<]*)</string>").find(text)?.groupValues?.get(1)
                ?: error("app_name not found")
        assertEquals("en and zh app_name must stay paired", label(appName), label(appNameZh))
        assertTrue(
            "app_name must be distinguishable from the upstream 'OpalDesk' label",
            label(appName) != "OpalDesk" && label(appName).contains("cdx"),
        )
    }
}
