package app.kinclude.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupTest {
    private val household = HouseholdJson.write(HouseholdData(
        name = "Mum", child = false, phoneSecret = "d".repeat(64), family = emptyList(), children = emptyList(),
        guardians = emptyList(), contacts = emptyList(),
        rooms = listOf(RoomSecrets("2".repeat(64), "3".repeat(64), "4".repeat(64), mapOf(1 to "5".repeat(64)))),
        handled = emptyList(), invites = emptyList(),
    ))
    private val mine = BackupContents(false, "Mum", secretKey = "a".repeat(64), household = household,
        relays = listOf("wss://relay.example"), callServers = listOf("stun:stun.example:3478"))
    private val fast = 100_000

    @Test fun aBackupOpensWithItsPassphraseAndGivesBackEverything() {
        val file = Backup.seal(mine, "correct horse battery staple".toCharArray(), fast)
        assertEquals(mine, Backup.open(file, "correct horse battery staple".toCharArray()))
    }

    @Test fun aSignerAppIdentityRoundTrips() {
        val signed = mine.copy(secretKey = null, signerPackage = "app.example.signer", pubkey = "b".repeat(64))
        assertEquals(signed, Backup.open(Backup.seal(signed, "pass phrase".toCharArray(), fast), "pass phrase".toCharArray()))
    }

    @Test fun aSignerOnAnotherDeviceRoundTrips() {
        val signed = mine.copy(secretKey = null, pubkey = "b".repeat(64), bunkerSigner = "c".repeat(64),
            bunkerClientKey = "e".repeat(64), bunkerRelays = listOf("wss://bunker.example"))
        assertEquals(signed, Backup.open(Backup.seal(signed, "pass phrase".toCharArray(), fast), "pass phrase".toCharArray()))
    }

    @Test fun alwaysRelayAndTheServersStoppedComeBack() {
        val kept = mine.copy(relayOnly = true, stoppedCallServers = listOf("b".repeat(64), "@node.example.org"))
        assertEquals(kept, Backup.open(Backup.seal(kept, "pass phrase".toCharArray(), fast), "pass phrase".toCharArray()))
        val off = mine.copy(relayOnly = false, stoppedCallServers = emptyList())
        assertEquals("off and none stopped are kept as such", off, Backup.open(Backup.seal(off, "pass phrase".toCharArray(), fast), "pass phrase".toCharArray()))
        assertEquals("an older backup says nothing about them", null, Backup.open(Backup.seal(mine, "pass phrase".toCharArray(), fast), "pass phrase".toCharArray())!!.relayOnly)
    }

    @Test fun theFileGivesNothingAway() {
        val file = Backup.seal(mine, "pass phrase".toCharArray(), fast)
        assertFalse(file.contains("a".repeat(16)))
        assertFalse(file.contains("Mum"))
        assertFalse(file.contains("relay.example"))
    }

    @Test fun aWrongPassphraseOrAChangedByteIsRefused() {
        val file = Backup.seal(mine, "pass phrase".toCharArray(), fast)
        assertThrows(Backup.WrongPassphrase::class.java) { Backup.open(file, "pass phrasE".toCharArray()) }
        val data = Regex("\"data\":\"([^\"]+)\"").find(file)!!.groupValues[1]
        val flipped = (if (data[5] == 'A') "B" else "A")
        val tampered = file.replace(data, data.substring(0, 5) + flipped + data.substring(6))
        assertThrows(Backup.WrongPassphrase::class.java) { Backup.open(tampered, "pass phrase".toCharArray()) }
    }

    @Test fun somethingElseIsNotABackup() {
        assertThrows(Backup.NotABackup::class.java) { Backup.open("hello", "x".toCharArray()) }
        assertThrows(Backup.NotABackup::class.java) { Backup.open("{\"format\":\"other\"}", "x".toCharArray()) }
    }
}
