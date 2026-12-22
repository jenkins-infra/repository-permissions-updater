package io.jenkins.infra.repository_permissions_updater;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonWriter;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.jenkins.lib.support_log_formatter.SupportLogFormatter;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.error.YAMLException;

public final class ArtifactoryPermissionsUpdater {

    /**
     * Directory containing the permissions definition files in YAML format
     */
    private static final File DEFINITIONS_DIR = new File(System.getProperty("definitionsDir", "./permissions"));

    /**
     * Temporary directory that this tool will write Artifactory API JSON payloads to. Must not exist prior to execution.
     */
    private static final File ARTIFACTORY_API_DIR = new File(System.getProperty("artifactoryApiTempDir", "./json"));

    /**
     * Whether this instance is running in dry-run mode: if enabled, will not send PUT/DELETE requests to
     * Artifactory, only GET (i.e. not modifying), and does not generate CD tokens.
     */
    private final boolean dryRunMode;

    public ArtifactoryPermissionsUpdater(boolean dryRunMode) {
        this.dryRunMode = dryRunMode;
    }

    /**
     * Set to true during development to prevent collisions with production behavior:
     *
     * - Different prefixes for groups and permission targets in {@link ArtifactoryAPI}.
     * - Different GitHub secret names in {@link #generateTokens(java.io.File)}
     * - Permissions are only granted for
     *
     */
    private static final boolean DEVELOPMENT = Boolean.getBoolean("development");

    /**
     * Loads all teams from the teams/ folder.
     * Always returns non null.
     */
    private static Map<String, Set<TeamDefinition>> loadTeams() throws IOException {
        return loadTeams(new File("teams/"));
    }

    /**
     * Loads all teams from the given folder.
     * Always returns non null.
     */
    static Map<String, Set<TeamDefinition>> loadTeams(File teamsDir) throws IOException {
        Yaml yaml = new Yaml(new Constructor(TeamDefinition.class, new LoaderOptions()));

        Map<String, Set<TeamDefinition>> teams = new HashMap<>();

        for (File teamFile : Objects.requireNonNull(teamsDir.listFiles())) {
            try (InputStream is = Files.newInputStream(teamFile.toPath())) {
                TeamDefinition newTeam = yaml.loadAs(is, TeamDefinition.class);

                String expectedName = newTeam.getName() + ".yml";
                if (!teamFile.getName().equals(expectedName)) {
                    throw new IllegalArgumentException("team file should be named " + expectedName
                            + " instead of the current " + teamFile.getName());
                }

                teams.computeIfAbsent(newTeam.getName(), unused -> new HashSet<>())
                        .add(newTeam);
            } catch (YAMLException e) {
                throw new IOException("Failed to read " + teamFile.getName(), e);
            }
        }
        return teams;
    }

    /**
     * Checks if any developer has its name starting with `@`.
     * In which case, for `@some-team` it will replace it with the developers
     * listed for the team whose name equals `some-team` under the teams/ directory.
     * <p>
     * Operates on the raw {@code developers} entries (see {@link Definition#getDevelopers()}) so that any
     * {@code {ldap, github}} mapping entries (not just plain LDAP id strings) survive expansion unchanged.
     */
    private static void expandTeams(Definition definition, Map<String, Set<TeamDefinition>> teamsByName) {
        definition.setDevelopers(
                DeveloperEntries.expandTeamReferences(definition.getName(), definition.getDevelopers(), teamsByName));
    }

    /**
     * The set of GitHub repository permission roles accepted for {@link Definition.AdditionalGitHubTeam#role}.
     * @see <a href="https://docs.github.com/en/organizations/managing-user-access-to-your-organizations-repositories/managing-repository-roles/repository-roles-for-an-organization">GitHub repository roles</a>
     */
    private static final Set<String> VALID_GITHUB_ROLES = Set.of("pull", "triage", "push", "maintain", "admin");

    private static final Pattern GITHUB_USERNAME_PATTERN = Pattern.compile("[a-zA-Z0-9-]+");

