package com.trevornk.ramblr

import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException

/**
 * Guards the Android 17 Advanced Protection (AAPM) accessibility-tool declaration across every
 * accessibility-service config and manifest source set in the package (Refs #448).
 *
 * AccessibilityManagerService.getPermittedServicesStrictApm permits a package to run accessibility
 * services under Advanced Protection only when EVERY accessibility service in that package
 * declares android:isAccessibilityTool="true" — one non-tool service blocks the whole package.
 */
class AccessibilityToolDeclarationTest {

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        const val ACCESSIBILITY_SERVICE_ACTION = "android.accessibilityservice.AccessibilityService"
        const val ACCESSIBILITY_SERVICE_META_DATA = "android.accessibilityservice"
        const val AAPM_FAILURE_REASON =
            "Refs #448: Android 17 Advanced Protection (getPermittedServicesStrictApm) requires " +
                "every accessibility service in the package to declare " +
                "android:isAccessibilityTool=\"true\"; one non-tool service blocks the whole package."
    }

    private fun appRelativeFile(path: String): File =
        File(path).takeIf { it.exists() } ?: File("app/$path")

    private fun newDocumentBuilder(): DocumentBuilder =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder()

    private fun parseXml(file: File): Document =
        newDocumentBuilder().parse(file)

    private fun parseXml(xml: String): Document =
        newDocumentBuilder().parse(InputSource(StringReader(xml)))

    private fun parseXmlOrNull(file: File): Document? =
        try {
            parseXml(file)
        } catch (_: SAXException) {
            null
        }

    private fun xmlDirs(): List<File> {
        val resDir = appRelativeFile("src/main/res")
        assertTrue(
            "Expected main resource directory at ${resDir.path}. $AAPM_FAILURE_REASON",
            resDir.isDirectory,
        )
        val dirs = resDir
            .listFiles { file ->
                file.isDirectory && (file.name == "xml" || file.name.startsWith("xml-"))
            }
            .orEmpty()
            .sortedBy { it.name }
        assertTrue(
            "Expected at least one xml* resource directory under ${resDir.path}. " +
                AAPM_FAILURE_REASON,
            dirs.isNotEmpty(),
        )
        return dirs
    }

    private fun manifestFiles(): List<File> {
        val srcDir = appRelativeFile("src")
        assertTrue(
            "Expected source directory at ${srcDir.path}. $AAPM_FAILURE_REASON",
            srcDir.isDirectory,
        )
        val manifests = srcDir
            .listFiles { file -> file.isDirectory }
            .orEmpty()
            .sortedBy { it.name }
            .map { sourceSetDir -> File(sourceSetDir, "AndroidManifest.xml") }
            .filter { it.isFile }
        assertTrue(
            "Expected src/main/AndroidManifest.xml under ${srcDir.path}. $AAPM_FAILURE_REASON",
            manifests.any { it.parentFile?.name == "main" },
        )
        return manifests
    }

    private fun isAccessibilityServiceConfig(document: Document): Boolean =
        document.documentElement.tagName == "accessibility-service"

    private fun declaresAccessibilityToolTrue(document: Document): Boolean =
        isAccessibilityServiceConfig(document) &&
            document.documentElement.getAttributeNS(ANDROID_NAMESPACE, "isAccessibilityTool") == "true"

    private fun discoverAccessibilityServiceConfigs(): List<Pair<File, Document>> =
        xmlDirs()
            .flatMap { dir ->
                dir.listFiles { file -> file.isFile && file.extension.equals("xml", ignoreCase = true) }
                    .orEmpty()
                    .sortedBy { it.name }
            }
            .mapNotNull { file ->
                val document = parseXmlOrNull(file) ?: return@mapNotNull null
                if (isAccessibilityServiceConfig(document)) file to document else null
            }

    private fun hasAccessibilityServiceIntentFilter(service: Element): Boolean {
        val intentFilters = service.getElementsByTagName("intent-filter")
        for (i in 0 until intentFilters.length) {
            val intentFilter = intentFilters.item(i) as Element
            val actions = intentFilter.getElementsByTagName("action")
            for (j in 0 until actions.length) {
                val action = actions.item(j) as Element
                if (action.getAttributeNS(ANDROID_NAMESPACE, "name") == ACCESSIBILITY_SERVICE_ACTION) {
                    return true
                }
            }
        }
        return false
    }

    private fun accessibilityServiceMetaData(service: Element): List<Element> {
        val metaDataNodes = service.getElementsByTagName("meta-data")
        val matches = mutableListOf<Element>()
        for (i in 0 until metaDataNodes.length) {
            val metaData = metaDataNodes.item(i) as Element
            if (metaData.getAttributeNS(ANDROID_NAMESPACE, "name") == ACCESSIBILITY_SERVICE_META_DATA) {
                matches += metaData
            }
        }
        return matches
    }

    @Test
    fun `every accessibility-service config declares isAccessibilityTool true`() {
        val configs = discoverAccessibilityServiceConfigs()
        assertTrue(
            "Expected at least two <accessibility-service> configs under src/main/res/xml* " +
                "(found ${configs.size}: ${configs.map { (file, _) -> file.path }}). " +
                AAPM_FAILURE_REASON,
            configs.size >= 2,
        )

        for ((configFile, configDoc) in configs) {
            assertTrue(
                "${configFile.path} must declare android:isAccessibilityTool=\"true\". " +
                    AAPM_FAILURE_REASON,
                declaresAccessibilityToolTrue(configDoc),
            )
        }
    }

    @Test
    fun `every manifest accessibility service points at a checked accessibility-service config`() {
        val checkedConfigs = discoverAccessibilityServiceConfigs()
        assertTrue(
            "Expected at least two <accessibility-service> configs under src/main/res/xml* " +
                "(found ${checkedConfigs.size}: ${checkedConfigs.map { (file, _) -> file.path }}). " +
                AAPM_FAILURE_REASON,
            checkedConfigs.size >= 2,
        )
        val checkedConfigsByResourceName = checkedConfigs.groupBy { (file, _) -> file.nameWithoutExtension }

        var accessibilityServiceCount = 0
        for (manifestFile in manifestFiles()) {
            val manifest = parseXml(manifestFile)
            val services = manifest.getElementsByTagName("service")
            for (i in 0 until services.length) {
                val service = services.item(i) as Element
                val hasIntentFilter = hasAccessibilityServiceIntentFilter(service)
                val metaDataList = accessibilityServiceMetaData(service)
                if (!hasIntentFilter && metaDataList.isEmpty()) continue

                accessibilityServiceCount++
                val serviceName = service.getAttributeNS(ANDROID_NAMESPACE, "name").ifEmpty { "<unnamed>" }
                assertTrue(
                    "Manifest ${manifestFile.path} service $serviceName is an accessibility service " +
                        "but is missing <meta-data android:name=\"$ACCESSIBILITY_SERVICE_META_DATA\" " +
                        "android:resource=\"@xml/...\"/>. $AAPM_FAILURE_REASON",
                    metaDataList.isNotEmpty(),
                )

                for (metaData in metaDataList) {
                    val resource = metaData.getAttributeNS(ANDROID_NAMESPACE, "resource")
                    assertTrue(
                        "Manifest ${manifestFile.path} service $serviceName has " +
                            "$ACCESSIBILITY_SERVICE_META_DATA meta-data resource '$resource', " +
                            "expected an @xml/<name> reference to a checked config. $AAPM_FAILURE_REASON",
                        resource.startsWith("@xml/"),
                    )
                    val resourceName = resource.removePrefix("@xml/")
                    val matchingConfigs = checkedConfigsByResourceName[resourceName].orEmpty()
                    assertTrue(
                        "Manifest ${manifestFile.path} service $serviceName references $resource, " +
                            "which is not in the checked <accessibility-service> config set " +
                            "${checkedConfigsByResourceName.keys.sorted()}. $AAPM_FAILURE_REASON",
                        matchingConfigs.isNotEmpty(),
                    )
                    for ((configFile, configDoc) in matchingConfigs) {
                        assertTrue(
                            "Manifest ${manifestFile.path} service $serviceName points at " +
                                "${configFile.path}, which does not declare " +
                                "android:isAccessibilityTool=\"true\". $AAPM_FAILURE_REASON",
                            declaresAccessibilityToolTrue(configDoc),
                        )
                    }
                }
            }
        }

        assertTrue(
            "Expected at least two accessibility <service> elements across src/*/AndroidManifest.xml " +
                "(found $accessibilityServiceCount). $AAPM_FAILURE_REASON",
            accessibilityServiceCount >= 2,
        )
    }

    @Test
    fun `DOM check rejects commented-out or false isAccessibilityTool`() {
        val commentedOnly = parseXml(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- android:isAccessibilityTool="true" -->
            <accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
                android:accessibilityEventTypes="typeViewFocused"
                android:canRetrieveWindowContent="true">
                <!-- android:isAccessibilityTool="true" -->
            </accessibility-service>
            """.trimIndent(),
        )
        assertTrue(isAccessibilityServiceConfig(commentedOnly))
        assertFalse(
            "A commented-out android:isAccessibilityTool=\"true\" must not pass the check. " +
                AAPM_FAILURE_REASON,
            declaresAccessibilityToolTrue(commentedOnly),
        )

        val falseFlag = parseXml(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
                android:isAccessibilityTool="false" />
            """.trimIndent(),
        )
        assertTrue(isAccessibilityServiceConfig(falseFlag))
        assertFalse(
            "android:isAccessibilityTool=\"false\" must not pass the check. $AAPM_FAILURE_REASON",
            declaresAccessibilityToolTrue(falseFlag),
        )
    }

    @Test
    fun `DOM check accepts explicit isAccessibilityTool true`() {
        val trueFlag = parseXml(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
                android:accessibilityEventTypes="typeViewFocused"
                android:isAccessibilityTool="true" />
            """.trimIndent(),
        )
        assertTrue(isAccessibilityServiceConfig(trueFlag))
        assertTrue(
            "android:isAccessibilityTool=\"true\" must pass the check. $AAPM_FAILURE_REASON",
            declaresAccessibilityToolTrue(trueFlag),
        )
    }
}
