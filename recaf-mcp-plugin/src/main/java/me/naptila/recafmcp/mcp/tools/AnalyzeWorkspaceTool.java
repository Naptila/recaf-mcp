package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import me.naptila.recafmcp.mcp.util.ToolErrors;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.FileInfo;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.member.ClassMember;
import software.coley.recaf.info.properties.builtin.InputFilePathProperty;
import software.coley.recaf.info.properties.builtin.OriginalFileHashesProperty;
import software.coley.recaf.info.properties.builtin.PatchedClassProperty;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.services.analysis.android.AndroidAnalysisService;
import software.coley.recaf.services.analysis.android.AndroidPermissionDetails;
import software.coley.recaf.services.analysis.android.AndroidPermissionEntry;
import software.coley.recaf.services.analysis.android.AndroidPermissionLevel;
import software.coley.recaf.services.analysis.antitamper.AntiReversalAnalysisService;
import software.coley.recaf.services.analysis.antitamper.IllegalNameAnalysis;
import software.coley.recaf.services.analysis.antitamper.IllegalNameAntiReversalAnalyzer;
import software.coley.recaf.services.analysis.antitamper.TransformerImpactAnalysis;
import software.coley.recaf.services.analysis.antitamper.TransformerImpactAntiReversalAnalyzer;
import software.coley.recaf.services.analysis.entry.EntryAnalysisService;
import software.coley.recaf.services.analysis.entry.EntryPoint;
import software.coley.recaf.services.analysis.metadata.FileHashResult;
import software.coley.recaf.services.analysis.metadata.FileMetadataAnalysisService;
import software.coley.recaf.services.analysis.metadata.HashAlgorithm;
import software.coley.recaf.services.analysis.metadata.JarCertificateResult;
import software.coley.recaf.services.analysis.metadata.JarSigningReport;
import software.coley.recaf.services.deobfuscation.transform.generic.CycleClassRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.DuplicateAnnotationRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.IllegalAnnotationRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.IllegalSignatureRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.LongAnnotationRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.LongExceptionRemovingTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Runs Recaf core workspace analysis services (entry points, anti-reversal,
 * Android permissions, file hashes, and JAR signing metadata).
 */
public final class AnalyzeWorkspaceTool implements McpTool {
    private static final int DEFAULT_MAX_ITEMS = 100;
    private static final int MAX_ITEMS_CAP = 500;
    private static final List<String> DEFAULT_SECTIONS = List.of(
            "entries",
            "anti_reversal",
            "android_permissions",
            "file_metadata",
            "jar_signing"
    );
    private static final Set<String> ALL_SECTIONS = Set.of(
            "entries",
            "anti_reversal",
            "transformer_impact",
            "android_permissions",
            "file_metadata",
            "jar_signing"
    );
    private static final Set<String> ARGUMENTS = Set.of(
            "sections",
            ClassToolSupport.RESOURCE_ARGUMENT,
            "max_items"
    );
    private static final Map<Class<? extends JvmClassTransformer>, String> TRANSFORMER_ALIASES = Map.of(
            CycleClassRemovingTransformer.class, "cycle_class_removal",
            DuplicateAnnotationRemovingTransformer.class, "duplicate_annotations",
            IllegalAnnotationRemovingTransformer.class, "illegal_annotations",
            IllegalSignatureRemovingTransformer.class, "illegal_signatures",
            LongAnnotationRemovingTransformer.class, "long_annotations",
            LongExceptionRemovingTransformer.class, "long_exceptions"
    );
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final EntryAnalysisService entryAnalysisService;
    private final AntiReversalAnalysisService antiReversalAnalysisService;
    private final AndroidAnalysisService androidAnalysisService;
    private final FileMetadataAnalysisService fileMetadataAnalysisService;

