package dev.jpm.mcbuild;

import dev.jpm.api.log.Log;
import org.eclipse.aether.RepositoryException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.impl.VersionRangeResolver;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.VersionRangeRequest;
import org.eclipse.aether.resolution.VersionRangeResolutionException;
import org.eclipse.aether.resolution.VersionRangeResult;
import org.eclipse.aether.spi.connector.checksum.ChecksumPolicy;
import org.eclipse.aether.spi.connector.checksum.ChecksumPolicyProvider;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.transfer.AbstractTransferListener;
import org.eclipse.aether.transfer.ChecksumFailureException;
import org.eclipse.aether.transfer.TransferEvent;
import org.eclipse.aether.transfer.TransferResource;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.artifact.SubArtifact;
import org.eclipse.aether.util.graph.transformer.ConfigurableVersionSelector;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.eclipse.aether.util.repository.DefaultMirrorSelector;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;
import org.eclipse.aether.version.Version;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Artifacts from Maven repositories. Each platform's libraries are resolved here rather than by jpm, since jpm gives
 * every module of a workspace the same version of a library, while each Minecraft version needs its own.
 */
final class Maven {
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    private static final String CENTRAL_TOO = "https://repo.maven.apache.org/maven2/";
    static final String MOJANG = "https://libraries.minecraft.net/";
    static final String FABRIC = "https://maven.fabricmc.net/";
    static final String FORGE = "https://maven.minecraftforge.net/";
    static final String NEOFORGE = "https://maven.neoforged.net/releases/";
    static final String PAPER = "https://repo.papermc.io/repository/maven-public/";

    private static final Pattern NO_JAR = Pattern.compile("<packaging>\\s*(?:pom|zip)\\s*</packaging>");
    private static final int MESSAGE = 700;
    private static final int CONNECTIONS = 12;
    /**
     * The annotations on many of the game's classes, which few versions come with. javac can crash without them.
     */
    static final String JSR305 = "com.google.code.findbugs:jsr305:3.0.2";
    private static final Pattern VERSION = Pattern.compile("<version>([^<]+)</version>");

    /**
     * What to resolve: coordinates as {@code group:artifact:version[:classifier][@extension]}, with what they depend on
     * or without.
     */
    record Dep(String coordinates, boolean transitive) {
    }

    /**
     * A resolved artifact. {@code snapshot} is the exact version of one that was asked for as a {@code -SNAPSHOT}, as
     * {@code group:artifact@version}, or null.
     */
    record Resolved(String id, Path file, String snapshot) {
    }

    /**
     * Fails on a wrong checksum but not on a missing one, as Forge's repository has old artifacts without any.
     * project.lock has the checksums of everything that comes out of here anyway.
     */
    private static final class Supplier extends RepositorySystemSupplier {
        @Override
        protected VersionRangeResolver createVersionRangeResolver() {
            VersionRangeResolver ranges = super.createVersionRangeResolver();
            return (session, request) -> newest(ranges, session, request);
        }

        @Override
        protected ChecksumPolicyProvider createChecksumPolicyProvider() {
            ChecksumPolicyProvider provider = super.createChecksumPolicyProvider();
            return new ChecksumPolicyProvider() {
                @Override
                public ChecksumPolicy newChecksumPolicy(
                        RepositorySystemSession session,
                        RemoteRepository repository,
                        TransferResource resource,
                        String policy
                ) {
                    ChecksumPolicy strict = provider.newChecksumPolicy(session, repository, resource, policy);
                    return strict == null ? null : new MissingAllowed(strict);
                }

                @Override
                public String getEffectiveChecksumPolicy(RepositorySystemSession session, String one, String other) {
                    return provider.getEffectiveChecksumPolicy(session, one, other);
                }
            };
        }
    }

