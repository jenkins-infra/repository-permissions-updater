package io.jenkins.infra.repository_permissions_updater.hosting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HostingCheckerTest {
    private static final VerificationMessage WARNING =
            new VerificationMessage(VerificationMessage.Severity.WARNING, "warning");
    private static final VerificationMessage INFO = new VerificationMessage(VerificationMessage.Severity.INFO, "info");
    private static final VerificationMessage REQUIRED =
            new VerificationMessage(VerificationMessage.Severity.REQUIRED, "required");

    @Test
    void recommendationsDoNotBlockSuccessfulChecks() {
        assertTrue(HostingChecker.checksPassed(Set.of(), List.of()));
        assertTrue(HostingChecker.checksPassed(Set.of(INFO), List.of()));
        assertTrue(HostingChecker.checksPassed(Set.of(WARNING), List.of()));
        assertTrue(HostingChecker.checksPassed(Set.of(INFO, WARNING), List.of()));
    }

    @Test
    void requiredFindingsBlockApproval() {
        assertFalse(HostingChecker.checksPassed(Set.of(REQUIRED), List.of()));
        assertFalse(HostingChecker.checksPassed(Set.of(REQUIRED, WARNING), List.of()));
    }

    @Test
    void incompleteChecksCannotPass() {
        assertFalse(HostingChecker.checksPassed(Set.of(), List.of("Maven")));
        assertFalse(HostingChecker.checksPassed(Set.of(INFO), List.of("History")));
    }
}
