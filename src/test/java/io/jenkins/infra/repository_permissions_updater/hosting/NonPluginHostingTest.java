package io.jenkins.infra.repository_permissions_updater.hosting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kohsuke.github.GHIssue;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;

class NonPluginHostingTest {
    private static final String LEGACY = """
            ### Repository URL

            https://github.com/example/tool

            ### New Repository Name

            tool

            ### GitHub and Jenkins project users

            @user user

            ### Automated release via GitHub Actions (recommended)

            No
            """;
    private static final String TOOL = LEGACY + "\n### Project type\n\nLibrary or standalone tool\n";

    @Test
    void onlyAnExplicitConsistentRequestUsesSharedChecks() {
        for (String body : List.of(
                LEGACY, LEGACY + "\n### Project type\n\nJenkins plugin", LEGACY + "\n### Project type\n\nUnknown")) {
            HostingRequest request = HostingRequestParser.parse(body, new HashSet<>());
            assertThat(request.isNonPlugin()).isFalse();
            assertThat(request.requiresPluginChecks()).isTrue();
        }
        for (String body : List.of(TOOL.replace("No\n", "Yes\n"), TOOL.replace("\ntool\n", "\ntool-plugin\n"))) {
            HashSet<VerificationMessage> issues = new HashSet<>();
            HostingRequest request = HostingRequestParser.parse(body, issues);
            assertThat(request.isNonPlugin()).isTrue();
            assertThat(request.requiresPluginChecks()).isTrue();
            new HostingFieldVerifier(issues).verify(request);
            assertThat(issues)
                    .extracting(VerificationMessage::getSeverity)
                    .contains(VerificationMessage.Severity.REQUIRED);
        }
    }

    @Test
    void acceptsLowercaseNamesWithSingleInteriorHyphens() {
        for (String name : List.of("x", "lib-example", "cli-2")) {
            assertThat(namedTool(name).requiresPluginChecks()).as(name).isFalse();
        }
        for (String name : List.of("", "-tool", "tool-", "a--b", "Foo", "a/b", "a b", "tool-plugin")) {
            assertThat(namedTool(name).requiresPluginChecks()).as(name).isTrue();
        }
    }

    private HostingRequest namedTool(String name) {
        return HostingRequestParser.parse(TOOL.replace("\ntool\n", "\n" + name + "\n"), new HashSet<>());
    }

    @Test
    void sameCheckoutStillRequiresPluginFilesByDefault(@TempDir Path dir) throws Exception {
        TestGitRepository repo = new TestGitRepository(dir)
                .commit(".github/CODEOWNERS", "* @jenkinsci/tool-developers\n")
                .commit(".gitignore", "out/\n")
                .commit("renovate.json", "{}");
        try (RepositoryCheckout checkout = repo.checkout()) {
            HashSet<VerificationMessage> issues = new HashSet<>();
            HostingRequest tool = HostingRequestParser.parse(TOOL.replace("\n", "\r\n"), issues);
            new HostingFieldVerifier(issues).verify(tool);
            RequiredFilesVerifier verifier = new RequiredFilesVerifier(issues, checkout);
            verifier.verify(tool);
            assertThat(issues).isEmpty();

            verifier.verify(HostingRequestParser.parse(LEGACY, issues));
            assertThat(issues)
                    .extracting(VerificationMessage::getMessage)
                    .anyMatch(m -> m.contains("Jenkinsfile"))
                    .anyMatch(m -> m.contains("jenkins-security-scan"))
                    .anyMatch(m -> m.contains("target"));
        }
    }

    @Test
    void sharedRequirementsStillBlock(@TempDir Path dir) throws Exception {
        TestGitRepository repo = new TestGitRepository(dir).commit("README.md", "tool");
        try (RepositoryCheckout checkout = repo.checkout()) {
            HashSet<VerificationMessage> issues = new HashSet<>();
            HostingRequest tool = HostingRequestParser.parse(TOOL.replace("@user user", "@user"), issues);
            new HostingFieldVerifier(issues).verify(tool);
            new RequiredFilesVerifier(issues, checkout).verify(tool);
            assertThat(issues)
                    .extracting(VerificationMessage::getMessage)
                    .anyMatch(m -> m.contains("Jenkins project user"))
                    .anyMatch(m -> m.contains("CODEOWNERS"))
                    .anyMatch(m -> m.contains(".gitignore"))
                    .anyMatch(m -> m.contains("dependabot"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualReviewNeverMarksPluginChecksComplete(boolean incomplete) throws Exception {
        try (var github = mockStatic(GitHub.class)) {
            GitHub client = mock(GitHub.class);
            github.when(GitHub::connect).thenReturn(client);
            GHIssue issue = issue(client, TOOL);
            new HostingChecker() {
                @Override
                public VerificationResult runVerifications(HostingRequest request) {
                    return new VerificationResult(
                            Set.of(new VerificationMessage(VerificationMessage.Severity.WARNING, "Recommendation")),
                            incomplete ? List.of("GitHub") : List.of());
                }
            }.checkRequest(1);
            verify(issue).removeLabels("bot-check-complete");
            verify(issue, never()).addLabels("hosting-request", "bot-check-complete");
            verify(issue).comment(contains("manual review"));
            verify(issue, never()).comment(contains("/hosting host"));
            if (incomplete) {
                verify(issue).addLabels("hosting-request", "needs-fix");
                verify(issue).comment(contains("GitHub"));
            } else {
                verify(issue).removeLabels("needs-fix");
            }
        }
    }

    @Test
    void legacyPluginStillReachesForkStep() throws Exception {
        try (var github = mockStatic(GitHub.class)) {
            GitHub client = mock(GitHub.class);
            github.when(GitHub::connect).thenReturn(client);
            issue(client, LEGACY.replace("\ntool\n", "\ntool-plugin\n"));
            Hoster hoster = spy(new Hoster());
            doReturn(false).when(hoster).forkGitHub(anyInt(), anyString(), anyString(), anyString(), any());
            hoster.run(1);
            verify(hoster).forkGitHub(1, "example", "tool", "tool-plugin", List.of("user"));
        }
    }

    @Test
    void refusesUnsupportedHostingBeforeForking() throws Exception {
        try (var github = mockStatic(GitHub.class)) {
            GitHub client = mock(GitHub.class);
            github.when(GitHub::connect).thenReturn(client);
            for (String body : List.of(LEGACY, TOOL, TOOL.replace("\ntool\n", "\ntool-plugin\n"))) {
                GHIssue issue = issue(client, body);
                Hoster hoster = spy(new Hoster());
                hoster.run(1);
                verify(issue).comment(contains("manual review"));
                verify(hoster, never()).forkGitHub(anyInt(), anyString(), anyString(), anyString(), any());
                verify(hoster, never()).createUploadPermissionPR(anyInt(), anyString(), any(), anyBoolean());
            }
        }
    }

    private GHIssue issue(GitHub client, String body) throws Exception {
        GHRepository repo = mock(GHRepository.class);
        GHIssue issue = mock(GHIssue.class);
        when(client.getRepository(HostingConfig.HOSTING_REPO_SLUG)).thenReturn(repo);
        when(repo.getIssue(1)).thenReturn(issue);
        when(issue.getBody()).thenReturn(body);
        return issue;
    }
}
