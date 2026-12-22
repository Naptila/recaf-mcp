package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.darknet.assembler.error.Diagnostic;
import me.darknet.assembler.util.Location;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.util.Hashing;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import me.naptila.recafmcp.mcp.util.ToolErrors;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.services.workspace.patch.PatchApplier;
import software.coley.recaf.services.workspace.patch.PatchFeedback;
import software.coley.recaf.services.workspace.patch.PatchGenerationException;
import software.coley.recaf.services.workspace.patch.PatchProvider;
import software.coley.recaf.services.workspace.patch.model.WorkspacePatch;
import software.coley.recaf.workspace.model.Workspace;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Exports or applies Recaf native JSON {@link WorkspacePatch} documents.
 */
public final class WorkspacePatchTool implements McpTool {
    private static final int DEFAULT_PAGE_CHARS = 32_768;
    private static final int MAX_PAGE_CHARS = 512 * 1024;
    private static final int MAX_EXPORT_CHARS = 16 * 1024 * 1024;
    private static final int MAX_IMPORT_CHARS = 2 * 1024 * 1024;
    private static final int MAX_DIAGNOSTICS = 100;
    private static final Set<String> ACTIONS = Set.of("export", "apply");
    private static final Set<String> ARGUMENTS = Set.of(
            "action",
            "patch_json",
            "dry_run",
            "offset",
            "limit",
            ConditionalReadSupport.ARGUMENT
    );
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final PatchProvider patchProvider;
    private final PatchApplier patchApplier;

