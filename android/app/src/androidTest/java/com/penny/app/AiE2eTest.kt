package com.penny.app

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.penny.app.core.AiContext
import com.penny.app.core.Allocation
import com.penny.app.core.AllocationException
import com.penny.app.core.AllocationStore
import com.penny.app.core.ChatLogic
import com.penny.app.core.ChatEvent
import com.penny.app.core.ChatModel
import com.penny.app.ui.PennyApp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * v2.1 Penny AI (frame 13 + S06): grounded replies with the month's own
 * numbers, the confirm-before-acting allocation card, threads, and the
 * non-destructive error state.
 */
class AiE2eTest {

    @get:Rule
    val compose = createComposeRule()

    private fun boot(
        chat: ChatModel = com.penny.app.core.FakeChatModel(),
        allocations: AllocationStore? = null,
    ): PennyServices {
        val defaults = PennyServices.fakes(signedIn = true)
        val services = PennyServices(
            auth = defaults.auth, users = defaults.users, prefs = defaults.prefs,
            profileImages = defaults.profileImages, expenses = defaults.expenses,
            courses = defaults.courses, mcq = defaults.mcq, stocks = defaults.stocks,
            meta = defaults.meta, allocations = allocations ?: defaults.allocations,
            learn = defaults.learn, connectivity = defaults.connectivity,
            chat = chat,
        )
        compose.setContent { PennyApp(services) }
        compose.onNodeWithTag("home-ai").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-page") }
        return services
    }

