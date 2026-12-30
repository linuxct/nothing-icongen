package space.linuxct.nothing.icongen

import org.junit.Assert.*
import org.junit.Test

class InstallerReleaseTest {
    private val current = WirelessPeer.Release("1.0.0.20", 20, setOf("official", "second"))

    @Test fun identicalInstallationBecomesSetupOnlyAndOlderVersionsCanUpgrade() {
        assertEquals(InstallerRelease.Action.INSTALL, InstallerRelease(current, null).action)
        assertEquals(InstallerRelease.Action.SETUP, InstallerRelease(current, current).action)
        val older = current.copy(name = "1.0.0.9", code = 9)
        assertEquals(InstallerRelease.Action.UPDATE, InstallerRelease(current, older).action)
    }

    @Test fun neverReplaceAnotherPublisherOrDowngradeNameOrCode() {
        for (installed in listOf(
            current.copy(code = 21), current.copy(name = "1.0.0.19"),
            current.copy(name = "1.0.0.21", code = 19), current.copy(name = "unknown", code = 19),
            current.copy(signers = emptySet()), current.copy(signers = setOf("official")),
            current.copy(signers = setOf("official", "second", "unexpected")),
            current.copy(name = "1.0.0.19", code = 19, signers = setOf("other")),
        )) assertThrows(SetupProblem::class.java) { InstallerRelease(current, installed) }
        assertThrows(SetupProblem::class.java) { InstallerRelease(current.copy(signers = emptySet()), null) }
    }

    @Test fun anArchiveNeedsTheExactPackageReleaseAndAllVerifiedSignersEvenForSetupOnly() {
        val plan = InstallerRelease(current, current)
        fun validate(pkg: String = WirelessPeer.GENERATOR, metadata: WirelessPeer.Release = current,
                     verified: Set<String> = current.signers) = plan.validateArchive(pkg, metadata, verified)
        validate()
        assertThrows(SetupProblem::class.java) { validate(pkg = WirelessPeer.INSTALLER) }
        assertThrows(SetupProblem::class.java) { validate(metadata = current.copy(name = "1.0.0.19")) }
        assertThrows(SetupProblem::class.java) { validate(metadata = current.copy(code = 19)) }
        assertThrows(SetupProblem::class.java) { validate(metadata = current.copy(signers = setOf("other"))) }
        assertThrows(SetupProblem::class.java) { validate(verified = emptySet()) }
        assertThrows(SetupProblem::class.java) { validate(verified = setOf("official")) }
        assertThrows(SetupProblem::class.java) { validate(verified = current.signers + "other") }
    }

    @Test fun partialGrantsAndSavedCredentialsCannotConfirmUnrelatedAccess() {
        val secure = Choices(secure = true)
        val system = Choices(system = true)
        val both = Choices(secure = true, system = true, transfer = true)
        assertTrue(secure.grantsConfirmed(IWirelessSetup.SECURE_SETTINGS))
        assertFalse(system.grantsConfirmed(IWirelessSetup.SECURE_SETTINGS))
        assertFalse(secure.grantsConfirmed(IWirelessSetup.SYSTEM_SETTINGS))
        assertTrue(system.grantsConfirmed(IWirelessSetup.SYSTEM_SETTINGS))
        assertFalse(both.grantsConfirmed(IWirelessSetup.SECURE_SETTINGS or IWirelessSetup.HAS_IDENTITY))
        assertTrue(both.grantsConfirmed(IWirelessSetup.SECURE_SETTINGS or IWirelessSetup.SYSTEM_SETTINGS))
        assertFalse(Choices().any)
        assertTrue(Choices(transfer = true).grantsConfirmed(0))
    }
}
