package io.github.brownkemosabe.dynamoscrobble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Names Android remembers from earlier versions. Changing one breaks Notification access or home-screen icons on update. */
class UpgradeNamesTest {
    private val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.exists() }.readText()

    @Test fun notificationAccessKeepsItsRegisteredName() {
        assertEquals("com.example.listenbrainzpoweramp.PowerampNotificationListener", com.example.listenbrainzpoweramp.PowerampNotificationListener::class.java.name)
        assertTrue("android:name=\"com.example.listenbrainzpoweramp.PowerampNotificationListener\"" in manifest)
    }

    @Test fun launcherEntryKeepsItsName() {
        val alias = manifest.substringAfter("<activity-alias").substringBefore("</activity-alias>")
        assertTrue("com.example.listenbrainzpoweramp.SettingsActivity" in alias && "category.LAUNCHER" in alias)
        assertEquals(1, Regex("category\\.LAUNCHER").findAll(manifest).count())
    }

    /** The policy in the app and the one in the repository must say the same. */
    @Test fun privacyTextsMatch() {
        val root = java.io.File(".").canonicalFile.let { if (it.name == "app") it.parentFile else it }
        val xml = java.io.File(root, "app/src/main/res/values/strings.xml").readText()
        val body = xml.substringAfter("<string name=\"privacy_policy_body\">").substringBefore("</string>").replace("\\n", "\n").replace("\\'", "'").replace("&amp;", "&")
        fun flat(t: String) = t.replace(Regex("\\s+"), " ").trim()
        assertTrue(flat(java.io.File(root, "PRIVACY.md").readText()).endsWith(flat(body)))
    }
}
