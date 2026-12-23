package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.member.FieldMember;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.info.properties.builtin.CachedDecompileProperty;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.PathNodes;
import software.coley.recaf.services.comment.ClassComments;
import software.coley.recaf.services.comment.CommentManager;
import software.coley.recaf.services.comment.WorkspaceComments;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.ClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Lists, reads, updates, or deletes Recaf class/member comments managed by {@link CommentManager}.
 */
public final class ManageCommentsTool implements McpTool {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_COMMENT_LENGTH = 32_768;
    private static final int MAX_FILTER_LENGTH = 500;
    private static final Set<String> ACTIONS = Set.of("list", "get", "set", "delete");
    private static final Set<String> MEMBER_KINDS = Set.of("field", "method");
    private static final Set<String> ARGUMENTS = Set.of(
            "action",
            "class_name",
            "member_kind",
            "member_name",
            "descriptor",
            "comment",
            "filter",
            "scope",
            "dex_name",
            ClassToolSupport.RESOURCE_ARGUMENT,
            ClassToolSupport.INCLUDE_EMBEDDED_ARGUMENT,
            "offset",
            "limit"
    );
    private static final Comparator<CommentEntry> ENTRY_ORDER = Comparator
            .comparing(CommentEntry::className)
            .thenComparing(CommentEntry::targetKind)
            .thenComparing(CommentEntry::memberName, Comparator.nullsFirst(String::compareTo))
            .thenComparing(CommentEntry::descriptor, Comparator.nullsFirst(String::compareTo));
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final CommentManager commentManager;

