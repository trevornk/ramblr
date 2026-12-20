package com.trevornk.ramblr

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Guards the Android 17 Advanced Protection (AAPM) accessibility-tool declaration across every
 * accessibility-service config in the package (Refs #448).
 *
 * AccessibilityManagerService.getPermittedServicesStrictApm permits a package to run accessibility
 * services under Advanced Protection only when EVERY accessibility service in that package
 * declares android:isAccessibilityTool="true" — one non-tool service blocks the whole package.
 */
class AccessibilityToolDeclarationTest {

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        const val AAPM_FAILURE_REASON =
            "Refs #448: Android 17 Advanced Protection (getPermittedServicesStrictApm) requires " +
                "every accessibility service in the package to declare " +
                "android:isAccessibilityTool=\"true\"; one non-tool service blocks the whole package."

        val XML_COMMENT_REGEX = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
        val ROOT_ACCESSIBILITY_SERVICE_REGEX =
            Regex("""^\s*(?:<\?xml[^?]*\?>\s*)*<accessibility-service(?:\s|>|/)""")
        val ACCESSIBILITY_SERVICE_OPEN_TAG_REGEX =
            Regex("""<accessibility-service(?=[\s/>])([^>]*)>""", RegexOption.DOT_MATCHES_ALL)
        val IS_ACCESSIBILITY_TOOL_TRUE_REGEX =
            Regex("""(?<=\s)android:isAccessibilityTool\s*=\s*"true"(?=[\s/]|\z)""")
    }

    private fun appRelativeFile(path: String): File =
        File(path).takeIf { it.exists() } ?: File("app/$path")

    private fun xmlDir(): File {
        val dir = appRelativeFile("src/main/res/xml")
        assertTrue(
            "Expected XML resource directory at ${dir.path}. $AAPM_FAILURE_REASON",
            dir.isDirectory,
        )
        return dir
    }

    private fun manifestFile(): File {
        val file = appRelativeFile("src/main/AndroidManifest.xml")
        assertTrue(
            "Expected manifest at ${file.path}. $AAPM_FAILURE_REASON",
            file.isFile,
        )
        return file
    }

    private fun stripXmlComments(xml: String): String = xml.replace(XML_COMMENT_REGEX, "")

    private fun isAccessibilityServiceConfig(xml: String): Boolean =
        ROOT_ACCESSIBILITY_SERVICE_REGEX.containsMatchIn(stripXmlComments(xml))

    private fun declaresAccessibilityToolTrue(xml: String): Boolean {
        val withoutComments = stripXmlComments(xml)
        val openTagAttrs = ACCESSIBILITY_SERVICE_OPEN_TAG_REGEX.find(withoutComments)
            ?.groupValues
            ?.get(1)
            ?: return false
        return IS_ACCESSIBILITY_TOOL_TRUE_REGEX.containsMatchIn(openTagAttrs)
    }

    private fun discoverAccessibilityServiceConfigs(): List<File> =
        xmlDir()
            .listFiles { file -> file.isFile && file.extension.equals("xml", ignoreCase = true) }
            .orEmpty()
            .sortedBy { it.name }
            .filter { file -> isAccessibilityServiceConfig(file.readText()) }

    @Test
    fun `every accessibility-service config declares isAccessibilityTool true`() {
        val configs = discoverAccessibilityServiceConfigs()
        assertTrue(
            "Expected at least two <accessibility-service> configs under src/main/res/xml " +
                "(found ${configs.size}: ${configs.map { it.name }}). $AAPM_FAILURE_REASON",
            configs.size >= 2,
        )

        for (config in configs) {
            assertTrue(
                "${config.path} must declare android:isAccessibilityTool=\"true\" outside XML comments. " +
                    AAPM_FAILURE_REASON,
                declaresAccessibilityToolTrue(config.readText()),
            )
        }
    }

    @Test
    fun `every manifest accessibility service points at a checked accessibility-service config`() {
        val checkedConfigs = discoverAccessibilityServiceConfigs()
        assertTrue(
            "Expected at least two <accessibility-service> configs under src/main/res/xml " +
                "(found ${checkedConfigs.size}: ${checkedConfigs.map { it.name }}). $AAPM_FAILURE_REASON",
            checkedConfigs.size >= 2,
        )
        val checkedConfigNames = checkedConfigs.map { it.name }.toSet()

        val manifest = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile())

        val services = manifest.getElementsByTagName("service")
        val accessibilityServiceRefs = mutableListOf<Pair<String, String>>()
        for (i in 0 until services.length) {
            val service = services.item(i) as Element
            val serviceName = service.getAttributeNS(ANDROID_NAMESPACE, "name")
            val metaDataNodes = service.getElementsByTagName("meta-data")
            for (j in 0 until metaDataNodes.length) {
                val metaData = metaDataNodes.item(j) as Element
                if (metaData.getAttributeNS(ANDROID_NAMESPACE, "name") == "android.accessibilityservice") {
                    val resource = metaData.getAttributeNS(ANDROID_NAMESPACE, "resource")
                    accessibilityServiceRefs += serviceName to resource
                }
            }
        }

        assertTrue(
            "Expected at least two <service> elements in src/main/AndroidManifest.xml with " +
                "android.accessibilityservice meta-data (found ${accessibilityServiceRefs.size}). " +
                AAPM_FAILURE_REASON,
            accessibilityServiceRefs.size >= 2,
        )

        for ((serviceName, resource) in accessibilityServiceRefs) {
            assertTrue(
                "Manifest service $serviceName has android.accessibilityservice meta-data " +
                    "resource '$resource', expected an @xml/<name> reference to a checked config. " +
                    AAPM_FAILURE_REASON,
                resource.startsWith("@xml/"),
            )
            val expectedFileName = "${resource.removePrefix("@xml/")}.xml"
            assertTrue(
                "Manifest service $serviceName references $resource ($expectedFileName), which is " +
                    "not in the checked <accessibility-service> config set $checkedConfigNames. " +
                    AAPM_FAILURE_REASON,
                expectedFileName in checkedConfigNames,
            )
            val configFile = appRelativeFile("src/main/res/xml/$expectedFileName")
            assertTrue(
                "Manifest service $serviceName points at ${configFile.path}, which does not " +
                    "declare android:isAccessibilityTool=\"true\" outside XML comments. " +
                    AAPM_FAILURE_REASON,
                declaresAccessibilityToolTrue(configFile.readText()),
            )
        }
    }

    @Test
    fun `commented-out isAccessibilityTool flag does not satisfy declaration check`() {
        val commentedOnly = """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- android:isAccessibilityTool="true" -->
            <accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
                android:accessibilityEventTypes="typeViewFocused"
                <!-- android:isAccessibilityTool="true" -->
                android:canRetrieveWindowContent="true" />
        """.trimIndent()
        assertFalse(
            "A commented-out android:isAccessibilityTool=\"true\" must not pass the check. " +
                AAPM_FAILURE_REASON,
            declaresAccessibilityToolTrue(commentedOnly),
        )

        val falseFlag = """
            <?xml version="1.0" encoding="utf-8"?>
            <accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
                android:isAccessibilityTool="false" />
        """.trimIndent()
        assertFalse(
            "android:isAccessibilityTool=\"false\" must not pass the check. $AAPM_FAILURE_REASON",
            declaresAccessibilityToolTrue(falseFlag),
        )
    }
}
