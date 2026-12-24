package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.member.ClassMember;
import software.coley.recaf.path.AndroidInstructionPathNode;
import software.coley.recaf.path.AnnotationPathNode;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.JvmInstructionPathNode;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.path.ResourcePathNode;
import software.coley.recaf.services.search.SearchFeedback;
import software.coley.recaf.services.search.SearchService;
import software.coley.recaf.services.search.match.NumberPredicate;
import software.coley.recaf.services.search.match.NumberPredicateProvider;
import software.coley.recaf.services.search.query.NumberQuery;
import software.coley.recaf.services.search.result.NumberResult;
import software.coley.recaf.services.search.result.Result;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.util.NumberUtil;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Searches primary or embedded JVM and Android numeric constants with bounded pagination.
 */
public final class SearchNumbersTool implements McpTool {
    private static final int MAX_FILTER_LENGTH = 500;
    private static final int MAX_LITERAL_LENGTH = 128;
    private static final int MAX_ANY_OF_VALUES = 64;
    private static final int MAX_COLLECTED_RESULTS = 20_000;
    private static final Set<String> MATCH_MODES = Set.of(
            "equal",
            "not",
            "gt",
            "gte",
            "lt",
            "lte",
            "range",
            "any_of"
    );
    private static final Set<String> ARGUMENTS = Set.of(
            "value",
            "values",
            "min",
            "max",
            "min_inclusive",
            "max_inclusive",
            "match",
            "filter",
            "scope",
            "dex_name",
            ClassToolSupport.RESOURCE_ARGUMENT,
            ClassToolSupport.INCLUDE_EMBEDDED_ARGUMENT,
            "offset",
            "limit"
    );
    private static final JsonObject INPUT_SCHEMA = createInputSchema();
    private static final Comparator<NumberHit> HIT_ORDER = Comparator
            .comparing(NumberHit::className)
            .thenComparing(NumberHit::classScope)
            .thenComparing(NumberHit::dexName, Comparator.nullsFirst(String::compareTo))
            .thenComparing(NumberHit::resourcePath, Comparator.nullsFirst(String::compareTo))
            .thenComparing(NumberHit::memberKind, Comparator.nullsFirst(String::compareTo))
            .thenComparing(NumberHit::memberName, Comparator.nullsFirst(String::compareTo))
            .thenComparing(NumberHit::descriptor, Comparator.nullsFirst(String::compareTo))
            .thenComparing(NumberHit::instructionIndex, Comparator.nullsFirst(Integer::compareTo))
            .thenComparing(hit -> formatValueText(hit.value()));

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final SearchOperation searchOperation;

