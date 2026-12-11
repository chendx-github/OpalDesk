package io.github.lengsukq.opaldesk

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Code namespace: `android:name=".X"` resolves against this, and classes live under it. */
private const val NAMESPACE = "io.github.lengsukq.opaldesk"
/**
 * Installed applicationId of this fork. It differs from [NAMESPACE] on purpose (the upstream
 * release-signed app must coexist with this debug-signed build), and implicit-broadcast actions
 * are prefixed with it so `am broadcast` never reaches the other installed build.
 */
private const val APPLICATION_ID = "com.chendx.opaldesk"
private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
private val COMPONENT_TAGS = listOf("application", "activity", "service", "receiver", "provider")

/** Components whose classes live in a dependency jar, not under `helper/src`. */
private val LIBRARY_COMPONENTS = setOf(
    "androidx.core.content.FileProvider",
    "rikka.shizuku.ShizukuProvider",
)

/**
 * Receivers reached only through an explicit `Intent(ctx, X::class.java)`, so they deliberately
 * declare no `<intent-filter>`: a filter would widen them to every app that knows the action string.
 * Adding a receiver here requires that reason to stay true.
 */
private val EXPLICIT_ONLY_RECEIVERS = mapOf(
    "$NAMESPACE.PairingActionReceiver" to
        "exported=false; sent from BridgeService as Intent(ctx, PairingActionReceiver::class.java)",
)

/** `"<APPLICATION_ID>.<ACTION>"` literals that a receiver's own source file defines. */
private val CUSTOM_ACTION_LITERAL = Regex("\"($APPLICATION_ID[^\"]*)\"")

/**
 * Structural guard for every component this app declares in `helper/AndroidManifest.xml`.
 *
 * The build never validates `android:name` against the sources, so a renamed, dropped or mis-filed
 * component only shows up as a dead entry path on a device. The incident this test exists for:
 * `am broadcast -a com.chendx.opaldesk.KEYMAP_SELFTEST -p <pkg>` completed with zero
 * receivers while the rescue receiver was declared *without* an `<intent-filter>`, so the adb
 * escape hatch the release notes promise silently did nothing.
 *
 * Three checks, all against the checked-in manifest and sources:
 * 1. every `.X` component name resolves to a `class`/`object` declaration under `helper/src`;
 * 2. every package-prefixed action in the manifest is quoted somewhere in `helper/src`;
 * 3. every `<receiver>` declares the package-prefixed action constants its own source file defines
 *    — i.e. a receiver reached by an implicit `am broadcast` must filter those actions.
 */
class ManifestComponentRoutingTest {

    private val helperDir: File = resolveHelperDir()
    private val manifestFile: File = File(helperDir, "AndroidManifest.xml")

    @Test
    fun `every manifest component has a class under helper src`() {
        val sourceTexts = sourceFiles().map { it.readText() }
        val missing = manifestComponents().mapNotNull { component ->
            if (component.binaryName in LIBRARY_COMPONENTS) return@mapNotNull null
            val simpleName = component.binaryName.substringAfterLast('.')
            val declared = sourceTexts.any { text -> declarationRegex(simpleName).containsMatchIn(text) }
            if (declared) {
                null
            } else {
                "<${component.tag} android:name=\"${component.declaredName}\"> has no `class $simpleName` " +
                    "under helper/src (manifest components are not validated by the build)"
            }
        }
        assertTrue(missing.joinToString("\n"), missing.isEmpty())
    }

    @Test
    fun `every custom action in the manifest is referenced by helper src`() {
        val sourceJoined = sourceFiles().joinToString("\n") { it.readText() }
        val unreferenced = manifestComponents()
            .flatMap { it.filterActions }
            .filter { it.startsWith("$APPLICATION_ID.") }
            .filterNot { sourceJoined.contains("\"$it\"") }
        assertTrue(
            "Manifest declares custom action(s) no helper source quotes: $unreferenced " +
                "(a filter for an action nothing handles is dead weight, and usually means the " +
                "handler constant was renamed or deleted)",
            unreferenced.isEmpty(),
        )
    }

