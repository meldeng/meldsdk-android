package io.meld.sdk

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** An override for an Activity a dependency renamed merges as an orphan and silently stops applying. */
class ManifestOverridesTest {
    @Test
    fun `every Activity the SDK manifest overrides still exists`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val overridden = Regex("""<activity\s+android:name="([^"]+)"[^>]*tools:replace""")
            .findAll(manifest).map { it.groupValues[1] }.toList()

        assertFalse("no overridden Activity found", overridden.isEmpty())
        val missing = overridden.filter { runCatching { Class.forName(it, false, javaClass.classLoader) }.isFailure }
        assertTrue("$missing no longer exist; recheck the override after the dependency bump", missing.isEmpty())
    }
}