    public SearchNumbersTool(WorkspaceManager workspaceManager,
                             SearchService searchService,
                             NumberPredicateProvider predicateProvider) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                (workspace, request, selection) -> runSearch(
                        workspace,
                        searchService,
                        predicateProvider,
                        request,
                        selection
                )
        );
    }

    SearchNumbersTool(BooleanSupplier hasWorkspace,
                      Supplier<Workspace> workspaceSupplier,
                      SearchOperation searchOperation) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.searchOperation = Objects.requireNonNull(searchOperation, "searchOperation");
    }

    @Override
    public String name() {
        return "search_numbers";
    }

    @Override
    public String description() {
        return "Search JVM and/or Android numeric constants (exact, comparison, range, or set, including 0x hex).";
    }

    @Override
    public JsonObject inputSchema() {
        return INPUT_SCHEMA.deepCopy();
    }

    @Override
    public JsonObject execute(JsonObject arguments) {
        Request request = parseRequest(arguments);
        ClassToolSupport.Selection selection = ClassToolSupport.parseSelection(
                arguments,
                true,
                true
        );
        if (!hasWorkspace.getAsBoolean()) {
            JsonObject error = new JsonObject();
            error.addProperty("error", "workspace not open");
            return McpTool.errorResult("workspace not open", error);
        }

        Workspace workspace = workspaceSupplier.get();
        WorkspaceResource primary = workspace == null ? null : workspace.getPrimaryResource();
        if (primary != null) {
            selection = ClassToolSupport.resolve(primary, selection);
            JsonObject selectionError = ClassToolSupport.validateSelection(primary, selection);
            if (selectionError != null) {
                return selectionError;
            }
        }

        List<NumberHit> hits = new ArrayList<>(searchOperation.run(
                workspace,
                request,
                selection
        ));
        if (request.filter() != null) {
            var filterMatcher = ClassToolSupport.classFilterMatcher(request.filter(), false);
            hits.removeIf(hit -> !filterMatcher.test(hit.className()));
        }
        hits.sort(HIT_ORDER);

        JsonArray page = new JsonArray();
        long end = (long) request.offset() + request.limit();
        for (int index = 0; index < hits.size(); index++) {
            if (index >= request.offset() && index < end) {
                page.add(toJson(hits.get(index)));
            }
        }

        JsonObject structured = new JsonObject();
        structured.add("hits", page);
        structured.addProperty("match", request.match());
        addNullable(structured, "filter", request.filter());
        structured.addProperty(
                "scope",
                ClassToolSupport.outputScope(selection.scope(), false, selection)
        );
        structured.addProperty("requested_scope", selection.scope().value());
        addNullable(structured, "dex_name", selection.dexName());
        ClassToolSupport.addSelectionMetadata(structured, selection);
        if (primary != null) {
            ClassToolSupport.addScopeDiagnostics(structured, primary, selection);
        }
        structured.addProperty(
                "collection_truncated",
                hits.size() >= MAX_COLLECTED_RESULTS
        );
        structured.addProperty("offset", request.offset());
        structured.addProperty("limit", request.limit());
        structured.addProperty("total", hits.size());
        structured.addProperty("returned", page.size());
        long next = (long) request.offset() + page.size();
        if (!page.isEmpty() && next < hits.size()) {
            structured.addProperty("next_offset", next);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        return McpTool.successResult(
                "found " + hits.size() + " matching numeric constant locations",
                structured
        );
    }

    private static List<NumberHit> runSearch(Workspace workspace,
                                             SearchService searchService,
                                             NumberPredicateProvider provider,
                                             Request request,
                                             ClassToolSupport.Selection selection) {
        NumberPredicate predicate = buildPredicate(provider, request);
        NumberQuery query = new NumberQuery(predicate);

        WorkspaceResource primary = workspace.getPrimaryResource();
        List<ClassToolSupport.ScopedResource> targets =
                ClassToolSupport.targetResources(primary, selection);
        Map<ClassInfo, ClassToolSupport.Entry> selectedByClass = new IdentityHashMap<>();
        ClassToolSupport.entries(primary, selection).forEach(entry ->
                selectedByClass.put(entry.classInfo(), entry));
        Set<ClassInfo> selectedClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        selectedClasses.addAll(selectedByClass.keySet());
        Set<WorkspaceResource> allowedResources = Collections.newSetFromMap(
                new IdentityHashMap<>()
        );
        targets.forEach(item -> allowedResources.add(item.resource()));

        List<NumberHit> hits = new ArrayList<>();
        if (selectedClasses.isEmpty()) {
            return hits;
        }
        AtomicInteger accepted = new AtomicInteger();
        SearchFeedback feedback = SearchToolSupport.classOnlyFeedback(
                selectedClasses,
                MAX_COLLECTED_RESULTS,
                accepted,
                null
        );
        for (Result<?> result : searchService.search(workspace, query, feedback)) {
            ToolCancellation.check();
            if (!(result instanceof NumberResult numberResult)) {
                continue;
            }
            PathNode<?> path = numberResult.getPath();
            ResourcePathNode resourcePath = SearchToolSupport.findPath(path, ResourcePathNode.class);
            ClassPathNode classPath = SearchToolSupport.findPath(path, ClassPathNode.class);
            if (resourcePath == null
                    || !allowedResources.contains(resourcePath.getValue())
                    || classPath == null
                    || !(classPath.getValue() instanceof ClassInfo classInfo)) {
                continue;
            }
            ClassToolSupport.Entry classEntry = selectedByClass.get(classInfo);
            if (classEntry == null) {
                continue;
            }
            ClassMemberPathNode memberPath = SearchToolSupport.findPath(path, ClassMemberPathNode.class);
            ClassMember member = memberPath == null ? null : memberPath.getValue();
            JvmInstructionPathNode jvmInsn = SearchToolSupport.findPath(path, JvmInstructionPathNode.class);
            AndroidInstructionPathNode androidInsn = SearchToolSupport.findPath(path, AndroidInstructionPathNode.class);
            Integer instructionIndex = null;
            if (jvmInsn != null) {
                instructionIndex = jvmInsn.getInstructionIndex();
            } else if (androidInsn != null) {
                instructionIndex = androidInsn.getInstructionIndex();
            }
            boolean inAnnotation = SearchToolSupport.findPath(path, AnnotationPathNode.class) != null;
            String locationKind;
            if (instructionIndex != null) {
                locationKind = "instruction";
            } else if (inAnnotation) {
                locationKind = "annotation";
            } else if (member != null && member.isField()) {
                locationKind = "field_constant";
            } else if (member != null) {
                locationKind = "member_metadata";
            } else {
                locationKind = "class_metadata";
            }
            hits.add(new NumberHit(
                    classInfo.getName(),
                    classEntry.scope().value(),
                    classEntry.dexName(),
                    classEntry.resourcePath(),
                    member == null ? null : member.isField() ? "field" : "method",
                    member == null ? null : member.getName(),
                    member == null ? null : member.getDescriptor(),
                    instructionIndex,
                    locationKind,
                    numberResult.getValue()
            ));
        }
        return hits;
    }

    private static NumberPredicate buildPredicate(NumberPredicateProvider provider,
                                                  Request request) {
        return switch (request.match()) {
            case "equal" -> provider.newEqualsPredicate(request.value());
            case "not" -> provider.newNotEqualsPredicate(request.value());
            case "gt" -> excludeNaN(provider.newGreaterThanPredicate(request.value()));
            case "gte" -> excludeNaN(provider.newGreaterThanOrEqualPredicate(request.value()));
            case "lt" -> excludeNaN(provider.newLessThanPredicate(request.value()));
            case "lte" -> excludeNaN(provider.newLessThanOrEqualPredicate(request.value()));
            case "range" -> excludeNaN(provider.newRangePredicate(
                    request.min(),
                    request.max(),
                    request.minInclusive(),
                    request.maxInclusive()
            ));
            case "any_of" -> provider.newAnyOfPredicate(request.values());
            default -> throw new IllegalArgumentException("unsupported match mode: " + request.match());
        };
    }

    private static NumberPredicate excludeNaN(NumberPredicate delegate) {
        return new NumberPredicate(
                delegate.getId(),
                candidate -> !isNaN(candidate) && delegate.match(candidate)
        );
    }

    private static boolean isNaN(Number number) {
        return (number instanceof Double d && d.isNaN())
                || (number instanceof Float f && f.isNaN());
    }

    private static String formatValueText(Number value) {
        if (value instanceof Float f && !Float.isFinite(f)) {
            return Float.toString(f);
        }
        return NumberUtil.toString(value);
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String match = ToolArguments.optionalString(arguments, "match");
        if (match == null) {
            if (arguments.has("values") && !arguments.get("values").isJsonNull()) {
                match = "any_of";
            } else if ((arguments.has("min") && !arguments.get("min").isJsonNull())
                    || (arguments.has("max") && !arguments.get("max").isJsonNull())) {
                match = "range";
            } else {
                match = "equal";
            }
        } else if (!MATCH_MODES.contains(match)) {
            throw new IllegalArgumentException(
                    "match must be one of: equal, not, gt, gte, lt, lte, range, any_of"
            );
        }

        Number value = parseOptionalNumber(arguments, "value");
        Number min = parseOptionalNumber(arguments, "min");
        Number max = parseOptionalNumber(arguments, "max");
        boolean minInclusive = ToolArguments.bool(arguments, "min_inclusive", true);
        boolean maxInclusive = ToolArguments.bool(arguments, "max_inclusive", true);
        List<Number> values = parseOptionalNumberList(arguments, "values");

        if ("range".equals(match)) {
            if (min == null || max == null) {
                throw new IllegalArgumentException("match=\"range\" requires both min and max");
            }
            if (value != null || !values.isEmpty()) {
                throw new IllegalArgumentException("match=\"range\" cannot be combined with value or values");
            }
            if (isNaN(min) || isNaN(max)) {
                throw new IllegalArgumentException("NaN cannot be used as a min/max bound for match=\"range\"");
            }
            if (NumberUtil.cmp(min, max) > 0) {
                throw new IllegalArgumentException("min must be less than or equal to max");
            }
        } else if ("any_of".equals(match)) {
            if (values.isEmpty()) {
                throw new IllegalArgumentException("match=\"any_of\" requires a non-empty values array");
            }
            if (value != null || min != null || max != null) {
                throw new IllegalArgumentException("match=\"any_of\" cannot be combined with value, min, or max");
            }
        } else {
            if (value == null) {
                throw new IllegalArgumentException("match=\"" + match + "\" requires value");
            }
            if (min != null || max != null || !values.isEmpty()) {
                throw new IllegalArgumentException("single-value match modes cannot be combined with min, max, or values");
            }
            if (isNaN(value) && ("gt".equals(match) || "gte".equals(match) || "lt".equals(match) || "lte".equals(match))) {
                throw new IllegalArgumentException("NaN cannot be used as a threshold for ordered comparison match=\"" + match + "\"");
            }
        }

        String filter = ToolArguments.optionalString(arguments, "filter");
        if (filter != null && filter.length() > MAX_FILTER_LENGTH) {
            throw new IllegalArgumentException("filter is too long");
        }
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ToolArguments.integer(
                arguments,
                "limit",
                SearchToolSupport.DEFAULT_LIMIT,
                1,
                SearchToolSupport.MAX_LIMIT
        );
        return new Request(
                match,
                value,
                min,
                max,
                minInclusive,
                maxInclusive,
                values,
                filter,
                offset,
                limit
        );
    }

    private static Number parseOptionalNumber(JsonObject arguments, String name) {
        if (!arguments.has(name) || arguments.get(name).isJsonNull()) {
            return null;
        }
        return parseNumberElement(arguments.get(name), name);
    }

    private static List<Number> parseOptionalNumberList(JsonObject arguments, String name) {
        if (!arguments.has(name) || arguments.get(name).isJsonNull()) {
            return List.of();
        }
        JsonElement elem = arguments.get(name);
        if (!elem.isJsonArray()) {
            throw new IllegalArgumentException(name + " must be an array of numeric literals");
        }
        JsonArray array = elem.getAsJsonArray();
        if (array.isEmpty() || array.size() > MAX_ANY_OF_VALUES) {
            throw new IllegalArgumentException(
                    name + " must contain 1 to " + MAX_ANY_OF_VALUES + " entries"
            );
        }
        List<Number> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            result.add(parseNumberElement(array.get(i), name + "[" + i + "]"));
        }
        return List.copyOf(result);
    }

    private static Number parseNumberElement(JsonElement element, String name) {
        if (element == null || !element.isJsonPrimitive()) {
            throw new IllegalArgumentException(name + " must be a numeric string or number");
        }
        var prim = element.getAsJsonPrimitive();
        if (prim.isBoolean()) {
            throw new IllegalArgumentException(name + " must be a numeric string or number");
        }
        String raw = prim.getAsString().strip();
        if (raw.isEmpty() || raw.length() > MAX_LITERAL_LENGTH) {
            throw new IllegalArgumentException(name + " must be a non-empty numeric literal");
        }
        return parseLiteral(raw, name);
    }

    static Number parseLiteral(String raw, String name) {
        String text = raw.replace("_", "").trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(name + " is not a valid number: " + raw);
        }
        try {
            String upper = text.toUpperCase(Locale.ROOT);
            boolean negative = upper.startsWith("-");
            String unsigned = negative || upper.startsWith("+") ? upper.substring(1) : upper;
            if (unsigned.startsWith("0X")) {
                boolean explicitLong = unsigned.endsWith("L");
                String hex = explicitLong
                        ? unsigned.substring(2, unsigned.length() - 1)
                        : unsigned.substring(2);
                if (hex.isEmpty()) {
                    throw new NumberFormatException("empty hex literal");
                }
                String signedHex = negative ? "-" + hex : hex;
                if (explicitLong) {
                    return Long.parseLong(signedHex, 16);
                }
                try {
                    return Integer.parseInt(signedHex, 16);
                } catch (NumberFormatException ignored) {
                    return Long.parseLong(signedHex, 16);
                }
            }
            if (unsigned.startsWith("0B")) {
                boolean explicitLong = unsigned.endsWith("L");
                String bin = explicitLong
                        ? unsigned.substring(2, unsigned.length() - 1)
                        : unsigned.substring(2);
                if (bin.isEmpty()) {
                    throw new NumberFormatException("empty binary literal");
                }
                String signedBin = negative ? "-" + bin : bin;
                if (explicitLong) {
                    return Long.parseLong(signedBin, 2);
                }
                try {
                    return Integer.parseInt(signedBin, 2);
                } catch (NumberFormatException ignored) {
                    return Long.parseLong(signedBin, 2);
                }
            }
            if (!upper.endsWith("D") && !upper.endsWith("F") && !upper.endsWith("L")
                    && (upper.contains(".") || upper.contains("E"))) {
                return Double.parseDouble(text);
            }
            return NumberUtil.parse(text);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException(name + " is not a valid number: " + raw, ex);
        }
    }

    private static JsonObject toJson(NumberHit hit) {
        JsonObject result = new JsonObject();
        result.addProperty("class_name", hit.className());
        result.addProperty("class_scope", hit.classScope());
        addNullable(result, "dex_name", hit.dexName());
        if (hit.resourcePath() != null) {
            result.addProperty("resource", hit.resourcePath());
        }
        addNullable(result, "member_kind", hit.memberKind());
        addNullable(result, "member_name", hit.memberName());
        addNullable(result, "descriptor", hit.descriptor());
        if (hit.instructionIndex() == null) {
            result.add("instruction_index", JsonNull.INSTANCE);
        } else {
            result.addProperty("instruction_index", hit.instructionIndex());
        }
        result.addProperty("location_kind", hit.locationKind());
        Number value = hit.value();
        if (value instanceof Double d) {
            if (Double.isFinite(d)) {
                result.addProperty("value", d);
            } else {
                result.addProperty("value", Double.toString(d));
            }
            result.addProperty("value_type", "double");
        } else if (value instanceof Float f) {
            if (Float.isFinite(f)) {
                result.addProperty("value", f);
            } else {
                result.addProperty("value", Float.toString(f));
            }
            result.addProperty("value_type", "float");
        } else if (value instanceof Long l) {
            result.addProperty("value", l);
            result.addProperty("value_type", "long");
            result.addProperty("hex", "0x" + Long.toHexString(l));
        } else {
            int i = value.intValue();
            result.addProperty("value", i);
            result.addProperty("value_type", "int");
            result.addProperty("hex", "0x" + Integer.toHexString(i));
        }
        result.addProperty("value_text", formatValueText(value));
        return result;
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
        JsonObject value = new JsonObject();
        value.addProperty("type", "string");
        value.addProperty("minLength", 1);
        value.addProperty("maxLength", MAX_LITERAL_LENGTH);
        value.addProperty(
                "description",
                "Numeric literal for equal/not/gt/gte/lt/lte (e.g. 42, -1, 0x7f0b0042, 100L, 3.14f, NaN). "
                        + "Ordered comparisons (gt/gte/lt/lte/range) reject NaN thresholds and exclude NaN constants per IEEE-754."
        );
        properties.add("value", value);

        JsonObject values = new JsonObject();
        values.addProperty("type", "array");
        JsonObject item = new JsonObject();
        item.addProperty("type", "string");
        item.addProperty("minLength", 1);
        item.addProperty("maxLength", MAX_LITERAL_LENGTH);
        values.add("items", item);
        values.addProperty("minItems", 1);
        values.addProperty("maxItems", MAX_ANY_OF_VALUES);
        values.addProperty(
                "description",
                "List of numeric literals for match=\"any_of\" (up to 64 values)."
        );
        properties.add("values", values);

        JsonObject min = new JsonObject();
        min.addProperty("type", "string");
        min.addProperty("minLength", 1);
        min.addProperty("maxLength", MAX_LITERAL_LENGTH);
        min.addProperty("description", "Lower bound literal for match=\"range\".");
        properties.add("min", min);

        JsonObject max = new JsonObject();
        max.addProperty("type", "string");
        max.addProperty("minLength", 1);
        max.addProperty("maxLength", MAX_LITERAL_LENGTH);
        max.addProperty("description", "Upper bound literal for match=\"range\".");
        properties.add("max", max);

        JsonObject minInclusive = new JsonObject();
        minInclusive.addProperty("type", "boolean");
        minInclusive.addProperty("default", true);
        properties.add("min_inclusive", minInclusive);

        JsonObject maxInclusive = new JsonObject();
        maxInclusive.addProperty("type", "boolean");
        maxInclusive.addProperty("default", true);
        properties.add("max_inclusive", maxInclusive);

        JsonObject match = new JsonObject();
        match.addProperty("type", "string");
        JsonArray modes = new JsonArray();
        List.of("equal", "not", "gt", "gte", "lt", "lte", "range", "any_of").forEach(modes::add);
        match.add("enum", modes);
        match.addProperty("default", "equal");
        match.addProperty(
                "description",
                "Numeric comparison mode; auto-selects range when min/max are supplied or any_of when values is supplied."
        );
        properties.add("match", match);

        JsonObject filter = new JsonObject();
        filter.addProperty("type", "string");
        filter.addProperty("minLength", 1);
        filter.addProperty("maxLength", MAX_FILTER_LENGTH);
        filter.addProperty(
                "description",
                "Class-name substring (internal a/b/C or dotted a.b.C) limiting scanned classes."
        );
        properties.add("filter", filter);

        ClassToolSupport.addScopeProperties(properties, true, true, true);

        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("minimum", 0);
        offset.addProperty("default", 0);
        properties.add("offset", offset);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", SearchToolSupport.MAX_LIMIT);
        limit.addProperty("default", SearchToolSupport.DEFAULT_LIMIT);
        properties.add("limit", limit);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    @FunctionalInterface
    interface SearchOperation {
        List<NumberHit> run(Workspace workspace,
                            Request request,
                            ClassToolSupport.Selection selection);
    }

    record Request(String match,
                   Number value,
                   Number min,
                   Number max,
                   boolean minInclusive,
                   boolean maxInclusive,
                   List<Number> values,
                   String filter,
                   int offset,
                   int limit) {
    }

    record NumberHit(String className,
                     String classScope,
                     String dexName,
                     String resourcePath,
                     String memberKind,
                     String memberName,
                     String descriptor,
                     Integer instructionIndex,
                     String locationKind,
                     Number value) {
        NumberHit {
            Objects.requireNonNull(className, "className");
            Objects.requireNonNull(classScope, "classScope");
            Objects.requireNonNull(locationKind, "locationKind");
            Objects.requireNonNull(value, "value");
        }
    }
}
