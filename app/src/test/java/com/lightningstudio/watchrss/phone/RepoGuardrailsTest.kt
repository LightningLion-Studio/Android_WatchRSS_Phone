package com.lightningstudio.watchrss.phone

import com.lightningstudio.watchrss.phone.connection.ip.IP_SYNC_PORT_CANDIDATES
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Executable repository guardrails converted from AGENTS.md / CLAUDE.md / docs prose rules.
 */
class RepoGuardrailsTest {

    @Test
    fun `inbound external intent handlers use showContentError instead of showError`() {
        val homeActivity = File("src/main/java/com/lightningstudio/watchrss/phone/HomeActivity.kt").readText()
        val importSharedFileBody = extractFunctionBody(homeActivity, "private fun importSharedFile(")
        val handleInboundIntentBody = extractFunctionBody(homeActivity, "private fun handleInboundIntent(")

        assertFalse(
            "importSharedFile must use viewModel.showContentError(...) so errors surface regardless of active pager page",
            importSharedFileBody.contains("viewModel.showError(")
        )
        assertFalse(
            "handleInboundIntent must use viewModel.showContentError(...) so errors surface regardless of active pager page",
            handleInboundIntentBody.contains("viewModel.showError(")
        )
        assertTrue(
            "importSharedFile should report failures via viewModel.showContentError(...)",
            importSharedFileBody.contains("viewModel.showContentError(")
        )
        assertTrue(
            "handleInboundIntent should report failures via viewModel.showContentError(...)",
            handleInboundIntentBody.contains("viewModel.showContentError(")
        )
    }

    @Test
    fun `activities use Compose exclusively with no XML layout files`() {
        val resDir = File("src/main/res")
        val xmlLayouts = resDir.listFiles()
            ?.filter { it.isDirectory && (it.name == "layout" || it.name.startsWith("layout-")) }
            ?.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "xml" }.toList() }
            .orEmpty()
        assertTrue(
            "Unexpected XML layout files found (Compose-only repo): ${xmlLayouts.map { it.path }}",
            xmlLayouts.isEmpty()
        )
    }

    @Test
    fun `only approved closed-source binary lives in app libs`() {
        val libsDir = File("libs")
        val binaries = libsDir.listFiles()
            ?.filter { it.isFile && it.extension in setOf("aar", "jar") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        assertEquals(
            "Only the approved OPPO Push SDK AAR may live in app/libs without explicit approval",
            listOf("com.heytap.msp_V3.7.1.aar"),
            binaries
        )
    }

    @Test
    fun `oppo push credentials are wired via productionSetting and never hardcoded`() {
        val buildGradle = File("build.gradle.kts").readText()
        assertTrue(
            buildGradle.contains("""productionSetting("WATCHRSS_OPPO_PUSH_APP_KEY")""")
        )
        assertTrue(
            buildGradle.contains("""productionSetting("WATCHRSS_OPPO_PUSH_APP_SECRET")""")
        )

        val mainSources = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val hardcodedPattern = Regex("""WATCHRSS_OPPO_PUSH_APP_(KEY|SECRET)\s*=\s*"[^"]+"""")
        mainSources.forEach { file ->
            assertFalse(
                "Hard-coded OPPO Push credential detected in ${file.path}",
                hardcodedPattern.containsMatchIn(file.readText())
            )
        }
    }

    @Test
    fun `prohibited connection permissions are absent from manifest`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.NEARBY_WIFI_DEVICES"
        ).forEach { permission ->
            assertFalse(
                "Manifest must not declare prohibited permission $permission",
                manifest.contains(permission)
            )
        }
    }

    @Test
    fun `pairing protocol and viewmodel package stays decoupled from Compose UI`() {
        val pairingDir = File("src/main/java/com/lightningstudio/watchrss/phone/pairing")
        assertTrue("Expected pairing package directory", pairingDir.isDirectory)
        val composeImports = pairingDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("import androidx.compose.") }
            .map { it.name }
            .toList()
        assertTrue(
            "pairing package must stay separate from Compose UI layout: $composeImports",
            composeImports.isEmpty()
        )
    }

    @Test
    fun `bluetooth proxy IP sync port range stays in signed-short bounds and avoids audio probe port`() {
        assertFalse("IP_SYNC_PORT_CANDIDATES must not be empty", IP_SYNC_PORT_CANDIDATES.isEmpty())
        assertTrue(
            "OPPO watch Bluetooth proxy truncates ports >= 32768 via signed short (see docs/bluetooth-proxy-ip-sync.md)",
            IP_SYNC_PORT_CANDIDATES.first >= 1 && IP_SYNC_PORT_CANDIDATES.last <= 32_767
        )
        assertFalse(
            "Port 18765 is reserved for LocalAudioProbeServer",
            18_765 in IP_SYNC_PORT_CANDIDATES
        )
    }

    @Test
    fun `phone companion database defines and registers contiguous migrations up to declared version`() {
        val dbSource = File("src/main/java/com/lightningstudio/watchrss/phone/data/db/PhoneCompanionDatabase.kt").readText()
        val versionMatch = Regex("""@Database\([\s\S]*?version\s*=\s*(\d+)""").find(dbSource)
        assertNotNull("@Database version missing in PhoneCompanionDatabase.kt", versionMatch)
        val version = versionMatch!!.groupValues[1].toInt()
        val containerText = File("src/main/java/com/lightningstudio/watchrss/phone/PhoneCompanionContainer.kt").readText()
        val companionClass = PhoneCompanionDatabase.Companion::class.java

        for (from in 1 until version) {
            val fieldName = "MIGRATION_${from}_${from + 1}"
            val getterName = "get$fieldName"
            val hasGetter = companionClass.methods.any { it.name == getterName }
            assertTrue("Missing $fieldName on PhoneCompanionDatabase.Companion", hasGetter)
            assertTrue(
                "PhoneCompanionContainer must register PhoneCompanionDatabase.$fieldName",
                containerText.contains("PhoneCompanionDatabase.$fieldName")
            )
        }
    }

    private fun extractFunctionBody(source: String, signaturePrefix: String): String {
        val start = source.indexOf(signaturePrefix)
        assertTrue("Could not find $signaturePrefix", start >= 0)
        val openBrace = source.indexOf('{', start)
        assertTrue("Could not find opening brace for $signaturePrefix", openBrace >= 0)
        var depth = 0
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openBrace, i + 1)
                }
            }
        }
        error("Unclosed function body for $signaturePrefix")
    }
}
