package me.naptila.recafmcp.mcp.tools;

import me.naptila.recafmcp.mcp.util.ToolCancellation;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.builder.JvmClassInfoBuilder;
import software.coley.recaf.info.properties.builtin.OriginalClassNameProperty;
import software.coley.recaf.workspace.model.BasicWorkspace;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.BasicJvmClassBundle;
import software.coley.recaf.workspace.model.bundle.BasicVersionedJvmClassBundle;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.bundle.VersionedJvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResourceBuilder;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Detached JVM bundles for transactional, multi-phase transformation plans. */
final class TransformationWorkspaceSupport implements AutoCloseable {
    private static final long MAX_SNAPSHOT_BYTES = 256L * 1024 * 1024;
    private final Map<JvmClassBundle, Snapshot> snapshots = new IdentityHashMap<>();
    private final Workspace detached;
    private long bytes;

    TransformationWorkspaceSupport(Workspace original) {
        WorkspaceResource primary = copy(original.getPrimaryResource(), true);
        List<WorkspaceResource> libraries = original.getSupportingResources().stream()
                .map(resource -> copy(resource, false)).toList();
        detached = new BasicWorkspace(primary, libraries, false) {
            @Override
            public List<WorkspaceResource> getInternalSupportingResources() {
                return original.getInternalSupportingResources();
            }
        };
    }

    Workspace workspace() {
        return detached;
    }

    boolean isPrimaryBundle(Object bundle) {
        return snapshots.values().stream().anyMatch(snapshot -> snapshot.copy() == bundle);
    }

    Map<JvmClassBundle, Map<String, byte[]>> captureCurrentBytes() {
        Map<JvmClassBundle, Map<String, byte[]>> state = new IdentityHashMap<>();
        snapshots.forEach((live, snapshot) -> {
            Map<String, byte[]> bundleBytes = new TreeMap<>();
            for (JvmClassInfo info : snapshot.copy().values()) {
                bundleBytes.put(info.getName(), info.getBytecode());
            }
            state.put(snapshot.copy(), bundleBytes);
        });
        return state;
    }

    TreeSet<String> changedSince(Map<JvmClassBundle, Map<String, byte[]>> baseline) {
        TreeSet<String> changed = new TreeSet<>();
        snapshots.forEach((live, snapshot) -> {
            Map<String, byte[]> prior = baseline.get(snapshot.copy());
            for (JvmClassInfo info : snapshot.copy().values()) {
                byte[] prev = prior == null ? null : prior.get(info.getName());
                if (prev != info.getBytecode() && !Arrays.equals(prev, info.getBytecode())) {
                    changed.add(info.getName());
                }
            }
        });
        return changed;
    }

    private WorkspaceResource copy(WorkspaceResource source, boolean primary) {
        ToolCancellation.check();
        JvmClassBundle base = copyBundle(source.getJvmClassBundle(), new BasicJvmClassBundle(), primary);
        var versioned = new TreeMap<Integer, VersionedJvmClassBundle>();
        source.getVersionedJvmClassBundles().forEach((version, bundle) -> versioned.put(version,
                (VersionedJvmClassBundle) copyBundle(bundle, new BasicVersionedJvmClassBundle(version), primary)));
        var embedded = new TreeMap<String, WorkspaceFileResource>();
        source.getEmbeddedResources().forEach((name, resource) -> embedded.put(name,
                (WorkspaceFileResource) copy(resource, false)));
        var builder = new WorkspaceResourceBuilder().withJvmClassBundle(base)
                .withVersionedJvmClassBundles(versioned).withEmbeddedResources(embedded);
        if (source instanceof WorkspaceFileResource file) {
            builder = builder.withFileInfo(file.getFileInfo());
        }
        // Every resource owns its copied bundles; closing this workspace never closes live resources.
        return builder.build();
    }

    private JvmClassBundle copyBundle(JvmClassBundle source, JvmClassBundle target, boolean primary) {
        Map<String, byte[]> originalBytes = new TreeMap<>();
        Map<String, JvmClassInfo> originalClasses = new TreeMap<>();
        for (JvmClassInfo info : source.values()) {
            ToolCancellation.check();
            byte[] bytecode = info.getBytecode();
            bytes += bytecode.length;
            if (bytes > MAX_SNAPSHOT_BYTES) {
                throw new IllegalArgumentException("JVM transformation snapshot exceeds 256 MiB; use a smaller workspace");
            }
            JvmClassInfo copy = new JvmClassInfoBuilder(bytecode, info.getClassReaderFlags()).build();
            String existingOriginal = OriginalClassNameProperty.get(info);
            if (existingOriginal != null) {
                OriginalClassNameProperty.set(copy, existingOriginal);
            }
            target.put(copy);
            if (primary) {
                originalBytes.put(info.getName(), bytecode.clone());
                originalClasses.put(info.getName(), info);
            }
        }
        if (primary) {
            snapshots.put(source, new Snapshot(target, originalBytes, originalClasses));
        }
        return target;
    }

