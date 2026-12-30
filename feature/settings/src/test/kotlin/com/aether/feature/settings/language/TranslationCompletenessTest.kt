package com.aether.feature.settings.language

import com.aether.core.database.prefs.AppLanguage
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

/**
 * Automated Zero-Latin Pure Persian UI guard.
 *
 * Enforces across every Android module (app, core, and feature):
 * 1. Every translatable string and plural uses Pure Persian with zero Latin letters (`A-Z`, `a-z`) and zero ASCII digits (`0-9`).
 * 2. The app name is `پیام‌رسان`.
 * 3. Only the `fa` locale is shipped in `locales_config.xml` and no legacy `values-{ar,es,fr,hi}` resource folders exist.
 */
class TranslationCompletenessTest {
    private val moduleRes = File("src/main/res")
    private val repoRoot: File = generateSequence(File(".").canonicalFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }

    private fun allDefaultStringFiles(): List<File> {
        val roots = listOf(File(repoRoot, "app"), File(repoRoot, "core"), File(repoRoot, "feature"))
        return roots.flatMap { base ->
            if (!base.isDirectory) return@flatMap emptyList()
            base.walkTopDown()
                .filter { it.isFile && it.extension == "xml" && it.parentFile?.name == "values" }
                .filter { it.path.replace('\\', '/').contains("/src/main/res/values/") }
                .toList()
        }.sortedBy { it.path }
    }

    @Test
    fun `every translatable Android UI string across all modules contains zero Latin letters and zero ASCII digits`() {
        val xmlFiles = allDefaultStringFiles()
        assertTrue(xmlFiles.size >= 15, "expected at least 15 values/*.xml files, found ${xmlFiles.size}")
        val latinViolations = mutableListOf<String>()
        val digitViolations = mutableListOf<String>()
        var checkedStrings = 0
        var appName: String? = null

        val factory = DocumentBuilderFactory.newInstance()
        for (file in xmlFiles) {
            val doc = factory.newDocumentBuilder().parse(file)
            val root = doc.documentElement
            if (root.tagName != "resources") continue
            val relPath = file.relativeTo(repoRoot).path.replace('\\', '/')
            val children = root.childNodes
            for (i in 0 until children.length) {
                val el = children.item(i) as? Element ?: continue
                if (el.getAttribute("translatable") == "false") continue
                val entries = when (el.tagName) {
                    "string" -> listOf(el.getAttribute("name") to el.textContent)
                    "plurals" -> {
                        val pname = el.getAttribute("name")
                        val items = el.getElementsByTagName("item")
                        (0 until items.length).map { idx ->
                            val item = items.item(idx) as Element
                            "$pname[${item.getAttribute("quantity")}]" to item.textContent
                        }
                    }
                    else -> emptyList()
                }
                for ((name, raw) in entries) {
                    checkedStrings++
                    if (relPath == "app/src/main/res/values/strings.xml" && name == "app_name") {
                        appName = raw.trim()
                    }
                    val cleaned = ESCAPE_SEQUENCE.replace(PRINTF_SPECIFIER.replace(raw, ""), "")
                    if (LATIN_LETTER.containsMatchIn(cleaned)) {
                        latinViolations += "$relPath:$name -> $raw"
                    }
                    if (ASCII_DIGIT.containsMatchIn(cleaned)) {
                        digitViolations += "$relPath:$name -> $raw"
                    }
                }
            }
        }

        assertTrue(checkedStrings > 1_000, "expected > 1000 strings audited, got $checkedStrings")
        assertEquals("پیام‌رسان", appName, "app_name must be پیام‌رسان")
        assertEquals(emptyList<String>(), latinViolations, "Found Latin letters in UI strings")
        assertEquals(emptyList<String>(), digitViolations, "Found ASCII digits in UI strings")
    }

    @Test
    fun `default settings strings only use positional arguments`() {
        val file = File(moduleRes, "values/strings.xml").readText()
        assertTrue(!Regex("%[sd]").containsMatchIn(file), "use %1\$s / %1\$d positional arguments")
    }

    @Test
    fun `locales config ships only Persian and no legacy non-Persian resource directories remain`() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(moduleRes, "xml/locales_config.xml"))
        val locales = doc.getElementsByTagName("locale")
        val tags = (0 until locales.length).map { (locales.item(it) as Element).getAttribute("android:name") }.toSet()
        assertEquals(setOf("fa"), tags)
        assertEquals(setOf("fa"), AppLanguage.entries.map { it.tag }.toSet())

        val legacyDirs = listOf("app", "core", "feature").flatMap { dir ->
            File(repoRoot, dir).walkTopDown()
                .filter { it.isDirectory && it.name in LEGACY_LOCALE_DIRS }
                .filter { it.path.replace('\\', '/').contains("/src/main/res/") }
                .map { it.relativeTo(repoRoot).path }
                .toList()
        }
        assertEquals(emptyList<String>(), legacyDirs, "Legacy non-Persian resource directories must be removed")
    }

    private companion object {
        val PRINTF_SPECIFIER = Regex("%(\\d+\\$)?[-#+ 0,(]*\\d*(\\.\\d+)?[sdfxXoebBhHcCaAgG%]")
        val ESCAPE_SEQUENCE = Regex("\\\\[nt'\"@\\\\]")
        val LATIN_LETTER = Regex("[A-Za-z]")
        val ASCII_DIGIT = Regex("[0-9]")
        val LEGACY_LOCALE_DIRS = setOf("values-ar", "values-es", "values-fr", "values-hi")
    }
}