    /**
     * Validates the shape of the polymorphic {@code developers} list: every entry must be either a plain
     * string (a Jenkins community/LDAP id, or a legacy {@code "@team-name"} team reference), a mapping with
     * exactly the {@code ldap} and {@code github} keys, a mapping with only a {@code github} key (a
     * developer with no Jenkins community/LDAP account, GitHub-only), a mapping with only an {@code ldap}
     * key (a developer who should be excluded from GitHub permissions management, e.g. because their LDAP id
     * doesn't also happen to be their GitHub login and there simply is no GitHub login for them to manage),
     * or a mapping with only a {@code team} key (an explicit, typed reference to a cross-repository
     * {@code teams/*.yml} team -- the typed equivalent of {@code "@team-name"}), all non-blank, GitHub logins
     * format-checked, team references checked against {@code teamsByName}. Also rejects a mapping entry
     * whose {@code ldap}/{@code github} duplicates another entry. Plain-string entries are not checked for
     * duplicates against each other, to preserve the pre-existing (silently deduplicated at team-reference
     * expansion time) tolerance for accidental repeats in legacy data.
     * <p>
     * When {@code githubManaged} is {@code true} (i.e. {@code manageGitHubPermissions}/
     * {@code manageGitHubTeam} is enabled), plain-string entries are rejected outright -- every developer
     * must use one of the explicit mapping forms above, so it's unambiguous (rather than implicitly assumed)
     * whether/how each developer is meant to be reflected in GitHub team membership. This also sidesteps
     * {@code "@team-name"} references silently being treated as literal (bogus) logins, since only the typed
     * {@code {team: "team-name"}} form is expanded for GitHub permissions management purposes.
     */
    static void validateDeveloperEntries(
            String fileName, Object[] developers, boolean githubManaged, Map<String, Set<TeamDefinition>> teamsByName) {
        Set<String> seenLdapIds = new HashSet<>();
        Set<String> seenGitHubLogins = new HashSet<>();
        for (Object entry : developers) {
            if (entry instanceof String ldapId) {
                if (ldapId.isBlank()) {
                    throw new IllegalArgumentException("developers entry must not be blank in " + fileName);
                }
                if (githubManaged) {
                    throw new IllegalArgumentException("developers entry '" + ldapId + "' in " + fileName
                            + " must use the {ldap, github}, {github}, {ldap}, or {team} mapping form once "
                            + "manageGitHubPermissions/manageGitHubTeam is enabled -- plain string entries "
                            + "are not supported for GitHub-managed components/teams");
                }
                if (!ldapId.startsWith("@")) {
                    seenLdapIds.add(ldapId);
                }
            } else if (entry instanceof Map<?, ?> map) {
                Set<String> keys = new HashSet<>();
                map.keySet().forEach(k -> keys.add(String.valueOf(k)));
                if (keys.equals(Set.of("team"))) {
                    Object teamNameValue = map.get("team");
                    String teamName = teamNameValue == null ? null : teamNameValue.toString();
                    if (teamName == null || teamName.isBlank()) {
                        throw new IllegalArgumentException("developers entry has a blank 'team' in " + fileName);
                    }
                    if (teamsByName != null && !teamsByName.containsKey(teamName)) {
                        throw new IllegalArgumentException(
                                "developers entry references unknown team '" + teamName + "' in " + fileName);
                    }
                    continue;
                }
                if (!keys.equals(Set.of("ldap", "github"))
                        && !keys.equals(Set.of("github"))
                        && !keys.equals(Set.of("ldap"))) {
                    throw new IllegalArgumentException(
                            "developers entry using the mapping form must specify either both 'ldap' and "
                                    + "'github', just 'github' (for a developer with no Jenkins "
                                    + "community/LDAP account), just 'ldap' (for a developer excluded from "
                                    + "GitHub permissions management), or just 'team' (for a reference to a "
                                    + "cross-repository team), in " + fileName + ", but got: " + keys);
                }
                boolean hasLdap = keys.contains("ldap");
                boolean hasGitHub = keys.contains("github");
                if (hasLdap) {
                    Object ldapValue = map.get("ldap");
                    if (!(ldapValue instanceof String ldapId) || ldapId.isBlank()) {
                        throw new IllegalArgumentException("developers entry has a blank 'ldap' in " + fileName);
                    }
                    if (!seenLdapIds.add(ldapId)) {
                        throw new IllegalArgumentException("Duplicate ldap entry '" + ldapId + "' in " + fileName);
                    }
                }
                if (hasGitHub) {
                    Object githubValue = map.get("github");
                    if (!(githubValue instanceof String githubLogin)
                            || githubLogin.isBlank()
                            || !GITHUB_USERNAME_PATTERN.matcher(githubLogin).matches()) {
                        throw new IllegalArgumentException("developers entry has an invalid GitHub user name '"
                                + githubValue + "' in " + fileName);
                    }
                    if (!seenGitHubLogins.add(githubLogin)) {
                        throw new IllegalArgumentException(
                                "Duplicate GitHub user name '" + githubLogin + "' in " + fileName);
                    }
                }
            } else {
                throw new IllegalArgumentException("Invalid developers entry in " + fileName + ": " + entry);
            }
        }
    }

