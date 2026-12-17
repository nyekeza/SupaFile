package com.supafile.app.util

import androidx.appcompat.app.AppCompatDelegate
import com.supafile.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Tests theme resources and launcher icon configuration. */
class ThemeAndLauncherIconTest {

    @Test
    fun splashAndNightModeMapCleanlyAcrossSystemLightAndDark() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, ThemeHelper.nightModeFor(0))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, ThemeHelper.nightModeFor(1))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, ThemeHelper.nightModeFor(2))

        assertEquals(0, ThemeHelper.splashThemeResForMode(0))
        assertEquals(R.style.Theme_Supafile_Splash_Light, ThemeHelper.splashThemeResForMode(1))
        assertEquals(R.style.Theme_Supafile_Splash_Dark, ThemeHelper.splashThemeResForMode(2))
        assertNotEquals(
            ThemeHelper.splashThemeResForMode(1),
            ThemeHelper.splashThemeResForMode(2)
        )
    }

    @Test
    fun adaptiveIconAndDialogResourcesParseCleanlyWithRoyalIndigoCutoutWindow() {
        val resRoot = sequenceOf(
            File("src/main/res"),
            File("app/src/main/res"),
            File("/home/user/SupaFile/app/src/main/res")
        ).firstOrNull { it.isDirectory } ?: return

        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val xmlFiles = listOf(
            "mipmap-anydpi-v26/ic_launcher.xml",
            "mipmap-anydpi-v26/ic_launcher_round.xml",
            "drawable/ic_launcher_background.xml",
            "drawable/ic_launcher_foreground.xml",
            "drawable/ic_launcher_monochrome.xml",
            "drawable/ic_supafile_logo.xml",
            "drawable/ic_splash_logo.xml",
            "drawable/ic_shrink.xml",
            "drawable/bg_welcome_hero.xml",
            "layout/activity_welcome.xml",
            "layout/dialog_name.xml",
            "layout/dialog_images_to_pdf.xml",
            "layout/dialog_shrink_size.xml",
            "layout/drawer_header.xml",
            "values/colors.xml",
            "values-night/colors.xml",
            "values/themes.xml",
            "values-night/themes.xml",
            "values/strings.xml"
        )
        for (rel in xmlFiles) {
            val f = File(resRoot, rel)
            assertTrue("Missing $rel", f.isFile)
            dbf.newDocumentBuilder().parse(f)
        }

        // Verify adaptive icons declare background, foreground, and monochrome layers.
        for (rel in listOf("mipmap-anydpi-v26/ic_launcher.xml", "mipmap-anydpi-v26/ic_launcher_round.xml")) {
            val doc = dbf.newDocumentBuilder().parse(File(resRoot, rel))
            assertEquals(1, doc.getElementsByTagName("background").length)
            assertEquals(1, doc.getElementsByTagName("foreground").length)
            assertEquals(1, doc.getElementsByTagName("monochrome").length)
        }

        val bgText = File(resRoot, "drawable/ic_launcher_background.xml").readText()
        assertTrue("Expected Royal Indigo gradient in background", bgText.contains("#FF4F34C6"))

        val fgText = File(resRoot, "drawable/ic_launcher_foreground.xml").readText()
        assertTrue("Expected evenOdd negative-space S cutout window", fgText.contains("evenOdd"))

        val monoText = File(resRoot, "drawable/ic_launcher_monochrome.xml").readText()
        assertTrue("Expected evenOdd cutout in monochrome icon", monoText.contains("evenOdd"))

        // Verify foreground stays cleanly inside the 18..90 adaptive mask while spanning >= 50dp width.
        val fgDoc = dbf.newDocumentBuilder().parse(File(resRoot, "drawable/ic_launcher_foreground.xml"))
        val paths = fgDoc.getElementsByTagName("path")
        assertTrue(paths.length >= 8)
        val coordPairRegex = Regex("""[MLCQ]\s*([0-9]+(?:\.[0-9]+)?),([0-9]+(?:\.[0-9]+)?)""")
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        for (i in 0 until paths.length) {
            val pd = paths.item(i).attributes?.getNamedItem("android:pathData")?.nodeValue ?: continue
            for (m in coordPairRegex.findAll(pd)) {
                val x = m.groupValues[1].toDouble()
                val y = m.groupValues[2].toDouble()
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                assertTrue("Foreground x=$x outside mask [20..86]", x in 20.0..86.0)
                assertTrue("Foreground y=$y outside mask [20..86]", y in 20.0..86.0)
            }
        }
        assertTrue("Center emblem should be large (width=${maxX - minX})", (maxX - minX) >= 50.0)
    }
}

