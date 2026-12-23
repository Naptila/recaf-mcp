package me.naptila.recafmcp.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import me.naptila.recafmcp.mcp.McpTool;
import me.naptila.recafmcp.mcp.android.AndroidInputImporter;
import me.naptila.recafmcp.mcp.util.ToolArguments;
import me.naptila.recafmcp.mcp.util.ToolCancellation;
import me.naptila.recafmcp.mcp.util.ToolErrors;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.properties.builtin.InputFilePathProperty;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.services.workspace.io.InfoImporter;
import software.coley.recaf.services.workspace.io.ResourceImporter;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Lists, attaches, or detaches supporting library resources on the current workspace
 * for improved decompilation, inheritance resolution, call graphs, and compilation.
 */
public final class ManageSupportingResourcesTool implements McpTool {
    private static final Logger logger = Logging.get(ManageSupportingResourcesTool.class);
    private static final int MAX_SUPPORTING_RESOURCES = 16;
    private static final Set<String> ACTIONS = Set.of("list", "add", "remove");
    private static final Set<String> ARGUMENTS = Set.of("action", "path", "name");
    private static final JsonObject INPUT_SCHEMA = createInputSchema();

    private final BooleanSupplier hasWorkspace;
    private final Supplier<Workspace> workspaceSupplier;
    private final ResourceImporter resourceImporter;
    private final InfoImporter infoImporter;

    public ManageSupportingResourcesTool(WorkspaceManager workspaceManager,
                                         ResourceImporter resourceImporter,
                                         InfoImporter infoImporter) {
        this(
                workspaceManager::hasCurrentWorkspace,
                workspaceManager::getCurrent,
                resourceImporter,
                infoImporter
        );
    }

    ManageSupportingResourcesTool(BooleanSupplier hasWorkspace,
                                  Supplier<Workspace> workspaceSupplier,
                                  ResourceImporter resourceImporter,
                                  InfoImporter infoImporter) {
        this.hasWorkspace = Objects.requireNonNull(hasWorkspace, "hasWorkspace");
        this.workspaceSupplier = Objects.requireNonNull(workspaceSupplier, "workspaceSupplier");
        this.resourceImporter = Objects.requireNonNull(resourceImporter, "resourceImporter");
        this.infoImporter = Objects.requireNonNull(infoImporter, "infoImporter");
    }

    @Override
    public String name() {
        return "manage_supporting_resources";
    }

