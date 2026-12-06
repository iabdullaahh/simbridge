package io.github.sparkcyf.voicesipagent.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseTest {
    @Test
    fun numbersDecide() {
        assertTrue(GitHubRelease.newer("2.10.0", "2.9.4"))
        assertFalse(GitHubRelease.newer("2.9.4", "2.10.0"))
        assertFalse(GitHubRelease.newer("2.10.0", "2.10.0"))
    }

    @Test
    fun finalReleaseBeatsItsTestBuilds() {
        assertTrue(GitHubRelease.newer("2.10.0", "2.10.0-rc1"))
        assertTrue(GitHubRelease.newer("2.10.0", "2.10.0-beta4"))
        assertFalse(GitHubRelease.newer("2.10.0-rc1", "2.10.0"))
    }

    @Test
    fun testBuildsCompareByLabelThenNumber() {
        assertTrue(GitHubRelease.newer("2.10.0-beta10", "2.10.0-beta9"))
        assertTrue(GitHubRelease.newer("2.10.0-rc1", "2.10.0-beta4"))
        assertFalse(GitHubRelease.newer("2.10.0-beta4", "2.10.0-beta4"))
    }
}
