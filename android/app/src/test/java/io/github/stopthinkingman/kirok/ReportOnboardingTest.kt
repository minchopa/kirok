package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.onboarding.OnboardingPage
import io.github.stopthinkingman.kirok.ui.onboarding.OnboardingStep
import org.junit.Assert.assertEquals
import org.junit.Test

/** The step about error reports: only where they can be sent, and its page is never reached otherwise. */
class ReportOnboardingTest {
    @Test fun theStepIsShownWhereReportsCanBeSent() {
        assertEquals(OnboardingStep.entries, OnboardingStep.shown(reports = true))
        assertEquals(OnboardingStep.entries - OnboardingStep.REPORTS, OnboardingStep.shown(reports = false))
        assertEquals("after the required consent", OnboardingStep.CONSENT.ordinal + 1, OnboardingStep.REPORTS.ordinal)
    }

    @Test fun backFromEveryPage() {
        for (gemini in listOf(true, false)) for (reports in listOf(true, false)) for (p in OnboardingPage.entries - OnboardingPage.CONSENT) {
            val b = p.back(gemini, reports)
            assertEquals("$p", true, b.ordinal < p.ordinal)
            assertEquals("$p $reports", false, b == OnboardingPage.REPORTS && !reports)
        }
        assertEquals(OnboardingPage.REPORTS, OnboardingPage.PERMISSIONS.back(gemini = true, reports = true))
        assertEquals(OnboardingPage.CONSENT, OnboardingPage.PERMISSIONS.back(gemini = true, reports = false))
    }
}