    /**
     * Performs static (no network access) validation of the GitHub permissions management fields
     * ({@code repositoryTeam}, {@code additionalGitHubTeams}, {@code manageGitHubPermissions}) on a
     * {@link Definition}. Failures here are fatal so PR builds fail fast, mirroring the validation already
     * performed for the Artifactory-related fields. No GitHub API calls are made from here, so this runs
     * safely even in credential-free PR/dry-run builds.
     */
    private static void validateGitHubPermissionsFields(
            File file, Definition definition, Map<String, Set<TeamDefinition>> teamsByName) {
        if (!definition.isManageGitHubPermissions()) {
            // Feature is opt-in per component; skip validation of the related (unused) fields entirely.
            return;
        }

        if (definition.getGithub() == null) {
            throw new IllegalArgumentException(
                    "manageGitHubPermissions requires a GitHub repository ('github') in " + file.getName());
        }

        String repositoryTeam = definition.getRepositoryTeam();
        if (repositoryTeam != null && repositoryTeam.isBlank()) {
            throw new IllegalArgumentException("repositoryTeam must not be blank in " + file.getName());
        }

        for (Definition.AdditionalGitHubTeam additionalTeam : definition.getAdditionalGitHubTeams()) {
            if (additionalTeam.name == null || additionalTeam.name.isBlank()) {
                throw new IllegalArgumentException(
                        "additionalGitHubTeams entry is missing 'name' in " + file.getName());
            }
            if (!teamsByName.containsKey(additionalTeam.name)) {
                throw new IllegalArgumentException("additionalGitHubTeams references unknown team '"
                        + additionalTeam.name + "' (no teams/" + additionalTeam.name + ".yml) in " + file.getName());
            }
            if (additionalTeam.role == null || !VALID_GITHUB_ROLES.contains(additionalTeam.role)) {
                throw new IllegalArgumentException("additionalGitHubTeams entry for '" + additionalTeam.name
                        + "' has invalid 'role' (must be one of " + VALID_GITHUB_ROLES + ") in " + file.getName());
            }
        }
    }

    /**
     * Take the YAML permission definitions and convert them to Artifactory permissions API payloads.
     */
    private static void generateApiPayloads(File yamlSourceDirectory, File apiOutputDir) throws IOException {

        if (!yamlSourceDirectory.exists()) {
            throw new IOException("Directory " + DEFINITIONS_DIR + " does not exist");
        }
        if (apiOutputDir.exists()) {
            throw new IOException(apiOutputDir.getPath() + " already exists");
        }
        doGenerateApiPayloads(yamlSourceDirectory, apiOutputDir, ArtifactoryAPI.getInstance());
    }

