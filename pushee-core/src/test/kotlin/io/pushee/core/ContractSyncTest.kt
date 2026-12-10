package io.pushee.core

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The wire-format tests read contract-examples.json, a copy of the example blocks of
 * docs/sdk-contract.md (the same file every client SDK uses, canonical in sdks/contract/fixtures),
 * so they also run in the mirrored public repository. Inside the monorepo this test fails when the
 * copy is stale. Refresh every SDK's copy with: node sdks/contract/sync.mjs
 */
class ContractSyncTest {
    @Test
    fun fixtureEqualsTheExampleBlocksOfTheContract() {
        val contract = File(System.getProperty("pushee.contract") ?: "")
        assumeTrue("docs/sdk-contract.md is not available (mirrored repository)", contract.isFile)
        val fresh = Contract.parse(contract.readText())
        if (System.getenv("UPDATE_CONTRACT_FIXTURES") == "1") {
            Contract.fixtureFile.writeText(Json.encodePretty(fresh) + "\n")
        }
        assertEquals(fresh, Json.parse(Contract.fixtureFile.readText()))
    }

    @Test
    fun sdkVersionEqualsTheGradleVersion() {
        val version = System.getProperty("pushee.version")
        assumeTrue(version != null)
        assertEquals(version, PusheeSdk.VERSION)
    }
}