    /**
     * Understands Gradle's {@code 1.0.+}, which the POMs of old Forge libraries have, as the newest version that starts
     * with it.
     */
    private static VersionRangeResult newest(
            VersionRangeResolver ranges,
            RepositorySystemSession session,
            VersionRangeRequest request
    ) throws VersionRangeResolutionException {
        String wanted = request.getArtifact().getVersion();
        if (!wanted.endsWith("+")) return ranges.resolveVersionRange(session, request);
        String prefix = wanted.substring(0, wanted.length() - 1);
        VersionRangeRequest all = new VersionRangeRequest(
                request.getArtifact().setVersion("[0,)"),
                request.getRepositories(),
                request.getRequestContext()
        );
        VersionRangeResult result = ranges.resolveVersionRange(session, all);
        List<Version> matching = result.getVersions().stream().filter(v -> v.toString().startsWith(prefix)).toList();
        result.setVersions(matching.isEmpty() ? List.of() : List.of(matching.getLast()));
        return result;
    }

    private record MissingAllowed(ChecksumPolicy strict) implements ChecksumPolicy {
        @Override
        public boolean onChecksumMatch(String algorithm, ChecksumKind kind) {
            return strict.onChecksumMatch(algorithm, kind);
        }

        @Override
        public void onChecksumMismatch(String algorithm, ChecksumKind kind, ChecksumFailureException e)
                throws ChecksumFailureException {
            strict.onChecksumMismatch(algorithm, kind, e);
        }

        @Override
        public void onChecksumError(String algorithm, ChecksumKind kind, ChecksumFailureException e)
                throws ChecksumFailureException {
            strict.onChecksumError(algorithm, kind, e);
        }

        @Override
        public void onNoMoreChecksums() {
            Log.debug("an artifact has no checksum");
        }

        @Override
        public void onTransferRetry() {
            strict.onTransferRetry();
        }

        @Override
        public boolean onTransferChecksumFailure(ChecksumFailureException e) {
            return strict.onTransferChecksumFailure(e);
        }
    }

    /**
     * Logs what is asked for like {@link Net} does.
     */
    private static final class Requests extends AbstractTransferListener {
        @Override
        public void transferInitiated(TransferEvent event) {
            TransferResource r = event.getResource();
            Log.debug("downloading " + r.getRepositoryUrl() + r.getResourceName());
        }
    }

    private static final RepositorySystem SYSTEM = new Supplier().get();
    /**
     * One for the whole process, as each remembers the POMs it read and what repositories answered.
     */
    private static final RepositorySystemSession SESSION = session();

    private final List<RemoteRepository> repositories;
    private final List<String> urls;

    Maven(List<String> urls) {
        this.urls = urls.stream().map(u -> u.equals(CENTRAL_TOO) ? CENTRAL : u).distinct().toList();
        RepositoryPolicy policy = new RepositoryPolicy(
                true,
                RepositoryPolicy.UPDATE_POLICY_ALWAYS,
                RepositoryPolicy.CHECKSUM_POLICY_FAIL
        );
        List<RemoteRepository> out = new ArrayList<>();
        for (String url : this.urls)
            out.add(new RemoteRepository.Builder(Store.key(url), "default", url).setPolicy(policy).build());
        this.repositories = out;
    }

    /**
     * The same with more repositories, asked after these.
     */
    Maven with(List<String> more) {
        List<String> all = new ArrayList<>(urls);
        all.addAll(more);
        return new Maven(all);
    }