    public ManageCommentsTool(WorkspaceManager workspaceManager, CommentManager commentManager) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                commentManager
        );
    }

    ManageCommentsTool(BooleanSupplier hasWorkspace,
                       Supplier<Workspace> workspaceSupplier,
                       CommentManager commentManager) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.commentManager = Objects.requireNonNull(commentManager, "commentManager");
    }

    @Override
    public String name() {
        return "manage_comments";
    }

    @Override
    public String description() {
        return "List, get, set, or delete Recaf comments on classes, fields, or methods "
                + "(comments also integrate with decompiled output).";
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
        ClassToolSupport.Selection selection = ClassToolSupport.resolve(primary, request.selection());
        JsonObject selectionError = ClassToolSupport.validateSelection(primary, selection);
        if (selectionError != null) {
            return selectionError;
        }

        if ("list".equals(request.action())) {
            return executeList(workspace, primary, selection, request);
        }

        List<ClassToolSupport.Entry> matches = ClassToolSupport.exact(
                primary,
                selection,
                request.className()
        );
        if (matches.isEmpty()) {
            JsonObject err = error("class not found in requested scope", request, List.of());
            JsonObject structured = err.getAsJsonObject("structuredContent");
            ClassToolSupport.addScopeDiagnostics(structured, primary, selection);
            ClassToolSupport.addDidYouMeanClasses(structured, primary, selection, request.className());
            return err;
        }
        if (matches.size() > 1) {
            return error("class name is ambiguous; specify dex_name", request, matches);
        }

        ClassToolSupport.Entry entry = matches.getFirst();
        WorkspaceResource targetResource = entry.resource() == null ? primary : entry.resource();
        ClassBundle<? extends ClassInfo> bundle = resolveBundle(targetResource, entry);
        if (bundle == null) {
            return error("class bundle could not be resolved", request, List.of());
        }
        ClassPathNode classPath = PathNodes.classPath(workspace, targetResource, bundle, entry.classInfo());

        FieldMember field = null;
        MethodMember method = null;
        if ("field".equals(request.memberKind())) {
            field = ClassToolSupport.findDeclaredField(
                    entry.classInfo(),
                    request.memberName(),
                    request.descriptor()
            );
            if (field == null) {
                JsonObject err = error("field with exact descriptor not found in owner class", request, List.of());
                ClassToolSupport.addDidYouMeanMembers(
                        err.getAsJsonObject("structuredContent"),
                        entry.classInfo(),
                        request.memberName(),
                        request.descriptor(),
                        false
                );
                return err;
            }
        } else if ("method".equals(request.memberKind())) {
            method = ClassToolSupport.findDeclaredMethod(
                    entry.classInfo(),
                    request.memberName(),
                    request.descriptor()
            );
            if (method == null) {
                JsonObject err = error("method with exact descriptor not found in owner class", request, List.of());
                ClassToolSupport.addDidYouMeanMembers(
                        err.getAsJsonObject("structuredContent"),
                        entry.classInfo(),
                        request.memberName(),
                        request.descriptor(),
                        true
                );
                return err;
            }
        }

        return switch (request.action()) {
            case "get" -> executeGet(workspace, entry, classPath, field, method);
            case "set" -> executeSet(workspace, bundle, entry, classPath, field, method, request.comment());
            case "delete" -> executeDelete(workspace, bundle, entry, classPath, field, method);
            default -> throw new IllegalArgumentException("unsupported action: " + request.action());
        };
    }

    private JsonObject executeList(Workspace workspace,
                                   WorkspaceResource primary,
                                   ClassToolSupport.Selection selection,
                                   Request request) {
        WorkspaceComments workspaceComments = commentManager.getWorkspaceComments(workspace);
        List<CommentEntry> entries = new ArrayList<>();
        if (workspaceComments != null) {
            var filterMatcher = request.filter() == null
                    ? null
                    : ClassToolSupport.classFilterMatcher(request.filter(), false);
            List<ClassToolSupport.Entry> classEntries = request.className() != null
                    ? ClassToolSupport.exact(primary, selection, request.className())
                    : ClassToolSupport.entries(primary, selection);
            for (ClassToolSupport.Entry entry : classEntries) {
                ToolCancellation.check();
                if (filterMatcher != null && !filterMatcher.test(entry.className())) {
                    continue;
                }
                WorkspaceResource res = entry.resource() == null ? primary : entry.resource();
                ClassBundle<? extends ClassInfo> bundle = resolveBundle(res, entry);
                if (bundle == null) {
                    continue;
                }
                ClassPathNode classPath = PathNodes.classPath(workspace, res, bundle, entry.classInfo());
                ClassComments classComments = workspaceComments.getClassComments(classPath);
                if (classComments == null || !classComments.hasComments()) {
                    continue;
                }
                String clsComment = classComments.getClassComment();
                if (clsComment != null) {
                    entries.add(new CommentEntry(
                            entry.className(),
                            entry.scope().value(),
                            entry.dexName(),
                            entry.resourcePath(),
                            "class",
                            null,
                            null,
                            clsComment
                    ));
                }
                for (FieldMember f : entry.classInfo().getFields()) {
                    String comment = classComments.getFieldComment(f);
                    if (comment != null) {
                        entries.add(new CommentEntry(
                                entry.className(),
                                entry.scope().value(),
                                entry.dexName(),
                                entry.resourcePath(),
                                "field",
                                f.getName(),
                                f.getDescriptor(),
                                comment
                        ));
                    }
                }
                for (MethodMember m : entry.classInfo().getMethods()) {
                    String comment = classComments.getMethodComment(m);
                    if (comment != null) {
                        entries.add(new CommentEntry(
                                entry.className(),
                                entry.scope().value(),
                                entry.dexName(),
                                entry.resourcePath(),
                                "method",
                                m.getName(),
                                m.getDescriptor(),
                                comment
                        ));
                    }
                }
            }
        }
        entries.sort(ENTRY_ORDER);

        int start = Math.min(request.offset(), entries.size());
        int end = Math.min(start + request.limit(), entries.size());
        JsonArray page = new JsonArray();
        for (CommentEntry item : entries.subList(start, end)) {
            page.add(toJson(item));
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("action", "list");
        addNullable(structured, "filter", request.filter());
        structured.add("comments", page);
        structured.addProperty("offset", request.offset());
        structured.addProperty("limit", request.limit());
        structured.addProperty("total", entries.size());
        structured.addProperty("returned", page.size());
        long next = (long) request.offset() + page.size();
        if (!page.isEmpty() && next < entries.size()) {
            structured.addProperty("next_offset", next);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        return McpTool.successResult(
                "found " + entries.size() + " comment(s)",
                structured
        );
    }

    private JsonObject executeGet(Workspace workspace,
                                  ClassToolSupport.Entry entry,
                                  ClassPathNode classPath,
                                  FieldMember field,
                                  MethodMember method) {
        WorkspaceComments workspaceComments = commentManager.getWorkspaceComments(workspace);
        ClassComments classComments = workspaceComments == null
                ? null
                : workspaceComments.getClassComments(classPath);
        String comment = null;
        if (classComments != null) {
            if (field != null) {
                comment = classComments.getFieldComment(field);
            } else if (method != null) {
                comment = classComments.getMethodComment(method);
            } else {
                comment = classComments.getClassComment();
            }
        }
        JsonObject structured = targetMetadata("get", entry, field, method);
        structured.addProperty("exists", comment != null);
        addNullable(structured, "comment", comment);
        return McpTool.successResult(
                comment == null ? "no comment set on target" : "retrieved comment",
                structured
        );
    }

    private JsonObject executeSet(Workspace workspace,
                                  ClassBundle<? extends ClassInfo> bundle,
                                  ClassToolSupport.Entry entry,
                                  ClassPathNode classPath,
                                  FieldMember field,
                                  MethodMember method,
                                  String comment) {
        WorkspaceComments workspaceComments = commentManager.getOrCreateWorkspaceComments(workspace);
        ClassComments classComments = workspaceComments.getOrCreateClassComments(classPath);
        String previous;
        if (field != null) {
            previous = classComments.getFieldComment(field);
            classComments.setFieldComment(field, comment);
        } else if (method != null) {
            previous = classComments.getMethodComment(method);
            classComments.setMethodComment(method, comment);
        } else {
            previous = classComments.getClassComment();
            classComments.setClassComment(comment);
        }
        invalidateDecompileCache(bundle, entry);
        JsonObject structured = targetMetadata("set", entry, field, method);
        structured.addProperty("comment", comment);
        addNullable(structured, "previous_comment", previous);
        return McpTool.successResult("updated comment on target", structured);
    }

    private JsonObject executeDelete(Workspace workspace,
                                     ClassBundle<? extends ClassInfo> bundle,
                                     ClassToolSupport.Entry entry,
                                     ClassPathNode classPath,
                                     FieldMember field,
                                     MethodMember method) {
        WorkspaceComments workspaceComments = commentManager.getWorkspaceComments(workspace);
        ClassComments classComments = workspaceComments == null
                ? null
                : workspaceComments.getClassComments(classPath);
        String previous = null;
        if (classComments != null) {
            if (field != null) {
                previous = classComments.getFieldComment(field);
                classComments.setFieldComment(field, null);
            } else if (method != null) {
                previous = classComments.getMethodComment(method);
                classComments.setMethodComment(method, null);
            } else {
                previous = classComments.getClassComment();
                classComments.setClassComment(null);
            }
            if (!classComments.hasComments()) {
                workspaceComments.deleteClassComments(classPath);
            }
        }
        if (previous != null) {
            invalidateDecompileCache(bundle, entry);
        }
        JsonObject structured = targetMetadata("delete", entry, field, method);
        structured.addProperty("deleted", previous != null);
        addNullable(structured, "previous_comment", previous);
        return McpTool.successResult(
                previous != null ? "deleted comment on target" : "no comment existed on target",
                structured
        );
    }

    private static void invalidateDecompileCache(ClassBundle<? extends ClassInfo> bundle,
                                                 ClassToolSupport.Entry entry) {
        CachedDecompileProperty.remove(entry.classInfo());
        String className = entry.className();
        int dollar = className.indexOf('$');
        if (dollar > 0 && bundle != null) {
            ClassInfo outer = bundle.get(className.substring(0, dollar));
            if (outer != null) {
                CachedDecompileProperty.remove(outer);
            }
        }
    }

    private static JsonObject targetMetadata(String action,
                                             ClassToolSupport.Entry entry,
                                             FieldMember field,
                                             MethodMember method) {
        JsonObject structured = new JsonObject();
        structured.addProperty("action", action);
        structured.addProperty("class_name", entry.className());
        ClassToolSupport.addIdentity(structured, entry);
        if (field != null) {
            structured.addProperty("target_kind", "field");
            structured.addProperty("member_name", field.getName());
            structured.addProperty("descriptor", field.getDescriptor());
        } else if (method != null) {
            structured.addProperty("target_kind", "method");
            structured.addProperty("member_name", method.getName());
            structured.addProperty("descriptor", method.getDescriptor());
        } else {
            structured.addProperty("target_kind", "class");
            structured.add("member_name", JsonNull.INSTANCE);
            structured.add("descriptor", JsonNull.INSTANCE);
        }
        return structured;
    }

    private static JsonObject toJson(CommentEntry item) {
        JsonObject obj = new JsonObject();
        obj.addProperty("class_name", item.className());
        obj.addProperty("class_scope", item.classScope());
        addNullable(obj, "dex_name", item.dexName());
        if (item.resourcePath() != null) {
            obj.addProperty("resource", item.resourcePath());
        }
        obj.addProperty("target_kind", item.targetKind());
        addNullable(obj, "member_name", item.memberName());
        addNullable(obj, "descriptor", item.descriptor());
        obj.addProperty("comment", item.comment());
        return obj;
    }

    private static ClassBundle<? extends ClassInfo> resolveBundle(WorkspaceResource resource,
                                                                  ClassToolSupport.Entry entry) {
        if (entry.scope() == ClassToolSupport.Scope.ANDROID) {
            return resource.getAndroidClassBundles().get(entry.dexName());
        }
        return resource.getJvmClassBundle();
    }

    private static JsonObject error(String message,
                                    Request request,
                                    List<ClassToolSupport.Entry> candidates) {
        JsonObject structured = new JsonObject();
        structured.addProperty("action", request.action());
        addNullable(structured, "class_name", request.className());
        if (!candidates.isEmpty()) {
            structured.add("candidates", ClassToolSupport.candidates(candidates));
        }
        structured.addProperty("error", message);
        return McpTool.errorResult(message, structured);
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String action = ToolArguments.optionalString(arguments, "action");
        if (action == null) {
            action = "list";
        } else if (!ACTIONS.contains(action)) {
            throw new IllegalArgumentException("action must be list, get, set, or delete");
        }
        String className = ToolArguments.optionalString(arguments, "class_name");
        String memberKind = ToolArguments.optionalString(arguments, "member_kind");
        String memberName = ToolArguments.optionalString(arguments, "member_name");
        String descriptor = ToolArguments.optionalString(arguments, "descriptor");
        String comment = ToolArguments.optionalString(arguments, "comment");
        String filter = ToolArguments.optionalString(arguments, "filter");

        if (memberKind != null && !MEMBER_KINDS.contains(memberKind)) {
            throw new IllegalArgumentException("member_kind must be field or method");
        }
        boolean anyMember = memberKind != null || memberName != null || descriptor != null;
        if (anyMember && (memberKind == null || memberName == null || descriptor == null)) {
            throw new IllegalArgumentException(
                    "member_kind, member_name, and descriptor must all be provided together"
            );
        }
        if (filter != null && filter.length() > MAX_FILTER_LENGTH) {
            throw new IllegalArgumentException("filter is too long");
        }

        if ("list".equals(action)) {
            if (anyMember || comment != null) {
                throw new IllegalArgumentException("list action does not accept member selectors or comment");
            }
        } else {
            if (className == null) {
                throw new IllegalArgumentException(action + " action requires class_name");
            }
            if (filter != null) {
                throw new IllegalArgumentException(action + " action does not accept filter");
            }
            if ("set".equals(action)) {
                if (comment == null) {
                    throw new IllegalArgumentException("set action requires non-empty comment");
                }
                if (comment.length() > MAX_COMMENT_LENGTH) {
                    throw new IllegalArgumentException("comment exceeds maximum length");
                }
            } else if (comment != null) {
                throw new IllegalArgumentException(action + " action does not accept comment");
            }
        }

        ClassToolSupport.Selection selection = ClassToolSupport.parseSelection(
                arguments,
                "list".equals(action),
                "list".equals(action)
        );
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ToolArguments.integer(arguments, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        return new Request(
                action,
                className,
                memberKind,
                memberName,
                descriptor,
                comment,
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

        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray actions = new JsonArray();
        actions.add("list");
        actions.add("get");
        actions.add("set");
        actions.add("delete");
        action.add("enum", actions);
        action.addProperty("default", "list");
        properties.add("action", action);

        JsonObject className = new JsonObject();
        className.addProperty("type", "string");
        className.addProperty("minLength", 1);
        className.addProperty("maxLength", 1_000);
        className.addProperty(
                "description",
                "Target class name (internal a/b/C or dotted a.b.C); required for get/set/delete."
        );
        properties.add("class_name", className);

        JsonObject memberKind = new JsonObject();
        memberKind.addProperty("type", "string");
        JsonArray kinds = new JsonArray();
        kinds.add("field");
        kinds.add("method");
        memberKind.add("enum", kinds);
        memberKind.addProperty("description", "Optional member kind (requires member_name and descriptor).");
        properties.add("member_kind", memberKind);

        JsonObject memberName = new JsonObject();
        memberName.addProperty("type", "string");
        memberName.addProperty("minLength", 1);
        memberName.addProperty("maxLength", 1_000);
        properties.add("member_name", memberName);

        JsonObject descriptor = new JsonObject();
        descriptor.addProperty("type", "string");
        descriptor.addProperty("minLength", 1);
        descriptor.addProperty("maxLength", 4_000);
        properties.add("descriptor", descriptor);

        JsonObject comment = new JsonObject();
        comment.addProperty("type", "string");
        comment.addProperty("minLength", 1);
        comment.addProperty("maxLength", MAX_COMMENT_LENGTH);
        comment.addProperty("description", "Comment text for action=\"set\".");
        properties.add("comment", comment);

        JsonObject filter = new JsonObject();
        filter.addProperty("type", "string");
        filter.addProperty("minLength", 1);
        filter.addProperty("maxLength", MAX_FILTER_LENGTH);
        filter.addProperty("description", "Optional class-name substring for action=\"list\".");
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
        limit.addProperty("maximum", MAX_LIMIT);
        limit.addProperty("default", DEFAULT_LIMIT);
        properties.add("limit", limit);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    private record CommentEntry(String className,
                                String classScope,
                                String dexName,
                                String resourcePath,
                                String targetKind,
                                String memberName,
                                String descriptor,
                                String comment) {
    }

    record Request(String action,
                   String className,
                   String memberKind,
                   String memberName,
                   String descriptor,
                   String comment,
                   String filter,
                   ClassToolSupport.Selection selection,
                   int offset,
                   int limit) {
    }
}