    @Test
    fun `manifest receivers declare the custom actions their class handles`() {
        val violations = mutableListOf<String>()
        for (receiver in manifestComponents().filter { it.tag == "receiver" }) {
            if (receiver.binaryName in EXPLICIT_ONLY_RECEIVERS) continue
            val sourceFile = declaringSourceFile(receiver.binaryName) ?: continue
            val handled = CUSTOM_ACTION_LITERAL.findAll(sourceFile.readText())
                .map { it.groupValues[1] }
                .toSet()
            val unfiltered = handled - receiver.filterActions
            if (unfiltered.isNotEmpty()) {
                val declared = receiver.filterActions.ifEmpty { setOf("no custom action") }
                violations += "<receiver android:name=\"${receiver.declaredName}\"> handles $unfiltered " +
                    "but its <intent-filter> declares $declared (an implicit `am broadcast -a … -p …` " +
                    "then resolves to zero receivers)"
            }
        }
        assertTrue(violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun `keymap rescue receiver is reachable from an implicit broadcast`() {
        val receiver = manifestComponents()
            .single { it.binaryName == "$NAMESPACE.KeyMappingBroadcastReceiver" }
        assertTrue(
            "The adb rescue receiver must filter both entry actions, otherwise " +
                "`am broadcast -a <action> -p $APPLICATION_ID` matches nothing",
            receiver.filterActions.containsAll(setOf(ACTION_KEYMAP, ACTION_KEYMAP_SELFTEST)),
        )
        // The DUMP guard is the security property of this receiver: `adb shell` (uid 2000) holds it,
        // ordinary apps do not, so they can never toggle the keyboard mapping.
        assertTrue(
            "The adb rescue receiver must stay guarded by android.permission.DUMP",
            receiver.element.getAttributeNS(ANDROID_NS, "permission") == "android.permission.DUMP",
        )
    }

    private data class ManifestComponent(
        val tag: String,
        val declaredName: String,
        val element: Element,
        val filterActions: Set<String>,
    ) {
        /** `.X` is shorthand for `<namespace>/X`; library components use their full name. */
        val binaryName: String = if (declaredName.startsWith(".")) NAMESPACE + declaredName else declaredName
    }

    private fun manifestComponents(): List<ManifestComponent> {
        val document = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifestFile)
        return COMPONENT_TAGS.flatMap { tag ->
            document.getElementsByTagName(tag).toElementList().mapNotNull { element ->
                val name = element.getAttributeNS(ANDROID_NS, "name")
                if (name.isEmpty()) {
                    null
                } else {
                    ManifestComponent(tag, name, element, intentFilterActions(element))
                }
            }
        }
    }

    /** Actions declared directly in one component's own `<intent-filter>` children. */
    private fun intentFilterActions(component: Element): Set<String> =
        component.directChildren("intent-filter")
            .flatMap { it.directChildren("action") }
            .map { it.getAttributeNS(ANDROID_NS, "name") }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun declaringSourceFile(binaryName: String): File? {
        val regex = declarationRegex(binaryName.substringAfterLast('.'))
        return sourceFiles().firstOrNull { regex.containsMatchIn(it.readText()) }
    }

    private fun declarationRegex(simpleName: String): Regex =
        Regex("""(?:^|\s)(?:class|object)\s+${Regex.escape(simpleName)}(?:\s|\()""", RegexOption.MULTILINE)

    /** Main source roots of `:helper`, mirroring `sourceSets["main"]` in helper/build.gradle.kts. */
    private fun sourceFiles(): List<File> =
        listOf("src", "../shared/input/src", "../shared/network/src")
            .map { File(helperDir, it) }
            .filter { it.isDirectory }
            .flatMap { root ->
                root.walkTopDown()
                    .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                    .toList()
            }

    private fun resolveHelperDir(): File =
        listOf(File("."), File("helper"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "AndroidManifest.xml").isFile }
            ?: error("AndroidManifest.xml not found from ${File(".").absolutePath}")

    private fun NodeList.toElementList(): List<Element> =
        (0 until length).mapNotNull { item(it) as? Element }

    private fun Element.directChildren(tag: String): List<Element> =
        childNodes.toElementList().filter { it.tagName == tag }
}
