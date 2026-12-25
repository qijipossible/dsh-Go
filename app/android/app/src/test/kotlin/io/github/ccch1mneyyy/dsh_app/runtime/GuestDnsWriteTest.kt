package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GuestDnsWriteTest {
    @get:Rule val temporary = TemporaryFolder()
    private val servers = listOf("1.1.1.1", "2001:4860:4860::8888", "223.5.5.5")
    private val expected = "# written by dsh-app from the device's active network\n" +
        "nameserver 1.1.1.1\nnameserver 2001:4860:4860::8888\nnameserver 223.5.5.5\n" +
        "options timeout:2 attempts:2\n"

    private fun replace(from: String, to: String) {
        Files.move(File(from).toPath(), File(to).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun existing(root: File, text: String = "old configuration\n"): File =
        File(root, "etc/resolv.conf").apply { parentFile!!.mkdirs(); writeText(text) }

    private fun line(report: DnsConfigReport) = DnsConfigLog().line(report, DnsConfigSource.NETWORK, 123L, 456L)!!

    @Test fun newFileKeepsExactLegacyContents() {
        val root = temporary.newFolder()
        val report = GuestDns.writeResolvConf(root, servers, ::replace)
        assertEquals(DnsConfigOutcome.WRITTEN, report.outcome)
        assertEquals(servers, report.requestedServers)
        assertEquals(expected, File(root, "etc/resolv.conf").readText())
        assertFalse(File(root, "etc/.resolv.conf.dsh-tmp").exists())
    }

    @Test fun matchingFileDoesNotWriteOrRename() {
        val root = temporary.newFolder()
        val file = existing(root, expected)
        assertTrue(file.setLastModified(123456789000L))
        val before = file.lastModified()
        var replacements = 0
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> replacements++ }
        assertEquals(DnsConfigOutcome.UNCHANGED, report.outcome)
        assertEquals(0, replacements)
        assertEquals(before, file.lastModified())
        assertEquals(expected, file.readText())
        assertFalse(File(root, "etc/.resolv.conf.dsh-tmp").exists())
    }

    @Test fun changedSymlinkIsReplacedWithoutChangingItsReferent() {
        val root = temporary.newFolder()
        val referent = temporary.newFile().apply { writeText("other resolver\n") }
        val target = File(root, "etc/resolv.conf").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(target.toPath(), referent.toPath())
        val report = GuestDns.writeResolvConf(root, servers, ::replace)
        assertEquals(DnsConfigOutcome.WRITTEN, report.outcome)
        assertFalse(Files.isSymbolicLink(target.toPath()))
        assertEquals(expected, target.readText())
        assertEquals("other resolver\n", referent.readText())
    }

    @Test fun matchingSymlinkKeepsTheLegacyNoop() {
        val root = temporary.newFolder()
        val referent = temporary.newFile().apply { writeText(expected) }
        val target = File(root, "etc/resolv.conf").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(target.toPath(), referent.toPath())
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> fail("No rename expected") }
        assertEquals(DnsConfigOutcome.UNCHANGED, report.outcome)
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertEquals(expected, referent.readText())
    }

    @Test fun replaceFailurePreservesOldFileAndDoesNotLogTheExceptionMessage() {
        val root = temporary.newFolder()
        val target = existing(root)
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> throw IOException("secret-path-and-token") }
        assertEquals(DnsConfigOutcome.FAILED, report.outcome)
        assertEquals(DnsConfigStage.REPLACE, report.stage)
        assertEquals(DnsConfigError.IO, report.error)
        assertEquals("old configuration\n", target.readText())
        assertTrue(line(report).contains("result=failed requested=ns1=1.1.1.1"))
        assertFalse(line(report).contains("secret-path-and-token"))
        assertFalse(line(report).contains(root.path))
    }

    @Test fun occupiedTemporaryPathReportsWriteFailure() {
        val root = temporary.newFolder()
        val target = existing(root)
        assertTrue(File(root, "etc/.resolv.conf.dsh-tmp").mkdir())
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> fail("Write failed before rename") }
        assertEquals(DnsConfigOutcome.FAILED, report.outcome)
        assertEquals(DnsConfigStage.WRITE, report.stage)
        assertEquals(DnsConfigError.IO, report.error)
        assertEquals("old configuration\n", target.readText())
    }

    @Test fun nonDirectoryEtcReportsPrepareFailure() {
        val root = temporary.newFolder()
        val etc = File(root, "etc").apply { writeText("keep me") }
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> fail("Cannot prepare directory") }
        assertEquals(DnsConfigOutcome.FAILED, report.outcome)
        assertEquals(DnsConfigStage.PREPARE, report.stage)
        assertEquals(DnsConfigError.IO, report.error)
        assertEquals("keep me", etc.readText())
    }

    @Test fun unreadableCurrentFileReportsReadFailure() {
        val root = temporary.newFolder()
        val target = existing(root)
        assertTrue(target.setReadable(false, false))
        try {
            assumeFalse("This permission case requires an unprivileged test process", target.canRead())
            val report = GuestDns.writeResolvConf(root, servers) { _, _ -> fail("Cannot read current file") }
            assertEquals(DnsConfigOutcome.FAILED, report.outcome)
            assertEquals(DnsConfigStage.READ, report.stage)
            assertEquals(DnsConfigError.IO, report.error)
        } finally {
            assertTrue(target.setReadable(true, true))
        }
        assertEquals("old configuration\n", target.readText())
    }

    @Test fun failedNetworkReadPreservesThePreviousConfiguration() {
        val root = temporary.newFolder()
        val target = existing(root)
        val report = GuestDns.sync(root, { throw SecurityException("private-network-detail") }, ::replace)
        assertEquals(DnsConfigOutcome.SKIPPED, report.outcome)
        assertEquals(DnsNetworkRead.FAILED, report.networkRead)
        assertEquals("old configuration\n", target.readText())
        assertTrue(line(report).contains("networkRead=failed"))
        assertFalse(line(report).contains("private-network-detail"))
    }

    @Test fun emptyNetworkDoesNotWriteAFallbackOnColdStart() {
        val root = temporary.newFolder()
        val report = GuestDns.sync(root, { GuestDns.Selection(emptyList(), DnsNetworkRead.EMPTY) }, ::replace)
        assertEquals(DnsConfigOutcome.SKIPPED, report.outcome)
        assertEquals(DnsNetworkRead.EMPTY, report.networkRead)
        assertFalse(File(root, "etc/resolv.conf").exists())
    }

    @Test fun dnsLessVpnReplacesTheStalePublicFallbackWithUnderlyingDns() {
        val root = temporary.newFolder()
        val target = existing(root, "nameserver 223.5.5.5\n")
        val report = GuestDns.sync(root, {
            GuestDns.select(emptyList(), { true }, { listOf(InetAddress.getByName("10.42.0.53")) })
        }, ::replace)
        assertEquals(DnsConfigOutcome.WRITTEN, report.outcome)
        assertEquals(DnsNetworkRead.UNDERLYING, report.networkRead)
        assertEquals(listOf("10.42.0.53"), report.requestedServers)
        assertTrue(target.readText().contains("nameserver 10.42.0.53\n"))
        assertFalse(target.readText().contains("223.5.5.5"))
    }

    @Test fun identifiesWriteFailureAfterSuccessfulDnsDiscovery() {
        val root = temporary.newFolder()
        File(root, "etc").writeText("not a directory")
        val report = GuestDns.sync(root, { GuestDns.Selection(servers, DnsNetworkRead.READ) }, ::replace)
        assertEquals(DnsConfigOutcome.FAILED, report.outcome)
        assertEquals(DnsConfigStage.PREPARE, report.stage)
        assertEquals(DnsNetworkRead.READ, report.networkRead)
        assertTrue(line(report).contains("networkRead=read stage=prepare error=io"))
    }

    @Test fun unexpectedReplaceExceptionDoesNotEscapeOrDiscloseText() {
        val root = temporary.newFolder()
        val target = existing(root)
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> throw IllegalStateException("private-account") }
        assertEquals(DnsConfigError.OTHER, report.error)
        assertEquals(DnsConfigOutcome.FAILED, report.outcome)
        assertEquals("old configuration\n", target.readText())
        assertFalse(line(report).contains("private-account"))
    }

    @Test fun securityReplaceExceptionIsReportedWithoutItsMessage() {
        val root = temporary.newFolder()
        val target = existing(root)
        val report = GuestDns.writeResolvConf(root, servers) { _, _ -> throw SecurityException("private-path") }
        assertEquals(DnsConfigError.SECURITY, report.error)
        assertEquals(DnsConfigStage.REPLACE, report.stage)
        assertEquals("old configuration\n", target.readText())
        assertFalse(line(report).contains("private-path"))
    }
}
