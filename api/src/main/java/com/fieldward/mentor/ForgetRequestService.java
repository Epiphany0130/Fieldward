package com.fieldward.mentor;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
class ForgetRequestService {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    // Ephemeral per-process key: restart or another instance invalidates old previews safely.
    private final byte[] previewKey = new java.security.SecureRandom().generateSeed(32);
    ForgetRequestService(JdbcTemplate jdbc, JsonMapper json) { this.jdbc = jdbc; this.json = json; }

    // Internal groundwork only. The public endpoints remain unavailable until derived content
    // and in-flight generation can be invalidated reliably.
    // This independent transaction sees only committed caller data and commits its proposal
    // even if an outer transaction later rolls back. Callers must not hold locks on selected
    // rows while invoking it: the inner transaction may wait on those locks indefinitely.
    // REQUIRES_NEW prevents an outer READ_COMMITTED transaction from weakening the snapshot.
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ, propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public ForgetProposal propose(long accountId, String description, Scope scope) {
        if (description == null || description.isBlank() || description.length() > 1000 || description.indexOf(0) >= 0)
            throw bad("请输入要忘记的信息");
        validate(scope);
        Scope fixed = new Scope(List.copyOf(scope.notes()), List.copyOf(scope.turns()), List.copyOf(scope.files()), List.copyOf(scope.resumes()));
        var snapshot = snapshot(accountId, fixed);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO mentor_forget_requests(id,account_id,description,proposed_scope,preview_fingerprint) VALUES (?,?,?,CAST(? AS jsonb),?)",
                id, accountId, "", json.writeValueAsString(fixed), fingerprint(snapshot));
        return new ForgetProposal(id.toString(), description.strip(), fixed, snapshot.objects(), snapshot.dependencies(), snapshot.sharedSources(), snapshot.sharedDependencies(), snapshot.references(), true);
    }

    private PreviewSnapshot snapshot(long accountId, Scope scope) {
        List<PreviewObject> objects = new ArrayList<>();
        preview(objects, scope.notes(), "note", "SELECT n.body FROM mentor_memory_notes n JOIN mentor_main_conversations c ON c.id=n.conversation_id WHERE c.account_id=? AND n.id=? FOR SHARE OF n", accountId);
        preview(objects, scope.turns(), "turn", "SELECT concat_ws(E'\\n',t.student_message,t.mentor_reply) FROM mentor_turns t JOIN mentor_main_conversations c ON c.id=t.conversation_id WHERE c.account_id=? AND t.id=? FOR SHARE OF t", accountId);
        preview(objects, scope.files(), "file", "SELECT f.file_name FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND f.id=? FOR SHARE OF f", accountId);
        preview(objects, scope.resumes(), "resume", "SELECT content::text FROM resume_versions WHERE account_id=? AND version=? FOR SHARE", accountId);
        // Source content stays out of the returned preview and persisted proposal.
        var fileState = new ArrayList<String>();
        for (long file : scope.files()) fileState.add(jdbc.queryForObject(
                "SELECT json_build_array(content_type, sha256, extracted_text, md5(file_bytes))::text FROM mentor_files WHERE id=?", String.class, file));
        var selected = new java.util.LinkedHashSet<Dependency>();
        for (var entry : java.util.Map.of("note", scope.notes(), "turn", scope.turns(), "file", scope.files(), "resume", scope.resumes()).entrySet())
            for (long source : entry.getValue()) selected.add(new Dependency(entry.getKey(), source));

        var budget = new PreviewBudget();
        var hashes = new java.util.LinkedHashSet<String>();
        for (long file : scope.files()) hashes.addAll(jdbc.queryForList("SELECT f.sha256 FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND f.id=?", String.class, accountId, file));
        for (long version : scope.resumes()) hashes.addAll(jdbc.queryForList("SELECT u.sha256 FROM resume_versions v JOIN resume_uploads u ON u.account_id=v.account_id AND u.request_id=v.upload_request_id WHERE v.account_id=? AND v.version=?", String.class, accountId, version));
        // Files under the first-resume conversation would also be cascaded.
        for (long version : scope.resumes()) {
            var cascadeHashes = jdbc.queryForList("SELECT DISTINCT f.sha256 FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND c.first_resume_version=? ORDER BY f.sha256 LIMIT 501", String.class, accountId, version);
            budget.consume(cascadeHashes.size());
            hashes.addAll(cascadeHashes);
        }
        var ocrState = new ArrayList<String>();
        for (String hash : hashes.stream().sorted().toList()) {
            var rows = jdbc.queryForList("SELECT json_build_array(sha256,status,body)::text FROM mentor_document_ocr WHERE account_id=? AND sha256=?", String.class, accountId, hash);
            ocrState.add(rows.isEmpty() ? json.writeValueAsString(List.of(hash)) : rows.getFirst());
        }
        var cascadeFiles = new java.util.HashSet<Long>();
        for (long version : scope.resumes()) {
            var ids = jdbc.queryForList("SELECT f.id FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND c.first_resume_version=? ORDER BY f.id LIMIT 501", Long.class, accountId, version);
            budget.consume(ids.size());
            cascadeFiles.addAll(ids);
        }
        var shared = new java.util.LinkedHashSet<SharedSource>();
        var sharedRoots = new java.util.LinkedHashSet<Dependency>();
        for (String hash : hashes) {
            var files = jdbc.query("SELECT f.id FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND f.sha256=? ORDER BY f.id LIMIT 501", (rs, row) -> new Dependency("file", rs.getLong(1)), accountId, hash);
            var versions = jdbc.query("SELECT v.version FROM resume_versions v JOIN resume_uploads u ON u.account_id=v.account_id AND u.request_id=v.upload_request_id WHERE v.account_id=? AND u.sha256=? ORDER BY v.version LIMIT 501", (rs, row) -> new Dependency("resume", rs.getLong(1)), accountId, hash);
            var uploads = jdbc.queryForList("SELECT request_id::text FROM resume_uploads WHERE account_id=? AND sha256=? ORDER BY request_id LIMIT 501", String.class, accountId, hash);
            budget.consume(files.size() + versions.size() + uploads.size());
            for (var item : files) if (!selected.contains(item) && !cascadeFiles.contains(item.id())) { sharedRoots.add(item); shared.add(new SharedSource(item.type(), Long.toString(item.id()))); }
            for (var item : versions) if (!selected.contains(item)) { sharedRoots.add(item); shared.add(new SharedSource(item.type(), Long.toString(item.id()))); }
            for (String upload : uploads) shared.add(new SharedSource("resume_upload", upload));
            if (shared.size() > 500) throw tooLarge();
        }
        // Database cascades are separate from recorded model provenance. In particular,
        // deleting the first resume currently deletes the owning conversation and all
        // its contents. Surface those objects even when no provenance edge exists.
        var cascadeRoots = new java.util.LinkedHashSet<Dependency>();
        for (long version : scope.resumes()) {
            var affected = jdbc.query("""
                    SELECT type, id FROM (
                        SELECT 'conversation' AS type, c.id FROM mentor_main_conversations c WHERE c.account_id=? AND c.first_resume_version=?
                        UNION ALL SELECT 'turn', t.id FROM mentor_turns t JOIN mentor_main_conversations c ON c.id=t.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                        UNION ALL SELECT 'note', n.id FROM mentor_memory_notes n JOIN mentor_main_conversations c ON c.id=n.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                        UNION ALL SELECT 'file', f.id FROM mentor_files f JOIN mentor_main_conversations c ON c.id=f.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                        UNION ALL SELECT 'side_chat', s.id FROM mentor_side_chats s JOIN mentor_main_conversations c ON c.id=s.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                        UNION ALL SELECT 'career_assessment', a.id FROM career_assessments a WHERE a.account_id=? AND a.resume_version=?
                        UNION ALL SELECT 'career_target', t.account_id FROM career_targets t JOIN career_assessments a ON a.account_id=t.account_id AND a.id=t.assessment_id WHERE a.account_id=? AND a.resume_version=?
                    ) affected ORDER BY type, id LIMIT 501
                    """, (rs, row) -> new Dependency(rs.getString(1), rs.getLong(2)),
                    accountId, version, accountId, version, accountId, version, accountId, version,
                    accountId, version, accountId, version, accountId, version);
            budget.consume(affected.size());
            cascadeRoots.addAll(affected);
        }
        cascadeRoots.removeAll(selected);
        var references = new java.util.LinkedHashSet<Reference>();
        for (long version : scope.resumes()) {
            var affected = jdbc.query("""
                SELECT type, identity, effect FROM (
                    SELECT 'resume_evidence_update' AS type, json_build_array(e.account_id,e.request_id)::text AS identity, 'restrict' AS effect FROM resume_evidence_updates e WHERE e.account_id=? AND e.version=?
                    UNION SELECT 'career_skill_session', json_build_array(s.assessment_id)::text, 'cascade' FROM career_skill_sessions s JOIN career_assessments a ON a.account_id=s.account_id AND a.id=s.assessment_id LEFT JOIN mentor_main_conversations c ON c.id=s.conversation_id WHERE a.account_id=? AND (a.resume_version=? OR (c.account_id=a.account_id AND c.first_resume_version=?))
                    UNION SELECT 'direction_change_proposal', json_build_array(p.id)::text, 'cascade' FROM direction_change_proposals p JOIN career_assessments a ON a.account_id=p.account_id AND (a.id=p.old_assessment_id OR a.id=p.confirmed_assessment_id) WHERE a.account_id=? AND a.resume_version=?
                    UNION SELECT 'legacy_capability_migration', json_build_array(m.account_id,m.assessment_id)::text, 'cascade' FROM legacy_capability_migrations m JOIN career_assessments a ON a.account_id=m.account_id AND a.id=m.assessment_id WHERE a.account_id=? AND a.resume_version=?
                    UNION SELECT 'legacy_capability_unmapped', json_build_array(m.account_id,m.source_type,m.source_id)::text, 'cascade' FROM legacy_capability_unmapped m JOIN career_assessments a ON a.account_id=m.account_id AND a.id=m.assessment_id WHERE a.account_id=? AND a.resume_version=?
                    UNION SELECT 'learning_topic_chat', json_build_array(t.conversation_id,t.capability_id)::text, 'cascade' FROM learning_topic_chats t JOIN mentor_main_conversations c ON c.id=t.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                    UNION SELECT 'interview_topic_chat', json_build_array(t.session_id,t.topic_index)::text, 'cascade' FROM interview_topic_chats t JOIN mentor_side_chats s ON s.id=t.side_chat_id JOIN mentor_main_conversations c ON c.id=s.conversation_id WHERE c.account_id=? AND c.first_resume_version=?
                ) refs ORDER BY type, identity LIMIT 501
                """, (rs, row) -> new Reference(rs.getString(1), rs.getString(2), rs.getString(3)),
                accountId, version, accountId, version, version, accountId, version, accountId, version,
                accountId, version, accountId, version, accountId, version);
            budget.consume(affected.size());
            references.addAll(affected);
            if (Boolean.TRUE.equals(jdbc.queryForObject(CROSS_ACCOUNT_SKILL_DEPENDENCY, Boolean.class,
                    accountId, version, accountId, version))) {
                references.add(new Reference("cross_account_skill_session", "[]", "review_required"));
            }
            if (references.size() > 500) throw tooLarge();
        }
        var dependencies = traverse(accountId, selected, budget);
        dependencies.addAll(cascadeRoots);
        dependencies.addAll(traverse(accountId, cascadeRoots, budget));
        dependencies.removeAll(selected);
        if (dependencies.size() > 500) throw tooLarge();
        var sharedDependencies = traverse(accountId, sharedRoots, budget);
        sharedDependencies.removeAll(selected);
        sharedDependencies.removeAll(dependencies);
        var dependencyOrder = java.util.Comparator.comparing(Dependency::type).thenComparingLong(Dependency::id);
        var sharedOrder = java.util.Comparator.comparing(SharedSource::type).thenComparing(SharedSource::id);
        return new PreviewSnapshot(List.copyOf(objects), dependencies.stream().sorted(dependencyOrder).toList(),
                shared.stream().sorted(sharedOrder).toList(), sharedDependencies.stream().sorted(dependencyOrder).toList(),
                references.stream().sorted(java.util.Comparator.comparing(Reference::type).thenComparing(Reference::identity)).toList(),
                hashes.stream().sorted().toList(), List.copyOf(fileState), List.copyOf(ocrState));
    }

    private String fingerprint(PreviewSnapshot snapshot) {
        try {
            byte[] bytes = json.writeValueAsBytes(snapshot);
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(previewKey, "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private java.util.LinkedHashSet<Dependency> traverse(long accountId, java.util.Set<Dependency> roots, PreviewBudget budget) {
        var discovered = new java.util.LinkedHashSet<>(roots);
        var frontier = new java.util.LinkedHashSet<>(roots);
        while (!frontier.isEmpty()) {
            var next = new ArrayList<Dependency>();
            var turns = frontier.stream().filter(d -> d.type().equals("turn")).map(Dependency::id).toList();
            if (!turns.isEmpty()) {
                var args = new ArrayList<Object>();
                args.add(accountId); args.addAll(turns);
                next.addAll(jdbc.query("SELECT n.id FROM mentor_memory_notes n JOIN mentor_main_conversations c ON c.id=n.conversation_id WHERE c.account_id=? AND n.source_turn_id IN (" + placeholders(turns.size()) + ") ORDER BY n.id LIMIT 501",
                        (rs, row) -> new Dependency("note", rs.getLong(1)), args.toArray()));
            }
            for (String type : List.of("note", "turn", "file", "resume")) {
                var ids = frontier.stream().filter(d -> d.type().equals(type)).map(d -> Long.toString(d.id())).toList();
                if (ids.isEmpty()) continue;
                var args = new ArrayList<Object>();
                args.add(accountId); args.add(type.toUpperCase(java.util.Locale.ROOT)); args.addAll(ids);
                next.addAll(jdbc.query("SELECT DISTINCT s.turn_id FROM mentor_generation_sources s JOIN mentor_main_conversations c ON c.id=s.conversation_id WHERE c.account_id=? AND s.source_type=? AND s.source_id IN (" + placeholders(ids.size()) + ") ORDER BY s.turn_id LIMIT 501",
                        (rs, row) -> new Dependency("turn", rs.getLong(1)), args.toArray()));
            }
            budget.consume(next.size());
            var following = new java.util.LinkedHashSet<Dependency>();
            for (var dependency : next) if (discovered.add(dependency)) following.add(dependency);
            if (discovered.size() > 500) throw tooLarge();
            frontier = following;
        }
        discovered.removeAll(roots);
        return discovered;
    }

    private String placeholders(int count) { return String.join(",", java.util.Collections.nCopies(count, "?")); }

    private ResponseStatusException tooLarge() { return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "关联资料过多，无法安全预览"); }
    private class PreviewBudget {
        private int rows;
        void consume(int amount) { rows += amount; if (amount > 500 || rows > 5000) throw tooLarge(); }
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ, propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public ForgetResult confirm(long accountId, String proposalId, Scope scope, boolean consent) {
        if (!consent) throw bad("请明确确认遗忘范围");
        UUID id;
        try { id = UUID.fromString(proposalId); } catch (RuntimeException e) { throw bad("请求编号无效"); }
        validate(scope);
        var rows = jdbc.queryForList("SELECT proposed_scope::text, preview_fingerprint FROM mentor_forget_requests WHERE id=? AND account_id=? AND created_at > now()-interval '24 hours' FOR UPDATE", id, accountId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到遗忘请求");
        if (rows.getFirst().get("proposed_scope") == null || !json.readTree((String) rows.getFirst().get("proposed_scope")).equals(json.readTree(json.writeValueAsString(scope))))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "确认范围与预览不一致");
        String expected = (String) rows.getFirst().get("preview_fingerprint");
        String actual;
        try { actual = fingerprint(snapshot(accountId, scope)); }
        catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == 404 || e.getStatusCode().value() == 422)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "预览已变更，请重新预览");
            throw e;
        }
        if (expected == null || !expected.equals(actual))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "预览已变更，请重新预览");
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "遗忘功能尚未开放，请稍后再试");
    }

    private void preview(List<PreviewObject> objects, List<Long> ids, String type, String sql, long owner) {
        for (Long id : ids) {
            List<String> rows = jdbc.queryForList(sql, String.class, owner, id);
            if (rows.size() != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到所选资料");
            objects.add(new PreviewObject(type, id, rows.getFirst()));
        }
    }
    private void validate(Scope scope) {
        if (scope == null || scope.notes() == null || scope.turns() == null || scope.files() == null || scope.resumes() == null)
            throw bad("请明确选择处理范围");
        int total = 0;
        for (List<Long> ids : List.of(scope.notes(), scope.turns(), scope.files(), scope.resumes())) {
            if (ids.stream().anyMatch(id -> id == null || id <= 0) || ids.size() != ids.stream().distinct().count()) throw bad("对象无效或重复");
            total += ids.size();
        }
        if (total == 0 || total > 100) throw bad("请选择一至一百项资料");
    }
    private ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private record PreviewSnapshot(List<PreviewObject> objects, List<Dependency> dependencies, List<SharedSource> sharedSources, List<Dependency> sharedDependencies, List<Reference> references, List<String> hashes, List<String> fileState, List<String> ocrState) {}
    // Report only the presence of an invalid legacy link, never the other account's identifiers.
    static final String CROSS_ACCOUNT_SKILL_DEPENDENCY = """
            SELECT EXISTS (
                SELECT 1 FROM career_skill_sessions s
                JOIN career_assessments a ON a.account_id=s.account_id AND a.id=s.assessment_id
                JOIN mentor_main_conversations c ON c.id=s.conversation_id
                WHERE c.account_id <> s.account_id
                  AND ((a.account_id=? AND a.resume_version=?)
                       OR (c.account_id=? AND c.first_resume_version=?))
            )
            """;

    record Scope(List<Long> notes, List<Long> turns, List<Long> files, List<Long> resumes) {}
    record PreviewObject(String type, long id, String description) {}
    record Dependency(String type, long id) {}
    record SharedSource(String type, String id) {}
    record Reference(String type, String identity, String effect) {}
    record ForgetProposal(String id, String description, Scope scope, List<PreviewObject> objects, List<Dependency> dependencies, List<SharedSource> sharedSources, List<Dependency> sharedDependencies, List<Reference> references, boolean incompleteProvenance) {}
    record ForgetResult(String id, Scope scope) {}
}
