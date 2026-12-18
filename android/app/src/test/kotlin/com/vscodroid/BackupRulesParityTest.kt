package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What may leave the device in a backup, on the two generations that read
 * different files.
 *
 * Android 11 and below read `android:fullBackupContent`; Android 12 and above
 * read `android:dataExtractionRules`. With `minSdk` 29 both are live, and an
 * app whose rules disagree backs up one set on one release and another on the
 * next. The set that matters is what is NOT in them: the SSH key generated
 * without a passphrase and the server's connection token sit under `home/` and
 * `data/`, and a rule file that stops being an allowlist, or an attribute that
 * stops naming its file, sends them to the cloud with nothing failing and
 * nothing logged.
 *
 * Reads the XML, so it proves the two files agree and the manifest names them,
 * not that a device honours them.
 */
class BackupRulesParityTest {

    private val manifest = File("src/main/AndroidManifest.xml")
    private val legacy = File("src/main/res/xml/backup_rules.xml")
    private val modern = File("src/main/res/xml/data_extraction_rules.xml")

    private fun root(file: File): Element {
        check(file.isFile) { "${file.path} not found; this test would otherwise pass by reading nothing" }
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    /** `domain:path` for every `<include>` under [parent], and the number of `<exclude>` there. */
    private fun rules(parent: Element): Pair<Set<String>, Int> {
        val includes = parent.getElementsByTagName("include")
        val set = (0 until includes.length).map { includes.item(it) as Element }
            .map { "${it.getAttribute("domain")}:${it.getAttribute("path")}" }
            .toSet()
        return set to parent.getElementsByTagName("exclude").length
    }

    private fun section(name: String): Element {
        val nodes = root(modern).getElementsByTagName(name)
        assertEquals(1, nodes.length, "data_extraction_rules.xml has no single <$name> section")
        return nodes.item(0) as Element
    }

    private val expectedAllowlist = setOf("file:home/.vscodroid/data/Machine")

    private val forbiddenPaths = setOf(
        "",
        ".",
        "home",
        "home/.ssh",
        "home/.vscodroid/data",
        "home/.vscodroid/data/token",
        "server",
        "usr",
    )

    private val forbiddenDomains = setOf("sharedpref", "root")

    private fun isNarrowAllowlist(entries: Set<String>): Boolean {
        if (entries != expectedAllowlist) return false
        return entries.none { entry ->
            val domain = entry.substringBefore(':')
            val path = entry.substringAfter(':', "")
            domain in forbiddenDomains || path in forbiddenPaths
        }
    }

    @Test
    fun `both generations back up the exact narrow allowlist and nothing is excluded by name`() {
        val old = rules(root(legacy))
        val cloud = rules(section("cloud-backup"))
        val transfer = rules(section("device-transfer"))

        assertEquals(expectedAllowlist, old.first) {
            "backup_rules.xml must contain only the exact Machine settings allowlist: $expectedAllowlist"
        }
        assertEquals(expectedAllowlist, cloud.first) {
            "<cloud-backup> must contain only the exact Machine settings allowlist: $expectedAllowlist"
        }
        assertEquals(expectedAllowlist, transfer.first) {
            "<device-transfer> must contain only the exact Machine settings allowlist: $expectedAllowlist"
        }
        assertEquals(cloud, old) {
            "backup_rules.xml (Android 11 and below) and the <cloud-backup> section of " +
                "data_extraction_rules.xml (Android 12 and above) no longer agree"
        }
        assertEquals(cloud, transfer) {
            "the <cloud-backup> and <device-transfer> sections no longer agree"
        }
        assertEquals(0, old.second) {
            "an <exclude> is back: these files are allowlists, and a denylist protects only what " +
                "somebody remembered to list"
        }
        assertEquals(0, cloud.second) {
            "<cloud-backup> must not use <exclude> elements"
        }
        assertEquals(0, transfer.second) {
            "<device-transfer> must not use <exclude> elements"
        }
    }

    @Test
    fun `broad or sensitive paths and disallowed backup domains are rejected`() {
        val sections = listOf(
            "backup_rules.xml" to rules(root(legacy)).first,
            "cloud-backup" to rules(section("cloud-backup")).first,
            "device-transfer" to rules(section("device-transfer")).first,
        )
        for ((name, entries) in sections) {
            assertTrue(isNarrowAllowlist(entries)) { "$name deviated from $expectedAllowlist: $entries" }
            for (path in forbiddenPaths) {
                assertFalse(entries.any { it.substringAfter(':', "") == path }) {
                    "$name must not back up forbidden path '$path': $entries"
                }
            }
            for (domain in forbiddenDomains) {
                assertFalse(entries.any { it.substringBefore(':') == domain }) {
                    "$name must not back up forbidden domain '$domain': $entries"
                }
            }
        }
        for (path in forbiddenPaths) {
            assertFalse(isNarrowAllowlist(setOf("file:$path")), "validator accepted forbidden path '$path'")
        }
        for (domain in forbiddenDomains) {
            assertFalse(
                isNarrowAllowlist(setOf("$domain:home/.vscodroid/data/Machine")),
                "validator accepted forbidden domain '$domain'",
            )
        }
    }

    @Test
    fun `the application names both files, so neither release falls back to everything`() {
        val application = root(manifest).getElementsByTagName("application").item(0) as Element
        assertEquals("@xml/backup_rules", application.getAttribute("android:fullBackupContent")) {
            "Android 10 and 11 read android:fullBackupContent, and without it back up the whole data directory"
        }
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules")) {
            "Android 12 and above read android:dataExtractionRules, and without it back up the whole data directory"
        }
    }

    @Test
    fun `cloud backup requires client-side encryption capabilities`() {
        val cloud = section("cloud-backup")
        assertEquals("true", cloud.getAttribute("disableIfNoEncryptionCapabilities")) {
            "cloud-backup must set disableIfNoEncryptionCapabilities=\"true\" so settings are not uploaded unencrypted"
        }
    }
}