    List<String> modifiedClasses(String prefix) {
        return modifiedClasses(prefix, false);
    }

    List<String> modifiedClasses(String prefix, boolean allowMappingSideEffects) {
        TreeSet<String> modified = new TreeSet<>();
        snapshots.forEach((live, snapshot) -> snapshot.copy().forEach(info -> {
            ToolCancellation.check();
            if (!Arrays.equals(snapshot.bytes().get(info.getName()), info.getBytecode())) {
                if (!allowMappingSideEffects) {
                    requireScope(info.getName(), prefix);
                }
                modified.add(info.getName());
            }
        }));
        return List.copyOf(modified);
    }

    List<String> removedClasses(String prefix) {
        return removedClasses(prefix, false, Map.of());
    }

    List<String> removedClasses(String prefix,
                                boolean allowMappingSideEffects,
                                Map<String, String> jvmRenames) {
        TreeSet<String> removed = new TreeSet<>();
        snapshots.forEach((live, snapshot) -> snapshot.bytes().keySet().forEach(name -> {
            ToolCancellation.check();
            if (!snapshot.copy().containsKey(name)) {
                String renamedTo = jvmRenames.get(name);
                if (renamedTo != null && snapshot.copy().containsKey(renamedTo)) {
                    return;
                }
                if (!allowMappingSideEffects) {
                    requireScope(name, prefix);
                }
                removed.add(name);
            }
        }));
        return List.copyOf(removed);
    }

    void commit(String prefix) {
        commit(prefix, false, Map.of());
    }

    void commit(String prefix,
                boolean allowMappingSideEffects,
                Map<String, String> jvmRenames) {
        Map<String, String> reverseRenames = new TreeMap<>();
        jvmRenames.forEach((oldName, newName) -> {
            if (oldName != null && newName != null && !oldName.equals(newName)) {
                reverseRenames.put(newName, oldName);
            }
        });
        // Finish all validation and cancellation checks before the first live write.
        Map<JvmClassBundle, List<JvmClassInfo>> stagedUpdates = new IdentityHashMap<>();
        Map<JvmClassBundle, List<String>> stagedRemovals = new IdentityHashMap<>();
        snapshots.forEach((live, snapshot) -> {
            ToolCancellation.check();
            if (!live.keySet().equals(snapshot.bytes().keySet()) || live.values().stream()
                    .anyMatch(info -> !Arrays.equals(snapshot.bytes().get(info.getName()), info.getBytecode()))) {
                throw new IllegalStateException("workspace changed while preparing transformations; retry");
            }
            List<String> removals = new ArrayList<>();
            for (String name : snapshot.bytes().keySet()) {
                ToolCancellation.check();
                if (!snapshot.copy().containsKey(name)) {
                    if (!allowMappingSideEffects) {
                        requireScope(name, prefix);
                    }
                    removals.add(name);
                }
            }
            List<JvmClassInfo> updates = new ArrayList<>();
            for (JvmClassInfo info : snapshot.copy()) {
                ToolCancellation.check();
                if (!Arrays.equals(snapshot.bytes().get(info.getName()), info.getBytecode())) {
                    if (!allowMappingSideEffects) {
                        requireScope(info.getName(), prefix);
                    }
                    if (OriginalClassNameProperty.get(info) == null) {
                        String priorName = reverseRenames.get(info.getName());
                        if (priorName != null) {
                            JvmClassInfo orig = snapshot.classes().get(priorName);
                            String origName = orig == null ? null : OriginalClassNameProperty.get(orig);
                            OriginalClassNameProperty.set(info, origName != null ? origName : priorName);
                        }
                    }
                    updates.add(info);
                }
            }
            stagedRemovals.put(live, removals);
            stagedUpdates.put(live, updates);
        });
        ToolCancellation.check();
        List<JvmClassBundle> written = new ArrayList<>();
        try {
            snapshots.forEach((live, snapshot) -> {
                written.add(live);
                stagedRemovals.get(live).forEach(live::remove);
                stagedUpdates.get(live).forEach(live::put);
            });
        } catch (RuntimeException | Error failure) {
            for (JvmClassBundle live : written) {
                Snapshot snapshot = snapshots.get(live);
                try {
                    for (String name : new ArrayList<>(live.keySet())) {
                        if (!snapshot.classes().containsKey(name)) {
                            live.remove(name);
                        }
                    }
                    snapshot.classes().values().forEach(live::put);
                } catch (RuntimeException | Error rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        }
    }

    private static void requireScope(String name, String prefix) {
        if (prefix != null && !name.startsWith(prefix)) {
            throw new IllegalStateException("transformer changed a class outside class_prefix: " + name);
        }
    }

    @Override
    public void close() {
        detached.close();
    }

    private record Snapshot(JvmClassBundle copy, Map<String, byte[]> bytes, Map<String, JvmClassInfo> classes) {}
}