    @Test
    fun theBudgetCheckChipAnswersWithTheMonthsOwnNumbers() {
        boot()
        compose.onNodeWithTag("ai-chip-0").performClick() // "50/30/20 check"
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("• SIP goal: ₹17,000 of ₹17,000 · 100%", substring = true) } // the reply streams in sentence chunks
        assertTrue(compose.onAllNodesWithTextExists("You retained ₹53,550 after spending.", substring = true))
        assertTrue(compose.onAllNodesWithTextExists("₹36,550 unallocated", substring = true))
        assertTrue(compose.onAllNodesWithTextExists("• Needs: ₹23,800 of ₹42,500 · ₹18,700 remainder", substring = true))
        assertTrue(compose.onAllNodesWithTextExists("Based on ", substring = true)) // the note always cites the month
    }

    @Test
    fun movingSavingsIntoTheEmergencyFundRequiresAnExplicitConfirmation() {
        val services = boot()
        compose.onNodeWithTag("ai-input").performTextInput("Move that into my emergency fund?")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-action") }

        compose.onNodeWithTag("ai-action-cancel").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("Allocation cancelled. No budget change was made.") }

        compose.onNodeWithTag("ai-input").performTextInput("Move it into my emergency fund")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-action") }
        compose.onNodeWithTag("ai-action-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("Allocation recorded: ₹2,150 → Emergency Fund goal.") }
    }

    /** B3: recording reaches the server now, and can fail. */
    @Test
    fun aConfirmThatFailsKeepsTheCardAndCanBeRetried() {
        val recorded = mutableListOf<Allocation>()
        var fail = true
        val store = object : AllocationStore {
            override suspend fun record(user: String, allocation: Allocation) {
                if (fail) throw AllocationException("Could not record the allocation: offline")
                recorded += allocation
            }
            override suspend fun forMonth(user: String, year: Int, month: String) = emptyList<Allocation>()
        }
        boot(allocations = store)
        compose.onNodeWithTag("ai-input").performTextInput("Move it into my emergency fund")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-action") }

        compose.onNodeWithTag("ai-action-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-action-error") }
        compose.onNodeWithTag("ai-action-error").assertTextEquals(ChatLogic.ALLOCATION_FAILED)
        assertTrue(compose.onAllNodesWithTagExists("ai-action-confirm"))
        assertTrue(!compose.onAllNodesWithTextExists("Allocation recorded", substring = true))

        fail = false
        compose.onNodeWithTag("ai-action-confirm").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("Allocation recorded: ₹2,150 → Emergency Fund goal.") }
        assertEquals(1, recorded.size)
        assertEquals(2150.0, recorded.single().amount, 0.0)
    }

    @Test
    fun threadsPillCountsAndSwitches() {
        boot()
        compose.onNodeWithTag("ai-threads").assertTextEquals("Threads · 1")
        compose.onNodeWithTag("ai-threads").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-new-thread") }
        compose.onNodeWithTag("ai-new-thread").performClick()
        compose.onNodeWithTag("ai-threads").assertTextEquals("Threads · 2")
    }

    @Test
    fun aFailingModelPreservesTheMessageAndOffersRetry() {
        val exploding = object : ChatModel {
            override fun reply(question: String, context: AiContext): Flow<ChatEvent> = flow {
                throw RuntimeException("backend down")
            }
        }
        boot(exploding)
        compose.onNodeWithTag("ai-input").performTextInput("Can I increase my SIP next month?")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-error") }
        assertTrue(compose.onAllNodesWithTextExists("Penny couldn't answer right now.", substring = true))
        assertTrue(compose.onAllNodesWithTextExists("No allocation or financial change was made.", substring = true))
        // The user's message stays in the thread.
        assertTrue(compose.onAllNodesWithTextExists("Can I increase my SIP next month?"))
    }

    /**
     * CI flake on PR #33 (ConnectedChatE2eTest on a cold emulator): a question
     * sent before the month's snapshot loaded was dropped silently. It now
     * waits for the snapshot and is answered from it.
     */
    @Test
    fun aQuestionSentWhileTheMonthIsStillLoadingIsAnsweredOnceItLoads() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val defaults = PennyServices.fakes(signedIn = true)
        val asked = java.util.concurrent.CopyOnWriteArrayList<Pair<String, AiContext>>()
        val model = object : ChatModel {
            override fun reply(question: String, context: AiContext): Flow<ChatEvent> = flow {
                asked += question to context
                emit(ChatEvent.Text(listOf("Answered from your month.")))
            }
        }
        val slowExpenses: (String) -> com.penny.app.core.ExpenseApi = { user ->
            val real = defaults.expenses(user)
            object : com.penny.app.core.ExpenseApi by real {
                override suspend fun getExpenses(year: Int?, month: String?): kotlinx.serialization.json.JsonObject {
                    gate.await()
                    return real.getExpenses(year, month)
                }
            }
        }
        val services = PennyServices(
            auth = defaults.auth, users = defaults.users, prefs = defaults.prefs,
            profileImages = defaults.profileImages, expenses = slowExpenses,
            meta = defaults.meta, allocations = defaults.allocations, learn = defaults.learn,
            chat = model,
        )
        compose.setContent { PennyApp(services) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("home-ai") }
        compose.onNodeWithTag("home-ai").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-page") }

        compose.onNodeWithTag("ai-input").performTextInput("How is my budget?")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitForIdle()
        // Sent, still waiting for the month: shown as pending, nothing asked yet.
        assertTrue(compose.onAllNodesWithTextExists("How is my budget?"))
        assertTrue(asked.isEmpty())

        gate.complete(Unit)
        compose.waitUntil(5_000) { compose.onAllNodesWithTextExists("Answered from your month.", substring = true) }
        assertEquals("How is my budget?", asked.single().first)
        // Grounded in the loaded month, not an empty stand-in.
        assertEquals(85_000.0, asked.single().second.plan.income, 0.0)
        assertTrue(asked.single().second.txCount > 0)
    }

    /** OC review of the fix above: a month that never loads ends in Retry, not an endless wait. */
    @Test
    fun aQuestionWaitingForAMonthThatNeverLoadsOffersRetry() {
        val defaults = PennyServices.fakes(signedIn = true)
        val never: (String) -> com.penny.app.core.ExpenseApi = { user ->
            object : com.penny.app.core.ExpenseApi by defaults.expenses(user) {
                override suspend fun getExpenses(year: Int?, month: String?): kotlinx.serialization.json.JsonObject =
                    kotlinx.coroutines.awaitCancellation()
            }
        }
        val services = PennyServices(
            auth = defaults.auth, users = defaults.users, prefs = defaults.prefs,
            profileImages = defaults.profileImages, expenses = never,
            meta = defaults.meta, allocations = defaults.allocations, learn = defaults.learn,
        )
        compose.setContent { PennyApp(services) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("home-ai") }
        compose.onNodeWithTag("home-ai").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTagExists("ai-page") }
        compose.onNodeWithTag("ai-input").performTextInput("How is my budget?")
        compose.waitForIdle()
        compose.onNodeWithTag("ai-send").performClick()
        compose.waitUntil(com.penny.app.ui.CONTEXT_WAIT_MS + 10_000) { compose.onAllNodesWithTagExists("ai-error") }
        assertTrue(compose.onAllNodesWithTextExists("How is my budget?"))
    }
}