    public AnalyzeWorkspaceTool(WorkspaceManager workspaceManager,
                                EntryAnalysisService entryAnalysisService,
                                AntiReversalAnalysisService antiReversalAnalysisService,
                                AndroidAnalysisService androidAnalysisService,
                                FileMetadataAnalysisService fileMetadataAnalysisService) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                entryAnalysisService,
                antiReversalAnalysisService,
                androidAnalysisService,
                fileMetadataAnalysisService
        );
    }

    AnalyzeWorkspaceTool(BooleanSupplier hasWorkspace,
                         Supplier<Workspace> workspaceSupplier,
                         EntryAnalysisService entryAnalysisService,
                         AntiReversalAnalysisService antiReversalAnalysisService,
                         AndroidAnalysisService androidAnalysisService,
                         FileMetadataAnalysisService fileMetadataAnalysisService) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.entryAnalysisService = Objects.requireNonNull(entryAnalysisService, "entryAnalysisService");
        this.antiReversalAnalysisService = Objects.requireNonNull(
                antiReversalAnalysisService, "antiReversalAnalysisService");
        this.androidAnalysisService = Objects.requireNonNull(
                androidAnalysisService, "androidAnalysisService");
        this.fileMetadataAnalysisService = Objects.requireNonNull(
                fileMetadataAnalysisService, "fileMetadataAnalysisService");
    }

    @Override
    public String name() {
        return "analyze_workspace";
    }

    @Override
    public String description() {
        return "Run Recaf workspace triage: entry points, anti-reversal indicators, "
                + "Android permissions, file hashes, JAR/APK v1 (META-INF) signing, and optional transformer impact.";
    }

    @Override
    public JsonObject inputSchema() {
        return INPUT_SCHEMA.deepCopy();
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        Request request = parseRequest(arguments);
        if (!hasWorkspace.getAsBoolean()) {
            JsonObject error = new JsonObject();
            error.addProperty("error", "workspace not open");
            return McpTool.errorResult("workspace not open", error);
        }

        Workspace workspace = workspaceSupplier.get();
        WorkspaceResource primary = workspace.getPrimaryResource();
        WorkspaceResource target = primary;
        if (request.resourcePath() != null) {
            target = ClassToolSupport.resolveEmbeddedResource(primary, request.resourcePath());
            if (target == null) {
                String message = "embedded resource not found: " + request.resourcePath();
                JsonObject error = new JsonObject();
                error.addProperty("error", message);
                error.addProperty("requested_resource", request.resourcePath());
                JsonArray available = new JsonArray();
                ClassToolSupport.embeddedResources(primary).stream()
                        .map(ClassToolSupport.ScopedResource::path)
                        .limit(200)
                        .forEach(available::add);
                error.add("available_embedded_resources", available);
                return McpTool.errorResult(message, error);
            }
        }

        JsonObject structured = new JsonObject();
        JsonArray ranSections = new JsonArray();
        request.sections().forEach(ranSections::add);
        structured.add("sections", ranSections);
        if (request.resourcePath() != null) {
            structured.addProperty("resource", request.resourcePath());
        }
        structured.addProperty("max_items", request.maxItems());

        List<String> summaryParts = new ArrayList<>();
        for (String section : request.sections()) {
            ToolCancellation.check();
            switch (section) {
                case "entries" -> {
                    JsonObject entries = analyzeEntries(workspace, target, request.maxItems());
                    structured.add("entries", entries);
                    summaryParts.add(entries.get("total").getAsInt() + " entry point(s)");
                }
                case "anti_reversal" -> {
                    JsonObject anti = analyzeAntiReversal(workspace, target, request.maxItems());
                    structured.add("anti_reversal", anti);
                    summaryParts.add(anti.get("illegal_name_class_count").getAsInt()
                            + " illegal-name, "
                            + anti.get("patched_on_import_class_count").getAsInt()
                            + " patched class(es)");
                }
                case "transformer_impact" -> {
                    JsonObject impact = analyzeTransformerImpact(workspace, target, request.maxItems());
                    structured.add("transformer_impact", impact);
                    summaryParts.add(impact.get("impacted_class_count").getAsInt()
                            + " transformer-impacted class(es)");
                }
                case "android_permissions" -> {
                    JsonObject perms = analyzeAndroidPermissions(workspace, target, request.maxItems());
                    structured.add("android_permissions", perms);
                    summaryParts.add(perms.get("total").getAsInt() + " Android permission(s)");
                }
                case "file_metadata" -> {
                    JsonObject meta = analyzeFileMetadata(workspace, target, request.maxItems());
                    structured.add("file_metadata", meta);
                    summaryParts.add(meta.get("total").getAsInt() + " hashed file(s)");
                }
                case "jar_signing" -> {
                    JsonObject signing = analyzeJarSigning(workspace, target);
                    structured.add("jar_signing", signing);
                    summaryParts.add(signing.get("signed").getAsBoolean()
                            ? "JAR/APK v1 signed"
                            : "no JAR/APK v1 signature");
                }
                default -> throw new IllegalArgumentException("unsupported section: " + section);
            }
        }

        return McpTool.successResult(
                "workspace analysis completed: " + String.join(", ", summaryParts),
                structured
        );
    }

    private JsonObject analyzeEntries(Workspace workspace,
                                      WorkspaceResource target,
                                      int maxItems) {
        List<EntryPoint> found = new ArrayList<>(entryAnalysisService.findEntryPoints(workspace, target));
        List<ClassToolSupport.ScopedResource> embedded = ClassToolSupport.embeddedResources(target);
        found.sort(Comparator
                .comparing((EntryPoint ep) -> ep.kind().id())
                .thenComparing(ep -> ep.classPath().getValue().getName())
                .thenComparing(ep -> ep.memberPath() == null ? "" : ep.memberPath().getValue().getName())
                .thenComparing(ep -> ep.memberPath() == null ? "" : ep.memberPath().getValue().getDescriptor()));

        Map<String, Integer> byKind = new TreeMap<>();
        JsonArray items = new JsonArray();
        for (int i = 0; i < found.size(); i++) {
            EntryPoint ep = found.get(i);
            String kindId = ep.kind().id();
            byKind.merge(kindId, 1, Integer::sum);
            if (i >= maxItems) {
                continue;
            }
            ClassPathNode classPath = ep.classPath();
            ClassInfo classInfo = classPath.getValue();
            JsonObject item = new JsonObject();
            item.addProperty("kind_id", kindId);
            item.addProperty("kind_name", ep.kind().displayName());
            item.addProperty("class_name", classInfo.getName());
            item.addProperty("class_scope", classInfo.isAndroidClass() ? "android" : "jvm");

            WorkspaceResource ownerResource = classPath.getValueOfType(WorkspaceResource.class);
            String resourcePath = resolveRelativeResourcePath(target, embedded, ownerResource);
            if (resourcePath != null) {
                item.addProperty("resource", resourcePath);
            }
            if (classInfo.isAndroidClass() && ownerResource != null) {
                String dexName = findDexName(ownerResource, classInfo);
                addNullable(item, "dex_name", dexName);
            } else {
                item.add("dex_name", JsonNull.INSTANCE);
            }

            ClassMemberPathNode memberPath = ep.memberPath();
            if (memberPath != null) {
                ClassMember member = memberPath.getValue();
                item.addProperty("member_kind", member.isField() ? "field" : "method");
                item.addProperty("member_name", member.getName());
                item.addProperty("descriptor", member.getDescriptor());
            } else {
                item.add("member_kind", JsonNull.INSTANCE);
                item.add("member_name", JsonNull.INSTANCE);
                item.add("descriptor", JsonNull.INSTANCE);
            }
            items.add(item);
        }

        JsonObject byKindJson = new JsonObject();
        byKind.forEach(byKindJson::addProperty);

        JsonObject result = new JsonObject();
        result.addProperty("total", found.size());
        result.addProperty("returned", items.size());
        result.addProperty("truncated", found.size() > maxItems);
        result.add("counts_by_kind", byKindJson);
        result.add("items", items);
        return result;
    }

    private JsonObject analyzeAntiReversal(Workspace workspace,
                                           WorkspaceResource target,
                                           int maxItems) {
        IllegalNameAnalysis illegalAnalysis = antiReversalAnalysisService.analyze(
                workspace,
                target,
                IllegalNameAntiReversalAnalyzer.class
        );
        List<String> illegalNames = illegalAnalysis.classesWithIllegalNames().stream()
                .map(path -> path.getValue().getName())
                .distinct()
                .sorted()
                .toList();
        JsonArray illegalArray = new JsonArray();
        illegalNames.stream().limit(maxItems).forEach(illegalArray::add);

        Set<String> patchedNames = new TreeSet<>();
        for (JvmClassInfo cls : target.getJvmClassBundle().values()) {
            if (PatchedClassProperty.get(cls)) {
                patchedNames.add(cls.getName());
            }
        }
        for (var bundle : target.getVersionedJvmClassBundles().values()) {
            for (JvmClassInfo cls : bundle.values()) {
                if (PatchedClassProperty.get(cls)) {
                    patchedNames.add(cls.getName());
                }
            }
        }
        JsonArray patchedArray = new JsonArray();
        patchedNames.stream().limit(maxItems).forEach(patchedArray::add);

        JsonObject result = new JsonObject();
        result.addProperty("illegal_name_class_count", illegalNames.size());
        result.add("illegal_name_classes", illegalArray);
        result.addProperty("illegal_name_classes_truncated", illegalNames.size() > maxItems);
        result.addProperty("patched_on_import_class_count", patchedNames.size());
        result.add("patched_on_import_classes", patchedArray);
        result.addProperty("patched_on_import_classes_truncated", patchedNames.size() > maxItems);
        return result;
    }

    private JsonObject analyzeTransformerImpact(Workspace workspace,
                                                WorkspaceResource target,
                                                int maxItems) {
        TransformerImpactAnalysis analysis = antiReversalAnalysisService.analyze(
                workspace,
                target,
                TransformerImpactAntiReversalAnalyzer.class
        );
        JsonObject result = new JsonObject();
        TransformerImpactAnalysis.JVM jvm = analysis.jvm();
        if (jvm.transformError() != null) {
            result.addProperty("error", ToolErrors.message(jvm.transformError(), 500));
            result.addProperty("impacted_class_count", 0);
            result.addProperty("removed_class_count", 0);
            result.addProperty("failure_count", 0);
            result.add("impacted_classes_per_transformer", new JsonObject());
            result.add("recommended_transform_aliases", new JsonArray());
            result.add("impacted_classes", new JsonArray());
            return result;
        }
        var transformResult = jvm.result();
        if (transformResult == null) {
            result.addProperty("impacted_class_count", 0);
            result.addProperty("removed_class_count", 0);
            result.addProperty("failure_count", 0);
            result.add("impacted_classes_per_transformer", new JsonObject());
            result.add("recommended_transform_aliases", new JsonArray());
            result.add("impacted_classes", new JsonArray());
            return result;
        }

        Set<String> impactedClasses = new TreeSet<>();
        transformResult.getTransformedClasses().keySet()
                .forEach(path -> impactedClasses.add(path.getValue().getName()));
        Set<String> removedClasses = new TreeSet<>();
        transformResult.getClassesToRemove()
                .forEach(path -> removedClasses.add(path.getValue().getName()));

        Map<String, Integer> perTransformer = new TreeMap<>();
        Set<String> recommendedAliases = new LinkedHashSet<>();
        transformResult.getModifiedClassesPerTransformer().forEach((type, paths) -> {
            if (paths == null || paths.isEmpty()) {
                return;
            }
            String alias = TRANSFORMER_ALIASES.get(type);
            String label = alias != null ? alias : type.getSimpleName();
            perTransformer.put(label, paths.size());
            if (alias != null) {
                recommendedAliases.add(alias);
            }
        });

        int failureCount = transformResult.getTransformerFailures().values().stream()
                .mapToInt(Map::size)
                .sum();

        JsonObject perTransformerJson = new JsonObject();
        perTransformer.forEach(perTransformerJson::addProperty);
        JsonArray aliasArray = new JsonArray();
        recommendedAliases.forEach(aliasArray::add);
        JsonArray impactedArray = new JsonArray();
        impactedClasses.stream().limit(maxItems).forEach(impactedArray::add);
        JsonArray removedArray = new JsonArray();
        removedClasses.stream().limit(maxItems).forEach(removedArray::add);

        result.addProperty("impacted_class_count", impactedClasses.size());
        result.add("impacted_classes", impactedArray);
        result.addProperty("impacted_classes_truncated", impactedClasses.size() > maxItems);
        result.addProperty("removed_class_count", removedClasses.size());
        result.add("removed_classes", removedArray);
        result.addProperty("removed_classes_truncated", removedClasses.size() > maxItems);
        result.addProperty("failure_count", failureCount);
        result.add("impacted_classes_per_transformer", perTransformerJson);
        result.add("recommended_transform_aliases", aliasArray);
        return result;
    }

    private JsonObject analyzeAndroidPermissions(Workspace workspace,
                                                 WorkspaceResource target,
                                                 int maxItems) {
        List<AndroidPermissionDetails> details = new ArrayList<>(
                androidAnalysisService.findRequestedPermissionDetails(workspace, target)
        );
        details.sort(Comparator
                .comparing((AndroidPermissionDetails d) -> d.entry().permission())
                .thenComparing(d -> d.entry().elementName())
                .thenComparing(d -> d.entry().attributeName()));

        Map<String, Integer> countsByBaseLevel = new TreeMap<>();
        JsonArray items = new JsonArray();
        for (int i = 0; i < details.size(); i++) {
            AndroidPermissionDetails detail = details.get(i);
            AndroidPermissionEntry entry = detail.entry();
            for (AndroidPermissionLevel level : detail.levels()) {
                countsByBaseLevel.merge(level.baseLevel(), 1, Integer::sum);
            }
            if (i >= maxItems) {
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("permission", entry.permission());
            item.addProperty("element", entry.elementName());
            item.addProperty("attribute", entry.attributeName());
            item.addProperty("manifest_path", entry.manifestPath().getValue().getName());
            JsonArray levels = new JsonArray();
            for (AndroidPermissionLevel level : detail.levels()) {
                JsonObject levelJson = new JsonObject();
                levelJson.addProperty("base", level.baseLevel());
                levelJson.addProperty("raw", level.rawLevel());
                levels.add(levelJson);
            }
            item.add("levels", levels);
            items.add(item);
        }

        JsonObject levelCounts = new JsonObject();
        countsByBaseLevel.forEach(levelCounts::addProperty);

        JsonObject result = new JsonObject();
        result.addProperty("total", details.size());
        result.addProperty("returned", items.size());
        result.addProperty("truncated", details.size() > maxItems);
        result.add("counts_by_base_level", levelCounts);
        result.add("items", items);
        return result;
    }

    private JsonObject analyzeFileMetadata(Workspace workspace,
                                           WorkspaceResource target,
                                           int maxItems) {
        List<FileHashResult> rawResults = fileMetadataAnalysisService.computeHashes(workspace, target);
        JsonArray items = new JsonArray();
        int count = 0;
        for (FileHashResult hashResult : rawResults) {
            ToolCancellation.check();
            if (count < maxItems) {
                FileInfo fileInfo = hashResult.filePath().getValue();
                Map<String, String> hashes = resolveHashes(fileInfo, hashResult);
                JsonObject item = new JsonObject();
                item.addProperty("name", fileInfo.getName());
                hashes.forEach(item::addProperty);
                items.add(item);
            }
            count++;
        }

        JsonObject result = new JsonObject();
        result.addProperty("total", rawResults.size());
        result.addProperty("returned", items.size());
        result.addProperty("truncated", rawResults.size() > maxItems);
        result.add("files", items);
        return result;
    }

    private static Map<String, String> resolveHashes(FileInfo fileInfo, FileHashResult hashResult) {
        // AndroidInputImporter leaves the top-level APK/DEX FileInfo rawContent empty to avoid
        // duplicating huge archives in heap; stream-hash the backing disk file when present.
        if (OriginalFileHashesProperty.get(fileInfo) == null
                && fileInfo.getRawContent().length == 0) {
            Path diskPath = InputFilePathProperty.get(fileInfo);
            if (diskPath != null && Files.isRegularFile(diskPath) && Files.isReadable(diskPath)) {
                try {
                    return hashFileStreaming(diskPath);
                } catch (IOException ignored) {
                    // Fall back to Recaf's computed hashes below.
                }
            }
        }
        Map<String, String> hashes = new LinkedHashMap<>();
        hashResult.hashes().forEach((algo, hex) ->
                hashes.put(algo.name().toLowerCase(Locale.ROOT), hex));
        return hashes;
    }

    private static Map<String, String> hashFileStreaming(Path path) throws IOException {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            byte[] buffer = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(path)) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    ToolCancellation.check();
                    md5.update(buffer, 0, read);
                    sha1.update(buffer, 0, read);
                    sha256.update(buffer, 0, read);
                    sha512.update(buffer, 0, read);
                }
            }
            HexFormat hex = HexFormat.of();
            Map<String, String> result = new LinkedHashMap<>();
            result.put(HashAlgorithm.MD5.name().toLowerCase(Locale.ROOT), hex.formatHex(md5.digest()));
            result.put(HashAlgorithm.SHA1.name().toLowerCase(Locale.ROOT), hex.formatHex(sha1.digest()));
            result.put(HashAlgorithm.SHA256.name().toLowerCase(Locale.ROOT), hex.formatHex(sha256.digest()));
            result.put(HashAlgorithm.SHA512.name().toLowerCase(Locale.ROOT), hex.formatHex(sha512.digest()));
            return result;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Required hash algorithm unavailable", ex);
        }
    }

    private JsonObject analyzeJarSigning(Workspace workspace, WorkspaceResource target) {
        JarSigningReport report = fileMetadataAnalysisService.analyzeJarSigning(workspace, target);
        JsonObject result = new JsonObject();
        result.addProperty("signature_scope", "jar_v1_meta_inf_only");
        result.addProperty("apk_v2_v3_checked", false);
        if (report == null) {
            result.addProperty("signed", false);
            result.add("manifest_path", JsonNull.INSTANCE);
            result.add("signature_files", new JsonArray());
            result.add("certificates", new JsonArray());
            return result;
        }
        result.addProperty("signed", true);
        result.addProperty("manifest_path", report.manifestPath().getValue().getName());
        JsonArray sigFiles = new JsonArray();
        report.signatureFilePaths().stream()
                .map(path -> path.getValue().getName())
                .sorted()
                .forEach(sigFiles::add);
        result.add("signature_files", sigFiles);

        JsonArray certResults = new JsonArray();
        for (JarCertificateResult certResult : report.certificateResults()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("file", certResult.filePath().getValue().getName());
            addNullable(entry, "parse_error", certResult.parseError());
            JsonArray certs = new JsonArray();
            for (Certificate cert : certResult.certificates()) {
                JsonObject certJson = new JsonObject();
                certJson.addProperty("type", cert.getType());
                try {
                    byte[] encoded = cert.getEncoded();
                    certJson.addProperty("sha256_fingerprint", sha256(encoded));
                } catch (CertificateEncodingException ignored) {
                    // Omit fingerprint if encoding fails.
                }
                if (cert instanceof X509Certificate x509) {
                    certJson.addProperty("subject", x509.getSubjectX500Principal().getName());
                    certJson.addProperty("issuer", x509.getIssuerX500Principal().getName());
                    certJson.addProperty("serial_hex", x509.getSerialNumber().toString(16));
                    certJson.addProperty("sig_alg", x509.getSigAlgName());
                    certJson.addProperty("not_before", x509.getNotBefore().toInstant().toString());
                    certJson.addProperty("not_after", x509.getNotAfter().toInstant().toString());
                }
                certs.add(certJson);
            }
            entry.add("certificates", certs);
            certResults.add(entry);
        }
        result.add("certificates", certResults);
        return result;
    }

    private static String resolveRelativeResourcePath(
            WorkspaceResource root,
            List<ClassToolSupport.ScopedResource> embedded,
            WorkspaceResource candidate) {
        if (candidate == null || candidate == root) {
            return null;
        }
        for (ClassToolSupport.ScopedResource item : embedded) {
            if (item.resource() == candidate) {
                return item.path();
            }
        }
        if (candidate instanceof WorkspaceFileResource fileResource) {
            return fileResource.getFileInfo().getName();
        }
        return null;
    }

    private static String findDexName(WorkspaceResource resource, ClassInfo classInfo) {
        for (var entry : resource.getAndroidClassBundles().entrySet()) {
            if (entry.getValue().get(classInfo.getName()) == classInfo) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        List<String> sections;
        if (!arguments.has("sections") || arguments.get("sections").isJsonNull()) {
            sections = DEFAULT_SECTIONS;
        } else {
            JsonElement elem = arguments.get("sections");
            if (!elem.isJsonArray() || elem.getAsJsonArray().isEmpty()) {
                throw new IllegalArgumentException("sections must be a non-empty array");
            }
            JsonArray arr = elem.getAsJsonArray();
            if (arr.size() > ALL_SECTIONS.size()) {
                throw new IllegalArgumentException("too many sections");
            }
            LinkedHashSet<String> parsed = new LinkedHashSet<>();
            for (JsonElement item : arr) {
                if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("sections must contain strings");
                }
                String section = item.getAsString();
                if (!ALL_SECTIONS.contains(section)) {
                    throw new IllegalArgumentException("unsupported section: " + section);
                }
                if (!parsed.add(section)) {
                    throw new IllegalArgumentException("sections must not contain duplicates");
                }
            }
            sections = List.copyOf(parsed);
        }
        String resourcePath = ToolArguments.optionalString(arguments, ClassToolSupport.RESOURCE_ARGUMENT);
        int maxItems = ToolArguments.integer(arguments, "max_items", DEFAULT_MAX_ITEMS, 1, MAX_ITEMS_CAP);
        return new Request(sections, resourcePath, maxItems);
    }

    private static void addNullable(JsonObject target, String name, String value) {
        if (value == null) {
            target.add(name, JsonNull.INSTANCE);
        } else {
            target.addProperty(name, value);
        }
    }

    private static JsonObject createInputSchema() {
        JsonObject properties = new JsonObject();

        JsonArray sectionNames = new JsonArray();
        List.of(
                "entries",
                "anti_reversal",
                "transformer_impact",
                "android_permissions",
                "file_metadata",
                "jar_signing"
        ).forEach(sectionNames::add);
        JsonObject sectionItem = new JsonObject();
        sectionItem.addProperty("type", "string");
        sectionItem.add("enum", sectionNames);
        JsonObject sections = new JsonObject();
        sections.addProperty("type", "array");
        sections.add("items", sectionItem);
        sections.addProperty("minItems", 1);
        sections.addProperty("maxItems", ALL_SECTIONS.size());
        sections.addProperty("uniqueItems", true);
        sections.addProperty(
                "description",
                "Optional analysis sections to run; omit for fast triage "
                        + "(entries, anti_reversal, android_permissions, file_metadata, jar_signing). "
                        + "Note: jar_signing checks traditional JAR / APK v1 (META-INF) signatures only "
                        + "and does not inspect APK Signature Scheme v2/v3/v4 Signing Blocks. "
                        + "Include transformer_impact to dry-run anti-tamper cleanup impact."
        );
        properties.add("sections", sections);

        ClassToolSupport.addResourceProperty(properties);

        JsonObject maxItems = new JsonObject();
        maxItems.addProperty("type", "integer");
        maxItems.addProperty("minimum", 1);
        maxItems.addProperty("maximum", MAX_ITEMS_CAP);
        maxItems.addProperty("default", DEFAULT_MAX_ITEMS);
        maxItems.addProperty("description", "Maximum items returned per list section.");
        properties.add("max_items", maxItems);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    record Request(List<String> sections, String resourcePath, int maxItems) {
    }
}
