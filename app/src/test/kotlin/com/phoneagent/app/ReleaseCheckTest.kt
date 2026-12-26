package com.phoneagent.app

import com.phoneagent.app.bridge.ReleaseCheck
import org.junit.Assert.*
import org.junit.Test

class ReleaseCheckTest {
    private fun response(v: String) = """{"tag_name":"v$v","draft":false,"prerelease":false,
        "assets":[{"name":"bridge.apk","state":"uploaded","browser_download_url":"https://github.com/SimpleIntUser/bridge/releases/download/v$v/bridge.apk"}]}"""

    @Test fun comparesNumericComponents() {
        assertEquals("1.10.0", ReleaseCheck.parse(response("1.10.0"), "1.9.9")?.version)
        assertEquals("2.0.0", ReleaseCheck.parse(response("2.0.0"), "1.10.1")?.version)
        assertNull(ReleaseCheck.parse(response("1.2.0"), "1.2.0"))
        assertNull(ReleaseCheck.parse(response("1.1.9"), "1.2.0"))
    }

    @Test fun refusesUntrustedOrMissingFiles() {
        val valid = response("1.3.0")
        for (invalid in listOf(valid.replace("github.com", "example.org"), valid.replace("uploaded", "starter"),
            valid.replace("bridge.apk", "other.apk"), valid.replace("false", "true"), response("1.3.0-rc1"),
            response("1.3.0/extra"), "{}")) {
            assertTrue(runCatching { ReleaseCheck.parse(invalid, "1.2.0") }.isFailure)
        }
    }
}