    @Override
    public String description() {
        return "List, add, or remove supporting library JAR/APK/DEX/JMOD/class resources "
                + "on the open workspace without modifying the primary archive.";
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
            case "list" -> executeList(workspace);
            case "add" -> executeAdd(workspace, request.path());
            case "remove" -> executeRemove(workspace, request.path(), request.name());
            default -> throw new IllegalArgumentException("unsupported action: " + request.action());
        };
    }

    private JsonObject executeList(Workspace workspace) {
        JsonObject structured = new JsonObject();
        structured.addProperty("action", "list");
        addResourceSummaries(structured, workspace);
        int count = workspace.getSupportingResources().size();
        return McpTool.successResult(
                count + " supporting resource(s) attached",
                structured
        );
    }

    private JsonObject executeAdd(Workspace workspace, String rawPath) {
        if (workspace.getSupportingResources().size() >= MAX_SUPPORTING_RESOURCES) {
            return error(
                    "supporting resource limit (" + MAX_SUPPORTING_RESOURCES + ") reached",
                    "add",
                    workspace
            );
        }
        Path candidate;
        try {
            candidate = Path.of(rawPath);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("path is not a valid filesystem path", ex);
        }
        if (!candidate.isAbsolute()) {
            throw new IllegalArgumentException("path must be an absolute path");
        }
        if (!Files.exists(candidate) || !Files.isRegularFile(candidate) || !Files.isReadable(candidate)) {
            return error("supporting resource path does not exist or is not a readable file: " + rawPath,
                    "add", workspace);
        }
        Path canonical = canonicalize(candidate);
        try {
            validateSupportedMagic(canonical);
        } catch (IOException | IllegalArgumentException ex) {
            return error(ex.getMessage(), "add", workspace);
        }

        Path primaryPath = resourceInputPath(workspace.getPrimaryResource());
        if (canonical.equals(primaryPath)) {
            return error("supporting resource path matches the primary workspace input", "add", workspace);
        }
        for (WorkspaceResource existing : workspace.getSupportingResources()) {
            if (canonical.equals(resourceInputPath(existing))) {
                return error("supporting resource is already attached: " + canonical, "add", workspace);
            }
        }

        ToolCancellation.check();
        WorkspaceResource imported;
        try {
            var androidResource = new AndroidInputImporter(infoImporter).readIfAndroid(canonical);
            imported = androidResource != null
                    ? androidResource
                    : resourceImporter.importResource(canonical);
        } catch (Exception ex) {
            ToolCancellation.propagateIfRequested(ex);
            return error(
                    "failed to import supporting resource: " + ToolErrors.message(ex, 500),
                    "add",
                    workspace
            );
        }

        if (imported instanceof WorkspaceFileResource fileResource
                && InputFilePathProperty.get(fileResource.getFileInfo()) == null) {
            InputFilePathProperty.set(fileResource.getFileInfo(), canonical);
        }
        try {
            ToolCancellation.check();
            workspace.addSupportingResource(imported);
        } catch (RuntimeException | Error ex) {
            try {
                imported.close();
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            ToolCancellation.propagateIfRequested(ex);
            return error(
                    "failed to attach supporting resource: " + ToolErrors.message(ex, 500),
                    "add",
                    workspace
            );
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("action", "add");
        structured.addProperty("added", true);
        structured.add("resource", summarizeResource(imported));
        addResourceSummaries(structured, workspace);
        return McpTool.successResult(
                "attached supporting resource " + canonical.getFileName(),
                structured
        );
    }

    private JsonObject executeRemove(Workspace workspace, String rawPath, String name) {
        Path canonicalTarget = null;
        if (rawPath != null) {
            Path parsed;
            try {
                parsed = Path.of(rawPath);
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException("path is not a valid filesystem path", ex);
            }
            if (!parsed.isAbsolute()) {
                throw new IllegalArgumentException("path must be an absolute path");
            }
            canonicalTarget = canonicalize(parsed);
        }

        List<WorkspaceResource> matches = new ArrayList<>();
        for (WorkspaceResource resource : workspace.getSupportingResources()) {
            if (canonicalTarget != null) {
                if (canonicalTarget.equals(resourceInputPath(resource))) {
                    matches.add(resource);
                }
            } else if (name != null) {
                String resName = resourceName(resource);
                if (name.equals(resName)) {
                    matches.add(resource);
                }
            }
        }
        if (matches.isEmpty()) {
            return error("matching supporting resource not found", "remove", workspace);
        }
        if (matches.size() > 1) {
            return error(
                    "multiple supporting resources share name '" + name + "'; specify absolute path instead",
                    "remove",
                    workspace
            );
        }

        WorkspaceResource target = matches.getFirst();
        JsonObject removedSummary = summarizeResource(target);
        boolean removed = workspace.removeSupportingResource(target);
        if (removed) {
            try {
                target.close();
            } catch (RuntimeException ex) {
                logger.warn("Failed to close detached supporting resource {}", resourceName(target), ex);
            }
        }

        JsonObject structured = new JsonObject();
        structured.addProperty("action", "remove");
        structured.addProperty("removed", removed);
        structured.add("resource", removedSummary);
        addResourceSummaries(structured, workspace);
        return McpTool.successResult(
                removed ? "removed supporting resource" : "supporting resource was not attached",
                structured
        );
    }

    static JsonObject summarizeResource(WorkspaceResource resource) {
        int jvm = resource.getJvmClassBundle().size();
        int versioned = resource.getVersionedJvmClassBundles().values().stream()
                .mapToInt(Map::size)
                .sum();
        int android = resource.getAndroidClassBundles().values().stream()
                .mapToInt(Map::size)
                .sum();
        int files = resource.getFileBundle().size();
        JsonObject obj = new JsonObject();
        String name = resourceName(resource);
        if (name == null) {
            obj.add("name", JsonNull.INSTANCE);
        } else {
            obj.addProperty("name", name);
        }
        Path inputPath = resourceInputPath(resource);
        if (inputPath == null) {
            obj.add("input_path", JsonNull.INSTANCE);
        } else {
            obj.addProperty("input_path", inputPath.toString());
        }
        obj.addProperty("jvm_class_count", jvm);
        obj.addProperty("versioned_jvm_class_count", versioned);
        obj.addProperty("android_class_count", android);
        obj.addProperty("class_count", jvm + versioned + android);
        obj.addProperty("file_count", files);
        obj.addProperty("embedded_resource_count", resource.getEmbeddedResources().size());
        return obj;
    }

    private static void addResourceSummaries(JsonObject target, Workspace workspace) {
        JsonArray list = new JsonArray();
        for (WorkspaceResource resource : workspace.getSupportingResources()) {
            list.add(summarizeResource(resource));
        }
        target.addProperty("supporting_resource_count", list.size());
        target.addProperty("max_supporting_resources", MAX_SUPPORTING_RESOURCES);
        target.add("supporting_resources", list);
    }

    private static JsonObject error(String message, String action, Workspace workspace) {
        JsonObject structured = new JsonObject();
        structured.addProperty("action", action);
        structured.addProperty("error", message);
        addResourceSummaries(structured, workspace);
        return McpTool.errorResult(message, structured);
    }

    private static String resourceName(WorkspaceResource resource) {
        if (resource instanceof WorkspaceFileResource fileResource) {
            return fileResource.getFileInfo().getName();
        }
        return null;
    }

    private static Path resourceInputPath(WorkspaceResource resource) {
        if (resource instanceof WorkspaceFileResource fileResource) {
            Path path = InputFilePathProperty.get(fileResource.getFileInfo());
            return path == null ? null : canonicalize(path);
        }
        return null;
    }

    private static void validateSupportedMagic(Path path) throws IOException {
        byte[] prefix;
        try (var stream = Files.newInputStream(path)) {
            prefix = stream.readNBytes(8);
        }
        if (prefix.length < 4) {
            throw new IllegalArgumentException("supporting resource file is empty or too short");
        }
        boolean zip = prefix[0] == 'P' && prefix[1] == 'K'
                && (prefix[2] == 3 || prefix[2] == 5 || prefix[2] == 7);
        boolean jmod = prefix[0] == 'J' && prefix[1] == 'M' && prefix[2] == 1 && prefix[3] == 0;
        boolean dex = prefix[0] == 'd' && prefix[1] == 'e'
                && (prefix[2] == 'x' || prefix[2] == 'y') && prefix[3] == '\n';
        boolean classFile = prefix[0] == (byte) 0xCA && prefix[1] == (byte) 0xFE
                && prefix[2] == (byte) 0xBA && prefix[3] == (byte) 0xBE;
        if (!zip && !jmod && !dex && !classFile) {
            throw new IllegalArgumentException(
                    "supporting resource must be a valid JAR, ZIP, JMOD, APK, DEX, or JVM .class file"
            );
        }
    }

    private static Path canonicalize(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ex) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static Request parseRequest(JsonObject arguments) {
        ToolArguments.rejectUnknown(arguments, ARGUMENTS);
        String action = ToolArguments.optionalString(arguments, "action");
        if (action == null) {
            action = "list";
        } else if (!ACTIONS.contains(action)) {
            throw new IllegalArgumentException("action must be list, add, or remove");
        }
        String path = ToolArguments.optionalString(arguments, "path");
        String name = ToolArguments.optionalString(arguments, "name");
        if ("list".equals(action) && (path != null || name != null)) {
            throw new IllegalArgumentException("list action does not accept path or name");
        }
        if ("add".equals(action)) {
            if (path == null) {
                throw new IllegalArgumentException("add action requires absolute path");
            }
            if (name != null) {
                throw new IllegalArgumentException("add action does not accept name");
            }
        }
        if ("remove".equals(action)) {
            if (path == null && name == null) {
                throw new IllegalArgumentException("remove action requires path or name");
            }
            if (path != null && name != null) {
                throw new IllegalArgumentException("remove action accepts either path or name, not both");
            }
        }
        return new Request(action, path, name);
    }

    private static JsonObject createInputSchema() {
        JsonObject properties = new JsonObject();

        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray actions = new JsonArray();
        actions.add("list");
        actions.add("add");
        actions.add("remove");
        action.add("enum", actions);
        action.addProperty("default", "list");
        action.addProperty("description", "Operation to perform on supporting library resources.");
        properties.add("action", action);

        JsonObject path = new JsonObject();
        path.addProperty("type", "string");
        path.addProperty("minLength", 1);
        path.addProperty(
                "description",
                "Absolute path to a JAR, ZIP, JMOD, APK, DEX, or .class file (required for add; optional selector for remove)."
        );
        properties.add("path", path);

        JsonObject name = new JsonObject();
        name.addProperty("type", "string");
        name.addProperty("minLength", 1);
        name.addProperty(
                "description",
                "Supporting resource file name selector for action=\"remove\"."
        );
        properties.add("name", name);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    record Request(String action, String path, String name) {
    }
}
