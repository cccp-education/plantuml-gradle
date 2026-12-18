package plantuml

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Publication guard for issue #5 (rollout): `plantuml-plugin` published the
 * workspace BOM platform (its `kotlin-stdlib 2.5.0` constraint) and a direct
 * `kotlin-stdlib-jdk8`. The BOM is build-time only and the stdlib is compileOnly.
 */
class PublishedKotlinStdBoundaryTest {
    private val build = File(System.getProperty("user.dir")).resolve("build.gradle.kts").readText()

    @Test
    fun `the workspace BOM is build-time only, never published`() {
        assertTrue(build.contains("compileOnly(platform("), "the workspace BOM must stay compileOnly (issue #5)")
        assertFalse(build.contains("implementation(platform("), "publishing the BOM leaks its kotlin-stdlib constraint")
    }

    @Test
    fun `the Kotlin stdlib is compileOnly, never published`() {
        assertTrue(build.contains("compileOnly(kotlin(\"stdlib-jdk8\"))"), "kotlin-stdlib-jdk8 must stay compileOnly")
        assertFalse(
            Regex("""\b(implementation|api)\(kotlin\("stdlib""").containsMatchIn(build),
            "kotlin-stdlib must never be published",
        )
    }
}
