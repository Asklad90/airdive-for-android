package com.airdive.agent

import com.airdive.agent.data.MemoryEntry
import com.airdive.agent.data.MemoryLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryLogicTest {
    @Test fun slugNormalizes() = assertEquals("bank_pin", MemoryLogic.slug(" Bank PIN "))

    @Test fun promptHidesSecretValues() {
        val block = MemoryLogic.promptBlock(
            listOf(
                MemoryEntry("task 33", "open Chrome and resume the movie", false),
                MemoryEntry("Bank PIN", "ENCRYPTEDBLOB", true)
            )
        )
        assertTrue(block.contains("task 33: open Chrome and resume the movie"))
        assertTrue(block.contains("{{secret:bank_pin}}"))
        assertFalse(block.contains("ENCRYPTEDBLOB"))
    }

    @Test fun emptyMemoryGivesEmptyBlock() = assertEquals("", MemoryLogic.promptBlock(emptyList()))

    @Test fun resolveAndRedact() {
        val (txt, used) = MemoryLogic.resolve("{{secret:bank_pin}}") { if (it == "bank_pin") "4821" else null }
        assertEquals("4821", txt)
        assertEquals("Typed ••••", MemoryLogic.redact("Typed 4821", used))
        assertTrue(MemoryLogic.hasPlaceholder(MemoryLogic.resolve("{{secret:nope}}") { null }.first))
    }
}
