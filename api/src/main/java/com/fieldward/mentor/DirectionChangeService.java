package com.fieldward.mentor;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class DirectionChangeService {
    private final JdbcTemplate db;
    private final CareerDirections directions;
    DirectionChangeService(JdbcTemplate db, CareerDirections directions) { this.db = db; this.directions = directions; }
    record Proposal(UUID id, String introduction, List<String> shared, List<String> added, List<String> removed, String advice) {}
    record DirectionView(String directionId) {}
    private ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "方向变更不存在"); }
    private ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT, "当前方向已变更，请重新比较"); }
    void lock(long account) {
        if (db.query("SELECT id FROM accounts WHERE id=? FOR UPDATE", (r,n)->r.getLong(1), account).isEmpty()) throw missing();
    }
    private record Capability(String id, String title) {}
    private List<Capability> route(String direction) {
        return db.query("""
            SELECT i.capability_id,c.title FROM career_route_items i JOIN career_capabilities c ON c.id=i.capability_id
            WHERE i.direction_id=? AND i.version=(SELECT max(version) FROM career_route_versions WHERE direction_id=?)
            ORDER BY i.position
            """, (r,n) -> new Capability(r.getString(1),r.getString(2)), direction, direction);
    }
    @Transactional
    public Proposal propose(long account, String direction) {
        lock(account);
        var current = db.query("SELECT a.id,a.direction_id FROM career_targets t JOIN career_assessments a ON a.id=t.assessment_id AND a.account_id=t.account_id WHERE t.account_id=?", (r,n)->new Object[]{r.getLong(1),r.getString(2)}, account).stream().findFirst().orElseThrow(this::missing);
        String from = (String) current[1];
        if (from.equals(direction)) throw conflict();
        UUID id = UUID.randomUUID();
        var proposal = compare(id,from,direction);
        db.update("INSERT INTO direction_change_proposals(id,account_id,old_assessment_id,direction_id) VALUES (?,?,?,?)", id, account, current[0], direction);
        return proposal;
    }
    private Proposal compare(UUID id, String from, String direction) {
        directions.require(direction);
        String description = db.query("SELECT description FROM career_directions WHERE id=?", (rs, row) -> rs.getString(1), direction).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择一个有效的职业方向"));
        var old = route(from);
        var next = route(direction);
        var shared = next.stream().filter(old::contains).map(Capability::title).toList();
        var added = next.stream().filter(item -> !old.contains(item)).map(Capability::title).toList();
        var removed = old.stream().filter(item -> !next.contains(item)).map(Capability::title).toList();
        String counts = "新路线共 " + next.size() + " 项能力，与原路线重合 " + shared.size() + " 项，新增 " + added.size() + " 项。";
        String recommendation = shared.size() >= added.size()
                ? "如果新方向的工作更符合你的兴趣，切换值得考虑。重合能力的已有核验记录可以继续使用。"
                : "新内容占多数。建议先试学“" + added.getFirst() + "”，体验新方向的工作内容后再决定是否切换。";
        return new Proposal(id, description, shared, added, removed, counts + recommendation);

    }

    String chatText(String direction, Proposal proposal) {
        String name = db.queryForObject("SELECT title FROM career_directions WHERE id=?",String.class,direction);
        return "目标方向："+name+"。"+proposal.introduction()+"\n\n共同能力："+labels(proposal.shared())
            +"\n\n新增能力："+labels(proposal.added())+"\n\n移除能力："+labels(proposal.removed())+"\n\n"+proposal.advice();
    }
    private String labels(List<String> items) { return items.isEmpty() ? "无" : String.join("、",items); }

    record ChatAction(UUID id,String status) {}
    private record ChatComparison(UUID id, String state, String from, String target, String shown) {}
    ChatAction action(long turn) {
        var comparison = db.query("""
            SELECT p.id,CASE WHEN p.confirmed_assessment_id IS NOT NULL THEN 'CONFIRMED'
              WHEN p.cancelled_at IS NOT NULL THEN 'CANCELLED'
              WHEN t.assessment_id IS DISTINCT FROM p.old_assessment_id THEN 'STALE'
              ELSE 'PENDING' END,a.direction_id,p.direction_id,m.mentor_reply
            FROM direction_change_proposals p
            JOIN career_assessments a ON a.id=p.old_assessment_id AND a.account_id=p.account_id
            JOIN mentor_turns m ON m.id=p.chat_turn_id
            LEFT JOIN career_targets t ON t.account_id=p.account_id WHERE p.chat_turn_id=?
            """, (r,n) -> new ChatComparison(r.getObject(1,UUID.class), r.getString(2), r.getString(3),
                    r.getString(4), r.getString(5)), turn).stream().findFirst().orElse(null);
        if (comparison == null) return null;
        String state = comparison.state();
        if (state.equals("PENDING") && !stillMatches(comparison.id(), comparison.from(), comparison.target(), comparison.shown()))
            state = "STALE";
        return new ChatAction(comparison.id(), state);
    }
    private boolean stillMatches(UUID id, String from, String target, String shown) {
        try {
            return chatText(target, compare(id, from, target)).equals(shown);
        } catch (ResponseStatusException unavailable) {
            if (unavailable.getStatusCode().equals(HttpStatus.BAD_REQUEST)) return false;
            throw unavailable;
        }
    }
    @Transactional
    public void cancel(long account, UUID id) {
        lock(account);
        if (db.update("UPDATE direction_change_proposals SET cancelled_at=COALESCE(cancelled_at,now()) WHERE id=? AND account_id=? AND confirmed_assessment_id IS NULL",id,account)==0)
            throw missing();
    }
    private record StoredProposal(long fromAssessment, String direction, Long confirmedAssessment, Long chatTurn, boolean cancelled) {}
    @Transactional
    public DirectionView confirmDirectionChange(long account, UUID id) {
        lock(account);
        var proposal = db.query("""
            SELECT old_assessment_id,direction_id,confirmed_assessment_id,chat_turn_id,cancelled_at IS NOT NULL
            FROM direction_change_proposals WHERE id=? AND account_id=? FOR UPDATE
            """, (r,n) -> new StoredProposal(r.getLong(1), r.getString(2), r.getObject(3, Long.class),
                r.getObject(4, Long.class), r.getBoolean(5)), id, account).stream().findFirst().orElseThrow(this::missing);
        String direction = proposal.direction();
        Long active = db.query("SELECT assessment_id FROM career_targets WHERE account_id=?", (r,n)->r.getLong(1), account).stream().findFirst().orElseThrow(this::missing);
        if (proposal.confirmedAssessment() != null) {
            String currentDirection = db.queryForObject("SELECT direction_id FROM career_assessments WHERE account_id=? AND id=?", String.class, account, active);
            if (!direction.equals(currentDirection)) throw conflict();
            return new DirectionView(direction);
        }
        if (active != proposal.fromAssessment() || proposal.cancelled()) throw conflict();
        if (proposal.chatTurn() != null) {
            String from = db.queryForObject("SELECT direction_id FROM career_assessments WHERE id=? AND account_id=?",String.class,active,account);
            String shown = db.queryForObject("SELECT mentor_reply FROM mentor_turns WHERE id=?",String.class, proposal.chatTurn());
            if (!stillMatches(id, from, direction, shown))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"方向或路线已经更新，请重新比较。");
        }
        Long version = db.queryForObject("SELECT max(version) FROM resume_versions WHERE account_id=?", Long.class, account);
        String digest = id.toString().replace("-", "") + "0".repeat(32);
        Long assessment = db.queryForObject("INSERT INTO career_assessments(account_id,resume_version,direction_id,source_digest,status,attempt) VALUES (?,?,?,?,'WAITING_TEXT',1) RETURNING id", Long.class, account, version, direction, digest);
        db.update("UPDATE career_targets SET assessment_id=? WHERE account_id=?", assessment, account);
        db.update("UPDATE direction_change_proposals SET confirmed_assessment_id=? WHERE id=? AND account_id=?", assessment, id, account);
        return new DirectionView(direction);
    }
}