    @SuppressFBWarnings(
            value = {"NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE", "VA_FORMAT_STRING_USES_NEWLINE"},
            justification = "TODO needs triage")
    protected static void doGenerateApiPayloads(
            File yamlSourceDirectory, File apiOutputDir, ArtifactoryAPI artifactoryAPI) throws IOException {
        Yaml yaml = new Yaml(new Constructor(Definition.class, new LoaderOptions()));
        Map<String, Set<TeamDefinition>> teamsByName = loadTeams();
        for (Set<TeamDefinition> teamDefinitions : teamsByName.values()) {
            for (TeamDefinition team : teamDefinitions) {
                validateDeveloperEntries(
                        team.getName() + ".yml", team.getDevelopers(), team.isManageGitHubTeam(), teamsByName);
            }
        }

        Map<String, Set<String>> pathsByGitHub = new TreeMap<>();
        Map<String, List<Map<String, String>>> issueTrackersByPlugin = new TreeMap<>();
        Map<String, List<Definition>> cdEnabledComponentsByGitHub = new TreeMap<>();
        Map<String, List<String>> maintainersByComponent = new HashMap<>();

        Gson gson = new GsonBuilder().disableHtmlEscaping().create();

        for (File file : Objects.requireNonNull(yamlSourceDirectory.listFiles())) {
            if (!file.getName().endsWith(".yml")) {
                throw new IOException("Unexpected file: `" + file.getName() + "`. YAML files must end with `.yml`");
            }

            Definition definition;

            try (InputStream is = Files.newInputStream(file.toPath())) {
                definition = yaml.loadAs(is, Definition.class);

                validateDeveloperEntries(
                        file.getName(),
                        definition.getDevelopers(),
                        definition.isManageGitHubPermissions(),
                        teamsByName);
                expandTeams(definition, teamsByName);
                validateGitHubPermissionsFields(file, definition, teamsByName);

            } catch (Exception e) {
                throw new IOException("Failed to read " + file.getName(), e);
            }

            if (definition.getGithub() != null) {
                if (!definition.isReleaseBlocked()) {
                    Set<String> paths =
                            pathsByGitHub.computeIfAbsent(definition.getGithub(), unused -> new TreeSet<>());
                    paths.addAll(List.of(definition.getPaths()));
                }
                if (definition.getCd() != null && definition.getCd().enabled) {
                    if (!definition.getGithub().matches("(jenkinsci|jenkins-infra)/.+")) {
                        throw new IllegalArgumentException(
                                "CD is only supported when the GitHub repository is in @jenkinsci");
                    }
                    if (definition.getDeveloperIds().length > 0) {
                        List<Definition> definitions = cdEnabledComponentsByGitHub.get(definition.getGithub());
                        if (definitions == null || definitions.isEmpty()) {
                            definitions = new ArrayList<>();
                            cdEnabledComponentsByGitHub.put(definition.getGithub(), definitions);
                        }
                        LOGGER.log(
                                Level.INFO,
                                "CD-enabled component '" + definition.getName() + "' in repository '"
                                        + definition.getGithub() + "'");
                        definitions.add(definition);
                    } else {
                        LOGGER.log(
                                Level.INFO,
                                "Skipping CD-enablement for '" + definition.getName() + "' in repository '"
                                        + definition.getGithub() + "' as it is unmaintained");
                    }
                }
            } else {
                if (definition.getCd() != null && definition.getCd().enabled) {
                    throw new IllegalArgumentException(
                            "Cannot have CD ('cd') enabled without specifying GitHub repository ('github'), for component: "
                                    + definition.getName());
                }
            }

            if (definition.getIssues() != null && definition.getIssues().length > 0) {
                if (definition.getGithub() != null) {
                    List<String> names = new ArrayList<>(List.of(definition.getExtraNames()));
                    names.add(definition.getName());
                    for (String name : names) {
                        List<Map<String, String>> trackers = Stream.of(definition.getIssues())
                                .filter(t -> t.isJira() || t.isGitHubIssues())
                                .map(t -> {
                                    Map<String, String> m = new LinkedHashMap<>();
                                    m.put("type", t.getType());
                                    m.put("reference", t.getReference());
                                    if (t.getViewUrl() != null) {
                                        m.put("viewUrl", t.getViewUrl());
                                    }
                                    String reportUrl = t.getReportUrl(name);
                                    if (reportUrl != null) {
                                        m.put("reportUrl", reportUrl);
                                    }
                                    return m;
                                })
                                .collect(Collectors.toList());
                        issueTrackersByPlugin.put(name, trackers);
                    }
                } else {
                    throw new IllegalArgumentException(
                            "Issue trackers ('issues') support requires GitHub repository ('github')");
                }
            }

            String artifactId = definition.getName();
            for (String path : definition.getPaths()) {
                String lastPathElement = path.substring(path.lastIndexOf("/") + 1);
                if (!lastPathElement.equals(artifactId) && !lastPathElement.contains("*")) {
                    // We could throw an exception here, but we actively abuse this for unusually structured components
                    LOGGER.log(Level.WARNING, "Unexpected path: " + path + " for artifact ID: " + artifactId);
                }

                String groupId = path.substring(0, path.lastIndexOf("/")).replace("/", ".");
                if (lastPathElement.contains("*")) {
                    for (String name : definition.getExtraNames()) {
                        addMaintainers(maintainersByComponent, groupId + ":" + name, definition);
                    }

                } else {
                    addMaintainers(maintainersByComponent, groupId + ":" + artifactId, definition);
                }
            }

            String jsonName = artifactoryAPI.toGeneratedPermissionTargetName(
                    file.getName().replaceAll("\\.ya?ml$", ""));

            JsonObject perm = new JsonObject();
            perm.addProperty("name", jsonName);

            // includes / excludes
            JsonArray includePatterns = new JsonArray();
            if (definition.isReleaseBlocked()) {
                includePatterns.add("blocked");
            } else {
                for (String path : definition.getPaths()) {
                    includePatterns.add(path + "/*/" + definition.getName() + "-*");
                    includePatterns.add(path + "/*/maven-metadata.xml");
                    includePatterns.add(path + "/*/maven-metadata.xml.*");
                    includePatterns.add(path + "/maven-metadata.xml");
                    includePatterns.add(path + "/maven-metadata.xml.*");
                }
            }

            JsonObject targets = new JsonObject();
            for (String repo : DEVELOPMENT ? List.of("snapshots") : List.of("snapshots", "releases")) {
                JsonObject target = new JsonObject();
                target.add("include_patterns", includePatterns.deepCopy());
                target.add("exclude_patterns", new JsonArray());
                targets.add(repo, target);
            }

            JsonObject usersJson = new JsonObject();
            JsonObject groupsJson = new JsonObject();

            if (definition.getDeveloperIds().length == 0) {
                if (definition.getCd() != null && definition.getCd().enabled) {
                    LOGGER.log(
                            Level.INFO,
                            "Skipping CD group definition for " + definition.getName()
                                    + " as there are no maintainers");
                }
            } else {
                if (definition.getCd() == null || !definition.getCd().enabled || !definition.getCd().exclusive) {
                    for (String dev : definition.getDeveloperIds()) {
                        boolean inArtifactory = KnownUsers.existsInArtifactory(dev);
                        boolean inJira = KnownUsers.existsInJira(dev);

                        if (!inArtifactory && !inJira) {
                            reportChecksApiDetails(dev + " needs to log in to Artifactory and Jira", """
                                    %s needs to log in to [Artifactory](https://repo.jenkins-ci.org/) and [Jira](https://issues.jenkins.io/).

                                    We resync our Artifactory and Jira user list every 2 hours, so you will need to wait some time before rebuilding your pull request.
                                    The easiest way to trigger a rebuild is to close your pull request, wait a few seconds and then reopen it.

                                    Alternatively the hosting team can re-trigger it if you post a comment saying you have now logged in.
                                    """.formatted(dev)
                                    .stripIndent());
                            throw new IllegalStateException("User name not known to Artifactory and Jira: " + dev);
                        }
                        if (!inArtifactory) {
                            reportChecksApiDetails(dev + " needs to log in to Artifactory", """
                                    %s needs to log in to [Artifactory](https://repo.jenkins-ci.org/).

                                    We resync our Artifactory user list every 2 hours, so you will need to wait some time before rebuilding your pull request.
                                    The easiest way to trigger a rebuild is to close your pull request, wait a few seconds and then reopen it.

                                    Alternatively the hosting team can re-trigger it if you post a comment saying you have now logged in.
                                    """.formatted(dev)
                                    .stripIndent());
                            throw new IllegalStateException("User name not known to Artifactory: " + dev);
                        }
                        if (!inJira) {
                            reportChecksApiDetails(dev + " needs to log in to Jira", """
                                    %s needs to log in to [Jira](https://issues.jenkins.io/)

                                    We resync our Jira user list every 2 hours, so you will need to wait some time before rebuilding your pull request.
                                    The easiest way to trigger a rebuild is to close your pull request, wait a few seconds and then reopen it.

                                    Alternatively the hosting team can re-trigger it if you post a comment saying you have now logged in.
                                    """.formatted(dev)
                                    .stripIndent());
                            throw new IllegalStateException("User name not known to Jira: " + dev);
                        }

                        JsonArray rights = new JsonArray();
                        rights.add("WRITE");
                        rights.add("ANNOTATE");
                        usersJson.add(dev.toLowerCase(Locale.US), rights);
                    }
                } else {
                    for (String dev : definition.getDeveloperIds()) {
                        if (!KnownUsers.existsInJira(dev)) {
                            reportChecksApiDetails(dev + " needs to log in to Jira", """
                                    %s needs to log in to [Jira](https://issues.jenkins.io/)

                                    We resync our Jira user list every 2 hours, so you will need to wait some time before rebuilding your pull request.
                                    The easiest way to trigger a rebuild is to close your pull request, wait a few seconds and then reopen it.

                                    Alternatively the hosting team can re-trigger it if you post a comment saying you have now logged in.
                                    """.formatted(dev)
                                    .stripIndent());
                            throw new IllegalStateException("User name not known to Jira: " + dev);
                        }
                    }
                }
            }

            if (definition.getCd() != null && definition.getCd().enabled && definition.getDeveloperIds().length != 0) {
                JsonArray rights = new JsonArray();
                rights.add("WRITE");
                rights.add("ANNOTATE");
                groupsJson.add(artifactoryAPI.toGeneratedGroupName(definition.getGithub()), rights);
            }

            JsonObject actions = new JsonObject();
            actions.add("users", usersJson);
            actions.add("groups", groupsJson);

            JsonObject artifactResource = new JsonObject();
            artifactResource.add("actions", actions);
            artifactResource.add("targets", targets);

            JsonObject resources = new JsonObject();
            resources.add("artifact", artifactResource);
            perm.add("resources", resources);

            Path permFile = apiOutputDir.toPath().resolve("permissions").resolve(jsonName + ".json");
            Files.createDirectories(permFile.getParent());
            try (BufferedWriter bw = Files.newBufferedWriter(permFile);
                    JsonWriter jw = gson.newJsonWriter(bw)) {
                jw.setIndent("    ");
                gson.toJson(perm, perm.getClass(), jw);
            }
        }

        for (String githubRepo : cdEnabledComponentsByGitHub.keySet()) {
            String groupName = artifactoryAPI.toGeneratedGroupName(githubRepo);
            JsonObject group = new JsonObject();
            group.addProperty("name", groupName);
            group.addProperty("description", "CD group with permissions to deploy from " + githubRepo);

            Path groupFile = apiOutputDir.toPath().resolve("groups").resolve(groupName + ".json");
            Files.createDirectories(groupFile.getParent());
            try (BufferedWriter bw = Files.newBufferedWriter(groupFile);
                    JsonWriter jw = gson.newJsonWriter(bw)) {
                jw.setIndent("    ");
                gson.toJson(group, group.getClass(), jw);
            }
        }

        writePrettyJson(apiOutputDir.toPath().resolve("github.index.json"), pathsByGitHub, gson);
        writePrettyJson(apiOutputDir.toPath().resolve("issues.index.json"), issueTrackersByPlugin, gson);
        writePrettyJson(
                apiOutputDir.toPath().resolve("cd.index.json"),
                new ArrayList<>(cdEnabledComponentsByGitHub.keySet()),
                gson);
        writePrettyJson(apiOutputDir.toPath().resolve("maintainers.index.json"), maintainersByComponent, gson);
    }

