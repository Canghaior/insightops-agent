package com.jundaodsj.insightops.server.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jundaodsj.insightops.identity.application.AccountWorkspaceStore;
import com.jundaodsj.insightops.identity.application.AdminAccountStore;
import com.jundaodsj.insightops.knowledge.application.KnowledgeStore;
import com.jundaodsj.insightops.project.application.AdminProjectStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class AdminKnowledgeSourceService {
    private static final Set<String> SOURCE_TYPES = Set.of(
            "OFFICIAL_DOCUMENTATION", "MIGRATION_GUIDE", "OFFICIAL_RELEASE_NOTES",
            "OFFICIAL_BLOG_RSS", "OFFICIAL_ROADMAP");
    private final KnowledgeStore store;
    private final AdminProjectStore projectStore;
    private final AdminAccountStore auditStore;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public AdminKnowledgeSourceService(KnowledgeStore store, AdminProjectStore projectStore,
                                       AdminAccountStore auditStore, ObjectMapper objectMapper) {
        this(store, projectStore, auditStore, objectMapper, Clock.systemUTC());
    }

    AdminKnowledgeSourceService(KnowledgeStore store, AdminProjectStore projectStore,
                                AdminAccountStore auditStore, ObjectMapper objectMapper, Clock clock) {
        this.store = store;
        this.projectStore = projectStore;
        this.auditStore = auditStore;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public KnowledgeStore.SourceStatus create(AccountWorkspaceStore.AccountRecord actor,
                                               UUID projectId, String name, String sourceType,
                                               String rootUrl, String discoveryUrl,
                                               String allowedPathPrefix, int syncIntervalHours) {
        requireAdmin(actor);
        projectStore.find(actor.workspaceId(), projectId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project was not found in this workspace"));
        UUID sourceId = UUID.randomUUID();
        KnowledgeStore.SourceDefinition definition = definition(sourceId, actor.workspaceId(), projectId,
                "custom-" + sourceId.toString().substring(0, 12), name, sourceType,
                rootUrl, discoveryUrl, allowedPathPrefix, syncIntervalHours);
        try {
            KnowledgeStore.SourceStatus created = store.createSource(definition, clock.instant());
            audit(actor, "KNOWLEDGE_SOURCE_CREATED", created);
            return created;
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A knowledge source with this root URL already exists", exception);
        }
    }

    @Transactional
    public KnowledgeStore.SourceStatus update(AccountWorkspaceStore.AccountRecord actor, UUID sourceId,
                                               UUID projectId, String name, String sourceType,
                                               String rootUrl, String discoveryUrl,
                                               String allowedPathPrefix, int syncIntervalHours) {
        requireAdmin(actor);
        KnowledgeStore.SourceStatus existing = source(actor.workspaceId(), sourceId);
        projectStore.find(actor.workspaceId(), projectId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project was not found in this workspace"));
        KnowledgeStore.SourceDefinition definition = definition(sourceId, actor.workspaceId(), projectId,
                existing.sourceKey(), name, sourceType, rootUrl, discoveryUrl,
                allowedPathPrefix, syncIntervalHours);
        boolean boundaryChanged = !existing.projectId().equals(projectId)
                || !existing.rootUrl().equals(definition.rootUrl())
                || !existing.allowedHost().equals(definition.allowedHost())
                || !existing.allowedPathPrefix().equals(definition.allowedPathPrefix());
        if (boundaryChanged && existing.documentCount() > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Project and crawl boundary cannot change after documents were collected");
        }
        try {
            KnowledgeStore.SourceStatus updated = store.updateSource(
                    actor.workspaceId(), sourceId, definition, clock.instant())
                    .orElseThrow(() -> conflictOrNotFound(existing));
            audit(actor, "KNOWLEDGE_SOURCE_UPDATED", updated);
            return updated;
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A knowledge source with this root URL already exists", exception);
        }
    }

    @Transactional
    public KnowledgeStore.SourceStatus setEnabled(AccountWorkspaceStore.AccountRecord actor,
                                                   UUID sourceId, boolean enabled) {
        requireAdmin(actor);
        KnowledgeStore.SourceStatus existing = source(actor.workspaceId(), sourceId);
        KnowledgeStore.SourceStatus updated = store.setSourceEnabled(
                actor.workspaceId(), sourceId, enabled, clock.instant())
                .orElseThrow(() -> conflictOrNotFound(existing));
        audit(actor, enabled ? "KNOWLEDGE_SOURCE_ENABLED" : "KNOWLEDGE_SOURCE_DISABLED", updated);
        return updated;
    }

    @Transactional
    public void delete(AccountWorkspaceStore.AccountRecord actor, UUID sourceId) {
        requireAdmin(actor);
        KnowledgeStore.SourceStatus existing = source(actor.workspaceId(), sourceId);
        KnowledgeStore.DeleteResult result = store.deleteEmptySource(actor.workspaceId(), sourceId);
        if (result == KnowledgeStore.DeleteResult.HAS_DEPENDENCIES) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Sources with documents or an active collection job cannot be deleted; disable the source instead");
        }
        if (result == KnowledgeStore.DeleteResult.NOT_FOUND) throw notFound();
        audit(actor, "KNOWLEDGE_SOURCE_DELETED", existing);
    }

    @Transactional
    public KnowledgeStore.SyncResult importArchive(AccountWorkspaceStore.AccountRecord actor, ArchiveRequest request) {
        requireAdmin(actor);
        if (request.projectId() == null || request.documents() == null || request.documents().isEmpty()
                || request.documents().size() > 16) {
            throw badRequest("请选择组件并提供 1 到 16 份官方归档资料。");
        }
        projectStore.find(actor.workspaceId(), request.projectId())
                .orElseThrow(() -> badRequest("当前工作区没有所选组件。"));
        URI root = secureHttps(request.rootUrl());
        if (root.getFragment() != null || !Set.of("OFFICIAL_DOCUMENTATION", "MIGRATION_GUIDE",
                "OFFICIAL_RELEASE_NOTES").contains(java.util.Objects.toString(request.sourceType(), ""))) {
            throw badRequest("请填写官方归档网址及资料类型。");
        }
        UUID id = UUID.randomUUID();
        var source = definition(id, actor.workspaceId(), request.projectId(),
                "archive-" + id.toString().substring(0, 12), request.name(), request.sourceType(),
                root.toString(), root.toString(), normalizedPath(root), 720);
        var pages = new java.util.ArrayList<KnowledgeStore.DocumentPage>();
        var urls = new java.util.HashSet<String>();
        for (var document : request.documents()) {
            if (document == null) throw badRequest("归档资料不能为空。");
            URI url = secureHttps(document.url());
            String version = archiveText(document.version(), 80);
            String title = archiveText(document.title(), 300);
            String section = archiveText(document.section(), 300);
            String content = archiveText(document.content(), 6000);
            if (!source.rootUrl().equals(canonical(url)) || !urls.add(url.toString())
                    || !version.matches("[vV]?\\d+\\.\\d+(?:\\.\\d+)?[.A-Za-z0-9_+\\-]*")) {
                throw badRequest("请检查资料链接、页码锚点及版本标记。");
            }
            String hash = sha256(content);
            var chunk = new KnowledgeStore.DocumentChunk(0, section, content, hash,
                    content.length(), Math.max(1, content.length() / 3));
            pages.add(new KnowledgeStore.DocumentPage(url.toString(), title, "zh", version,
                    hash, content, null, null, List.of(chunk)));
        }
        try {
            var result = store.importArchive(source, pages, clock.instant());
            store.sourceStatus(actor.workspaceId()).stream().filter(item -> item.rootUrl().equals(source.rootUrl()))
                    .findFirst().ifPresent(item -> audit(actor, "KNOWLEDGE_ARCHIVE_IMPORTED", item));
            return result;
        } catch (IllegalArgumentException exception) {
            throw badRequest(exception.getMessage());
        }
    }

    private static String archiveText(String value, int max) {
        String clean = java.util.Objects.toString(value, "").strip();
        if (clean.isBlank() || clean.length() > max || clean.indexOf('\0') >= 0) {
            throw badRequest("官方归档资料缺少必填字段或超出长度。");
        }
        return clean;
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public record ArchiveRequest(UUID projectId, String name, String sourceType, String rootUrl,
                                 List<ArchiveDocument> documents) {}

    public record ArchiveDocument(String url, String version, String title, String section, String content) {}

    private KnowledgeStore.SourceDefinition definition(UUID sourceId, UUID workspaceId, UUID projectId,
                                                       String sourceKey, String name, String sourceType,
                                                       String rootUrl, String discoveryUrl,
                                                       String pathPrefix, int interval) {
        String normalizedName = name == null ? "" : name.trim();
        if (normalizedName.isBlank() || normalizedName.length() > 256) {
            throw badRequest("Source name must contain 1-256 characters");
        }
        String normalizedType = sourceType == null ? "" : sourceType.trim().toUpperCase(Locale.ROOT);
        if (!SOURCE_TYPES.contains(normalizedType)) throw badRequest("Unsupported knowledge source type");
        if (interval < 1 || interval > 720) {
            throw badRequest("Collection interval must be between 1 and 720 hours");
        }
        URI root = secureHttps(rootUrl);
        URI discovery = secureHttps(discoveryUrl);
        if (!root.getHost().equalsIgnoreCase(discovery.getHost())) {
            throw badRequest("Root URL and discovery URL must use the same host");
        }
        String prefix = normalizePrefix(pathPrefix);
        if (!normalizedPath(root).startsWith(prefix)) {
            throw badRequest("Root URL must be inside the allowed path prefix");
        }
        return new KnowledgeStore.SourceDefinition(sourceId, workspaceId, projectId, sourceKey,
                normalizedName, normalizedType, canonical(root), canonical(discovery),
                root.getHost().toLowerCase(Locale.ROOT), prefix, "T1_PROJECT_DOMAIN", interval);
    }

    private static URI secureHttps(String value) {
        try {
            URI uri = URI.create(value == null ? "" : value.trim()).normalize();
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host.isBlank()
                    || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                    || host.equals("localhost") || host.endsWith(".local") || privateLiteral(host)) {
                throw badRequest("Knowledge source URLs must use a public HTTPS host");
            }
            return uri;
        } catch (IllegalArgumentException exception) {
            throw badRequest("Knowledge source URL is invalid");
        }
    }

    private static boolean privateLiteral(String host) {
        if (host.equals("::1") || host.startsWith("fc") || host.startsWith("fd")
                || host.startsWith("fe8") || host.startsWith("fe9")
                || host.startsWith("fea") || host.startsWith("feb")) return true;
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        try {
            int first = Integer.parseInt(parts[0]);
            int second = Integer.parseInt(parts[1]);
            return first == 0 || first == 10 || first == 127
                    || (first == 169 && second == 254)
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String normalizePrefix(String value) {
        String prefix = value == null ? "" : value.trim();
        if (prefix.isBlank() || !prefix.startsWith("/") || prefix.contains("..")) {
            throw badRequest("Allowed path prefix must be an absolute path without '..'");
        }
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }

    private static String normalizedPath(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isBlank()) return "/";
        return path.endsWith("/") ? path : path + "/";
    }

    private static String canonical(URI uri) {
        String path = uri.getPath() == null || uri.getPath().isBlank() ? "/" : uri.getPath();
        return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://"
                + uri.getHost().toLowerCase(Locale.ROOT) + path).toASCIIString();
    }

    private KnowledgeStore.SourceStatus source(UUID workspaceId, UUID sourceId) {
        return store.sourceStatus(workspaceId).stream()
                .filter(source -> source.sourceId().equals(sourceId))
                .findFirst().orElseThrow(AdminKnowledgeSourceService::notFound);
    }

    private void audit(AccountWorkspaceStore.AccountRecord actor, String action,
                       KnowledgeStore.SourceStatus source) {
        try {
            String details = objectMapper.writeValueAsString(Map.of(
                    "sourceId", source.sourceId(), "sourceKey", source.sourceKey(),
                    "rootUrl", source.rootUrl(), "syncIntervalHours", source.syncIntervalHours(),
                    "enabled", source.enabled()));
            auditStore.appendAudit(UUID.randomUUID(), actor.workspaceId(), actor.userId(), null,
                    action, details, clock.instant());
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize knowledge source audit", exception);
        }
    }

    private static void requireAdmin(AccountWorkspaceStore.AccountRecord actor) {
        if (!"SYSTEM_ADMIN".equals(actor.systemRole())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Knowledge administration requires a system administrator");
        }
    }

    private static ResponseStatusException conflictOrNotFound(KnowledgeStore.SourceStatus source) {
        return "RUNNING".equals(source.status())
                ? new ResponseStatusException(HttpStatus.CONFLICT, "A running knowledge source cannot be changed")
                : notFound();
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,
                "Knowledge source was not found in this workspace");
    }
}
