package com.goodgym.cam

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {

    @Test
    fun acceptsOnlyHttpsWithHost() {
        assertTrue(UpdatePolicy.isHttpsUrl("https://api.github.com/repos/x/y/contents/m.json"))
        assertFalse(UpdatePolicy.isHttpsUrl("http://example.com/app.apk"))
        assertFalse(UpdatePolicy.isHttpsUrl("ftp://example.com/app.apk"))
        assertFalse(UpdatePolicy.isHttpsUrl("https:///no-host"))
        assertFalse(UpdatePolicy.isHttpsUrl(""))
        assertFalse(UpdatePolicy.isHttpsUrl("not a url"))
    }

    @Test
    fun knownLengthMustBeFullyReceived() {
        assertTrue(UpdatePolicy.isComplete(2853160, 2853160))
        assertFalse(UpdatePolicy.isComplete(2853160, 2853159))
        assertFalse(UpdatePolicy.isComplete(2853160, 0))
    }

    @Test
    fun unknownLengthSkipsCompletenessCheck() {
        assertTrue(UpdatePolicy.isComplete(-1, 123))
        assertTrue(UpdatePolicy.isComplete(0, 0))
    }
}