    private static void writePrettyJson(Path target, Object content, Gson gson) throws IOException {
        Files.createDirectories(Objects.requireNonNull(target.getParent()));
        try (BufferedWriter bw = Files.newBufferedWriter(target);
                JsonWriter jw = gson.newJsonWriter(bw)) {
            jw.setIndent("    ");
            gson.toJson(content, content.getClass(), jw);
        }
    }

    // TODO It's a really weird decision to have this in the otherwise invocation agnostic standalone tool
    private static void reportChecksApiDetails(String errorMessage, String details) throws IOException {
        Files.writeString(
                Path.of("checks-title.txt"),
                errorMessage,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
        Files.writeString(
                Path.of("checks-details.txt"),
                details,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void addMaintainers(
            Map<String, List<String>> maintainersByComponent, String key, Definition definition) {
        if (maintainersByComponent.containsKey(key)) {
            LOGGER.log(Level.WARNING, "Duplicate maintainers entry for component: {0}", key);
        }
        // A potential issue with this implementation is that groupId changes will result in lack of maintainer
        // information for the old groupId.
        // In practice this will probably not be a problem when path changes here and subsequent release are close
        // enough in time.
        // Alternatively, always keep the old groupId around for a while.
        maintainersByComponent.computeIfAbsent(key, unused -> List.of(definition.getDeveloperIds()));
    }

    /**
     * Takes a directory with Artifactory API payloads and submits them to the appropriate Artifactory API,
     * creating/updating the specified objects identified through the file name.
     *
     * @param payloadsDir the directory containing the payload file for the objects matching the file name without .json extension
     * @param kind the kind of object to create (used for log messages only)
     * @param creator the closure called to create or update an object. Takes two arguments, the {@code String} name and {@code File} payload file.
     */
    private static void submitArtifactoryObjects(File payloadsDir, String kind, BiConsumer<String, File> creator) {
        LOGGER.log(Level.INFO, "Submitting {0}s...", kind);
        if (!payloadsDir.exists() || !payloadsDir.isDirectory()) {
            LOGGER.log(Level.INFO, "{0} does not exist or is not a directory, skipping {1} submission", new Object[] {
                payloadsDir, kind
            });
            return;
        }
        for (File file : Objects.requireNonNull(payloadsDir.listFiles((d, n) -> n.endsWith(".json")))) {
            String name = file.getName().replace(".json", "");
            try {
                creator.accept(name, file);
            } catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Failed to create/replace {0} {1}", new Object[] {kind, name, ex});
            }
        }
        LOGGER.log(Level.INFO, "Done submitting {0}s", kind);
    }

    /**
     * Compares the list of (generated) objects returned from Artifactory using the specified {@code lister} with the
     * list of JSON payload files in the specified directory, and deletes all objects using {@code deleter} that match
     * and that have no corresponding payload file.
     *
     * @param payloadsDir the directory containing payload files whose file names correspond to object names (.json extension is ignored)
     * @param kind the kind of object to remove (used for log messages only)
     * @param lister no-argument closure returning a list of {@code String} names of objects
     * @param deleter removes the specified object identified through the single {@code String} argument
     */
    @SuppressFBWarnings(value = "PATH_TRAVERSAL_IN", justification = "intentional")
    private static void removeExtraArtifactoryObjects(
            File payloadsDir, String kind, Supplier<List<String>> lister, Consumer<String> deleter) {
        if (!payloadsDir.exists() || !payloadsDir.isDirectory()) {
            // TODO this will not remove objects if there would not be any left
            LOGGER.log(
                    Level.INFO,
                    "{0} does not exist or is not a directory, skipping extra {1}s removal",
                    new Object[] {payloadsDir, kind});
            return;
        }
        LOGGER.log(Level.INFO, "Removing extra {0}s from Artifactory...", kind);
        List<String> objects;
        try {
            objects = lister.get();
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Failed listing {0}s from Artifactory", new Object[] {kind, ex});
            return;
        }
        if (objects != null && !objects.isEmpty()) {
            LOGGER.log(Level.INFO, "Discovered {0} {1}s", new Object[] {objects.size(), kind});
            for (String object : objects) {
                if (!new File(payloadsDir, object + ".json").exists()) {
                    LOGGER.log(
                            Level.INFO, "{0} {1} has no corresponding file, deleting...", new Object[] {kind, object});
                    try {
                        deleter.accept(object);
                    } catch (Exception ex) {
                        LOGGER.log(Level.WARNING, "Failed to delete {0} {1} from Artifactory", new Object[] {
                            kind, object, ex
                        });
                    }
                }
            }
        }
        LOGGER.log(Level.INFO, "Done removing extra {0}s from Artifactory", kind);
    }

    /**
     * Generates Artifactory access tokens for the Artifactory groups corresponding to the GitHub repo names, and then
     * attaches the token username and password to the GitHub repo as a secret.
     *
     * @param githubReposForCdIndex JSON file containing a list of GitHub repo names in the format 'orgname/reponame'
     */
    private void generateTokens(File githubReposForCdIndex) throws IOException {
        JsonArray repos;
        try (BufferedReader br = Files.newBufferedReader(githubReposForCdIndex.toPath())) {
            repos = new Gson().fromJson(br, JsonArray.class);
        }

        for (JsonElement element : repos) {
            String repo = element.getAsString();
            LOGGER.log(Level.INFO, "Processing repository {0} for CD", repo);

            String username = ArtifactoryAPI.toTokenUsername(repo);
            String groupName = ArtifactoryAPI.toGeneratedGroupName(repo);
            long validFor = TimeUnit.MINUTES.toSeconds(Integer.getInteger("artifactoryTokenMinutesValid", 240));

            String token;
            try {
                if (dryRunMode) {
                    LOGGER.log(
                            Level.INFO,
                            "Skipped creation of token for GitHub repo: ''{0}'', Artifactory user: ''{1}'', group name: ''{2}'', valid for {3} seconds",
                            new Object[] {repo, username, groupName, validFor});
                    continue;
                }
                token = ArtifactoryAPI.getInstance().generateTokenForGroup(username, groupName, validFor);
            } catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Failed to generate token for {0}", new Object[] {repo, ex});
                continue;
            }

            GitHubAPI.GitHubPublicKey publicKey = GitHubAPI.getInstance().getRepositoryPublicKey(repo);
            if (publicKey == null) {
                LOGGER.log(Level.WARNING, "Failed to retrieve public key for {0}", repo);
                continue;
            }
            LOGGER.log(Level.INFO, "Public key of {0} is {1}", new Object[] {repo, publicKey});

            String encryptedUsername = CryptoUtil.encryptSecret(username, publicKey.getKey());
            String encryptedToken = CryptoUtil.encryptSecret(token, publicKey.getKey());
            LOGGER.log(Level.INFO, "Encrypted secrets are username:{0}; token:{1}", new Object[] {
                encryptedUsername, encryptedToken
            });

            GitHubAPI.getInstance()
                    .createOrUpdateRepositorySecret(
                            System.getProperty("gitHubSecretNamePrefix", DEVELOPMENT ? "DEV_MAVEN_" : "MAVEN_")
                                    + "USERNAME",
                            encryptedUsername,
                            repo,
                            publicKey.getKeyId());
            GitHubAPI.getInstance()
                    .createOrUpdateRepositorySecret(
                            System.getProperty("gitHubSecretNamePrefix", DEVELOPMENT ? "DEV_MAVEN_" : "MAVEN_")
                                    + "TOKEN",
                            encryptedToken,
                            repo,
                            publicKey.getKeyId());
        }
    }

    public void syncPermissions() throws IOException {
        for (Handler h : Logger.getLogger("").getHandlers()) {
            if (h instanceof ConsoleHandler) {
                ((ConsoleHandler) h).setFormatter(new SupportLogFormatter());
            }
        }

        if (dryRunMode) {
            LOGGER.log(Level.INFO, "Running in dry run mode");
        }
        ArtifactoryAPI artifactory = ArtifactoryAPI.getInstance();

        /*
         * Generate JSON payloads from YAML permission definition files in DEFINITIONS_DIR and writes them to ARTIFACTORY_API_DIR.
         * Any problems with the input here are fatal so PR builds fails.
         */
        generateApiPayloads(DEFINITIONS_DIR, ARTIFACTORY_API_DIR);
        /*
         * Submit generated Artifactory group JSON payloads to Artifactory, and delete generated groups no longer relevant.
         * Any problems here are logged to allow troubleshooting.
         */
        File groupsJsonDir = new File(ARTIFACTORY_API_DIR, "groups");
        submitArtifactoryObjects(groupsJsonDir, "group", artifactory::createOrReplaceGroup);
        removeExtraArtifactoryObjects(
                groupsJsonDir, "group", artifactory::listGeneratedGroups, artifactory::deleteGroup);
        /*
         * Submit generated Artifactory permission target JSON payloads to Artifactory, and delete generated groups no longer relevant.
         * Any problems here are logged to allow troubleshooting.
         */
        File permissionTargetsJsonDir = new File(ARTIFACTORY_API_DIR, "permissions");
        submitArtifactoryObjects(
                permissionTargetsJsonDir, "permission target", artifactory::createOrReplacePermissionTarget);
        removeExtraArtifactoryObjects(
                permissionTargetsJsonDir,
                "permission target",
                artifactory::listGeneratedPermissionTargets,
                artifactory::deletePermissionTarget);

        /*
         * For all CD-enabled GitHub repositories, obtain a token from Artifactory and attach it to a GH repo as secret.
         */
        generateTokens(new File(ARTIFACTORY_API_DIR, "cd.index.json"));
    }

    private static final Logger LOGGER = Logger.getLogger(ArtifactoryPermissionsUpdater.class.getName());
}
