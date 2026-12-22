package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.FileInfo;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.PathNodes;
import software.coley.recaf.services.search.SearchFeedback;
import software.coley.recaf.services.search.SimilaritySearchService;
import software.coley.recaf.services.search.similarity.MemberOrderMode;
import software.coley.recaf.services.search.similarity.ParameterMatchMode;
import software.coley.recaf.services.search.similarity.ReturnMatchMode;
import software.coley.recaf.services.search.similarity.SimilarClassScoreBreakdown;
import software.coley.recaf.services.search.similarity.SimilarClassSearchOptions;
import software.coley.recaf.services.search.similarity.SimilarClassSearchResult;
import software.coley.recaf.services.search.similarity.SimilarClassSearchScope;
import software.coley.recaf.services.search.similarity.SimilarMethodSearchOptions;
import software.coley.recaf.services.search.similarity.SimilarMethodSearchResult;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.ClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Finds structurally and behaviorally similar classes or methods using Recaf's
 * {@link SimilaritySearchService}.
 */
public final class SearchSimilarTool implements McpTool {
    private static final int DEFAULT_THRESHOLD = 70;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_FILTER_LENGTH = 500;
    private static final Set<String> ARGUMENTS = Set.of(
            "class_name",
            "method_name",
            "method_descriptor",
            "min_similarity",
            "parameter_match",
            "return_match",
            "member_order",
            "filter",
            "scope",
            "dex_name",
            ClassToolSupport.RESOURCE_ARGUMENT,
            ClassToolSupport.INCLUDE_EMBEDDED_ARGUMENT,
            "offset",
            "limit"
    );
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final SimilaritySearchService similaritySearchService;

