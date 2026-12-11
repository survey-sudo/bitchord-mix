package com.music.bitchord.devctl

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class DevctlSecurityTest {
    @Test fun shellAndRootAreTheOnlyAdmittedUids() {
        DevctlAccess.enforce(0)
        DevctlAccess.enforce(2000)
        for (uid in listOf(-1, 1, 1000, 1001, 1999, 2001, 9999, 10000, 10123, 19999, 99000, 101000, 102000)) {
            try { DevctlAccess.enforce(uid); fail("admitted UID $uid") } catch (_: SecurityException) { }
        }
    }

    @Test fun installedAppsCannotReachProviderCommandsEvenInsideTheAppProcess() {
        // Same admission used by query and every supported IPC, BEFORE request parsing/context/I/O.
        for (uid in 10000..19999) {
            val provider = DevctlProvider { uid }
            try { provider.call("v1", "pretend-shell", null); fail("admitted app UID $uid") }
            catch (_: SecurityException) { }
        }
    }

    @Test fun providerGatePrecedesIdentityClearingAndParsingAndDoesNotTrustRequestUid() {
        val source = projectFile("src/devDebug/java/com/music/bitchord/devctl/DevctlProvider.kt").readText()
        assertTrue(source.indexOf("admit() // Before") < source.indexOf("Binder.clearCallingIdentity()"))
        for (entry in listOf("getType", "call", "insert", "delete", "update", "openFile", "bulkInsert", "applyBatch", "canonicalize", "uncanonicalize", "refresh", "getStreamTypes", "getTypeAnonymous", "openAssetFile", "openTypedAssetFile")) {
            assertTrue(entry, Regex("override fun $entry\\([^\\{]+\\{\\s*admit\\(\\)").containsMatchIn(source))
        }
        assertTrue(source.contains("Binder.getCallingUid()"))
        assertFalse(source.contains("getQueryParameter(\"uid\")"))
    }

    @Test fun componentExistsOnlyInDevDebugAndCannotGrantUris() {
        val manifest = projectFile("src/devDebug/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(manifest)
        val provider = doc.getElementsByTagName("provider").item(0) as org.w3c.dom.Element
        val ns = "http://schemas.android.com/apk/res/android"
        assertEquals("false", provider.getAttributeNS(ns, "grantUriPermissions"))
        assertEquals("true", provider.getAttributeNS(ns, "exported"))
        for (path in listOf("src/main/AndroidManifest.xml", "src/dev/AndroidManifest.xml", "src/debug/AndroidManifest.xml")) {
            assertFalse(path, projectFile(path).readText().contains("devctl", ignoreCase = true))
        }
    }

    private fun projectFile(path: String): File = File(path).takeIf { it.isFile } ?: File("app", path)
}
