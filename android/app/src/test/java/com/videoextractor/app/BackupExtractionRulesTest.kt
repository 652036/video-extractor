package com.videoextractor.app

import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import org.xmlpull.v1.XmlPullParser
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupExtractionRulesTest {

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private val EXPECTED_EXCLUDED_DOMAINS = setOf("root", "file", "database", "sharedpref", "external")
    }

    private fun resolveMergedDebugManifest(): File {
        val candidates = listOf(
            File("build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml"),
            File("build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"),
            File("build/intermediates/packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "Merged debug AndroidManifest.xml not found in expected Gradle intermediate paths: " +
                    candidates.joinToString { it.absolutePath }
            )
    }

    @Test
    fun mergedManifestDisablesBackupAndDeclaresBothRuleXmls() {
        val manifestFile = resolveMergedDebugManifest()
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(manifestFile)
        val appNodes = doc.getElementsByTagName("application")
        assertEquals("Expected a single <application> element in merged manifest", 1, appNodes.length)

        val appElement = appNodes.item(0) as Element
        assertEquals("false", appElement.getAttributeNS(ANDROID_NS, "allowBackup"))
        assertEquals("@xml/data_extraction_rules", appElement.getAttributeNS(ANDROID_NS, "dataExtractionRules"))
        assertEquals("@xml/backup_rules", appElement.getAttributeNS(ANDROID_NS, "fullBackupContent"))

        val app = ApplicationProvider.getApplicationContext<Application>()
        val allowBackupFlag = app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP
        assertEquals("ApplicationInfo.FLAG_ALLOW_BACKUP must be disabled", 0, allowBackupFlag)
    }

    @Test
    fun dataExtractionRulesExcludeAppAndWebViewStorageFromCloudAndDeviceTransfer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val parser = app.resources.getXml(R.xml.data_extraction_rules)

        val sectionExcludes = mutableMapOf<String, MutableSet<Pair<String, String>>>()
        val sectionIncludes = mutableMapOf<String, Int>()
        var currentSection: String? = null

        parser.use { xml ->
            var eventType = xml.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> when (xml.name) {
                        "cloud-backup", "device-transfer" -> {
                            currentSection = xml.name
                            sectionExcludes.putIfAbsent(xml.name, mutableSetOf())
                            sectionIncludes.putIfAbsent(xml.name, 0)
                        }
                        "exclude" -> {
                            val section = currentSection
                            assertNotNull("<exclude> must be nested inside <cloud-backup> or <device-transfer>", section)
                            val domain = xml.getAttributeValue(null, "domain")
                            val path = xml.getAttributeValue(null, "path")
                            assertNotNull("<exclude> must declare domain", domain)
                            assertNotNull("<exclude> must declare path", path)
                            sectionExcludes[section!!]!!.add(domain to path)
                        }
                        "include" -> {
                            val section = currentSection
                            if (section != null) {
                                sectionIncludes[section] = (sectionIncludes[section] ?: 0) + 1
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (xml.name == currentSection) {
                            currentSection = null
                        }
                    }
                }
                eventType = xml.next()
            }
        }

        for (section in listOf("cloud-backup", "device-transfer")) {
            assertTrue("Missing <$section> section in data_extraction_rules.xml", sectionExcludes.containsKey(section))
            assertEquals("Expected no <include> rules in <$section>", 0, sectionIncludes[section])

            val excludes = sectionExcludes[section]!!
            for (domain in EXPECTED_EXCLUDED_DOMAINS) {
                assertTrue(
                    "Expected <$section> to exclude domain=\"$domain\" path=\".\"",
                    excludes.contains(domain to "."),
                )
            }
        }
    }

    @Test
    fun legacyBackupRulesExcludeAppAndWebViewStorage() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val parser = app.resources.getXml(R.xml.backup_rules)

        val excludes = mutableSetOf<Pair<String, String>>()
        var includeCount = 0
        var sawRootTag = false

        parser.use { xml ->
            var eventType = xml.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    when (xml.name) {
                        "full-backup-content" -> sawRootTag = true
                        "exclude" -> {
                            val domain = xml.getAttributeValue(null, "domain")
                            val path = xml.getAttributeValue(null, "path")
                            assertNotNull("<exclude> must declare domain", domain)
                            assertNotNull("<exclude> must declare path", path)
                            excludes.add(domain to path)
                        }
                        "include" -> includeCount++
                    }
                }
                eventType = xml.next()
            }
        }

        assertTrue("Expected <full-backup-content> root tag in backup_rules.xml", sawRootTag)
        assertEquals("Expected no <include> rules in backup_rules.xml", 0, includeCount)
        assertFalse("Expected at least one <exclude> rule in backup_rules.xml", excludes.isEmpty())
        for (domain in EXPECTED_EXCLUDED_DOMAINS) {
            assertTrue(
                "Expected backup_rules.xml to exclude domain=\"$domain\" path=\".\"",
                excludes.contains(domain to "."),
            )
        }
    }
}