    public SearchSimilarTool(WorkspaceManager workspaceManager,
                             SimilaritySearchService similaritySearchService) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                similaritySearchService
        );
    }

    SearchSimilarTool(BooleanSupplier hasWorkspace,
                      Supplier<Workspace> workspaceSupplier,
                      SimilaritySearchService similaritySearchService) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.similaritySearchService = Objects.requireNonNull(
                similaritySearchService,
                "similaritySearchService"
        );
    }

    @Override
    public String name() {
        return "search_similar";
    }

    @Override
    public String description() {
        return "Find similar classes or methods by instruction fingerprint and member structure "
                + "using Recaf's similarity search service.";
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
        ClassToolSupport.Selection refSelection = ClassToolSupport.resolve(primary, request.selection());
        JsonObject selectionError = ClassToolSupport.validateSelection(primary, refSelection);
        if (selectionError != null) {
            return selectionError;
        }

        // Exact lookup of the reference class uses the reference's own resource (never include_embedded).
        ClassToolSupport.Selection exactSelection = new ClassToolSupport.Selection(
                refSelection.scope(),
                refSelection.dexName(),
                refSelection.scopeExplicit(),
                refSelection.resourcePath(),
                false
        );
        List<ClassToolSupport.Entry> matches = ClassToolSupport.exact(
                primary,
                exactSelection,
                request.className()
        );
        if (matches.isEmpty()) {
            JsonObject err = error("reference class not found in requested scope", request, List.of());
            JsonObject structured = err.getAsJsonObject("structuredContent");
            ClassToolSupport.addScopeDiagnostics(structured, primary, exactSelection);
            ClassToolSupport.addDidYouMeanClasses(structured, primary, exactSelection, request.className());
            return err;
        }
        if (matches.size() > 1) {
            return error("reference class is ambiguous; specify dex_name", request, matches);
        }

        ClassToolSupport.Entry refEntry = matches.getFirst();
        WorkspaceResource refResource = refEntry.resource() == null ? primary : refEntry.resource();
        ClassBundle<? extends ClassInfo> refBundle = resolveBundle(refResource, refEntry);
        if (refBundle == null) {
            return error("reference class bundle could not be resolved", request, List.of());
        }
        ClassPathNode refClassPath = PathNodes.classPath(
                workspace,
                refResource,
                refBundle,
                refEntry.classInfo()
        );

        Set<ClassInfo> allowedCandidates = collectAllowedCandidates(
                primary,
                refEntry,
                refSelection,
                request.filter()
        );
        SearchFeedback feedback = new SearchFeedback() {
            @Override
            public boolean hasRequestedCancellation() {
                return ToolCancellation.requested();
            }

            @Override
            public boolean doVisitClass(ClassInfo cls) {
                return allowedCandidates.contains(cls);
            }

            @Override
            public boolean doVisitFile(FileInfo file) {
                return false;
            }
        };

        List<ClassToolSupport.ScopedResource> embeddedList = ClassToolSupport.embeddedResources(primary);

        if (request.isMethodSearch()) {
            MethodMember refMethod = ClassToolSupport.findDeclaredMethod(
                    refEntry.classInfo(),
                    request.methodName(),
                    request.methodDescriptor()
            );
            if (refMethod == null) {
                JsonObject err = error(
                        "reference method with exact descriptor not found in owner class",
                        request,
                        List.of()
                );
                ClassToolSupport.addDidYouMeanMembers(
                        err.getAsJsonObject("structuredContent"),
                        refEntry.classInfo(),
                        request.methodName(),
                        request.methodDescriptor(),
                        true
                );
                return err;
            }
            ClassMemberPathNode refMethodPath = refClassPath.child(refMethod);
            SimilarMethodSearchOptions options = new SimilarMethodSearchOptions(
                    request.minSimilarity(),
                    request.parameterMatch(),
                    request.returnMatch(),
                    true
            );
            List<SimilarMethodSearchResult> results = similaritySearchService.searchMethods(
                    refMethodPath,
                    options,
                    feedback
            );
            ToolCancellation.check();

            int start = Math.min(request.offset(), results.size());
            int end = Math.min(start + request.limit(), results.size());
            JsonArray hits = new JsonArray();
            for (SimilarMethodSearchResult item : results.subList(start, end)) {
                hits.add(methodHitJson(primary, embeddedList, item));
            }
            JsonObject structured = baseResponse(request, refEntry, refSelection, results.size(), hits);
            structured.addProperty("target_kind", "method");
            structured.addProperty("method_name", refMethod.getName());
            structured.addProperty("method_descriptor", refMethod.getDescriptor());
            return McpTool.successResult(
                    "found " + results.size() + " similar method(s)",
                    structured
            );
        }

        SimilarClassSearchOptions options = new SimilarClassSearchOptions(
                request.minSimilarity(),
                request.parameterMatch(),
                request.returnMatch(),
                request.memberOrder(),
                request.memberOrder(),
                SimilarClassSearchOptions.DEFAULT_METHOD_WEIGHT,
                SimilarClassSearchOptions.DEFAULT_FIELD_WEIGHT,
                SimilarClassSearchScope.selfResource()
        );
        List<SimilarClassSearchResult> results = similaritySearchService.searchClasses(
                refClassPath,
                options,
                feedback
        );
        ToolCancellation.check();

        int start = Math.min(request.offset(), results.size());
        int end = Math.min(start + request.limit(), results.size());
        JsonArray hits = new JsonArray();
        for (SimilarClassSearchResult item : results.subList(start, end)) {
            hits.add(classHitJson(primary, embeddedList, item));
        }
        JsonObject structured = baseResponse(request, refEntry, refSelection, results.size(), hits);
        structured.addProperty("target_kind", "class");
        return McpTool.successResult(
                "found " + results.size() + " similar class(es)",
                structured
        );
    }

    private static Set<ClassInfo> collectAllowedCandidates(WorkspaceResource primary,
                                                           ClassToolSupport.Entry refEntry,
                                                           ClassToolSupport.Selection selection,
                                                           String filter) {
        ClassToolSupport.Selection candidateSelection = new ClassToolSupport.Selection(
                refEntry.scope(),
                selection.dexName(),
                true,
                selection.resourcePath(),
                selection.includeEmbedded()
        );
        Predicate<String> filterMatcher = filter == null
                ? ignored -> true
                : ClassToolSupport.classFilterMatcher(filter, false);
        Set<ClassInfo> allowed = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassToolSupport.Entry entry : ClassToolSupport.entries(primary, candidateSelection)) {
            if (filterMatcher.test(entry.className())) {
                allowed.add(entry.classInfo());
            }
        }
        return allowed;
    }

    private static ClassBundle<? extends ClassInfo> resolveBundle(WorkspaceResource resource,
                                                                  ClassToolSupport.Entry entry) {
        if (entry.scope() == ClassToolSupport.Scope.ANDROID) {
            return resource.getAndroidClassBundles().get(entry.dexName());
        }
        return resource.getJvmClassBundle();
    }

    private static JsonObject classHitJson(WorkspaceResource primary,
                                           List<ClassToolSupport.ScopedResource> embeddedList,
                                           SimilarClassSearchResult result) {
        ClassPathNode path = result.path();
        ClassInfo cls = path.getValue();
        WorkspaceResource res = path.getValueOfType(WorkspaceResource.class);
        JsonObject hit = new JsonObject();
        hit.addProperty("class_name", cls.getName());
        hit.addProperty("similarity_percent", roundPercent(result.similarity()));
        hit.addProperty("class_scope", cls.isAndroidClass() ? "android" : "jvm");
        addNullable(hit, "dex_name", cls.isAndroidClass() && res != null ? findDexName(res, cls) : null);
        String resourcePath = resolveResourcePath(primary, embeddedList, res);
        if (resourcePath != null) {
            hit.addProperty("resource", resourcePath);
        }
        SimilarClassScoreBreakdown b = result.breakdown();
        JsonObject breakdown = new JsonObject();
        breakdown.addProperty("method_similarity_percent", roundPercent(b.methodSimilarity()));
        breakdown.addProperty("field_similarity_percent", roundPercent(b.fieldSimilarity()));
        breakdown.addProperty("method_mismatch_penalty", round4(b.methodMismatchPenalty()));
        breakdown.addProperty("field_mismatch_penalty", round4(b.fieldMismatchPenalty()));
        hit.add("breakdown", breakdown);
        return hit;
    }

    private static JsonObject methodHitJson(WorkspaceResource primary,
                                            List<ClassToolSupport.ScopedResource> embeddedList,
                                            SimilarMethodSearchResult result) {
        ClassMemberPathNode memberPath = result.path();
        ClassPathNode classPath = memberPath.getParent();
        ClassInfo cls = classPath == null ? null : classPath.getValue();
        WorkspaceResource res = memberPath.getValueOfType(WorkspaceResource.class);
        JsonObject hit = new JsonObject();
        hit.addProperty("owner", cls == null ? "" : cls.getName());
        hit.addProperty("name", memberPath.getValue().getName());
        hit.addProperty("descriptor", memberPath.getValue().getDescriptor());
        hit.addProperty("similarity_percent", roundPercent(result.similarity()));
        if (cls != null) {
            hit.addProperty("class_scope", cls.isAndroidClass() ? "android" : "jvm");
            addNullable(hit, "dex_name", cls.isAndroidClass() && res != null ? findDexName(res, cls) : null);
        } else {
            hit.add("class_scope", JsonNull.INSTANCE);
            hit.add("dex_name", JsonNull.INSTANCE);
        }
        String resourcePath = resolveResourcePath(primary, embeddedList, res);
        if (resourcePath != null) {
            hit.addProperty("resource", resourcePath);
        }
        return hit;
    }

    private static JsonObject baseResponse(Request request,
                                           ClassToolSupport.Entry refEntry,
                                           ClassToolSupport.Selection selection,
                                           int total,
                                           JsonArray hits) {
        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", refEntry.className());
        ClassToolSupport.addIdentity(structured, refEntry);
        structured.addProperty("min_similarity", request.minSimilarity());
        structured.addProperty("parameter_match", request.parameterMatchName());
        structured.addProperty("return_match", request.returnMatchName());
        structured.addProperty("member_order", request.memberOrderName());
        addNullable(structured, "filter", request.filter());
        ClassToolSupport.addSelectionMetadata(structured, selection);
        structured.add("hits", hits);
        structured.addProperty("offset", request.offset());
        structured.addProperty("limit", request.limit());
        structured.addProperty("total", total);
        structured.addProperty("returned", hits.size());
        long next = (long) request.offset() + hits.size();
        if (!hits.isEmpty() && next < total) {
            structured.addProperty("next_offset", next);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        return structured;
    }

    private static JsonObject error(String message,
                                    Request request,
                                    List<ClassToolSupport.Entry> candidates) {
        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", request.className());
        if (request.methodName() != null) {
            structured.addProperty("method_name", request.methodName());
        }
        if (request.methodDescriptor() != null) {
            structured.addProperty("method_descriptor", request.methodDescriptor());
        }
        if (!candidates.isEmpty()) {
            structured.add("candidates", ClassToolSupport.candidates(candidates));
        }
        structured.addProperty("error", message);
        return McpTool.errorResult(message, structured);
    }

    private static String findDexName(WorkspaceResource resource, ClassInfo cls) {
        for (var entry : resource.getAndroidClassBundles().entrySet()) {
            if (entry.getValue().get(cls.getName()) == cls) {
                return entry.getKey();
            }
        }
        return null;
    }

    private static String resolveResourcePath(WorkspaceResource primary,
                                              List<ClassToolSupport.ScopedResource> embeddedList,
                                              WorkspaceResource candidate) {
        if (candidate == null || candidate == primary) {
            return null;
        }
        for (ClassToolSupport.ScopedResource item : embeddedList) {
            if (item.resource() == candidate) {
                return item.path();
            }
        }
        if (candidate instanceof WorkspaceFileResource fileResource) {
            return fileResource.getFileInfo().getName();
        }
        return null;
    }

    private static double roundPercent(double fraction) {
        return Math.round(fraction * 10000.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        if (className.length() > 1_000) {
            throw new IllegalArgumentException("class_name is too long");
        }
        String methodName = ToolArguments.optionalString(arguments, "method_name");
        String methodDescriptor = ToolArguments.optionalString(arguments, "method_descriptor");
        if ((methodName == null) != (methodDescriptor == null)) {
            throw new IllegalArgumentException(
                    "method_name and method_descriptor must either both be provided or both be omitted"
            );
        }
        int minSimilarity = ToolArguments.integer(arguments, "min_similarity", DEFAULT_THRESHOLD, 0, 100);

        String paramMatchName = ToolArguments.optionalString(arguments, "parameter_match");
        if (paramMatchName == null) {
            paramMatchName = "exact_count_and_order";
        }
        ParameterMatchMode paramMatch = switch (paramMatchName) {
            case "exact_count_and_order" -> ParameterMatchMode.EXACT_COUNT_AND_ORDER;
            case "exact_count_any_order" -> ParameterMatchMode.EXACT_COUNT_ANY_ORDER;
            case "anything" -> ParameterMatchMode.ANYTHING;
            default -> throw new IllegalArgumentException(
                    "parameter_match must be exact_count_and_order, exact_count_any_order, or anything"
            );
        };

        String returnMatchName = ToolArguments.optionalString(arguments, "return_match");
        if (returnMatchName == null) {
            returnMatchName = "any_assignable";
        }
        ReturnMatchMode returnMatch = switch (returnMatchName) {
            case "exact_type" -> ReturnMatchMode.EXACT_TYPE;
            case "any_assignable" -> ReturnMatchMode.ANY_ASSIGNABLE;
            default -> throw new IllegalArgumentException(
                    "return_match must be exact_type or any_assignable"
            );
        };

        String memberOrderName = ToolArguments.optionalString(arguments, "member_order");
        if (memberOrderName == null) {
            memberOrderName = "ignore_order";
        }
        MemberOrderMode memberOrder = switch (memberOrderName) {
            case "ordered" -> MemberOrderMode.ORDERED;
            case "permutation" -> MemberOrderMode.PERMUTATION;
            case "ignore_order" -> MemberOrderMode.IGNORE_ORDER;
            default -> throw new IllegalArgumentException(
                    "member_order must be ordered, permutation, or ignore_order"
            );
        };

        String filter = ToolArguments.optionalString(arguments, "filter");
        if (filter != null && filter.length() > MAX_FILTER_LENGTH) {
            throw new IllegalArgumentException("filter is too long");
        }
        ClassToolSupport.Selection selection = ClassToolSupport.parseSelection(arguments, false, true);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ToolArguments.integer(arguments, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        return new Request(
                className,
                methodName,
                methodDescriptor,
                minSimilarity,
                paramMatchName,
                paramMatch,
                returnMatchName,
                returnMatch,
                memberOrderName,
                memberOrder,
                filter,
                selection,
                offset,
                limit
        );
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

        JsonObject className = new JsonObject();
        className.addProperty("type", "string");
        className.addProperty("minLength", 1);
        className.addProperty("maxLength", 1_000);
        className.addProperty(
                "description",
                "Exact reference class name (internal a/b/C or dotted a.b.C)."
        );
        properties.add("class_name", className);

        JsonObject methodName = new JsonObject();
        methodName.addProperty("type", "string");
        methodName.addProperty("minLength", 1);
        methodName.addProperty("maxLength", 1_000);
        methodName.addProperty(
                "description",
                "Optional exact method name to search for similar methods instead of similar classes."
        );
        properties.add("method_name", methodName);

        JsonObject methodDescriptor = new JsonObject();
        methodDescriptor.addProperty("type", "string");
        methodDescriptor.addProperty("minLength", 1);
        methodDescriptor.addProperty("maxLength", 4_000);
        methodDescriptor.addProperty(
                "description",
                "Optional exact JVM method descriptor (required when method_name is provided)."
        );
        properties.add("method_descriptor", methodDescriptor);

        JsonObject minSim = new JsonObject();
        minSim.addProperty("type", "integer");
        minSim.addProperty("minimum", 0);
        minSim.addProperty("maximum", 100);
        minSim.addProperty("default", DEFAULT_THRESHOLD);
        minSim.addProperty("description", "Minimum similarity percentage (0-100).");
        properties.add("min_similarity", minSim);

        JsonObject paramMatch = new JsonObject();
        paramMatch.addProperty("type", "string");
        JsonArray paramModes = new JsonArray();
        paramModes.add("exact_count_and_order");
        paramModes.add("exact_count_any_order");
        paramModes.add("anything");
        paramMatch.add("enum", paramModes);
        paramMatch.addProperty("default", "exact_count_and_order");
        properties.add("parameter_match", paramMatch);

        JsonObject returnMatch = new JsonObject();
        returnMatch.addProperty("type", "string");
        JsonArray returnModes = new JsonArray();
        returnModes.add("exact_type");
        returnModes.add("any_assignable");
        returnMatch.add("enum", returnModes);
        returnMatch.addProperty("default", "any_assignable");
        properties.add("return_match", returnMatch);

        JsonObject memberOrder = new JsonObject();
        memberOrder.addProperty("type", "string");
        JsonArray orderModes = new JsonArray();
        orderModes.add("ordered");
        orderModes.add("permutation");
        orderModes.add("ignore_order");
        memberOrder.add("enum", orderModes);
        memberOrder.addProperty("default", "ignore_order");
        memberOrder.addProperty("description", "Member declaration ordering mode for class similarity.");
        properties.add("member_order", memberOrder);

        JsonObject filter = new JsonObject();
        filter.addProperty("type", "string");
        filter.addProperty("minLength", 1);
        filter.addProperty("maxLength", MAX_FILTER_LENGTH);
        filter.addProperty(
                "description",
                "Optional candidate class-name substring (internal a/b/C or dotted a.b.C)."
        );
        properties.add("filter", filter);

        ClassToolSupport.addScopeProperties(properties, false, true, true);

        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("minimum", 0);
        offset.addProperty("default", 0);
        properties.add("offset", offset);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", MAX_LIMIT);
        limit.addProperty("default", DEFAULT_LIMIT);
        properties.add("limit", limit);

        JsonArray required = new JsonArray();
        required.add("class_name");
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.add("required", required);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    record Request(String className,
                   String methodName,
                   String methodDescriptor,
                   int minSimilarity,
                   String parameterMatchName,
                   ParameterMatchMode parameterMatch,
                   String returnMatchName,
                   ReturnMatchMode returnMatch,
                   String memberOrderName,
                   MemberOrderMode memberOrder,
                   String filter,
                   ClassToolSupport.Selection selection,
                   int offset,
                   int limit) {
        boolean isMethodSearch() {
            return methodName != null && methodDescriptor != null;
        }
    }
}