    public WorkspacePatchTool(WorkspaceManager workspaceManager,
                              PatchProvider patchProvider,
                              PatchApplier patchApplier) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                patchProvider,
                patchApplier
        );
    }

    WorkspacePatchTool(BooleanSupplier hasWorkspace,
                       Supplier<Workspace> workspaceSupplier,
                       PatchProvider patchProvider,
                       PatchApplier patchApplier) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.patchProvider = Objects.requireNonNull(patchProvider, "patchProvider");
        this.patchApplier = Objects.requireNonNull(patchApplier, "patchApplier");
    }

    @Override
    public String name() {
        return "workspace_patch";
    }

    @Override
    public String description() {
        return "Export or apply Recaf native JSON workspace patches (JVM assembler diffs, text file diffs, and removals).";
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
        return switch (request.action()) {
            case "export" -> executeExport(workspace, request);
            case "apply" -> executeApply(workspace, request);
            default -> throw new IllegalArgumentException("unsupported action: " + request.action());
        };
    }

    private JsonObject executeExport(Workspace workspace, Request request) {
        ToolCancellation.check();
        WorkspacePatch patch;
        String serialized;
        try {
            patch = patchProvider.createPatch(workspace);
            ToolCancellation.check();
            serialized = patchProvider.serializePatch(patch);
        } catch (PatchGenerationException | RuntimeException ex) {
            ToolCancellation.propagateIfRequested(ex);
            JsonObject err = new JsonObject();
            err.addProperty("action", "export");
            err.addProperty("error", "failed to create workspace patch: " + ToolErrors.message(ex, 500));
            return McpTool.errorResult(err.get("error").getAsString(), err);
        }
        if (serialized.length() > MAX_EXPORT_CHARS) {
            JsonObject err = new JsonObject();
            err.addProperty("action", "export");
            err.addProperty("error", "serialized workspace patch exceeds 16 Mi character limit");
            return McpTool.errorResult(err.get("error").getAsString(), err);
        }

        String sha256 = Hashing.sha256(serialized);
        int totalChars = serialized.length();
        int totalBytes = serialized.getBytes(StandardCharsets.UTF_8).length;

        JsonObject structured = new JsonObject();
        structured.addProperty("action", "export");
        structured.addProperty("patch_sha256", sha256);
        structured.addProperty("total_chars", totalChars);
        structured.addProperty("total_bytes", totalBytes);
        addPatchCounts(structured, patch);

        if (ConditionalReadSupport.matches(request.ifSha256(), sha256)) {
            ConditionalReadSupport.markUnchanged(structured);
            return McpTool.successResult("workspace patch unchanged", structured);
        }

        int start = Math.min(request.offset(), totalChars);
        int end = (int) Math.min((long) start + request.limit(), totalChars);
        String page = serialized.substring(start, end);
        structured.addProperty("content_text", page);
        structured.addProperty("offset", request.offset());
        structured.addProperty("limit", request.limit());
        structured.addProperty("returned_chars", page.length());
        if (end < totalChars) {
            structured.addProperty("next_offset", end);
        } else {
            structured.add("next_offset", JsonNull.INSTANCE);
        }
        return McpTool.successResult(
                "exported workspace patch ("
                        + patch.jvmAssemblerPatches().size() + " JVM, "
                        + patch.textFilePatches().size() + " text, "
                        + patch.removals().size() + " removal(s))",
                structured
        );
    }

    private JsonObject executeApply(Workspace workspace, Request request) {
        ToolCancellation.check();
        WorkspacePatch patch;
        try {
            patch = patchProvider.deserializePatch(workspace, request.patchJson());
        } catch (PatchGenerationException | RuntimeException ex) {
            ToolCancellation.propagateIfRequested(ex);
            JsonObject err = new JsonObject();
            err.addProperty("action", "apply");
            err.addProperty("dry_run", request.dryRun());
            err.addProperty("applied", false);
            err.addProperty("error", "failed to parse workspace patch: " + ToolErrors.message(ex, 500));
            return McpTool.errorResult(err.get("error").getAsString(), err);
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("action", "apply");
        structured.addProperty("dry_run", request.dryRun());
        structured.addProperty("patch_sha256", Hashing.sha256(request.patchJson()));
        addPatchCounts(structured, patch);

        if (request.dryRun()) {
            structured.addProperty("applied", false);
            structured.add("assembler_errors", new JsonArray());
            structured.add("incomplete_paths", new JsonArray());
            MappingMutationSupport.addPersistenceMetadata(structured, workspace, false);
            return McpTool.successResult(
                    "validated workspace patch without applying changes (dry_run)",
                    structured
            );
        }

        List<JsonObject> assemblerErrors = new ArrayList<>();
        List<String> incompletePaths = new ArrayList<>();
        PatchFeedback feedback = new PatchFeedback() {
            @Override
            public void onAssemblerErrorsObserved(List<Diagnostic> errors) {
                if (errors == null) {
                    return;
                }
                for (Diagnostic diag : errors) {
                    if (assemblerErrors.size() >= MAX_DIAGNOSTICS) {
                        break;
                    }
                    JsonObject item = new JsonObject();
                    Location loc = diag.location();
                    item.addProperty("line", loc == null ? -1 : loc.line());
                    item.addProperty("column", loc == null ? -1 : loc.column());
                    item.addProperty("message", ToolErrors.bounded(diag.message(), 500));
                    assemblerErrors.add(item);
                }
            }

            @Override
            public void onIncompletePathObserved(PathNode<?> path) {
                if (incompletePaths.size() < MAX_DIAGNOSTICS) {
                    incompletePaths.add(path == null ? "unknown" : path.toString());
                }
            }
        };

        boolean applied;
        try {
            applied = patchApplier.apply(patch, feedback);
        } catch (RuntimeException ex) {
            ToolCancellation.propagateIfRequested(ex);
            structured.addProperty("applied", false);
            structured.addProperty("error", "failed to apply workspace patch: " + ToolErrors.message(ex, 500));
            return McpTool.errorResult(structured.get("error").getAsString(), structured);
        }

        JsonArray errorsJson = new JsonArray();
        assemblerErrors.forEach(errorsJson::add);
        JsonArray incompleteJson = new JsonArray();
        incompletePaths.forEach(incompleteJson::add);

        structured.addProperty("applied", applied);
        structured.add("assembler_errors", errorsJson);
        structured.add("incomplete_paths", incompleteJson);
        MappingMutationSupport.addPersistenceMetadata(structured, workspace, applied);

        if (!applied) {
            String message = "workspace patch failed to apply cleanly";
            structured.addProperty("error", message);
            return McpTool.errorResult(message, structured);
        }
        return McpTool.successResult("applied workspace patch", structured);
    }

    private static void addPatchCounts(JsonObject target, WorkspacePatch patch) {
        target.addProperty("removal_count", patch.removals().size());
        target.addProperty("jvm_assembler_patch_count", patch.jvmAssemblerPatches().size());
        target.addProperty("text_file_patch_count", patch.textFilePatches().size());
        target.addProperty(
                "total_patch_entries",
                patch.removals().size() + patch.jvmAssemblerPatches().size() + patch.textFilePatches().size()
        );
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String action = ToolArguments.optionalString(arguments, "action");
        if (action == null) {
            action = "export";
        } else if (!ACTIONS.contains(action)) {
            throw new IllegalArgumentException("action must be export or apply");
        }
        String patchJson = ToolArguments.optionalString(arguments, "patch_json");
        boolean dryRun = ToolArguments.bool(arguments, "dry_run", false);
        int offset = ToolArguments.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = ToolArguments.integer(arguments, "limit", DEFAULT_PAGE_CHARS, 1, MAX_PAGE_CHARS);
        String ifSha256 = ConditionalReadSupport.parse(arguments);

        if ("export".equals(action)) {
            if (patchJson != null) {
                throw new IllegalArgumentException("export action does not accept patch_json");
            }
            if (arguments.has("dry_run")) {
                throw new IllegalArgumentException("export action does not accept dry_run");
            }
        } else {
            if (patchJson == null) {
                throw new IllegalArgumentException("apply action requires patch_json");
            }
            if (patchJson.length() > MAX_IMPORT_CHARS) {
                throw new IllegalArgumentException("patch_json exceeds maximum length");
            }
            if (ifSha256 != null) {
                throw new IllegalArgumentException("apply action does not accept if_sha256");
            }
        }
        return new Request(action, patchJson, dryRun, offset, limit, ifSha256);
    }

    private static JsonObject createInputSchema() {
        JsonObject properties = new JsonObject();

        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray actions = new JsonArray();
        actions.add("export");
        actions.add("apply");
        action.add("enum", actions);
        action.addProperty("default", "export");
        properties.add("action", action);

        JsonObject patchJson = new JsonObject();
        patchJson.addProperty("type", "string");
        patchJson.addProperty("minLength", 1);
        patchJson.addProperty("maxLength", MAX_IMPORT_CHARS);
        patchJson.addProperty("description", "Recaf JSON patch document for action=\"apply\".");
        properties.add("patch_json", patchJson);

        JsonObject dryRun = new JsonObject();
        dryRun.addProperty("type", "boolean");
        dryRun.addProperty("default", false);
        dryRun.addProperty("description", "Validate patch JSON without mutating the workspace (apply only).");
        properties.add("dry_run", dryRun);

        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("minimum", 0);
        offset.addProperty("default", 0);
        offset.addProperty("description", "Character offset into exported JSON patch text.");
        properties.add("offset", offset);

        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", MAX_PAGE_CHARS);
        limit.addProperty("default", DEFAULT_PAGE_CHARS);
        limit.addProperty("description", "Maximum exported JSON patch characters per page.");
        properties.add("limit", limit);

        properties.add(ConditionalReadSupport.ARGUMENT, ConditionalReadSupport.schemaProperty());

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    record Request(String action,
                   String patchJson,
                   boolean dryRun,
                   int offset,
                   int limit,
                   String ifSha256) {
    }
}
