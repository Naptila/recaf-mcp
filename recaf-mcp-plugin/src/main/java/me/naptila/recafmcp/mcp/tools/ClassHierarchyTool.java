package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import org.objectweb.asm.Opcodes;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.inheritance.InheritanceGraphService;
import software.coley.recaf.services.inheritance.InheritanceVertex;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Inspects supertypes (superclasses/interfaces) and subtypes (subclasses/implementors)
 * for a JVM, Android, or external/library class using Recaf's {@link InheritanceGraph}.
 */
public final class ClassHierarchyTool implements McpTool {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 500;
    private static final int DEFAULT_MAX_DEPTH = 8;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_SUPERTYPES = 500;
    private static final int MAX_COLLECTED_SUBTYPES = 20_000;
    private static final Set<String> DIRECTIONS = Set.of("supertypes", "subtypes", "both");
    private static final Set<String> ARGUMENTS = Set.of(
            "class_name",
            "direction",
            "include_library",
            "max_depth",
            "offset",
            "limit"
    );
    private static final Comparator<HierarchyNode> NODE_ORDER = Comparator
            .comparingInt(HierarchyNode::depth)
            .thenComparing(HierarchyNode::className);
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final InheritanceGraphService inheritanceGraphService;

    public ClassHierarchyTool(WorkspaceManager workspaceManager,
                              InheritanceGraphService inheritanceGraphService) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                inheritanceGraphService
        );
    }

    ClassHierarchyTool(BooleanSupplier hasWorkspace,
                       Supplier<Workspace> workspaceSupplier,
                       InheritanceGraphService inheritanceGraphService) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.inheritanceGraphService = Objects.requireNonNull(
                inheritanceGraphService,
                "inheritanceGraphService"
        );
    }

    @Override
    public String name() {
        return "class_hierarchy";
    }

    @Override
    public String description() {
        return "Query supertypes (superclasses/interfaces) and subtypes (subclasses/implementors) "
                + "for a JVM, Android, or external/library class.";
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
        InheritanceGraph graph = inheritanceGraphService.getOrCreateInheritanceGraph(workspace);

        String targetName = resolveTargetName(workspace, graph, request.className());
        InheritanceVertex rootVertex = graph.getVertex(targetName);
        ClassInfo rootInfo = resolveClassInfo(workspace, rootVertex, targetName);
        String rootOrigin = classifyOrigin(workspace, primary, rootVertex, rootInfo, targetName);

        boolean wantSupertypes = !"subtypes".equals(request.direction());
        boolean wantSubtypes = !"supertypes".equals(request.direction());

        List<HierarchyNode> supertypes = List.of();
        boolean supertypesTruncated = false;
        if (wantSupertypes) {
            WalkResult sup = collectSupertypes(workspace, primary, graph, targetName, rootVertex, rootInfo, request);
            supertypes = sup.nodes();
            supertypesTruncated = sup.truncated();
        }

        List<HierarchyNode> subtypes = List.of();
        boolean subtypesTruncated = false;
        int directSubtypesCount = 0;
        if (wantSubtypes) {
            WalkResult sub = collectSubtypes(workspace, primary, graph, targetName, rootVertex, request);
            subtypes = sub.nodes();
            subtypesTruncated = sub.truncated();
            for (HierarchyNode node : subtypes) {
                if (node.depth() == 1) {
                    directSubtypesCount++;
                }
            }
        }

        boolean found = rootVertex != null || rootInfo != null || !subtypes.isEmpty();
        if (!found) {
            String message = "class not found in workspace inheritance graph or subtype references: " + targetName;
            JsonObject error = new JsonObject();
            error.addProperty("class_name", targetName);
            error.addProperty("error", message);
            ClassToolSupport.Selection allSel = new ClassToolSupport.Selection(
                    ClassToolSupport.Scope.ALL, null, true, null, true);
            ClassToolSupport.addDidYouMeanClasses(error, primary, allSel, targetName);
            return McpTool.errorResult(message, error);
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("class_name", targetName);
        structured.addProperty("direction", request.direction());
        structured.addProperty("include_library", request.includeLibrary());
        structured.addProperty("max_depth", request.maxDepth());
        structured.addProperty("origin", rootOrigin);
        structured.addProperty("resolved", rootInfo != null || rootVertex != null);
        if (rootInfo != null) {
            structured.addProperty("is_interface", (rootInfo.getAccess() & Opcodes.ACC_INTERFACE) != 0);
            structured.addProperty("is_abstract", (rootInfo.getAccess() & Opcodes.ACC_ABSTRACT) != 0);
            addNullable(structured, "super_name", rootInfo.getSuperName());
            JsonArray ifaces = new JsonArray();
            rootInfo.getInterfaces().stream().filter(Objects::nonNull).sorted().forEach(ifaces::add);
            structured.add("interfaces", ifaces);
        } else {
            structured.add("is_interface", JsonNull.INSTANCE);
            structured.add("is_abstract", JsonNull.INSTANCE);
            structured.add("super_name", JsonNull.INSTANCE);
            structured.add("interfaces", new JsonArray());
        }

        if (wantSupertypes) {
            JsonArray supArray = new JsonArray();
            supertypes.stream().limit(MAX_SUPERTYPES).forEach(node -> supArray.add(toJson(node)));
            structured.addProperty("supertypes_total", supertypes.size());
            structured.addProperty("supertypes_truncated", supertypesTruncated || supertypes.size() > MAX_SUPERTYPES);
            structured.add("supertypes", supArray);
        }

        if (wantSubtypes) {
            int start = Math.min(request.offset(), subtypes.size());
            int end = Math.min(start + request.limit(), subtypes.size());
            JsonArray subArray = new JsonArray();
            subtypes.subList(start, end).forEach(node -> subArray.add(toJson(node)));
            long next = (long) request.offset() + subArray.size();
            boolean hasMore = !subArray.isEmpty() && next < subtypes.size();
            structured.addProperty("direct_subtypes_total", directSubtypesCount);
            structured.addProperty("subtypes_total", subtypes.size());
            structured.addProperty("subtypes_returned", subArray.size());
            structured.addProperty("subtypes_truncated", subtypesTruncated || hasMore);
            structured.add("subtypes", subArray);
            structured.addProperty("offset", request.offset());
            structured.addProperty("limit", request.limit());
            if (hasMore) {
                structured.addProperty("next_offset", next);
            } else {
                structured.add("next_offset", JsonNull.INSTANCE);
            }
        }

        String summary = "hierarchy for " + targetName + ": "
                + (wantSupertypes ? supertypes.size() + " supertype(s)" : "")
                + (wantSupertypes && wantSubtypes ? ", " : "")
                + (wantSubtypes ? subtypes.size() + " subtype(s)" : "");
        return McpTool.successResult(summary, structured);
    }

    private static WalkResult collectSupertypes(Workspace workspace,
                                                WorkspaceResource primary,
                                                InheritanceGraph graph,
                                                String rootName,
                                                InheritanceVertex rootVertex,
                                                ClassInfo rootInfo,
                                                Request request) {
        Map<String, HierarchyNode> collected = new LinkedHashMap<>();
        Queue<DepthItem> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        visited.add(rootName);

        enqueueDirectParents(queue, visited, rootVertex, rootInfo, 1);

        boolean truncated = false;
        while (!queue.isEmpty()) {
            ToolCancellation.check();
            DepthItem current = queue.remove();
            String name = current.className();
            InheritanceVertex vertex = graph.getVertex(name);
            ClassInfo info = resolveClassInfo(workspace, vertex, name);
            String origin = classifyOrigin(workspace, primary, vertex, info, name);
            boolean isLibraryOrUnresolved = "library".equals(origin)
                    || "supporting".equals(origin)
                    || "unresolved".equals(origin);

            if (request.includeLibrary() || !isLibraryOrUnresolved) {
                if (collected.size() >= MAX_SUPERTYPES) {
                    truncated = true;
                    break;
                }
                collected.put(name, buildNode(name, current.depth(), origin, info));
            }

            if (current.depth() < request.maxDepth()) {
                enqueueDirectParents(queue, visited, vertex, info, current.depth() + 1);
            }
        }

        List<HierarchyNode> sorted = new ArrayList<>(collected.values());
        sorted.sort(NODE_ORDER);
        return new WalkResult(sorted, truncated);
    }

    private static void enqueueDirectParents(Queue<DepthItem> queue,
                                             Set<String> visited,
                                             InheritanceVertex vertex,
                                             ClassInfo info,
                                             int nextDepth) {
        Set<String> parentNames = new TreeSet<>();
        if (info != null) {
            if (info.getSuperName() != null && !info.getSuperName().isBlank()) {
                parentNames.add(info.getSuperName());
            }
            for (String iface : info.getInterfaces()) {
                if (iface != null && !iface.isBlank()) {
                    parentNames.add(iface);
                }
            }
        }
        if (vertex != null) {
            for (InheritanceVertex parent : vertex.getParents()) {
                if (parent != null && parent.getName() != null && !parent.getName().isBlank()) {
                    parentNames.add(parent.getName());
                }
            }
        }
        for (String parentName : parentNames) {
            if (visited.add(parentName)) {
                queue.add(new DepthItem(parentName, nextDepth));
            }
        }
    }

    private static WalkResult collectSubtypes(Workspace workspace,
                                              WorkspaceResource primary,
                                              InheritanceGraph graph,
                                              String rootName,
                                              InheritanceVertex rootVertex,
                                              Request request) {
        // Also build a reverse parent->children index from primary + embedded classes
        // so subtypes of external/unresolved base classes (e.g. android/app/Activity)
        // are found even when no framework JAR is loaded in the workspace.
        Map<String, List<ClassInfo>> localChildren = buildLocalChildrenIndex(primary);

        Map<String, HierarchyNode> collected = new LinkedHashMap<>();
        Queue<DepthItem> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        visited.add(rootName);

        enqueueDirectChildren(queue, visited, rootName, rootVertex, localChildren, 1);

        boolean truncated = false;
        while (!queue.isEmpty()) {
            ToolCancellation.check();
            DepthItem current = queue.remove();
            String name = current.className();
            InheritanceVertex vertex = graph.getVertex(name);
            ClassInfo info = resolveClassInfo(workspace, vertex, name);
            String origin = classifyOrigin(workspace, primary, vertex, info, name);
            boolean isLibraryOrUnresolved = "library".equals(origin)
                    || "supporting".equals(origin)
                    || "unresolved".equals(origin);

            if (request.includeLibrary() || !isLibraryOrUnresolved) {
                if (collected.size() >= MAX_COLLECTED_SUBTYPES) {
                    truncated = true;
                    break;
                }
                collected.put(name, buildNode(name, current.depth(), origin, info));
            }

            if (current.depth() < request.maxDepth()) {
                enqueueDirectChildren(queue, visited, name, vertex, localChildren, current.depth() + 1);
            }
        }

        List<HierarchyNode> sorted = new ArrayList<>(collected.values());
        sorted.sort(NODE_ORDER);
        return new WalkResult(sorted, truncated);
    }

    private static void enqueueDirectChildren(Queue<DepthItem> queue,
                                              Set<String> visited,
                                              String parentName,
                                              InheritanceVertex parentVertex,
                                              Map<String, List<ClassInfo>> localChildren,
                                              int nextDepth) {
        Set<String> childNames = new TreeSet<>();
        if (parentVertex != null) {
            for (InheritanceVertex child : parentVertex.getChildren()) {
                if (child != null && child.getName() != null && !child.getName().isBlank()) {
                    childNames.add(child.getName());
                }
            }
        }
        List<ClassInfo> local = localChildren.get(parentName);
        if (local != null) {
            for (ClassInfo child : local) {
                if (child.getName() != null && !child.getName().isBlank()) {
                    childNames.add(child.getName());
                }
            }
        }
        for (String childName : childNames) {
            if (visited.add(childName)) {
                queue.add(new DepthItem(childName, nextDepth));
            }
        }
    }

    private static Map<String, List<ClassInfo>> buildLocalChildrenIndex(WorkspaceResource primary) {
        Map<String, List<ClassInfo>> index = new HashMap<>();
        indexResourceClasses(primary, index);
        for (ClassToolSupport.ScopedResource embedded : ClassToolSupport.embeddedResources(primary)) {
            indexResourceClasses(embedded.resource(), index);
        }
        return index;
    }

    private static void indexResourceClasses(WorkspaceResource resource,
                                             Map<String, List<ClassInfo>> index) {
        resource.classBundleStream().forEach(bundle -> {
            for (ClassInfo cls : bundle.values()) {
                ToolCancellation.check();
                String superName = cls.getSuperName();
                if (superName != null && !superName.isBlank()) {
                    index.computeIfAbsent(superName, ignored -> new ArrayList<>()).add(cls);
                }
                for (String iface : cls.getInterfaces()) {
                    if (iface != null && !iface.isBlank()) {
                        index.computeIfAbsent(iface, ignored -> new ArrayList<>()).add(cls);
                    }
                }
            }
        });
    }

    private static String resolveTargetName(Workspace workspace,
                                            InheritanceGraph graph,
                                            String rawName) {
        var exactNode = workspace.findClass(rawName);
        if (exactNode != null && exactNode.getValue() != null) {
            return exactNode.getValue().getName();
        }
        String normalized = ClassToolSupport.normalizeClassNameInput(rawName);
        InheritanceVertex normVertex = graph.getVertex(normalized);
        if (normVertex != null && normVertex.getName() != null && !normVertex.getName().isBlank()) {
            return normVertex.getName();
        }
        var normNode = workspace.findClass(normalized);
        if (normNode != null && normNode.getValue() != null) {
            return normNode.getValue().getName();
        }
        if (!normalized.equals(rawName)) {
            InheritanceVertex rawVertex = graph.getVertex(rawName);
            if (rawVertex != null && rawVertex.getName() != null && !rawVertex.getName().isBlank()) {
                return rawVertex.getName();
            }
        }
        return normalized;
    }

    private static ClassInfo resolveClassInfo(Workspace workspace,
                                              InheritanceVertex vertex,
                                              String internalName) {
        if (vertex != null && vertex.getValue() != null) {
            return vertex.getValue();
        }
        var node = workspace.findClass(internalName);
        return node == null ? null : node.getValue();
    }

    private static String classifyOrigin(Workspace workspace,
                                         WorkspaceResource primary,
                                         InheritanceVertex vertex,
                                         ClassInfo info,
                                         String internalName) {
        if (MethodHierarchySupport.ownsPrimaryClass(primary, internalName)) {
            return "primary";
        }
        if (ownsInEmbedded(primary, internalName)) {
            return "embedded";
        }
        if (vertex != null && vertex.isLibraryVertex()) {
            return "library";
        }
        if (info != null || vertex != null) {
            for (WorkspaceResource supporting : workspace.getSupportingResources()) {
                if (MethodHierarchySupport.ownsPrimaryClass(supporting, internalName)) {
                    return "supporting";
                }
            }
            return "library";
        }
        return "unresolved";
    }

    private static boolean ownsInEmbedded(WorkspaceResource resource, String internalName) {
        for (WorkspaceFileResource embedded : resource.getEmbeddedResources().values()) {
            if (MethodHierarchySupport.ownsPrimaryClass(embedded, internalName)
                    || ownsInEmbedded(embedded, internalName)) {
                return true;
            }
        }
        return false;
    }

    private static HierarchyNode buildNode(String name,
                                           int depth,
                                           String origin,
                                           ClassInfo info) {
        Boolean isInterface = info == null ? null : (info.getAccess() & Opcodes.ACC_INTERFACE) != 0;
        Boolean isAbstract = info == null ? null : (info.getAccess() & Opcodes.ACC_ABSTRACT) != 0;
        String superName = info == null ? null : info.getSuperName();
        String classScope = info == null ? null : (info.isAndroidClass() ? "android" : "jvm");
        return new HierarchyNode(name, depth, origin, classScope, isInterface, isAbstract, superName);
    }

    private static JsonObject toJson(HierarchyNode node) {
        JsonObject obj = new JsonObject();
        obj.addProperty("class_name", node.className());
        obj.addProperty("depth", node.depth());
        obj.addProperty("origin", node.origin());
        addNullable(obj, "class_scope", node.classScope());
        if (node.isInterface() == null) {
            obj.add("is_interface", JsonNull.INSTANCE);
        } else {
            obj.addProperty("is_interface", node.isInterface());
        }
        if (node.isAbstract() == null) {
            obj.add("is_abstract", JsonNull.INSTANCE);
        } else {
            obj.addProperty("is_abstract", node.isAbstract());
        }
        addNullable(obj, "super_name", node.superName());
        return obj;
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String className = ToolArguments.requiredString(arguments, "class_name");
        if (className.length() > 1_000) {
            throw new IllegalArgumentException("class_name is too long");
        }
        String direction = ToolArguments.optionalString(arguments, "direction");
        if (direction == null) {
            direction = "both";
        } else if (!DIRECTIONS.contains(direction)) {
            throw new IllegalArgumentException("direction must be supertypes, subtypes, or both");
        }
        boolean includeLibrary = ToolArguments.bool(arguments, "include_library", true);
        int maxDepth = ToolArguments.integer(arguments, "max_depth", DEFAULT_MAX_DEPTH, 1, MAX_DEPTH);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ToolArguments.integer(arguments, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        return new Request(className, direction, includeLibrary, maxDepth, offset, limit);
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
                "Target class name (internal a/b/C or dotted a.b.C), including workspace, JDK, or external base classes."
        );
        properties.add("class_name", className);

        JsonObject direction = new JsonObject();
        direction.addProperty("type", "string");
        JsonArray dirValues = new JsonArray();
        dirValues.add("supertypes");
        dirValues.add("subtypes");
        dirValues.add("both");
        direction.add("enum", dirValues);
        direction.addProperty("default", "both");
        properties.add("direction", direction);

        JsonObject includeLibrary = new JsonObject();
        includeLibrary.addProperty("type", "boolean");
        includeLibrary.addProperty("default", true);
        includeLibrary.addProperty(
                "description",
                "Include JDK, supporting-library, and unresolved types in supertypes/subtypes."
        );
        properties.add("include_library", includeLibrary);

        JsonObject maxDepth = new JsonObject();
        maxDepth.addProperty("type", "integer");
        maxDepth.addProperty("minimum", 1);
        maxDepth.addProperty("maximum", MAX_DEPTH);
        maxDepth.addProperty("default", DEFAULT_MAX_DEPTH);
        properties.add("max_depth", maxDepth);

        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("minimum", 0);
        offset.addProperty("default", 0);
        offset.addProperty("description", "Offset into the sorted subtypes list.");
        properties.add("offset", offset);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", MAX_LIMIT);
        limit.addProperty("default", DEFAULT_LIMIT);
        limit.addProperty("description", "Maximum subtypes returned in this page.");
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

    private record DepthItem(String className, int depth) {
    }

    private record WalkResult(List<HierarchyNode> nodes, boolean truncated) {
    }

    record HierarchyNode(String className,
                         int depth,
                         String origin,
                         String classScope,
                         Boolean isInterface,
                         Boolean isAbstract,
                         String superName) {
    }

    record Request(String className,
                   String direction,
                   boolean includeLibrary,
                   int maxDepth,
                   int offset,
                   int limit) {
    }
}