    private static RepositorySystemSession session() {
        DefaultMirrorSelector mirrors = new DefaultMirrorSelector();
        mirrors.add(Store.key(CENTRAL), CENTRAL, "default", false, false, "central", "default");
        return new SessionBuilderSupplier(SYSTEM).get()
                .withLocalRepositoryBaseDirectories(Store.work().resolve("maven"))
                .setOffline(Store.offline())
                .setTransferListener(new Requests())
                .setMirrorSelector(mirrors)
                .setSystemProperties(System.getProperties())
                .setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(true, false))
                .setConfigProperty(
                        ConfigurableVersionSelector.CONFIG_PROP_SELECTION_STRATEGY,
                        ConfigurableVersionSelector.HIGHEST_SELECTION_STRATEGY
                )
                .setConfigProperty(ConflictResolver.CONFIG_PROP_VERBOSE, ConflictResolver.Verbosity.NONE)
                .setConfigProperty("aether.artifactResolver.snapshotNormalization", false)
                .setConfigProperty("aether.syncContext.named.factory", "file-lock")
                .setConfigProperty("aether.syncContext.named.nameMapper", "file-gav")
                .setConfigProperty("aether.syncContext.named.time", 600L)
                .setConfigProperty("aether.remoteRepositoryFilter.prefixes", false)
                .setConfigProperty("aether.connector.userAgent", "jpm-mc-build")
                .setConfigProperty("aether.connector.basic.threads", CONNECTIONS)
                .setConfigProperty("aether.dependencyCollector.bf.threads", CONNECTIONS)
                .build();
    }

    static Artifact artifact(String coordinates) {
        String extension = "jar", rest = coordinates;
        int at = coordinates.lastIndexOf('@');
        if (at > 0) {
            extension = coordinates.substring(at + 1);
            rest = coordinates.substring(0, at);
        }
        String[] p = rest.split(":");
        if (p.length < 3 || p.length > 4)
            throw new McBuildException("\"" + coordinates + "\" is not group:artifact:version");
        return new DefaultArtifact(p[0], p[1], p.length == 4 ? p[3] : "", extension, p[2]);
    }

    /**
     * The file of one artifact.
     */
    Path file(String coordinates) {
        try (var ignored = Progress.of("downloading " + coordinates)) {
            return Store.used(
                    SYSTEM.resolveArtifact(SESSION, new ArtifactRequest(artifact(coordinates), repositories, null))
                            .getArtifact()
                            .getPath()
            );
        } catch (RepositoryException e) {
            throw new McBuildException("Could not get " + coordinates + ": " + reason(e), e);
        }
    }

    /**
     * The jars of dependencies and what they need to compile and to run, each package once in its highest version.
     * {@code pins} are versions to take whatever is asked for, by {@code group:artifact}.
     */
    List<Resolved> resolve(List<Dep> deps, Map<String, String> pins) {
        CollectRequest collect = new CollectRequest();
        collect.setRepositories(repositories);
        Set<String> seen = new LinkedHashSet<>();
        for (Dep d : deps) {
            Artifact a = artifact(d.coordinates());
            if (!seen.add(a.toString())) continue;
            a = pinned(a, pins);
            List<Exclusion> none = d.transitive() ? List.of() : List.of(new Exclusion("*", "*", "*", "*"));
            collect.addDependency(new Dependency(a, JavaScopes.COMPILE, false, none));
        }
        for (Map.Entry<String, String> pin : pins.entrySet()) {
            collect.addManagedDependency(
                    new Dependency(artifact(pin.getKey() + ":" + pin.getValue()), JavaScopes.COMPILE)
            );
        }
        try (var ignored = Progress.of("resolving libraries")) {
            Map<String, Resolved> out = new LinkedHashMap<>();
            DependencyRequest request = new DependencyRequest(collect, null);
            for (ArtifactResult r : results(request)) {
                Artifact a = r.getArtifact();
                if (!a.getExtension().equals("jar")) continue;
                String ga = a.getGroupId() + ":" + a.getArtifactId();
                String id = ga + (a.getClassifier().isEmpty() ? "" : ":" + a.getClassifier());
                String snapshot = a.isSnapshot() ? ga + "@" + a.getVersion() : null;
                out.putIfAbsent(id, new Resolved(id, Store.used(a.getPath()), snapshot));
            }
            return List.copyOf(out.values());
        } catch (RepositoryException e) {
            throw new McBuildException("Could not resolve the libraries: " + reason(e), e);
        }
    }

    /**
     * The versions that a package's POM, or a BOM, gives to others, by {@code group:artifact}.
     */
    Map<String, String> managed(String coordinates) {
        try {
            var request = new ArtifactDescriptorRequest(artifact(coordinates), repositories, null);
            Map<String, String> out = new LinkedHashMap<>();
            for (Dependency d : SYSTEM.readArtifactDescriptor(SESSION, request).getManagedDependencies()) {
                Artifact a = d.getArtifact();
                out.putIfAbsent(a.getGroupId() + ":" + a.getArtifactId(), a.getVersion());
            }
            return out;
        } catch (RepositoryException e) {
            throw new McBuildException("Could not read " + coordinates + ": " + reason(e), e);
        }
    }

    /**
     * Resolves dependencies, without those whose POM says that they have no jar: some are only a list of other
     * dependencies, and some a zip of data for the tools that build a platform. Any other missing jar is an error.
     */
    private List<ArtifactResult> results(DependencyRequest request) throws RepositoryException {
        try {
            return SYSTEM.resolveDependencies(SESSION, request).getArtifactResults();
        } catch (DependencyResolutionException e) {
            List<ArtifactResult> found = new ArrayList<>();
            for (ArtifactResult r : e.getResult().getArtifactResults()) {
                if (r.isResolved()) found.add(r);
                else if (!hasNoJar(r.getRequest().getArtifact())) throw e;
            }
            if (found.isEmpty()) throw e;
            return found;
        }
    }

    private boolean hasNoJar(Artifact a) {
        try {
            Artifact pom = new SubArtifact(a, "", "pom");
            Path file = SYSTEM.resolveArtifact(SESSION, new ArtifactRequest(pom, repositories, null))
                    .getArtifact()
                    .getPath();
            return NO_JAR.matcher(Files.readString(file)).find();
        } catch (RepositoryException | IOException e) {
            return false;
        }
    }

    /**
     * What a failure comes down to: the messages of the resolver's exceptions only say in which of its phases it was.
     */
    private static String reason(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause().getMessage() != null) root = root.getCause();
        String own = failure.getMessage(), last = root.getMessage();
        String text = root == failure || own.contains(last) ? own : own + ": " + last;
        return text.length() > MESSAGE ? text.substring(0, MESSAGE) + "..." : text;
    }

    private static Artifact pinned(Artifact a, Map<String, String> pins) {
        String version = pins.get(a.getGroupId() + ":" + a.getArtifactId());
        return version == null ? a : a.setVersion(version);
    }

    /**
     * The jar next to an artifact with another classifier, or null when none is published.
     */
    Path classified(String coordinates, String classifier) {
        try {
            Artifact a = new SubArtifact(artifact(coordinates), classifier, "jar");
            return Store.used(
                    SYSTEM.resolveArtifact(SESSION, new ArtifactRequest(a, repositories, null)).getArtifact().getPath()
            );
        } catch (RepositoryException e) {
            return null;
        }
    }

    /**
     * The versions a repository lists for {@code group:artifact}, in its order.
     */
    static List<String> versions(String repository, String ga) {
        String xml = Net.text(repository + ga.replace('.', '/').replace(':', '/') + "/maven-metadata.xml");
        List<String> out = new ArrayList<>();
        for (Matcher m = VERSION.matcher(xml); m.find(); ) out.add(m.group(1));
        return out;
    }

    /**
     * The newest build of a {@code -SNAPSHOT} version, such as {@code 1.21.4-R0.1-20250925.065901-228}.
     */
    static String snapshot(String repository, String ga, String version) {
        String xml = Net.text(
                repository + ga.replace('.', '/').replace(':', '/') + "/" + version + "/maven-metadata.xml"
        );
        Matcher time = Pattern.compile("<timestamp>([^<]+)</timestamp>").matcher(xml);
        Matcher build = Pattern.compile("<buildNumber>([^<]+)</buildNumber>").matcher(xml);
        if (!time.find() || !build.find()) return version;
        return version.replace("SNAPSHOT", time.group(1) + "-" + build.group(1));
    }
}
